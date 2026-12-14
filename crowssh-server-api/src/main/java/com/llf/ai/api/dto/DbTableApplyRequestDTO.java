package com.llf.ai.api.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;
import java.util.Map;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class DbTableApplyRequestDTO {
    private String dbSessionId;
    private String database;
    private String table;
    private List<Map<String, Object>> inserts;
    private List<RowUpdateDTO> updates;
    private List<Map<String, Object>> deletes;
    private Boolean dryRun;

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class RowUpdateDTO {
        private Map<String, Object> primaryKey;
        private Map<String, Object> changes;
    }
}
