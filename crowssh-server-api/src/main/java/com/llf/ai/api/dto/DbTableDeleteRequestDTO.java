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
public class DbTableDeleteRequestDTO {
    private String dbSessionId;
    private String database;
    private String table;
    private List<Map<String, Object>> primaryKeys;
    private Boolean dryRun;
}
