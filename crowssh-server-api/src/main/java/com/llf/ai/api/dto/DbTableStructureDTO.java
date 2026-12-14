package com.llf.ai.api.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class DbTableStructureDTO {
    private String database;
    private String table;
    private String tableType;
    private String engine;
    private String tableCollation;
    private String tableComment;
    private Long estimatedRows;
    private Long sizeBytes;
    private List<String> primaryKeyColumns;
    private boolean editable;
    private String readOnlyReason;
    private List<ColumnDetailDTO> columns;
    private List<IndexDetailDTO> indexes;
    private List<ForeignKeyDTO> foreignKeys;

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ColumnDetailDTO {
        private int ordinal;
        private String name;
        private String dataType;
        private String columnType;
        private boolean nullable;
        private String defaultValue;
        private String keyType;
        private String extra;
        private String comment;
        private Long characterMaximumLength;
        private Integer numericPrecision;
        private Integer numericScale;
        private String charset;
        private String collation;
        private boolean autoIncrement;
        private boolean generated;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class IndexDetailDTO {
        private String name;
        private boolean unique;
        private String indexType;
        private List<String> columns;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ForeignKeyDTO {
        private String constraintName;
        private String columnName;
        private String referencedDatabase;
        private String referencedTable;
        private String referencedColumn;
        private String updateRule;
        private String deleteRule;
    }
}
