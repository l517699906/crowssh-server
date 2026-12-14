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
public class DbTableRowsResponseDTO {
    private String database;
    private String table;
    private int page;
    private int pageSize;
    private boolean hasMore;
    private Long totalRows;
    private boolean totalRowsExact;
    private List<String> primaryKeyColumns;
    private boolean editable;
    private String readOnlyReason;
    private List<DbQueryResultDTO.ColumnDTO> columns;
    private List<List<String>> rows;
    private boolean truncated;
    private List<String> truncationReasons;
    private long executionMillis;
    private String previewSql;
}
