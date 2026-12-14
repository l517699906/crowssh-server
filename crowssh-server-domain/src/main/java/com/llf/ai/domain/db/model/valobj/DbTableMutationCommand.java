package com.llf.ai.domain.db.model.valobj;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public record DbTableMutationCommand(
        String database,
        String table,
        List<Map<String, Object>> inserts,
        List<RowUpdate> updates,
        List<Map<String, Object>> deletes,
        boolean dryRun
) {
    public record RowUpdate(Map<String, Object> primaryKey, Map<String, Object> changes) {
        public RowUpdate {
            primaryKey = primaryKey == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(primaryKey));
            changes = changes == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(changes));
        }
    }

    public DbTableMutationCommand {
        MysqlIdentifiers.requireValid(database, "数据库");
        MysqlIdentifiers.requireValid(table, "表");
        inserts = inserts == null ? List.of() : inserts.stream()
                .map(row -> row == null ? Map.<String, Object>of() : Collections.unmodifiableMap(new LinkedHashMap<>(row)))
                .toList();
        updates = updates == null ? List.of() : List.copyOf(updates);
        deletes = deletes == null ? List.of() : deletes.stream()
                .map(pk -> pk == null ? Map.<String, Object>of() : Collections.unmodifiableMap(new LinkedHashMap<>(pk)))
                .toList();
    }

    public int totalOperations() {
        return inserts.size() + updates.size() + deletes.size();
    }
}
