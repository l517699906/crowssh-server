package com.llf.ai.api.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Map;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class DbTableUpdateRequestDTO {
    private String dbSessionId;
    private String database;
    private String table;
    private Map<String, Object> primaryKey;
    private Map<String, Object> changes;
    private Boolean dryRun;
}
