package com.llf.ai.domain.db.model.entity;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class DbTableMutationResult {
    private String database;
    private String table;
    private boolean dryRun;
    private int insertedRows;
    private int updatedRows;
    private int deletedRows;
    private int affectedRows;
    private long executionMillis;
    private List<String> previewSqls;
    private List<String> generatedKeys;
}
