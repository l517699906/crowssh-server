package com.llf.ai.domain.db.service.table;

import com.llf.ai.domain.db.adapter.port.IDbTableDataPort;
import com.llf.ai.domain.db.model.entity.DbTableDdlEntity;
import com.llf.ai.domain.db.model.entity.DbTableMutationResult;
import com.llf.ai.domain.db.model.entity.DbTableRowsPage;
import com.llf.ai.domain.db.model.entity.DbTableStructureEntity;
import com.llf.ai.domain.db.model.valobj.DbTableMutationCommand;
import com.llf.ai.domain.db.model.valobj.DbTableRowsQuery;
import com.llf.ai.domain.db.model.valobj.MysqlIdentifiers;
import com.llf.ai.domain.db.service.IDbTableBrowseService;
import com.llf.ai.domain.db.service.session.DbSessionService;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * HexHub / TablePlus 风格的控制台直接库表浏览与安全行操作服务：
 * 所有操作均绑定当前用户的 CONSOLE 会话，并通过物理表结构白名单校验列名与主键边界。
 */
@Service
public class DbTableBrowseService implements IDbTableBrowseService {

    static final int MAX_MUTATION_BATCH = 200;
    static final int MAX_IN_FILTER_VALUES = 200;
    private static final long CONSOLE_WAIT_MILLIS = 3000L;
    private static final long STRUCTURE_CACHE_TTL_MILLIS = 30_000L;
    private static final int MAX_STRUCTURE_CACHE_ENTRIES = 256;

    private final DbSessionService sessionService;
    private final IDbTableDataPort tableDataPort;
    private final Map<StructureCacheKey, CachedStructure> structureCache = new ConcurrentHashMap<>();

    public DbTableBrowseService(DbSessionService sessionService, IDbTableDataPort tableDataPort) {
        this.sessionService = sessionService;
        this.tableDataPort = tableDataPort;
    }

    @Override
    public List<String> listDatabases(String ownerId, String dbSessionId, boolean includeSystem) {
        return sessionService.executeConsoleTableOperation(ownerId, dbSessionId, CONSOLE_WAIT_MILLIS,
                ctx -> tableDataPort.listDatabases(ctx.handleId(), includeSystem, ctx.timeoutSeconds()));
    }

    @Override
    public DbTableStructureEntity getTableStructure(String ownerId, String dbSessionId,
                                                    String database, String table, boolean refresh) {
        MysqlIdentifiers.requireValid(database, "数据库");
        MysqlIdentifiers.requireValid(table, "表");
        return sessionService.executeConsoleTableOperation(ownerId, dbSessionId, CONSOLE_WAIT_MILLIS,
                ctx -> loadOrGetStructure(dbSessionId, ctx, database, table, refresh));
    }

    @Override
    public DbTableDdlEntity getTableDdl(String ownerId, String dbSessionId, String database, String table) {
        MysqlIdentifiers.requireValid(database, "数据库");
        MysqlIdentifiers.requireValid(table, "表");
        return sessionService.executeConsoleTableOperation(ownerId, dbSessionId, CONSOLE_WAIT_MILLIS,
                ctx -> tableDataPort.loadTableDdl(ctx.handleId(), database, table, ctx.timeoutSeconds()));
    }

    @Override
    public DbTableRowsPage queryTableRows(String ownerId, String dbSessionId, DbTableRowsQuery query) {
        if (query == null) {
            throw new IllegalArgumentException("表数据查询参数不能为空");
        }
        return sessionService.executeConsoleTableOperation(ownerId, dbSessionId, CONSOLE_WAIT_MILLIS, ctx -> {
            DbTableStructureEntity structure = loadOrGetStructure(
                    dbSessionId, ctx, query.database(), query.table(), false);
            DbTableRowsQuery normalized = normalizeRowsQuery(query, structure, ctx.maxRows());
            int effectiveMaxRows = Math.min(normalized.pageSize(), Math.max(1, ctx.maxRows()));
            return tableDataPort.queryTableRows(
                    ctx.handleId(), structure, normalized, effectiveMaxRows, ctx.timeoutSeconds());
        });
    }

    @Override
    public DbTableMutationResult applyMutations(String ownerId, String dbSessionId, DbTableMutationCommand command) {
        if (command == null || command.totalOperations() == 0) {
            throw new IllegalArgumentException("至少需要提交一条新增、修改或删除操作");
        }
        if (command.totalOperations() > MAX_MUTATION_BATCH) {
            throw new IllegalArgumentException("单次提交的行变更数量不能超过 " + MAX_MUTATION_BATCH + " 条");
        }
        return sessionService.executeConsoleTableOperation(ownerId, dbSessionId, CONSOLE_WAIT_MILLIS, ctx -> {
            DbTableStructureEntity structure = loadOrGetStructure(
                    dbSessionId, ctx, command.database(), command.table(), false);
            DbTableMutationCommand normalized = normalizeAndValidateMutation(command, structure);
            DbTableMutationResult result = tableDataPort.applyMutations(
                    ctx.handleId(), structure, normalized, ctx.timeoutSeconds());
            if (!command.dryRun()) {
                structureCache.remove(new StructureCacheKey(
                        dbSessionId, ctx.sessionGeneration(), command.database(), command.table()));
            }
            return result;
        });
    }

    private DbTableStructureEntity loadOrGetStructure(String dbSessionId,
                                                      DbSessionService.ConsoleTableContext ctx,
                                                      String database,
                                                      String table,
                                                      boolean refresh) {
        StructureCacheKey key = new StructureCacheKey(dbSessionId, ctx.sessionGeneration(), database, table);
        long now = System.currentTimeMillis();
        if (!refresh) {
            CachedStructure cached = structureCache.get(key);
            if (cached != null && cached.expiresAtMillis() > now) {
                return cached.structure();
            }
        }
        DbTableStructureEntity loaded = tableDataPort.loadTableStructure(
                ctx.handleId(), database, table, ctx.timeoutSeconds());
        if (structureCache.size() >= MAX_STRUCTURE_CACHE_ENTRIES) {
            evictExpiredStructures(now);
            if (structureCache.size() >= MAX_STRUCTURE_CACHE_ENTRIES) {
                structureCache.clear();
            }
        }
        structureCache.put(key, new CachedStructure(loaded, now + STRUCTURE_CACHE_TTL_MILLIS));
        return loaded;
    }

    private void evictExpiredStructures(long now) {
        structureCache.entrySet().removeIf(entry -> entry.getValue().expiresAtMillis() <= now);
    }

    private DbTableRowsQuery normalizeRowsQuery(DbTableRowsQuery query,
                                                DbTableStructureEntity structure,
                                                int connectionMaxRows) {
        Map<String, DbTableStructureEntity.ColumnDetail> columnsByLower = indexColumns(structure);
        List<String> columns = new ArrayList<>();
        for (String requested : query.columns()) {
            columns.add(requireColumn(columnsByLower, requested).getName());
        }
        List<DbTableRowsQuery.SortItem> sorts = new ArrayList<>();
        for (DbTableRowsQuery.SortItem sort : query.sorts()) {
            if (sort == null) throw new IllegalArgumentException("排序项不能为空");
            String canonical = requireColumn(columnsByLower, sort.column()).getName();
            DbTableRowsQuery.SortDirection direction = sort.direction() == null
                    ? DbTableRowsQuery.SortDirection.ASC : sort.direction();
            sorts.add(new DbTableRowsQuery.SortItem(canonical, direction));
        }
        List<DbTableRowsQuery.FilterItem> filters = new ArrayList<>();
        for (DbTableRowsQuery.FilterItem filter : query.filters()) {
            if (filter == null || filter.operator() == null) {
                throw new IllegalArgumentException("筛选条件和操作符不能为空");
            }
            String canonical = requireColumn(columnsByLower, filter.column()).getName();
            if (filter.operator() == DbTableRowsQuery.FilterOperator.IN) {
                if (filter.values() == null || filter.values().isEmpty()) {
                    throw new IllegalArgumentException("IN 筛选必须提供至少一个值");
                }
                if (filter.values().size() > MAX_IN_FILTER_VALUES) {
                    throw new IllegalArgumentException("IN 筛选值不能超过 " + MAX_IN_FILTER_VALUES + " 个");
                }
            } else if (filter.operator() != DbTableRowsQuery.FilterOperator.IS_NULL
                    && filter.operator() != DbTableRowsQuery.FilterOperator.IS_NOT_NULL
                    && filter.value() == null) {
                throw new IllegalArgumentException("筛选条件缺少比较值: " + canonical);
            }
            filters.add(new DbTableRowsQuery.FilterItem(canonical, filter.operator(), filter.value(), filter.values()));
        }
        int boundedPageSize = Math.max(1, Math.min(query.pageSize(), Math.min(500, Math.max(1, connectionMaxRows))));
        return new DbTableRowsQuery(query.database(), query.table(), query.page(), boundedPageSize,
                columns, sorts, filters, query.quickSearch(), query.countMode());
    }

    private DbTableMutationCommand normalizeAndValidateMutation(DbTableMutationCommand command,
                                                                DbTableStructureEntity structure) {
        if (!"BASE TABLE".equalsIgnoreCase(structure.getTableType())) {
            throw new IllegalArgumentException("视图或非基础表不支持直接行写入: " + structure.getTable());
        }
        Map<String, DbTableStructureEntity.ColumnDetail> columnsByLower = indexColumns(structure);
        List<String> pkColumns = structure.getPrimaryKeyColumns() == null
                ? List.of() : structure.getPrimaryKeyColumns();
        if ((!command.updates().isEmpty() || !command.deletes().isEmpty()) && pkColumns.isEmpty()) {
            throw new IllegalArgumentException("表缺少主键，禁止执行安全按行更新或删除");
        }

        List<Map<String, Object>> normalizedInserts = new ArrayList<>();
        for (Map<String, Object> row : command.inserts()) {
            if (row == null || row.isEmpty()) {
                throw new IllegalArgumentException("新增行数据不能为空");
            }
            normalizedInserts.add(normalizeColumnValues(columnsByLower, row, true));
        }

        List<DbTableMutationCommand.RowUpdate> normalizedUpdates = new ArrayList<>();
        for (DbTableMutationCommand.RowUpdate update : command.updates()) {
            if (update == null || update.changes().isEmpty()) {
                throw new IllegalArgumentException("更新操作必须指定修改列");
            }
            Map<String, Object> normalizedPk = normalizePrimaryKey(columnsByLower, pkColumns, update.primaryKey());
            Map<String, Object> normalizedChanges = normalizeColumnValues(columnsByLower, update.changes(), true);
            normalizedUpdates.add(new DbTableMutationCommand.RowUpdate(normalizedPk, normalizedChanges));
        }

        List<Map<String, Object>> normalizedDeletes = new ArrayList<>();
        for (Map<String, Object> pk : command.deletes()) {
            normalizedDeletes.add(normalizePrimaryKey(columnsByLower, pkColumns, pk));
        }

        return new DbTableMutationCommand(command.database(), command.table(),
                normalizedInserts, normalizedUpdates, normalizedDeletes, command.dryRun());
    }

    private Map<String, Object> normalizePrimaryKey(Map<String, DbTableStructureEntity.ColumnDetail> columnsByLower,
                                                      List<String> pkColumns,
                                                      Map<String, Object> providedPk) {
        if (providedPk == null || providedPk.isEmpty()) {
            throw new IllegalArgumentException("主键值不能为空");
        }
        Map<String, Object> normalizedInput = normalizeColumnValues(columnsByLower, providedPk, false);
        Map<String, Object> orderedPk = new LinkedHashMap<>();
        for (String pkColumn : pkColumns) {
            if (!normalizedInput.containsKey(pkColumn) || normalizedInput.get(pkColumn) == null) {
                throw new IllegalArgumentException("缺少完整主键字段: " + pkColumn);
            }
            orderedPk.put(pkColumn, normalizedInput.get(pkColumn));
        }
        if (normalizedInput.size() != pkColumns.size()) {
            throw new IllegalArgumentException("主键定位字段与表主键定义不匹配");
        }
        return orderedPk;
    }

    private Map<String, Object> normalizeColumnValues(Map<String, DbTableStructureEntity.ColumnDetail> columnsByLower,
                                                        Map<String, Object> values,
                                                        boolean rejectGenerated) {
        Map<String, Object> normalized = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : values.entrySet()) {
            DbTableStructureEntity.ColumnDetail col = requireColumn(columnsByLower, entry.getKey());
            if (rejectGenerated && col.isGenerated()) {
                throw new IllegalArgumentException("生成列不支持直接写入: " + col.getName());
            }
            normalized.put(col.getName(), entry.getValue());
        }
        return normalized;
    }

    private Map<String, DbTableStructureEntity.ColumnDetail> indexColumns(DbTableStructureEntity structure) {
        Map<String, DbTableStructureEntity.ColumnDetail> map = new LinkedHashMap<>();
        if (structure.getColumns() != null) {
            for (DbTableStructureEntity.ColumnDetail col : structure.getColumns()) {
                if (col.getName() != null) {
                    map.put(col.getName().toLowerCase(Locale.ROOT), col);
                }
            }
        }
        if (map.isEmpty()) {
            throw new IllegalArgumentException("目标表不存在或无可用列: " + structure.getDatabase() + "." + structure.getTable());
        }
        return map;
    }

    private DbTableStructureEntity.ColumnDetail requireColumn(Map<String, DbTableStructureEntity.ColumnDetail> columnsByLower,
                                                             String columnName) {
        MysqlIdentifiers.requireValid(columnName, "列");
        DbTableStructureEntity.ColumnDetail col = columnsByLower.get(columnName.toLowerCase(Locale.ROOT));
        if (col == null) {
            throw new IllegalArgumentException("未知列名: " + columnName);
        }
        return col;
    }

    private record StructureCacheKey(String dbSessionId, long sessionGeneration, String database, String table) { }

    private record CachedStructure(DbTableStructureEntity structure, long expiresAtMillis) { }
}
