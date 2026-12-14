package com.llf.ai.trigger.http.db;

import com.llf.ai.api.dto.DbSchemaDTO;
import com.llf.ai.api.dto.DbTableDdlDTO;
import com.llf.ai.api.dto.DbTableStructureDTO;
import com.llf.ai.api.response.Response;
import com.llf.ai.domain.db.model.entity.DbSchemaEntity;
import com.llf.ai.domain.db.model.entity.DbTableDdlEntity;
import com.llf.ai.domain.db.model.entity.DbTableStructureEntity;
import com.llf.ai.domain.db.service.IDbMetadataService;
import com.llf.ai.domain.db.service.IDbTableBrowseService;
import com.llf.ai.types.enums.ResponseCode;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;
import java.util.List;

@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(name = "crowssh.db.enabled", havingValue = "true")
@RestController
@RequestMapping("/api/v1/db/metadata")
public class DbMetadataController {
    private final IDbMetadataService metadataService;
    private final IDbTableBrowseService tableBrowseService;

    public DbMetadataController(IDbMetadataService metadataService) {
        this.metadataService = metadataService;
        this.tableBrowseService = null;
    }

    @Autowired
    public DbMetadataController(IDbMetadataService metadataService,
                                ObjectProvider<IDbTableBrowseService> tableBrowseServiceProvider) {
        this.metadataService = metadataService;
        this.tableBrowseService = tableBrowseServiceProvider == null ? null : tableBrowseServiceProvider.getIfAvailable();
    }

    @org.springframework.web.bind.annotation.PostMapping("refresh_capabilities")
    public Response<java.util.Map<String, String>> refreshCapabilities(@RequestParam String dbSessionId, Principal principal) {
        return success(metadataService.refreshCapabilities(principal.getName(), dbSessionId).entrySet().stream()
                .collect(java.util.stream.Collectors.toUnmodifiableMap(java.util.Map.Entry::getKey, e -> e.getValue().name())));
    }

    @GetMapping("databases")
    public Response<List<String>> databases(@RequestParam String dbSessionId,
                                          @RequestParam(defaultValue = "false") boolean includeSystem,
                                          Principal principal) {
        if (!includeSystem) {
            return success(metadataService.listDatabases(principal.getName(), dbSessionId));
        }
        return success(requireTableBrowseService().listDatabases(principal.getName(), dbSessionId, true));
    }

    @GetMapping("tables")
    public Response<List<DbSchemaDTO>> tables(@RequestParam String dbSessionId,
                                              @RequestParam String database,
                                              Principal principal) {
        return success(metadataService.listTables(principal.getName(), dbSessionId, database).stream()
                .map(this::toSchema).toList());
    }

    @GetMapping("table")
    public Response<DbSchemaDTO> table(@RequestParam String dbSessionId,
                                       @RequestParam String database,
                                       @RequestParam String table,
                                       Principal principal) {
        return success(toSchema(metadataService.describeTable(principal.getName(), dbSessionId, database, table)));
    }

    @GetMapping("table/structure")
    public Response<DbTableStructureDTO> tableStructure(@RequestParam String dbSessionId,
                                                        @RequestParam String database,
                                                        @RequestParam String table,
                                                        @RequestParam(defaultValue = "false") boolean refresh,
                                                        Principal principal) {
        DbTableStructureEntity entity = requireTableBrowseService()
                .getTableStructure(principal.getName(), dbSessionId, database, table, refresh);
        return success(toStructureDto(entity));
    }

    @GetMapping("table/ddl")
    public Response<DbTableDdlDTO> tableDdl(@RequestParam String dbSessionId,
                                            @RequestParam String database,
                                            @RequestParam String table,
                                            Principal principal) {
        DbTableDdlEntity entity = requireTableBrowseService()
                .getTableDdl(principal.getName(), dbSessionId, database, table);
        return success(DbTableDdlDTO.builder()
                .database(entity.getDatabase())
                .table(entity.getTable())
                .objectType(entity.getObjectType())
                .ddl(entity.getDdl())
                .build());
    }

    private IDbTableBrowseService requireTableBrowseService() {
        if (tableBrowseService == null) {
            throw new IllegalStateException("库表浏览服务未启用");
        }
        return tableBrowseService;
    }

    private DbTableStructureDTO toStructureDto(DbTableStructureEntity entity) {
        return DbTableStructureDTO.builder()
                .database(entity.getDatabase())
                .table(entity.getTable())
                .tableType(entity.getTableType())
                .engine(entity.getEngine())
                .tableCollation(entity.getTableCollation())
                .tableComment(entity.getTableComment())
                .estimatedRows(entity.getEstimatedRows())
                .sizeBytes(entity.getSizeBytes())
                .primaryKeyColumns(entity.getPrimaryKeyColumns())
                .editable(entity.isEditable())
                .readOnlyReason(entity.getReadOnlyReason())
                .columns(entity.getColumns() == null ? List.of() : entity.getColumns().stream()
                        .map(col -> DbTableStructureDTO.ColumnDetailDTO.builder()
                                .ordinal(col.getOrdinal())
                                .name(col.getName())
                                .dataType(col.getDataType())
                                .columnType(col.getColumnType())
                                .nullable(col.isNullable())
                                .defaultValue(col.getDefaultValue())
                                .keyType(col.getKeyType())
                                .extra(col.getExtra())
                                .comment(col.getComment())
                                .characterMaximumLength(col.getCharacterMaximumLength())
                                .numericPrecision(col.getNumericPrecision())
                                .numericScale(col.getNumericScale())
                                .charset(col.getCharset())
                                .collation(col.getCollation())
                                .autoIncrement(col.isAutoIncrement())
                                .generated(col.isGenerated())
                                .build())
                        .toList())
                .indexes(entity.getIndexes() == null ? List.of() : entity.getIndexes().stream()
                        .map(idx -> DbTableStructureDTO.IndexDetailDTO.builder()
                                .name(idx.getName())
                                .unique(idx.isUnique())
                                .indexType(idx.getIndexType())
                                .columns(idx.getColumns())
                                .build())
                        .toList())
                .foreignKeys(entity.getForeignKeys() == null ? List.of() : entity.getForeignKeys().stream()
                        .map(fk -> DbTableStructureDTO.ForeignKeyDTO.builder()
                                .constraintName(fk.getConstraintName())
                                .columnName(fk.getColumnName())
                                .referencedDatabase(fk.getReferencedDatabase())
                                .referencedTable(fk.getReferencedTable())
                                .referencedColumn(fk.getReferencedColumn())
                                .updateRule(fk.getUpdateRule())
                                .deleteRule(fk.getDeleteRule())
                                .build())
                        .toList())
                .build();
    }

    private DbSchemaDTO toSchema(DbSchemaEntity entity) {
        return DbSchemaDTO.builder().database(entity.getDatabase()).name(entity.getName()).kind(entity.getKind())
                .engine(entity.getEngine()).estimatedRows(entity.getEstimatedRows()).sizeBytes(entity.getSizeBytes())
                .columns(entity.getColumns() == null ? List.of() : entity.getColumns().stream()
                        .map(column -> DbSchemaDTO.ColumnDTO.builder().ordinal(column.getOrdinal()).name(column.getName())
                                .typeName(column.getTypeName()).nullable(column.isNullable()).keyType(column.getKeyType())
                                .indexName(column.getIndexName())
                                .indexes(column.getIndexes().stream().map(index -> new DbSchemaDTO.IndexMemberDTO(
                                        index.name(), index.position(), index.unique(), index.type())).toList())
                                .build()).toList()).build();
    }

    private <T> Response<T> success(T data) {
        return Response.<T>builder().code(ResponseCode.SUCCESS.getCode()).info(ResponseCode.SUCCESS.getInfo()).data(data).build();
    }

    @org.springframework.web.bind.annotation.ExceptionHandler(com.llf.ai.domain.db.adapter.port.DbSessionBusyException.class)
    public Response<Void> busy(com.llf.ai.domain.db.adapter.port.DbSessionBusyException exception) {
        return failure(ResponseCode.DB_SESSION_BUSY, exception.getMessage());
    }

    @org.springframework.web.bind.annotation.ExceptionHandler(IllegalArgumentException.class)
    public Response<Void> invalid(IllegalArgumentException exception) {
        return failure(ResponseCode.ILLEGAL_PARAMETER, exception.getMessage());
    }

    @org.springframework.web.bind.annotation.ExceptionHandler(IllegalStateException.class)
    public Response<Void> unavailable(IllegalStateException exception) {
        return failure(ResponseCode.DB_CONTEXT_CHANGED, exception.getMessage());
    }

    private Response<Void> failure(ResponseCode code, String message) {
        return Response.<Void>builder().code(code.getCode()).info(message == null ? code.getInfo() : message).build();
    }
}
