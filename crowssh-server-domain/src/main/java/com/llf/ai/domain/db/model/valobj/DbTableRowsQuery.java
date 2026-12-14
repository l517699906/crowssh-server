package com.llf.ai.domain.db.model.valobj;

import java.util.List;

public record DbTableRowsQuery(
        String database,
        String table,
        int page,
        int pageSize,
        List<String> columns,
        List<SortItem> sorts,
        List<FilterItem> filters,
        String quickSearch,
        CountMode countMode
) {
    public enum SortDirection { ASC, DESC }

    public enum FilterOperator {
        EQ, NEQ, GT, GTE, LT, LTE, LIKE, NOT_LIKE, IN, IS_NULL, IS_NOT_NULL
    }

    public enum CountMode { ESTIMATED, EXACT, NONE }

    public record SortItem(String column, SortDirection direction) { }

    public record FilterItem(String column, FilterOperator operator, Object value, List<Object> values) { }

    public DbTableRowsQuery {
        MysqlIdentifiers.requireValid(database, "数据库");
        MysqlIdentifiers.requireValid(table, "表");
        page = Math.max(1, page);
        pageSize = Math.max(1, Math.min(pageSize, 500));
        columns = columns == null ? List.of() : List.copyOf(columns);
        sorts = sorts == null ? List.of() : List.copyOf(sorts);
        filters = filters == null ? List.of() : List.copyOf(filters);
        countMode = countMode == null ? CountMode.ESTIMATED : countMode;
    }
}
