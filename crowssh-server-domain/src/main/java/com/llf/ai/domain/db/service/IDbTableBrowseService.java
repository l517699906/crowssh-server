package com.llf.ai.domain.db.service;

import com.llf.ai.domain.db.model.entity.DbTableDdlEntity;
import com.llf.ai.domain.db.model.entity.DbTableMutationResult;
import com.llf.ai.domain.db.model.entity.DbTableRowsPage;
import com.llf.ai.domain.db.model.entity.DbTableStructureEntity;
import com.llf.ai.domain.db.model.valobj.DbTableMutationCommand;
import com.llf.ai.domain.db.model.valobj.DbTableRowsQuery;

import java.util.List;

public interface IDbTableBrowseService {

    List<String> listDatabases(String ownerId, String dbSessionId, boolean includeSystem);

    DbTableStructureEntity getTableStructure(String ownerId, String dbSessionId, String database,
                                             String table, boolean refresh);

    DbTableDdlEntity getTableDdl(String ownerId, String dbSessionId, String database, String table);

    DbTableRowsPage queryTableRows(String ownerId, String dbSessionId, DbTableRowsQuery query);

    DbTableMutationResult applyMutations(String ownerId, String dbSessionId, DbTableMutationCommand command);
}
