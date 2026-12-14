package com.llf.ai.domain.db.adapter.port;

import com.llf.ai.domain.db.model.entity.DbTableDdlEntity;
import com.llf.ai.domain.db.model.entity.DbTableMutationResult;
import com.llf.ai.domain.db.model.entity.DbTableRowsPage;
import com.llf.ai.domain.db.model.entity.DbTableStructureEntity;
import com.llf.ai.domain.db.model.valobj.DbTableMutationCommand;
import com.llf.ai.domain.db.model.valobj.DbTableRowsQuery;

import java.util.List;

public interface IDbTableDataPort {

    List<String> listDatabases(String handleId, boolean includeSystem, int timeoutSeconds);

    DbTableStructureEntity loadTableStructure(String handleId, String database, String table, int timeoutSeconds);

    DbTableDdlEntity loadTableDdl(String handleId, String database, String table, int timeoutSeconds);

    DbTableRowsPage queryTableRows(String handleId, DbTableStructureEntity structure, DbTableRowsQuery query,
                                   int maxRows, int timeoutSeconds);

    DbTableMutationResult applyMutations(String handleId, DbTableStructureEntity structure,
                                         DbTableMutationCommand command, int timeoutSeconds);
}
