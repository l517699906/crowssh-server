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
public class DbTableRowsRequestDTO {
    private String dbSessionId;
    private String database;
    private String table;
    private Integer page;
    private Integer pageSize;
    private List<String> columns;
    private List<SortItemDTO> sorts;
    private List<FilterItemDTO> filters;
    private String quickSearch;
    /** ESTIMATED | EXACT | NONE */
    private String countMode;

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class SortItemDTO {
        private String column;
        /** ASC | DESC */
        private String direction;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class FilterItemDTO {
        private String column;
        /** EQ | NEQ | GT | GTE | LT | LTE | LIKE | NOT_LIKE | IN | IS_NULL | IS_NOT_NULL */
        private String operator;
        private Object value;
        private List<Object> values;
    }
}
