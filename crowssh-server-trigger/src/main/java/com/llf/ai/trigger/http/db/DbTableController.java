package com.llf.ai.trigger.http.db;

import com.llf.ai.api.dto.DbQueryResultDTO;
import com.llf.ai.api.dto.DbTableApplyRequestDTO;
import com.llf.ai.api.dto.DbTableDeleteRequestDTO;
import com.llf.ai.api.dto.DbTableInsertRequestDTO;
import com.llf.ai.api.dto.DbTableMutationResponseDTO;
import com.llf.ai.api.dto.DbTableRowsRequestDTO;
import com.llf.ai.api.dto.DbTableRowsResponseDTO;
import com.llf.ai.api.dto.DbTableUpdateRequestDTO;
import com.llf.ai.api.response.Response;
import com.llf.ai.domain.db.adapter.port.DbSessionBusyException;
import com.llf.ai.domain.db.model.entity.DbTableMutationResult;
import com.llf.ai.domain.db.model.entity.DbTableRowsPage;
import com.llf.ai.domain.db.model.valobj.DbTableMutationCommand;
import com.llf.ai.domain.db.model.valobj.DbTableRowsQuery;
import com.llf.ai.domain.db.service.IDbTableBrowseService;
import com.llf.ai.types.enums.ResponseCode;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;
import java.util.List;
import java.util.Locale;

/**
 * HexHub / TablePlus 风格的直接库表数据浏览与安全行变更接口（仅面向用户 CONSOLE 会话）。
 */
@ConditionalOnProperty(name = "crowssh.db.enabled", havingValue = "true")
@RestController
@RequestMapping("/api/v1/db/table")
public class DbTableController {

    private final IDbTableBrowseService tableBrowseService;

    public DbTableController(IDbTableBrowseService tableBrowseService) {
        this.tableBrowseService = tableBrowseService;
    }

    @PostMapping("rows")
    public Response<DbTableRowsResponseDTO> rows(@RequestBody DbTableRowsRequestDTO request, Principal principal) {
        if (request == null || request.getDbSessionId() == null || request.getDbSessionId().isBlank()) {
            throw new IllegalArgumentException("dbSessionId 不能为空");
        }
        DbTableRowsQuery query = new DbTableRowsQuery(
                request.getDatabase(),
                request.getTable(),
                request.getPage() == null ? 1 : request.getPage(),
                request.getPageSize() == null ? 100 : request.getPageSize(),
                request.getColumns(),
                toSorts(request.getSorts()),
                toFilters(request.getFilters()),
                request.getQuickSearch(),
                parseCountMode(request.getCountMode())
        );
        DbTableRowsPage page = tableBrowseService.queryTableRows(principal.getName(), request.getDbSessionId(), query);
        return success(toRowsDto(page));
    }

    @PostMapping("insert")
    public Response<DbTableMutationResponseDTO> insert(@RequestBody DbTableInsertRequestDTO request, Principal principal) {
        if (request == null || request.getDbSessionId() == null || request.getDbSessionId().isBlank()) {
            throw new IllegalArgumentException("dbSessionId 不能为空");
        }
        DbTableMutationCommand command = new DbTableMutationCommand(
                request.getDatabase(),
                request.getTable(),
                request.getRows(),
                List.of(),
                List.of(),
                Boolean.TRUE.equals(request.getDryRun())
        );
        return success(toMutationDto(tableBrowseService.applyMutations(
                principal.getName(), request.getDbSessionId(), command)));
    }

    @PostMapping("update")
    public Response<DbTableMutationResponseDTO> update(@RequestBody DbTableUpdateRequestDTO request, Principal principal) {
        if (request == null || request.getDbSessionId() == null || request.getDbSessionId().isBlank()) {
            throw new IllegalArgumentException("dbSessionId 不能为空");
        }
        DbTableMutationCommand command = new DbTableMutationCommand(
                request.getDatabase(),
                request.getTable(),
                List.of(),
                List.of(new DbTableMutationCommand.RowUpdate(request.getPrimaryKey(), request.getChanges())),
                List.of(),
                Boolean.TRUE.equals(request.getDryRun())
        );
        return success(toMutationDto(tableBrowseService.applyMutations(
                principal.getName(), request.getDbSessionId(), command)));
    }

    @PostMapping("delete")
    public Response<DbTableMutationResponseDTO> delete(@RequestBody DbTableDeleteRequestDTO request, Principal principal) {
        if (request == null || request.getDbSessionId() == null || request.getDbSessionId().isBlank()) {
            throw new IllegalArgumentException("dbSessionId 不能为空");
        }
        DbTableMutationCommand command = new DbTableMutationCommand(
                request.getDatabase(),
                request.getTable(),
                List.of(),
                List.of(),
                request.getPrimaryKeys(),
                Boolean.TRUE.equals(request.getDryRun())
        );
        return success(toMutationDto(tableBrowseService.applyMutations(
                principal.getName(), request.getDbSessionId(), command)));
    }

    @PostMapping("apply")
    public Response<DbTableMutationResponseDTO> apply(@RequestBody DbTableApplyRequestDTO request, Principal principal) {
        if (request == null || request.getDbSessionId() == null || request.getDbSessionId().isBlank()) {
            throw new IllegalArgumentException("dbSessionId 不能为空");
        }
        List<DbTableMutationCommand.RowUpdate> updates = request.getUpdates() == null
                ? List.of()
                : request.getUpdates().stream()
                .map(item -> item == null ? null
                        : new DbTableMutationCommand.RowUpdate(item.getPrimaryKey(), item.getChanges()))
                .toList();
        DbTableMutationCommand command = new DbTableMutationCommand(
                request.getDatabase(),
                request.getTable(),
                request.getInserts(),
                updates,
                request.getDeletes(),
                Boolean.TRUE.equals(request.getDryRun())
        );
        return success(toMutationDto(tableBrowseService.applyMutations(
                principal.getName(), request.getDbSessionId(), command)));
    }

    private List<DbTableRowsQuery.SortItem> toSorts(List<DbTableRowsRequestDTO.SortItemDTO> sorts) {
        if (sorts == null || sorts.isEmpty()) return List.of();
        return sorts.stream()
                .map(s -> {
                    if (s == null) return null;
                    DbTableRowsQuery.SortDirection dir = parseSortDirection(s.getDirection());
                    return new DbTableRowsQuery.SortItem(s.getColumn(), dir);
                })
                .toList();
    }

    private DbTableRowsQuery.SortDirection parseSortDirection(String raw) {
        if (raw == null || raw.isBlank()) return DbTableRowsQuery.SortDirection.ASC;
        try {
            return DbTableRowsQuery.SortDirection.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("不支持的排序方向: " + raw);
        }
    }

    private List<DbTableRowsQuery.FilterItem> toFilters(List<DbTableRowsRequestDTO.FilterItemDTO> filters) {
        if (filters == null || filters.isEmpty()) return List.of();
        return filters.stream()
                .map(f -> {
                    if (f == null) return null;
                    DbTableRowsQuery.FilterOperator op = parseFilterOperator(f.getOperator());
                    return new DbTableRowsQuery.FilterItem(f.getColumn(), op, f.getValue(), f.getValues());
                })
                .toList();
    }

    private DbTableRowsQuery.FilterOperator parseFilterOperator(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("筛选操作符不能为空");
        }
        try {
            return DbTableRowsQuery.FilterOperator.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("不支持的筛选操作符: " + raw);
        }
    }

    private DbTableRowsQuery.CountMode parseCountMode(String raw) {
        if (raw == null || raw.isBlank()) return DbTableRowsQuery.CountMode.ESTIMATED;
        try {
            return DbTableRowsQuery.CountMode.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("不支持的行数统计模式: " + raw);
        }
    }

    private DbTableRowsResponseDTO toRowsDto(DbTableRowsPage page) {
        List<DbQueryResultDTO.ColumnDTO> columns = page.getColumns() == null
                ? List.of()
                : page.getColumns().stream()
                .map(col -> DbQueryResultDTO.ColumnDTO.builder()
                        .ordinal(col.getOrdinal())
                        .label(col.getLabel())
                        .typeName(col.getTypeName())
                        .jdbcType(col.getJdbcType())
                        .nullable(col.isNullable())
                        .precision(col.getPrecision())
                        .scale(col.getScale())
                        .build())
                .toList();
        return DbTableRowsResponseDTO.builder()
                .database(page.getDatabase())
                .table(page.getTable())
                .page(page.getPage())
                .pageSize(page.getPageSize())
                .hasMore(page.isHasMore())
                .totalRows(page.getTotalRows())
                .totalRowsExact(page.isTotalRowsExact())
                .primaryKeyColumns(page.getPrimaryKeyColumns())
                .editable(page.isEditable())
                .readOnlyReason(page.getReadOnlyReason())
                .columns(columns)
                .rows(page.getRows())
                .truncated(page.isTruncated())
                .truncationReasons(page.getTruncationReasons())
                .executionMillis(page.getExecutionMillis())
                .previewSql(page.getPreviewSql())
                .build();
    }

    private DbTableMutationResponseDTO toMutationDto(DbTableMutationResult result) {
        return DbTableMutationResponseDTO.builder()
                .database(result.getDatabase())
                .table(result.getTable())
                .dryRun(result.isDryRun())
                .insertedRows(result.getInsertedRows())
                .updatedRows(result.getUpdatedRows())
                .deletedRows(result.getDeletedRows())
                .affectedRows(result.getAffectedRows())
                .executionMillis(result.getExecutionMillis())
                .previewSqls(result.getPreviewSqls())
                .generatedKeys(result.getGeneratedKeys())
                .build();
    }

    private <T> Response<T> success(T data) {
        return Response.<T>builder()
                .code(ResponseCode.SUCCESS.getCode())
                .info(ResponseCode.SUCCESS.getInfo())
                .data(data)
                .build();
    }

    @ExceptionHandler(DbSessionBusyException.class)
    public Response<Void> busy(DbSessionBusyException exception) {
        return failure(ResponseCode.DB_SESSION_BUSY, exception.getMessage());
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public Response<Void> invalid(IllegalArgumentException exception) {
        return failure(ResponseCode.ILLEGAL_PARAMETER, exception.getMessage());
    }

    @ExceptionHandler(IllegalStateException.class)
    public Response<Void> unavailable(IllegalStateException exception) {
        return failure(ResponseCode.DB_CONTEXT_CHANGED, exception.getMessage());
    }

    private Response<Void> failure(ResponseCode code, String message) {
        return Response.<Void>builder()
                .code(code.getCode())
                .info(message == null ? code.getInfo() : message)
                .build();
    }
}
