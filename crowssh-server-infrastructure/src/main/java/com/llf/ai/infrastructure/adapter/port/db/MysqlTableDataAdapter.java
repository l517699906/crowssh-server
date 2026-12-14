package com.llf.ai.infrastructure.adapter.port.db;

import com.llf.ai.domain.db.adapter.port.IDbTableDataPort;
import com.llf.ai.domain.db.model.entity.DbQueryResultEntity;
import com.llf.ai.domain.db.model.entity.DbTableDdlEntity;
import com.llf.ai.domain.db.model.entity.DbTableMutationResult;
import com.llf.ai.domain.db.model.entity.DbTableRowsPage;
import com.llf.ai.domain.db.model.entity.DbTableStructureEntity;
import com.llf.ai.domain.db.model.valobj.DbTableMutationCommand;
import com.llf.ai.domain.db.model.valobj.DbTableRowsQuery;
import com.llf.ai.domain.db.model.valobj.MysqlIdentifiers;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

@Component
public class MysqlTableDataAdapter implements IDbTableDataPort {

    private static final int MAX_QUICK_SEARCH_COLUMNS = 12;
    private static final Set<String> NON_SEARCHABLE_TYPES = Set.of(
            "blob", "tinyblob", "mediumblob", "longblob", "binary", "varbinary", "bit",
            "geometry", "point", "linestring", "polygon", "multipoint", "multilinestring",
            "multipolygon", "geomcollection", "geometrycollection"
    );

    private final MysqlSessionPort sessionPort;

    public MysqlTableDataAdapter(MysqlSessionPort sessionPort) {
        this.sessionPort = sessionPort;
    }

    @Override
    public List<String> listDatabases(String handleId, boolean includeSystem, int timeoutSeconds) {
        String sql = includeSystem
                ? "SELECT SCHEMA_NAME FROM information_schema.SCHEMATA ORDER BY SCHEMA_NAME"
                : "SELECT SCHEMA_NAME FROM information_schema.SCHEMATA "
                + "WHERE SCHEMA_NAME NOT IN ('information_schema','performance_schema','mysql','sys') "
                + "ORDER BY SCHEMA_NAME";
        try {
            return sessionPort.withManagedConnection(handleId, "tbl_dbs_" + UUID.randomUUID(), timeoutSeconds, conn -> {
                try (PreparedStatement ps = conn.prepareStatement(sql)) {
                    ps.setMaxRows(2000);
                    List<String> databases = new ArrayList<>();
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            databases.add(rs.getString(1));
                        }
                    }
                    return List.copyOf(databases);
                }
            });
        } catch (SQLException e) {
            throw toDomainSqlException("读取数据库列表失败", e);
        }
    }

    @Override
    public DbTableStructureEntity loadTableStructure(String handleId, String database, String table, int timeoutSeconds) {
        MysqlIdentifiers.requireValid(database, "数据库");
        MysqlIdentifiers.requireValid(table, "表");
        try {
            return sessionPort.withManagedConnection(handleId, "tbl_struct_" + UUID.randomUUID(), timeoutSeconds, conn -> {
                TableMeta meta = readTableMeta(conn, database, table);
                List<DbTableStructureEntity.ColumnDetail> columns = readColumns(conn, database, table);
                if (meta == null && columns.isEmpty()) {
                    throw new IllegalArgumentException("数据库表不存在: " + database + "." + table);
                }
                List<DbTableStructureEntity.IndexDetail> indexes = readIndexes(conn, database, table);
                List<DbTableStructureEntity.ForeignKey> foreignKeys = readForeignKeys(conn, database, table);

                List<String> pkColumns = indexes.stream()
                        .filter(idx -> "PRIMARY".equalsIgnoreCase(idx.getName()))
                        .findFirst()
                        .map(DbTableStructureEntity.IndexDetail::getColumns)
                        .orElseGet(() -> columns.stream()
                                .filter(c -> "PRI".equalsIgnoreCase(c.getKeyType()))
                                .map(DbTableStructureEntity.ColumnDetail::getName)
                                .toList());

                String tableType = meta != null && meta.tableType() != null ? meta.tableType() : "BASE TABLE";
                boolean isBaseTable = "BASE TABLE".equalsIgnoreCase(tableType);
                boolean editable = isBaseTable && !pkColumns.isEmpty();
                String readOnlyReason = !isBaseTable
                        ? "视图或非基础表不支持直接行编辑"
                        : pkColumns.isEmpty() ? "表缺少主键，不支持安全行修改/删除（仍可浏览与新增）" : null;

                return DbTableStructureEntity.builder()
                        .database(database)
                        .table(table)
                        .tableType(tableType)
                        .engine(meta == null ? null : meta.engine())
                        .tableCollation(meta == null ? null : meta.collation())
                        .tableComment(meta == null ? null : meta.comment())
                        .estimatedRows(meta == null ? null : meta.estimatedRows())
                        .sizeBytes(meta == null ? null : meta.sizeBytes())
                        .primaryKeyColumns(List.copyOf(pkColumns))
                        .editable(editable)
                        .readOnlyReason(readOnlyReason)
                        .columns(List.copyOf(columns))
                        .indexes(List.copyOf(indexes))
                        .foreignKeys(List.copyOf(foreignKeys))
                        .build();
            });
        } catch (SQLException e) {
            throw toDomainSqlException("读取表结构失败", e);
        }
    }

    @Override
    public DbTableDdlEntity loadTableDdl(String handleId, String database, String table, int timeoutSeconds) {
        String qualified = MysqlIdentifiers.quote(database, "数据库") + "." + MysqlIdentifiers.quote(table, "表");
        try {
            return sessionPort.withManagedConnection(handleId, "tbl_ddl_" + UUID.randomUUID(), timeoutSeconds, conn -> {
                try (Statement st = conn.createStatement();
                     ResultSet rs = st.executeQuery("SHOW CREATE TABLE " + qualified)) {
                    if (!rs.next()) {
                        throw new IllegalArgumentException("无法读取建表 DDL: " + database + "." + table);
                    }
                    ResultSetMetaData md = rs.getMetaData();
                    String colLabel = md.getColumnLabel(2);
                    String objectType = colLabel != null && colLabel.toLowerCase(Locale.ROOT).contains("view")
                            ? "VIEW" : "TABLE";
                    return DbTableDdlEntity.builder()
                            .database(database)
                            .table(table)
                            .objectType(objectType)
                            .ddl(rs.getString(2))
                            .build();
                }
            });
        } catch (SQLException e) {
            throw toDomainSqlException("读取建表 DDL 失败", e);
        }
    }

    @Override
    public DbTableRowsPage queryTableRows(String handleId, DbTableStructureEntity structure, DbTableRowsQuery query,
                                          int maxRows, int timeoutSeconds) {
        long started = System.currentTimeMillis();
        BuiltRowsSql built = buildRowsSql(structure, query, maxRows);
        if (query.countMode() == DbTableRowsQuery.CountMode.ESTIMATED && built.whereClause().isEmpty()) {
            // Unfiltered browse can immediately reuse estimated table row count without an extra COUNT(*) RTT.
        }
        try {
            return sessionPort.withManagedConnection(handleId, "tbl_rows_" + UUID.randomUUID(), timeoutSeconds, conn -> {
                Long totalRows = null;
                boolean totalRowsExact = false;
                if (query.countMode() == DbTableRowsQuery.CountMode.EXACT) {
                    totalRows = executeCountQuery(conn, built.countSql(), built.whereParams());
                    totalRowsExact = true;
                } else if (query.countMode() == DbTableRowsQuery.CountMode.ESTIMATED && built.whereClause().isEmpty()) {
                    totalRows = structure.getEstimatedRows();
                }

                List<DbQueryResultEntity.DbColumnEntity> columns = new ArrayList<>();
                List<List<String>> rows = new ArrayList<>();
                List<String> truncationReasons = new ArrayList<>();
                boolean hasMore = false;
                boolean truncated = false;
                long totalBytes = 0;

                try (PreparedStatement ps = conn.prepareStatement(built.dataSql())) {
                    int idx = 1;
                    for (Object param : built.whereParams()) {
                        bindParameter(ps, idx++, param);
                    }
                    ps.setInt(idx++, built.limitPlusOne());
                    ps.setLong(idx, built.offset());
                    ps.setMaxRows(built.limitPlusOne());
                    try (ResultSet rs = ps.executeQuery()) {
                        ResultSetMetaData md = rs.getMetaData();
                        int colCount = md.getColumnCount();
                        for (int i = 1; i <= colCount; i++) {
                            columns.add(DbQueryResultEntity.DbColumnEntity.builder()
                                    .ordinal(i)
                                    .label(md.getColumnLabel(i))
                                    .typeName(md.getColumnTypeName(i))
                                    .jdbcType(md.getColumnType(i))
                                    .nullable(md.isNullable(i) != ResultSetMetaData.columnNoNulls)
                                    .precision(md.getPrecision(i))
                                    .scale(md.getScale(i))
                                    .build());
                        }
                        while (rs.next()) {
                            if (rows.size() >= built.effectivePageSize()) {
                                hasMore = true;
                                break;
                            }
                            List<String> row = new ArrayList<>(colCount);
                            for (int i = 1; i <= colCount; i++) {
                                String value = sessionPort.formatCellValue(
                                        rs, i, md.getColumnType(i), truncationReasons);
                                if (value != null) {
                                    totalBytes += value.getBytes(StandardCharsets.UTF_8).length;
                                }
                                if (totalBytes > sessionPort.getMaxResultBytes()) {
                                    row.add("[OMITTED]");
                                    truncated = true;
                                    if (!truncationReasons.contains("RESULT_LIMIT")) {
                                        truncationReasons.add("RESULT_LIMIT");
                                    }
                                } else {
                                    row.add(value);
                                }
                            }
                            rows.add(row);
                            if (totalBytes > sessionPort.getMaxResultBytes()) {
                                break;
                            }
                        }
                    }
                }
                if (!truncationReasons.isEmpty()) {
                    truncated = true;
                }
                long elapsed = Math.max(0L, System.currentTimeMillis() - started);
                return DbTableRowsPage.builder()
                        .database(structure.getDatabase())
                        .table(structure.getTable())
                        .page(query.page())
                        .pageSize(built.effectivePageSize())
                        .hasMore(hasMore)
                        .totalRows(totalRows)
                        .totalRowsExact(totalRowsExact)
                        .primaryKeyColumns(structure.getPrimaryKeyColumns())
                        .editable(structure.isEditable())
                        .readOnlyReason(structure.getReadOnlyReason())
                        .columns(columns)
                        .rows(rows)
                        .truncated(truncated)
                        .truncationReasons(truncationReasons)
                        .executionMillis(elapsed)
                        .previewSql(built.previewSql())
                        .build();
            });
        } catch (SQLException e) {
            throw toDomainSqlException("读取表数据失败", e);
        }
    }

    @Override
    public DbTableMutationResult applyMutations(String handleId, DbTableStructureEntity structure,
                                              DbTableMutationCommand command, int timeoutSeconds) {
        long started = System.currentTimeMillis();
        List<PreparedStatementSpec> specs = buildMutationSpecs(structure, command);
        List<String> previewSqls = specs.stream().map(PreparedStatementSpec::previewSql).toList();
        if (command.dryRun()) {
            return DbTableMutationResult.builder()
                    .database(command.database())
                    .table(command.table())
                    .dryRun(true)
                    .insertedRows(0)
                    .updatedRows(0)
                    .deletedRows(0)
                    .affectedRows(0)
                    .executionMillis(Math.max(0L, System.currentTimeMillis() - started))
                    .previewSqls(previewSqls)
                    .generatedKeys(List.of())
                    .build();
        }
        try {
            return sessionPort.withManagedConnection(handleId, "tbl_mut_" + UUID.randomUUID(), timeoutSeconds, conn -> {
                boolean useTransaction = specs.size() > 1 && conn.getAutoCommit();
                boolean autoCommitChanged = false;
                int inserted = 0;
                int updated = 0;
                int deleted = 0;
                List<String> generatedKeys = new ArrayList<>();
                try {
                    if (useTransaction) {
                        conn.setAutoCommit(false);
                        autoCommitChanged = true;
                    }
                    for (PreparedStatementSpec spec : specs) {
                        boolean returnKeys = spec.kind() == MutationKind.INSERT;
                        try (PreparedStatement ps = returnKeys
                                ? conn.prepareStatement(spec.sql(), Statement.RETURN_GENERATED_KEYS)
                                : conn.prepareStatement(spec.sql())) {
                            for (int i = 0; i < spec.params().size(); i++) {
                                bindParameter(ps, i + 1, spec.params().get(i));
                            }
                            int affected = ps.executeUpdate();
                            switch (spec.kind()) {
                                case INSERT -> {
                                    inserted += affected;
                                    try (ResultSet keys = ps.getGeneratedKeys()) {
                                        if (keys != null && keys.next()) {
                                            Object keyVal = keys.getObject(1);
                                            if (keyVal != null) generatedKeys.add(String.valueOf(keyVal));
                                        }
                                    }
                                }
                                case UPDATE -> updated += affected;
                                case DELETE -> deleted += affected;
                            }
                        }
                    }
                    if (autoCommitChanged) {
                        conn.commit();
                    }
                    return DbTableMutationResult.builder()
                            .database(command.database())
                            .table(command.table())
                            .dryRun(false)
                            .insertedRows(inserted)
                            .updatedRows(updated)
                            .deletedRows(deleted)
                            .affectedRows(inserted + updated + deleted)
                            .executionMillis(Math.max(0L, System.currentTimeMillis() - started))
                            .previewSqls(previewSqls)
                            .generatedKeys(List.copyOf(generatedKeys))
                            .build();
                } catch (SQLException | RuntimeException failure) {
                    if (autoCommitChanged) {
                        try {
                            conn.rollback();
                        } catch (SQLException rollbackError) {
                            failure.addSuppressed(rollbackError);
                        }
                    }
                    throw failure;
                } finally {
                    if (autoCommitChanged) {
                        try {
                            conn.setAutoCommit(true);
                        } catch (SQLException restoreError) {
                            try {
                                conn.close();
                            } catch (SQLException ignored) {
                                // ensure damaged connection cannot be reused if autocommit restoration fails
                            }
                            throw restoreError;
                        }
                    }
                }
            });
        } catch (SQLException e) {
            throw toDomainSqlException("提交表数据变更失败", e);
        }
    }

    BuiltRowsSql buildRowsSql(DbTableStructureEntity structure, DbTableRowsQuery query, int maxRows) {
        String qualifiedTable = MysqlIdentifiers.quote(structure.getDatabase(), "数据库")
                + "." + MysqlIdentifiers.quote(structure.getTable(), "表");
        List<String> selectedCols = query.columns().isEmpty()
                ? structure.getColumns().stream().map(DbTableStructureEntity.ColumnDetail::getName).toList()
                : query.columns();
        String projection = selectedCols.stream()
                .map(c -> MysqlIdentifiers.quote(c, "列"))
                .collect(Collectors.joining(", "));

        List<String> conditions = new ArrayList<>();
        List<Object> params = new ArrayList<>();
        for (DbTableRowsQuery.FilterItem filter : query.filters()) {
            String quotedCol = MysqlIdentifiers.quote(filter.column(), "列");
            switch (filter.operator()) {
                case EQ -> { conditions.add(quotedCol + " = ?"); params.add(filter.value()); }
                case NEQ -> { conditions.add(quotedCol + " <> ?"); params.add(filter.value()); }
                case GT -> { conditions.add(quotedCol + " > ?"); params.add(filter.value()); }
                case GTE -> { conditions.add(quotedCol + " >= ?"); params.add(filter.value()); }
                case LT -> { conditions.add(quotedCol + " < ?"); params.add(filter.value()); }
                case LTE -> { conditions.add(quotedCol + " <= ?"); params.add(filter.value()); }
                case LIKE -> {
                    conditions.add(quotedCol + " LIKE ? ESCAPE '\\\\'");
                    params.add(wrapLikePattern(filter.value()));
                }
                case NOT_LIKE -> {
                    conditions.add(quotedCol + " NOT LIKE ? ESCAPE '\\\\'");
                    params.add(wrapLikePattern(filter.value()));
                }
                case IN -> {
                    String placeholders = filter.values().stream().map(v -> "?").collect(Collectors.joining(", "));
                    conditions.add(quotedCol + " IN (" + placeholders + ")");
                    params.addAll(filter.values());
                }
                case IS_NULL -> conditions.add(quotedCol + " IS NULL");
                case IS_NOT_NULL -> conditions.add(quotedCol + " IS NOT NULL");
            }
        }

        if (query.quickSearch() != null && !query.quickSearch().isBlank()) {
            List<DbTableStructureEntity.ColumnDetail> searchable = structure.getColumns().stream()
                    .filter(col -> col.getDataType() == null
                            || !NON_SEARCHABLE_TYPES.contains(col.getDataType().toLowerCase(Locale.ROOT)))
                    .limit(MAX_QUICK_SEARCH_COLUMNS)
                    .toList();
            if (!searchable.isEmpty()) {
                String pattern = "%" + escapeLike(query.quickSearch().trim()) + "%";
                StringBuilder orClause = new StringBuilder("(");
                for (int i = 0; i < searchable.size(); i++) {
                    if (i > 0) orClause.append(" OR ");
                    orClause.append("CAST(").append(MysqlIdentifiers.quote(searchable.get(i).getName(), "列"))
                            .append(" AS CHAR) LIKE ? ESCAPE '\\\\'");
                    params.add(pattern);
                }
                orClause.append(")");
                conditions.add(orClause.toString());
            }
        }

        String whereClause = conditions.isEmpty() ? "" : " WHERE " + String.join(" AND ", conditions);
        String orderByClause = "";
        if (!query.sorts().isEmpty()) {
            orderByClause = " ORDER BY " + query.sorts().stream()
                    .map(s -> MysqlIdentifiers.quote(s.column(), "列")
                            + (s.direction() == DbTableRowsQuery.SortDirection.DESC ? " DESC" : " ASC"))
                    .collect(Collectors.joining(", "));
        }
        int effectivePageSize = Math.max(1, Math.min(query.pageSize(), Math.min(500, Math.max(1, maxRows))));
        long offset = (long) (query.page() - 1) * effectivePageSize;
        String baseSql = "SELECT " + projection + " FROM " + qualifiedTable + whereClause + orderByClause;
        String dataSql = baseSql + " LIMIT ? OFFSET ?";
        String countSql = "SELECT COUNT(*) FROM " + qualifiedTable + whereClause;
        String previewSql = baseSql + " LIMIT " + effectivePageSize + " OFFSET " + offset;
        return new BuiltRowsSql(dataSql, countSql, previewSql, whereClause, params,
                effectivePageSize, effectivePageSize + 1, offset);
    }

    List<PreparedStatementSpec> buildMutationSpecs(DbTableStructureEntity structure, DbTableMutationCommand command) {
        String qualifiedTable = MysqlIdentifiers.quote(structure.getDatabase(), "数据库")
                + "." + MysqlIdentifiers.quote(structure.getTable(), "表");
        List<PreparedStatementSpec> specs = new ArrayList<>();

        for (Map<String, Object> insert : command.inserts()) {
            List<String> cols = new ArrayList<>(insert.keySet());
            List<Object> params = cols.stream().map(insert::get).toList();
            String colList = cols.stream().map(c -> MysqlIdentifiers.quote(c, "列")).collect(Collectors.joining(", "));
            String placeholders = cols.stream().map(c -> "?").collect(Collectors.joining(", "));
            String sql = "INSERT INTO " + qualifiedTable + " (" + colList + ") VALUES (" + placeholders + ")";
            String literalValues = params.stream().map(MysqlTableDataAdapter::formatPreviewLiteral).collect(Collectors.joining(", "));
            String preview = "INSERT INTO " + qualifiedTable + " (" + colList + ") VALUES (" + literalValues + ")";
            specs.add(new PreparedStatementSpec(MutationKind.INSERT, sql, params, preview));
        }

        for (DbTableMutationCommand.RowUpdate update : command.updates()) {
            List<String> changeCols = new ArrayList<>(update.changes().keySet());
            List<String> pkCols = new ArrayList<>(update.primaryKey().keySet());
            List<Object> params = new ArrayList<>();
            changeCols.forEach(c -> params.add(update.changes().get(c)));
            pkCols.forEach(k -> params.add(update.primaryKey().get(k)));

            String setClause = changeCols.stream()
                    .map(c -> MysqlIdentifiers.quote(c, "列") + " = ?")
                    .collect(Collectors.joining(", "));
            String whereClause = pkCols.stream()
                    .map(k -> MysqlIdentifiers.quote(k, "列") + " = ?")
                    .collect(Collectors.joining(" AND "));
            String sql = "UPDATE " + qualifiedTable + " SET " + setClause + " WHERE " + whereClause + " LIMIT 1";

            String previewSet = changeCols.stream()
                    .map(c -> MysqlIdentifiers.quote(c, "列") + " = " + formatPreviewLiteral(update.changes().get(c)))
                    .collect(Collectors.joining(", "));
            String previewWhere = pkCols.stream()
                    .map(k -> MysqlIdentifiers.quote(k, "列") + " = " + formatPreviewLiteral(update.primaryKey().get(k)))
                    .collect(Collectors.joining(" AND "));
            String preview = "UPDATE " + qualifiedTable + " SET " + previewSet + " WHERE " + previewWhere + " LIMIT 1";
            specs.add(new PreparedStatementSpec(MutationKind.UPDATE, sql, params, preview));
        }

        for (Map<String, Object> deletePk : command.deletes()) {
            List<String> pkCols = new ArrayList<>(deletePk.keySet());
            List<Object> params = pkCols.stream().map(deletePk::get).toList();
            String whereClause = pkCols.stream()
                    .map(k -> MysqlIdentifiers.quote(k, "列") + " = ?")
                    .collect(Collectors.joining(" AND "));
            String sql = "DELETE FROM " + qualifiedTable + " WHERE " + whereClause + " LIMIT 1";
            String previewWhere = pkCols.stream()
                    .map(k -> MysqlIdentifiers.quote(k, "列") + " = " + formatPreviewLiteral(deletePk.get(k)))
                    .collect(Collectors.joining(" AND "));
            String preview = "DELETE FROM " + qualifiedTable + " WHERE " + previewWhere + " LIMIT 1";
            specs.add(new PreparedStatementSpec(MutationKind.DELETE, sql, params, preview));
        }
        return specs;
    }

    private TableMeta readTableMeta(Connection conn, String database, String table) throws SQLException {
        String sql = "SELECT TABLE_TYPE, ENGINE, TABLE_COLLATION, TABLE_COMMENT, TABLE_ROWS, "
                + "COALESCE(DATA_LENGTH,0)+COALESCE(INDEX_LENGTH,0) AS SIZE_BYTES "
                + "FROM information_schema.TABLES WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, database);
            ps.setString(2, table);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return null;
                Long rows = rs.getObject(5) == null ? null : rs.getLong(5);
                Long size = rs.getObject(6) == null ? null : rs.getLong(6);
                return new TableMeta(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rows, size);
            }
        }
    }

    private List<DbTableStructureEntity.ColumnDetail> readColumns(Connection conn, String database, String table)
            throws SQLException {
        String sql = "SELECT ORDINAL_POSITION, COLUMN_NAME, DATA_TYPE, COLUMN_TYPE, IS_NULLABLE, COLUMN_DEFAULT, "
                + "COLUMN_KEY, EXTRA, COLUMN_COMMENT, CHARACTER_MAXIMUM_LENGTH, NUMERIC_PRECISION, NUMERIC_SCALE, "
                + "CHARACTER_SET_NAME, COLLATION_NAME "
                + "FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ? ORDER BY ORDINAL_POSITION";
        List<DbTableStructureEntity.ColumnDetail> columns = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, database);
            ps.setString(2, table);
            ps.setMaxRows(2000);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String extra = rs.getString(8);
                    String upperExtra = extra == null ? "" : extra.toUpperCase(Locale.ROOT);
                    columns.add(DbTableStructureEntity.ColumnDetail.builder()
                            .ordinal(rs.getInt(1))
                            .name(rs.getString(2))
                            .dataType(rs.getString(3))
                            .columnType(rs.getString(4))
                            .nullable("YES".equalsIgnoreCase(rs.getString(5)))
                            .defaultValue(rs.getString(6))
                            .keyType(rs.getString(7))
                            .extra(extra)
                            .comment(rs.getString(9))
                            .characterMaximumLength(rs.getObject(10) == null ? null : rs.getLong(10))
                            .numericPrecision(rs.getObject(11) == null ? null : rs.getInt(11))
                            .numericScale(rs.getObject(12) == null ? null : rs.getInt(12))
                            .charset(rs.getString(13))
                            .collation(rs.getString(14))
                            .autoIncrement(upperExtra.contains("AUTO_INCREMENT"))
                            .generated(upperExtra.contains("GENERATED"))
                            .build());
                }
            }
        }
        return columns;
    }

    private List<DbTableStructureEntity.IndexDetail> readIndexes(Connection conn, String database, String table)
            throws SQLException {
        String sql = "SELECT INDEX_NAME, NON_UNIQUE, INDEX_TYPE, COLUMN_NAME "
                + "FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ? "
                + "ORDER BY INDEX_NAME, SEQ_IN_INDEX";
        Map<String, IndexAccumulator> grouped = new LinkedHashMap<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, database);
            ps.setString(2, table);
            ps.setMaxRows(2000);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String name = rs.getString(1);
                    boolean unique = rs.getInt(2) == 0;
                    String type = rs.getString(3);
                    String column = rs.getString(4);
                    IndexAccumulator acc = grouped.computeIfAbsent(name, ignored -> new IndexAccumulator(unique, type));
                    if (column != null) {
                        acc.columns.add(column);
                    }
                }
            }
        }
        return grouped.entrySet().stream()
                .map(entry -> DbTableStructureEntity.IndexDetail.builder()
                        .name(entry.getKey())
                        .unique(entry.getValue().unique)
                        .indexType(entry.getValue().type)
                        .columns(List.copyOf(entry.getValue().columns))
                        .build())
                .toList();
    }

    private List<DbTableStructureEntity.ForeignKey> readForeignKeys(Connection conn, String database, String table)
            throws SQLException {
        String sql = "SELECT k.CONSTRAINT_NAME, k.COLUMN_NAME, k.REFERENCED_TABLE_SCHEMA, k.REFERENCED_TABLE_NAME, "
                + "k.REFERENCED_COLUMN_NAME, r.UPDATE_RULE, r.DELETE_RULE "
                + "FROM information_schema.KEY_COLUMN_USAGE k "
                + "JOIN information_schema.REFERENTIAL_CONSTRAINTS r "
                + "ON k.CONSTRAINT_SCHEMA = r.CONSTRAINT_SCHEMA AND k.TABLE_NAME = r.TABLE_NAME "
                + "AND k.CONSTRAINT_NAME = r.CONSTRAINT_NAME "
                + "WHERE k.TABLE_SCHEMA = ? AND k.TABLE_NAME = ? AND k.REFERENCED_TABLE_NAME IS NOT NULL "
                + "ORDER BY k.CONSTRAINT_NAME, k.ORDINAL_POSITION";
        List<DbTableStructureEntity.ForeignKey> fks = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, database);
            ps.setString(2, table);
            ps.setMaxRows(1000);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    fks.add(DbTableStructureEntity.ForeignKey.builder()
                            .constraintName(rs.getString(1))
                            .columnName(rs.getString(2))
                            .referencedDatabase(rs.getString(3))
                            .referencedTable(rs.getString(4))
                            .referencedColumn(rs.getString(5))
                            .updateRule(rs.getString(6))
                            .deleteRule(rs.getString(7))
                            .build());
                }
            }
        }
        return fks;
    }

    private Long executeCountQuery(Connection conn, String countSql, List<Object> params) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(countSql)) {
            for (int i = 0; i < params.size(); i++) {
                bindParameter(ps, i + 1, params.get(i));
            }
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        }
    }

    private static void bindParameter(PreparedStatement ps, int index, Object value) throws SQLException {
        if (value == null) {
            ps.setObject(index, null);
        } else if (value instanceof Integer i) {
            ps.setInt(index, i);
        } else if (value instanceof Long l) {
            ps.setLong(index, l);
        } else if (value instanceof Double d) {
            ps.setDouble(index, d);
        } else if (value instanceof Float f) {
            ps.setFloat(index, f);
        } else if (value instanceof BigDecimal bd) {
            ps.setBigDecimal(index, bd);
        } else if (value instanceof Boolean b) {
            ps.setBoolean(index, b);
        } else {
            ps.setString(index, String.valueOf(value));
        }
    }

    private static String wrapLikePattern(Object value) {
        String raw = String.valueOf(value);
        if (raw.contains("%") || raw.contains("_")) {
            return raw;
        }
        return "%" + escapeLike(raw) + "%";
    }

    private static String escapeLike(String raw) {
        return raw.replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_");
    }

    private static String formatPreviewLiteral(Object value) {
        if (value == null) return "NULL";
        if (value instanceof Number || value instanceof Boolean) return String.valueOf(value);
        String text = String.valueOf(value);
        if (text.length() > 64) {
            text = text.substring(0, 64) + "...";
        }
        return "'" + text.replace("'", "''") + "'";
    }

    private static IllegalStateException toDomainSqlException(String prefix, SQLException e) {
        String sqlState = e.getSQLState() == null ? "UNKNOWN" : e.getSQLState();
        return new IllegalStateException(
                prefix + " (SQLState=" + sqlState + ", code=" + e.getErrorCode() + ")", e);
    }

    private record TableMeta(String tableType, String engine, String collation, String comment,
                             Long estimatedRows, Long sizeBytes) { }

    private static final class IndexAccumulator {
        final boolean unique;
        final String type;
        final List<String> columns = new ArrayList<>();

        IndexAccumulator(boolean unique, String type) {
            this.unique = unique;
            this.type = type;
        }
    }

    enum MutationKind { INSERT, UPDATE, DELETE }

    record PreparedStatementSpec(MutationKind kind, String sql, List<Object> params, String previewSql) { }

    record BuiltRowsSql(String dataSql, String countSql, String previewSql, String whereClause,
                        List<Object> whereParams, int effectivePageSize, int limitPlusOne, long offset) { }
}
