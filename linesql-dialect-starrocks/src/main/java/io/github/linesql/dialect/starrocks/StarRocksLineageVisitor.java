package io.github.linesql.dialect.starrocks;

import io.github.linesql.core.model.ColumnLineage;
import io.github.linesql.core.model.ColumnRef;
import io.github.linesql.core.model.ColumnSourceStatus;
import io.github.linesql.core.model.ColumnSources;
import io.github.linesql.core.model.ColumnUsage;
import io.github.linesql.core.model.ColumnUsageType;
import io.github.linesql.core.model.Diagnostic;
import io.github.linesql.core.model.LineageResult;
import io.github.linesql.core.model.ParseContext;
import io.github.linesql.core.model.SqlDialect;
import io.github.linesql.core.model.StatementType;
import io.github.linesql.core.model.TableRef;
import io.github.linesql.core.util.LineageModelUtils;
import io.github.linesql.core.util.MySqlPreparedSql;
import io.github.linesql.dialect.starrocks.antlr.StarRocksParser;
import io.github.linesql.dialect.starrocks.antlr.StarRocksParserBaseVisitor;
import org.antlr.v4.runtime.misc.Interval;
import org.antlr.v4.runtime.tree.ParseTree;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

class StarRocksLineageVisitor extends StarRocksParserBaseVisitor<Void> {
    private static final String GROUPING_ALIAS_SETTING = "enable_groupby_use_output_alias";
    private static final String STRICT_ORDER_SETTING = "enable_strict_order_by";
    private static final Pattern QUERY_SETTING_HINT = Pattern.compile(
            "(/\\*\\+\\s*SET_VAR\\s*\\()|--[^\\r\\n]*|#[^\\r\\n]*|(?s:/\\*.*?(?:\\*/|$))",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern QUERY_SETTING_OPTION = Pattern.compile(
            "\\s*+([a-z_][\\w$]*)\\s*+=\\s*+('(?:''|\\\\.|[^'\\\\])*'"
                    + "|\"(?:\"\"|\\\\.|[^\"\\\\])*\"|[^\\s'\\\",();]++)\\s*+([,)])",
            Pattern.CASE_INSENSITIVE);

    private final LineageResult result;
    private final List<SourceColumn> referenceCandidates = new ArrayList<>();
    private final List<String> outputColumnNames = new ArrayList<>();
    private final Set<TableRef> inputTables = new LinkedHashSet<>();
    private final Set<TableRef> outputTables = new LinkedHashSet<>();
    private final Map<String, TableRef> tableAliases = new LinkedHashMap<>();
    private final Set<String> cteNames = new LinkedHashSet<>();
    private final Map<String, Map<String, List<ColumnRef>>> derivedColumnLineage = new LinkedHashMap<>();
    private final Map<Map<String, List<ColumnRef>>, List<ColumnLineage>> derivedOutputPositions =
            new IdentityHashMap<>();
    private final Map<Map<String, List<ColumnRef>>, Set<String>> derivedWildcardExclusions =
            new IdentityHashMap<>();
    private final Map<Map<String, List<ColumnRef>>, List<ColumnRef>> derivedSetWildcardSources =
            new IdentityHashMap<>();
    private final Map<StarRocksParser.QueryTermContext, List<ColumnRef>> setWildcardSources =
            new IdentityHashMap<>();
    private final Map<String, String> derivedAliases = new LinkedHashMap<>();
    private final Map<StarRocksParser.RelationContext, Map<String, List<ColumnRef>>> usingKeysByRelation =
            new IdentityHashMap<>();
    private Map<String, List<ColumnRef>> usingJoinColumns = Collections.emptyMap();
    private final Map<String, List<ColumnRef>> pivotColumnLineage = new LinkedHashMap<>();
    private final Set<String> joinedPivotInputColumns = new LinkedHashSet<>();
    private List<ColumnLineage> joinedPivotOutputColumns;
    private final Set<String> derivedReferences = new LinkedHashSet<>();
    private final Set<String> hiddenJoinAliases = new LinkedHashSet<>();
    private final Map<StarRocksParser.QueryContext, StarRocksLineageVisitor> analyzedSubqueries = new IdentityHashMap<>();
    private final Map<StarRocksParser.SetOperationContext, Integer> knownSetOutputPrefixes = new IdentityHashMap<>();
    private final Deque<Set<String>> lambdaParameterScopes = new ArrayDeque<>();
    private final List<Projection> projections = new ArrayList<>();
    private StarRocksParser.SelectClauseContext setBranchSelect;
    private StarRocksParser.SelectClauseContext positionalTargetSelect;
    private final List<String> insertTargetColumns = new ArrayList<>();
    private final List<VisibleRelation> visibleRelations = new ArrayList<>();
    private final List<PendingColumnUsage> pendingColumnUsages = new ArrayList<>();
    private TableRef currentDmlTarget;
    private int visibleRelationCount;
    private int externalLoadCount;
    private boolean suppressColumnLineage;
    private boolean preserveDerivedPositions;
    private boolean preserveSetExclusionPositions;
    private boolean hasNonConcatenatingProjection;
    private boolean hasRestrictedRelationOutput;
    private boolean hasOneSidedJoinOutput;
    private StarRocksParser.RelationContext wildcardJoinRelation;
    private ParseContext context;

    StarRocksLineageVisitor(LineageResult result) {
        this.result = result;
    }

    void setContext(ParseContext context) {
        this.context = context;
    }

    @Override
    public Void visitStatementDefault(StarRocksParser.StatementDefaultContext ctx) {
        result.setStatementType(StatementType.SELECT);
        return visitChildren(ctx);
    }

    @Override
    public Void visitAdminStmt(StarRocksParser.AdminStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return null;
    }

    @Override
    public Void visitAlterTaskStmt(StarRocksParser.AlterTaskStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return null;
    }

    @Override
    public Void visitAdminShowStmt(StarRocksParser.AdminShowStmtContext ctx) {
        result.setStatementType(StatementType.READ_METADATA);
        return visitChildren(ctx);
    }

    @Override
    public Void visitAdminShowStatement(StarRocksParser.AdminShowStatementContext ctx) {
        inputTables.add(tableRef(ctx.multipartIdentifier()));
        result.setInputTables(new ArrayList<>(inputTables));
        return null;
    }

    @Override
    public Void visitAdminRepairStmt(StarRocksParser.AdminRepairStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return visitChildren(ctx);
    }

    @Override
    public Void visitAdminRepairStatement(StarRocksParser.AdminRepairStatementContext ctx) {
        outputTables.add(tableRef(ctx.multipartIdentifier()));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitAdminCheckTabletStmt(StarRocksParser.AdminCheckTabletStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return null;
    }

    @Override
    public Void visitAdminSetPartitionVersionStmt(StarRocksParser.AdminSetPartitionVersionStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return visitChildren(ctx);
    }

    @Override
    public Void visitAdminSetPartitionVersionStatement(StarRocksParser.AdminSetPartitionVersionStatementContext ctx) {
        outputTables.add(tableRef(ctx.multipartIdentifier()));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitInsertStmt(StarRocksParser.InsertStmtContext ctx) {
        result.setStatementType(StatementType.INSERT);
        return visitChildren(ctx);
    }

    @Override
    public Void visitExplainStmt(StarRocksParser.ExplainStmtContext ctx) {
        result.setStatementType(StatementType.READ_METADATA);
        return visitChildren(ctx);
    }

    @Override
    public Void visitSubmitTaskStmt(StarRocksParser.SubmitTaskStmtContext ctx) {
        return visitChildren(ctx);
    }

    @Override
    public Void visitSubmitTaskStatement(StarRocksParser.SubmitTaskStatementContext ctx) {
        if (ctx.insertStatement() != null) {
            result.setStatementType(StatementType.INSERT);
            visit(ctx.insertStatement());
        } else if (ctx.createTableStatement() != null) {
            visit(ctx.createTableStatement());
        } else if (ctx.cacheSelectStatement() != null) {
            result.setStatementType(StatementType.SELECT);
            visit(ctx.cacheSelectStatement().query());
        } else if (ctx.query() != null) {
            result.setStatementType(StatementType.SELECT);
            visit(ctx.query());
        }
        return null;
    }

    @Override
    public Void visitDropTaskStmt(StarRocksParser.DropTaskStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return null;
    }

    @Override
    public Void visitInsertStatement(StarRocksParser.InsertStatementContext ctx) {
        if (ctx.filesTarget() != null) {
            warnAboutFilesSchema(ctx.filesTarget().propertyList(), "INSERT INTO FILES");
        }
        if (ctx.ctes() != null) {
            visit(ctx.ctes());
        }
        TableRef target = ctx.targetTable == null ? null : tableRef(ctx.targetTable);
        if (target != null) {
            outputTables.add(target);
        }
        StarRocksParser.InsertColumnMappingContext columnMapping = ctx.insertColumnMapping();
        if (columnMapping != null && columnMapping.columnList != null) {
            for (StarRocksParser.IdentifierContext id : columnMapping.columnList.identifier()) {
                insertTargetColumns.add(cleanIdentifier(id));
            }
        }
        if (ctx.query() != null) {
            visitPositionalTargetQuery(ctx.query());
            refreshColumnLineage();
            if (target != null) {
                retargetColumnLineage(target);
            }
        } else {
            suppressColumnLineage = true;
        }
        addInsertMergeConditionUsages(target, ctx.propertiesClause());
        result.setInputTables(new ArrayList<>(inputTables));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    private void addInsertMergeConditionUsages(TableRef target, StarRocksParser.PropertiesClauseContext properties) {
        if (target == null || properties == null) {
            return;
        }
        for (StarRocksParser.PropertyContext property : properties.propertyList().property()) {
            String option = cleanPropertyValue(property.getChild(0).getText());
            if (!"merge_condition".equalsIgnoreCase(option)) {
                continue;
            }
            String column = cleanPropertyValue(property.getChild(2).getText());
            if (column.isEmpty()) {
                continue;
            }
            List<ColumnRef> compared = new ArrayList<>();
            compared.add(new ColumnRef(target, column));
            for (ColumnLineage lineage : result.getColumnLineage()) {
                if (column.equalsIgnoreCase(lineage.getTarget().getName())) {
                    compared.addAll(lineage.getSources());
                }
            }
            LineageModelUtils.addColumnUsages(result, ColumnUsageType.MERGE_WHEN, compared);
        }
    }

    private void visitPositionalTargetQuery(StarRocksParser.QueryContext query) {
        positionalTargetSelect = insertTargetColumns.isEmpty()
                ? null : selectClause(unwrapQueryTerm(query.queryTerm()));
        try {
            visit(query);
        } finally {
            positionalTargetSelect = null;
        }
    }

    @Override
    public Void visitExportTableStmt(StarRocksParser.ExportTableStmtContext ctx) {
        result.setStatementType(StatementType.SELECT);
        return visitChildren(ctx);
    }

    @Override
    public Void visitExportTableStatement(StarRocksParser.ExportTableStatementContext ctx) {
        TableRef source = tableRef(ctx.source);
        inputTables.add(source);
        if (ctx.identifierList() != null) {
            result.setColumnLineage(exportColumnLineage(source, identifierNames(ctx.identifierList())));
        }
        result.setInputTables(new ArrayList<>(inputTables));
        return null;
    }

    private List<ColumnLineage> exportColumnLineage(TableRef source, List<String> columns) {
        List<ColumnLineage> lineages = new ArrayList<>();
        for (String column : columns) {
            lineages.add(LineageModelUtils.columnLineage(
                    null,
                    column,
                    Collections.singletonList(new ColumnRef(source, column)),
                    null));
        }
        return lineages;
    }

    @Override
    public Void visitCreateRoutineLoadStmt(StarRocksParser.CreateRoutineLoadStmtContext ctx) {
        result.setStatementType(StatementType.LOAD_DATA);
        return visitChildren(ctx);
    }

    @Override
    public Void visitCreateRoutineLoadStatement(StarRocksParser.CreateRoutineLoadStatementContext ctx) {
        TableRef target = routineLoadTargetTable(ctx.job, ctx.target);
        currentDmlTarget = target;
        outputTables.add(target);
        List<ColumnLineage> lineages = new ArrayList<>();
        String sourcePrefix = "$routine_load" + (++externalLoadCount);
        for (StarRocksParser.RoutineLoadClauseContext clause : ctx.routineLoadClause()) {
            if (clause.loadColumnList() != null) {
                lineages.addAll(readLoadDataColumns(clause.loadColumnList(), target, sourcePrefix));
            }
            if (clause.whereClause() != null) {
                addExternalColumnUsages(ColumnUsageType.WHERE,
                        sourceColumns(clause.whereClause().expression()),
                        sourcePrefix);
            }
        }
        List<ColumnLineage> allLineages = new ArrayList<>(result.getColumnLineage());
        allLineages.addAll(lineages);
        result.setColumnLineage(allLineages);
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitAlterRoutineLoadStmt(StarRocksParser.AlterRoutineLoadStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return null;
    }

    @Override
    public Void visitRoutineLoadControlStmt(StarRocksParser.RoutineLoadControlStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return null;
    }

    @Override
    public Void visitCancelLoadStmt(StarRocksParser.CancelLoadStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return visitChildren(ctx);
    }

    @Override
    public Void visitCancelExportStmt(StarRocksParser.CancelExportStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return visitChildren(ctx);
    }

    @Override
    public Void visitCancelLoadStatement(StarRocksParser.CancelLoadStatementContext ctx) {
        LineageModelUtils.addColumnUsages(result,
                ColumnUsageType.READ_METADATA,
                metadataColumnRefs(null, sourceColumns(ctx.expression())));
        return null;
    }

    @Override
    public Void visitCancelExportStatement(StarRocksParser.CancelExportStatementContext ctx) {
        LineageModelUtils.addColumnUsages(result,
                ColumnUsageType.READ_METADATA,
                metadataColumnRefs(null, sourceColumns(ctx.expression())));
        return null;
    }

    @Override
    public Void visitCancelRefreshMaterializedViewStmt(StarRocksParser.CancelRefreshMaterializedViewStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return visitChildren(ctx);
    }

    @Override
    public Void visitCancelRefreshMaterializedViewStatement(
            StarRocksParser.CancelRefreshMaterializedViewStatementContext ctx) {
        outputTables.add(tableRef(ctx.multipartIdentifier()));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitCancelAlterTableStmt(StarRocksParser.CancelAlterTableStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return visitChildren(ctx);
    }

    @Override
    public Void visitCancelAlterTableStatement(StarRocksParser.CancelAlterTableStatementContext ctx) {
        outputTables.add(tableRef(ctx.multipartIdentifier()));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitCreatePipeStmt(StarRocksParser.CreatePipeStmtContext ctx) {
        return visit(ctx.createPipeStatement());
    }

    @Override
    public Void visitCreatePipeStatement(StarRocksParser.CreatePipeStatementContext ctx) {
        visit(ctx.insertStatement());
        result.setStatementType(StatementType.LOAD_DATA);
        TableRef target = outputTables.size() == 1 ? outputTables.iterator().next() : null;
        String sourcePrefix = "$pipe" + (++externalLoadCount);
        result.setColumnLineage(externalLoadColumnLineage(
                result.getColumnLineage(),
                target,
                insertColumns(ctx.insertStatement()),
                sourcePrefix));
        projections.clear();
        suppressColumnLineage = true;
        result.setInputTables(new ArrayList<>(inputTables));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    private List<String> insertColumns(StarRocksParser.InsertStatementContext ctx) {
        StarRocksParser.InsertColumnMappingContext columnMapping = ctx.insertColumnMapping();
        if (columnMapping == null || columnMapping.columnList == null) {
            return new ArrayList<>();
        }
        return identifierNames(columnMapping.columnList);
    }

    private List<ColumnLineage> externalLoadColumnLineage(
            List<ColumnLineage> lineages,
            TableRef target,
            List<String> targetColumns,
            String sourcePrefix) {
        List<ColumnLineage> sanitized = new ArrayList<>();
        for (ColumnLineage lineage : lineages) {
            if (lineage.getTarget() == null) {
                continue;
            }
            List<ColumnRef> sources = new ArrayList<>();
            for (ColumnRef source : lineage.getSources()) {
                sources.add(new ColumnRef(null, sourcePrefix + "." + simpleExternalColumnName(source)));
            }
            sanitized.add(LineageModelUtils.columnLineage(
                    lineage.getTarget().getTable(),
                    lineage.getTarget().getName(),
                    sources,
                    lineage.getExpression()));
        }
        if (sanitized.isEmpty() && target != null) {
            for (String columnName : targetColumns) {
                List<ColumnRef> sources = Collections.singletonList(new ColumnRef(null, sourcePrefix + "." + columnName));
                sanitized.add(LineageModelUtils.columnLineage(
                        target,
                        columnName,
                        sources,
                        null));
            }
        }
        return sanitized;
    }

    private static String simpleExternalColumnName(ColumnRef source) {
        if (source == null || source.getName() == null) {
            return "*";
        }
        String name = source.getName();
        int dot = name.lastIndexOf('.');
        return dot >= 0 && dot + 1 < name.length() ? name.substring(dot + 1) : name;
    }

    @Override
    public Void visitAlterPipeStmt(StarRocksParser.AlterPipeStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return null;
    }

    @Override
    public Void visitDropPipeStmt(StarRocksParser.DropPipeStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return null;
    }

    @Override
    public Void visitCreateAnalyzeStmt(StarRocksParser.CreateAnalyzeStmtContext ctx) {
        result.setStatementType(StatementType.READ_METADATA);
        return visit(ctx.createAnalyzeStatement());
    }

    @Override
    public Void visitCreateAnalyzeStatement(StarRocksParser.CreateAnalyzeStatementContext ctx) {
        if (ctx.multipartIdentifier() != null) {
            TableRef table = tableRef(ctx.multipartIdentifier());
            inputTables.add(table);
            result.setInputTables(new ArrayList<>(inputTables));
            addMetadataColumnUsages(table, ctx.identifierList());
        }
        return null;
    }

    @Override
    public Void visitDropAnalyzeStmt(StarRocksParser.DropAnalyzeStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return null;
    }

    @Override
    public Void visitDropStatsStmt(StarRocksParser.DropStatsStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return visitChildren(ctx);
    }

    @Override
    public Void visitDropStatsStatement(StarRocksParser.DropStatsStatementContext ctx) {
        outputTables.add(tableRef(ctx.multipartIdentifier()));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitKillAnalyzeStmt(StarRocksParser.KillAnalyzeStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return null;
    }

    @Override
    public Void visitAccountControlStmt(StarRocksParser.AccountControlStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return visitChildren(ctx);
    }

    @Override
    public Void visitAccountControlStatement(StarRocksParser.AccountControlStatementContext ctx) {
        if (ctx.privilegeRelations() != null) {
            for (StarRocksParser.MultipartIdentifierContext relation : ctx.privilegeRelations().multipartIdentifier()) {
                outputTables.add(tableRef(relation));
            }
            result.setOutputTables(new ArrayList<>(outputTables));
        } else if (ctx.multipartIdentifier() != null && (ctx.GRANT() != null || ctx.REVOKE() != null)) {
            outputTables.add(tableRef(ctx.multipartIdentifier()));
            result.setOutputTables(new ArrayList<>(outputTables));
        }
        return null;
    }

    @Override
    public Void visitBackupStmt(StarRocksParser.BackupStmtContext ctx) {
        result.setStatementType(StatementType.SELECT);
        return visitChildren(ctx);
    }

    @Override
    public Void visitBackupStatement(StarRocksParser.BackupStatementContext ctx) {
        collectBackupObjects(ctx.backupOnClause(), true, backupDatabase(ctx), false);
        result.setInputTables(new ArrayList<>(inputTables));
        return null;
    }

    @Override
    public Void visitRecoverStmt(StarRocksParser.RecoverStmtContext ctx) {
        return visitChildren(ctx);
    }

    @Override
    public Void visitRecoverStatement(StarRocksParser.RecoverStatementContext ctx) {
        if (ctx.DATABASE() != null) {
            result.setStatementType(StatementType.CREATE_SCHEMA);
            return null;
        }
        result.setStatementType(StatementType.ALTER_TABLE);
        if (ctx.multipartIdentifier() != null) {
            outputTables.add(tableRef(ctx.multipartIdentifier()));
            result.setOutputTables(new ArrayList<>(outputTables));
        }
        return null;
    }

    @Override
    public Void visitRestoreStmt(StarRocksParser.RestoreStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return visitChildren(ctx);
    }

    @Override
    public Void visitRestoreStatement(StarRocksParser.RestoreStatementContext ctx) {
        collectBackupObjects(ctx.backupOnClause(), false, restoreTargetDatabase(ctx), true);
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitRepositoryStmt(StarRocksParser.RepositoryStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return null;
    }

    @Override
    public Void visitFileStmt(StarRocksParser.FileStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return null;
    }

    @Override
    public Void visitCatalogStmt(StarRocksParser.CatalogStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return null;
    }

    @Override
    public Void visitStorageVolumeStmt(StarRocksParser.StorageVolumeStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return null;
    }

    private void collectBackupObjects(StarRocksParser.BackupOnClauseContext ctx, boolean input) {
        collectBackupObjects(ctx, input, null, false);
    }

    private void collectBackupObjects(StarRocksParser.BackupOnClauseContext ctx,
                                      boolean input,
                                      String schemaOverride,
                                      boolean useObjectAlias) {
        if (ctx == null) {
            return;
        }
        for (StarRocksParser.BackupObjectContext object : ctx.backupObject()) {
            if (object.multipartIdentifier() == null || object.FUNCTION() != null || object.FUNCTIONS() != null) {
                continue;
            }
            TableRef table = backupObjectTable(object, schemaOverride, useObjectAlias);
            if (input) {
                inputTables.add(table);
            } else {
                outputTables.add(table);
            }
        }
    }

    private TableRef backupObjectTable(StarRocksParser.BackupObjectContext object,
                                       String schemaOverride,
                                       boolean useObjectAlias) {
        TableRef table = tableRef(object.multipartIdentifier());
        List<String> parts = identifierParts(object.multipartIdentifier());
        String alias = backupObjectAlias(object);
        String name = useObjectAlias && alias != null ? alias : table.getName();
        if (schemaOverride != null && !schemaOverride.isEmpty()) {
            String catalog = parts.size() >= 3 ? parts.get(parts.size() - 3)
                    : (context == null ? null : context.getDefaultCatalog());
            return new TableRef(catalog, schemaOverride, name);
        }
        if (useObjectAlias && alias != null) {
            return new TableRef(table.getCatalog(), table.getSchema(), alias);
        }
        return table;
    }

    private static String backupObjectAlias(StarRocksParser.BackupObjectContext object) {
        if (object.backupObjectAlias() == null) {
            return null;
        }
        return cleanIdentifier(object.backupObjectAlias().identifier());
    }

    private static String restoreTargetDatabase(StarRocksParser.RestoreStatementContext ctx) {
        if (ctx.restoreDatabaseClause() == null) {
            if (ctx.restoreLegacyDatabaseClause() != null) {
                return cleanIdentifier(ctx.restoreLegacyDatabaseClause().identifier());
            }
            return snapshotDatabase(ctx.snapshot);
        }
        StarRocksParser.IdentifierContext target = ctx.restoreDatabaseClause().target;
        if (target != null) {
            return cleanIdentifier(target);
        }
        return cleanIdentifier(ctx.restoreDatabaseClause().source);
    }

    private static String backupDatabase(StarRocksParser.BackupStatementContext ctx) {
        if (ctx.database != null) {
            return cleanIdentifier(ctx.database);
        }
        return snapshotDatabase(ctx.snapshot);
    }

    private static String snapshotDatabase(StarRocksParser.MultipartIdentifierContext snapshot) {
        List<String> parts = identifierParts(snapshot);
        if (parts.size() < 2) {
            return null;
        }
        return parts.get(parts.size() - 2);
    }

    @Override
    public Void visitResourceStmt(StarRocksParser.ResourceStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return null;
    }

    @Override
    public Void visitResourceGroupStmt(StarRocksParser.ResourceGroupStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return null;
    }

    @Override
    public Void visitWarehouseStmt(StarRocksParser.WarehouseStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return null;
    }

    @Override
    public Void visitCreateFunctionStmt(StarRocksParser.CreateFunctionStmtContext ctx) {
        result.setStatementType(StatementType.CREATE_ROUTINE);
        return null;
    }

    @Override
    public Void visitDropFunctionStmt(StarRocksParser.DropFunctionStmtContext ctx) {
        result.setStatementType(StatementType.DROP_ROUTINE);
        return null;
    }

    @Override
    public Void visitCreateDictionaryStmt(StarRocksParser.CreateDictionaryStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return visitChildren(ctx);
    }

    @Override
    public Void visitCreateDictionaryStatement(StarRocksParser.CreateDictionaryStatementContext ctx) {
        TableRef source = tableRef(ctx.source);
        TableRef target = tableRef(ctx.name);
        inputTables.add(source);
        outputTables.add(target);
        List<ColumnLineage> lineages = new ArrayList<>();
        for (StarRocksParser.DictionaryColumnContext column : ctx.dictionaryColumn()) {
            String columnName = cleanIdentifier(column.identifier());
            lineages.add(LineageModelUtils.columnLineage(
                    target,
                    columnName,
                    Collections.singletonList(new ColumnRef(source, columnName)),
                    null));
        }
        List<ColumnLineage> allLineages = new ArrayList<>(result.getColumnLineage());
        allLineages.addAll(lineages);
        result.setColumnLineage(allLineages);
        result.setInputTables(new ArrayList<>(inputTables));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitRefreshDictionaryStmt(StarRocksParser.RefreshDictionaryStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return null;
    }

    @Override
    public Void visitCancelRefreshDictionaryStmt(StarRocksParser.CancelRefreshDictionaryStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return null;
    }

    @Override
    public Void visitDropDictionaryStmt(StarRocksParser.DropDictionaryStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return null;
    }

    @Override
    public Void visitLoadLabelStmt(StarRocksParser.LoadLabelStmtContext ctx) {
        result.setStatementType(StatementType.LOAD_DATA);
        return visitChildren(ctx);
    }

    @Override
    public Void visitAlterLoadStmt(StarRocksParser.AlterLoadStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return null;
    }

    @Override
    public Void visitAlterSystemStmt(StarRocksParser.AlterSystemStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return null;
    }

    @Override
    public Void visitCancelDecommissionStmt(StarRocksParser.CancelDecommissionStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return null;
    }

    @Override
    public Void visitBackendBlacklistStmt(StarRocksParser.BackendBlacklistStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return null;
    }

    @Override
    public Void visitSqlBlacklistStmt(StarRocksParser.SqlBlacklistStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return null;
    }

    @Override
    public Void visitKillStmt(StarRocksParser.KillStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return null;
    }

    @Override
    public Void visitSyncStmt(StarRocksParser.SyncStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return null;
    }

    @Override
    public Void visitLoadDataElement(StarRocksParser.LoadDataElementContext ctx) {
        TableRef target = tableRef(ctx.target);
        TableRef source = ctx.source == null ? null : tableRef(ctx.source);
        currentDmlTarget = target;
        if (source != null) {
            inputTables.add(source);
        }
        outputTables.add(target);
        List<ColumnLineage> lineages = new ArrayList<>();
        String sourcePrefix = "$load" + (++externalLoadCount);
        for (StarRocksParser.LoadDataOptionContext option : ctx.loadDataOption()) {
            if (isLoadColumnOption(option)) {
                if (source == null) {
                    lineages.addAll(readLoadDataColumns(option.loadColumnList(), target, sourcePrefix));
                } else {
                    lineages.addAll(readLoadTableColumns(option.loadColumnList(), target, source));
                }
            }
            if (source == null && option.FROM() != null && option.identifierList() != null) {
                lineages.addAll(readLoadDataColumns(option.identifierList(), target, sourcePrefix));
            }
            if (option.whereClause() != null) {
                if (source == null) {
                    addExternalColumnUsages(ColumnUsageType.WHERE,
                            sourceColumns(option.whereClause().expression()),
                            sourcePrefix);
                } else {
                    addLoadTableColumnUsages(ColumnUsageType.WHERE,
                            sourceColumns(option.whereClause().expression()),
                            source);
                }
            }
            if (option.assignmentList() != null) {
                collectSubqueryInputs(option.assignmentList());
                if (source == null) {
                    lineages.addAll(readExternalAssignments(option.assignmentList(), target, sourcePrefix));
                } else {
                    lineages.addAll(readLoadTableAssignments(option.assignmentList(), target, source));
                }
            }
        }
        List<ColumnLineage> allLineages = new ArrayList<>(result.getColumnLineage());
        allLineages.addAll(lineages);
        result.setColumnLineage(allLineages);
        result.setInputTables(new ArrayList<>(inputTables));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    private boolean isLoadColumnOption(StarRocksParser.LoadDataOptionContext option) {
        if (option.loadColumnList() == null) {
            return false;
        }
        int firstTokenType = option.getStart().getType();
        return firstTokenType == StarRocksParser.LPAREN;
    }

    private List<ColumnLineage> readLoadDataColumns(StarRocksParser.LoadColumnListContext ctx,
                                                    TableRef target,
                                                    String sourcePrefix) {
        List<ColumnLineage> lineages = new ArrayList<>();
        for (StarRocksParser.LoadColumnItemContext item : ctx.loadColumnItem()) {
            if (item.identifier() != null) {
                String columnName = cleanIdentifier(item.identifier());
                lineages.add(LineageModelUtils.columnLineage(
                        target,
                        columnName,
                        Collections.singletonList(new ColumnRef(null, sourcePrefix + "." + columnName)),
                        null));
            } else if (item.assignment() != null) {
                ColumnLineage lineage = readExternalAssignment(item.assignment(), target, sourcePrefix);
                if (lineage != null) {
                    lineages.add(lineage);
                }
            }
        }
        return lineages;
    }

    private List<ColumnLineage> readLoadTableColumns(StarRocksParser.LoadColumnListContext ctx,
                                                     TableRef target,
                                                     TableRef source) {
        List<ColumnLineage> lineages = new ArrayList<>();
        for (StarRocksParser.LoadColumnItemContext item : ctx.loadColumnItem()) {
            if (item.identifier() != null) {
                String columnName = cleanIdentifier(item.identifier());
                lineages.add(LineageModelUtils.columnLineage(
                        target,
                        columnName,
                        Collections.singletonList(new ColumnRef(source, columnName)),
                        null));
            } else if (item.assignment() != null) {
                ColumnLineage lineage = readLoadTableAssignment(item.assignment(), target, source);
                if (lineage != null) {
                    lineages.add(lineage);
                }
            }
        }
        return lineages;
    }

    private List<ColumnLineage> readLoadDataColumns(StarRocksParser.IdentifierListContext ctx,
                                                    TableRef target,
                                                    String sourcePrefix) {
        List<ColumnLineage> lineages = new ArrayList<>();
        for (String columnName : identifierNames(ctx)) {
            lineages.add(LineageModelUtils.columnLineage(
                    target,
                    columnName,
                    Collections.singletonList(new ColumnRef(null, sourcePrefix + "." + columnName)),
                    null));
        }
        return lineages;
    }

    private List<ColumnLineage> readExternalAssignments(StarRocksParser.AssignmentListContext ctx,
                                                        TableRef target,
                                                        String sourcePrefix) {
        List<ColumnLineage> lineages = new ArrayList<>();
        for (StarRocksParser.AssignmentContext assignment : ctx.assignment()) {
            ColumnLineage lineage = readExternalAssignment(assignment, target, sourcePrefix);
            if (lineage != null) {
                lineages.add(lineage);
            }
        }
        return lineages;
    }

    private List<ColumnLineage> readLoadTableAssignments(StarRocksParser.AssignmentListContext ctx,
                                                         TableRef target,
                                                         TableRef source) {
        List<ColumnLineage> lineages = new ArrayList<>();
        for (StarRocksParser.AssignmentContext assignment : ctx.assignment()) {
            ColumnLineage lineage = readLoadTableAssignment(assignment, target, source);
            if (lineage != null) {
                lineages.add(lineage);
            }
        }
        return lineages;
    }

    private ColumnLineage readExternalAssignment(StarRocksParser.AssignmentContext assignment,
                                                 TableRef target,
                                                 String sourcePrefix) {
        List<String> parts = identifierParts(assignment.multipartIdentifier());
        String columnName = parts.get(parts.size() - 1);
        ColumnLineage lineage = new ColumnLineage();
        lineage.setTarget(new ColumnRef(target, columnName));
        lineage.setSources(externalColumnRefs(sourceColumns(assignment.expression()), sourcePrefix));
        lineage.setExpression(assignment.expression().getText());
        return lineage;
    }

    private ColumnLineage readLoadTableAssignment(StarRocksParser.AssignmentContext assignment,
                                                  TableRef target,
                                                  TableRef source) {
        List<String> parts = identifierParts(assignment.multipartIdentifier());
        String columnName = parts.get(parts.size() - 1);
        List<ColumnRef> sources = loadTableColumnRefs(sourceColumns(assignment.expression()), source);
        ColumnLineage lineage = new ColumnLineage();
        lineage.setTarget(new ColumnRef(target, columnName));
        lineage.setSources(sources);
        lineage.setExpression(assignment.expression().getText());
        return lineage;
    }

    private void addLoadTableColumnUsages(ColumnUsageType type,
                                          List<SourceColumn> sourceColumns,
                                          TableRef source) {
        LineageModelUtils.addColumnUsages(result, type, loadTableColumnRefs(sourceColumns, source));
    }

    private List<ColumnRef> loadTableColumnRefs(List<SourceColumn> sourceColumns, TableRef source) {
        List<ColumnRef> refs = new ArrayList<>();
        for (SourceColumn sourceColumn : sourceColumns) {
            if (sourceColumn.resolvedRef != null) {
                refs.add(sourceColumn.resolvedRef);
            } else if (sourceColumn.qualifier == null) {
                refs.add(new ColumnRef(source, sourceColumn.name));
            } else if (sourceColumn.qualifier.equalsIgnoreCase(source.getName())) {
                refs.add(new ColumnRef(source, sourceColumn.name));
            } else {
                refs.add(new ColumnRef(source, sourceColumn.qualifier + "." + sourceColumn.name));
            }
        }
        return refs;
    }

    @Override
    public Void visitUpdateStmt(StarRocksParser.UpdateStmtContext ctx) {
        result.setStatementType(StatementType.UPDATE);
        return visitChildren(ctx);
    }

    @Override
    public Void visitUpdateStatement(StarRocksParser.UpdateStatementContext ctx) {
        if (ctx.ctes() != null) {
            visit(ctx.ctes());
        }
        TableRef target = tableRef(ctx.multipartIdentifier());
        currentDmlTarget = target;
        outputTables.add(target);
        addInputTable(target, ctx.tableAlias(), true);
        if (ctx.relationList() != null) {
            visitRelationList(ctx.relationList());
        }
        if (ctx.whereClause() != null) {
            addColumnUsages(ColumnUsageType.WHERE, sourceColumns(ctx.whereClause().expression()));
            collectSubqueryInputs(ctx.whereClause());
        }
        collectSubqueryInputs(ctx.assignmentList());
        List<ColumnLineage> assignments = readAssignments(ctx.assignmentList(), target);
        result.setColumnLineage(assignments);
        result.setInputTables(new ArrayList<>(inputTables));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitDeleteStmt(StarRocksParser.DeleteStmtContext ctx) {
        result.setStatementType(StatementType.DELETE);
        return visitChildren(ctx);
    }

    @Override
    public Void visitDeleteStatement(StarRocksParser.DeleteStatementContext ctx) {
        if (ctx.ctes() != null) {
            visit(ctx.ctes());
        }
        TableRef target = tableRef(ctx.multipartIdentifier());
        currentDmlTarget = target;
        outputTables.add(target);
        addInputTable(target, ctx.tableAlias(), true);
        if (ctx.relationList() != null) {
            visitRelationList(ctx.relationList());
        }
        if (ctx.whereClause() != null) {
            addColumnUsages(ColumnUsageType.WHERE, sourceColumns(ctx.whereClause().expression()));
            collectSubqueryInputs(ctx.whereClause());
        }
        result.setInputTables(new ArrayList<>(inputTables));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitMergeStmt(StarRocksParser.MergeStmtContext ctx) {
        result.setStatementType(StatementType.MERGE);
        return visitChildren(ctx);
    }

    @Override
    public Void visitMergeStatement(StarRocksParser.MergeStatementContext ctx) {
        if (ctx.ctes() != null) {
            visit(ctx.ctes());
        }
        TableRef target = tableRef(ctx.multipartIdentifier(0));
        currentDmlTarget = target;
        inputTables.add(target);
        outputTables.add(target);
        bindTable(target, tableAlias(ctx.tableAlias(0)));

        if (ctx.multipartIdentifier().size() > 1) {
            StarRocksParser.MultipartIdentifierContext sourceIdentifier = ctx.multipartIdentifier(1);
            String cte = cteReference(sourceIdentifier);
            if (cte != null) {
                addDerivedReference(cte, ctx.tableAlias(1));
            } else {
                TableRef source = tableRef(sourceIdentifier);
                inputTables.add(source);
                bindTable(source, tableAlias(ctx.tableAlias(1)));
            }
        } else if (ctx.query() != null) {
            String alias = tableAlias(ctx.tableAlias(1));
            String relationName = alias == null ? "$merge_source" : alias;
            registerDerivedRelation(relationName.toLowerCase(Locale.ROOT), ctx.query(), tableAliasColumns(ctx.tableAlias(1)));
            addDerivedReference(relationName, ctx.tableAlias(1));
        }

        addColumnUsages(ColumnUsageType.MERGE_ON, sourceColumns(ctx.expression()));

        List<ColumnLineage> lineages = new ArrayList<>();
        for (StarRocksParser.MergeClauseContext clause : ctx.mergeClause()) {
            if (clause.mergeCondition() != null) {
                addColumnUsages(ColumnUsageType.MERGE_WHEN, sourceColumns(clause.mergeCondition().expression()));
                collectSubqueryInputs(clause.mergeCondition().expression());
            }
            if (clause.mergeMatchedAction() != null && clause.mergeMatchedAction().assignmentList() != null) {
                collectSubqueryInputs(clause.mergeMatchedAction().assignmentList());
                lineages.addAll(readAssignments(clause.mergeMatchedAction().assignmentList(), target));
            }
            if (clause.mergeNotMatchedAction() != null && clause.mergeNotMatchedAction().expressionList() != null) {
                collectSubqueryInputs(clause.mergeNotMatchedAction().expressionList());
                lineages.addAll(readMergeInsertValues(clause.mergeNotMatchedAction(), target));
            }
        }
        result.setColumnLineage(lineages);
        result.setInputTables(new ArrayList<>(inputTables));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitCreateTableStmt(StarRocksParser.CreateTableStmtContext ctx) {
        return visitChildren(ctx);
    }

    @Override
    public Void visitCreateIndexStmt(StarRocksParser.CreateIndexStmtContext ctx) {
        result.setStatementType(StatementType.ALTER_TABLE);
        return visitChildren(ctx);
    }

    @Override
    public Void visitCreateIndexStatement(StarRocksParser.CreateIndexStatementContext ctx) {
        TableRef table = tableRef(ctx.multipartIdentifier());
        outputTables.add(table);
        result.setOutputTables(new ArrayList<>(outputTables));
        addIndexColumnUsages(table, ctx.identifierList());
        return null;
    }

    @Override
    public Void visitCreateDatabaseStmt(StarRocksParser.CreateDatabaseStmtContext ctx) {
        result.setStatementType(StatementType.CREATE_SCHEMA);
        return null;
    }

    @Override
    public Void visitCreateTableStatement(StarRocksParser.CreateTableStatementContext ctx) {
        if (ctx.source != null) {
            result.setStatementType(StatementType.CREATE_TABLE_LIKE);
            TableRef target = tableRef(ctx.target);
            TableRef source = tableRef(ctx.source);
            outputTables.add(target);
            inputTables.add(source);
            registerLikeSchema(source, target, ctx.IF() != null);
            result.setInputTables(new ArrayList<>(inputTables));
            result.setOutputTables(new ArrayList<>(outputTables));
            return null;
        }
        TableRef target = tableRef(ctx.multipartIdentifier(0));
        outputTables.add(target);
        boolean preserveExisting = ctx.IF() != null && temporaryRelationName(target) != null;
        addTableModelColumnUsages(target, ctx.keyDesc(), ctx.distributionDesc(), ctx.orderByDesc());
        addPartitionColumnUsages(target, ctx.partitionDesc());
        addRollupColumnUsages(target, ctx.rollupClause());
        if (ctx.propertiesClause() != null) {
            addBloomFilterColumnUsages(target, ctx.propertiesClause().propertyList());
        }
        if (ctx.ctasElements != null) {
            insertTargetColumns.addAll(ctasElementNames(ctx.ctasElements));
        }
        if (ctx.query() != null) {
            result.setStatementType(StatementType.CREATE_TABLE_AS_SELECT);
            visitPositionalTargetQuery(ctx.query());
            refreshColumnLineage();
            retargetColumnLineage(target);
            if (!preserveExisting) {
                registerTemporaryRelation(target);
            }
        } else {
            result.setStatementType(StatementType.CREATE_TABLE);
            result.setColumnLineage(readGeneratedColumnLineage(ctx.tableElementList(), target));
            addTableElementIndexColumnUsages(target, ctx.tableElementList());
            if (!preserveExisting) {
                registerTableSchema(target, ctx.tableElementList());
            }
        }
        result.setInputTables(new ArrayList<>(inputTables));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitCreateViewStmt(StarRocksParser.CreateViewStmtContext ctx) {
        result.setStatementType(StatementType.CREATE_VIEW);
        return visitChildren(ctx);
    }

    @Override
    public Void visitCreateViewStatement(StarRocksParser.CreateViewStatementContext ctx) {
        TableRef target = tableRef(ctx.multipartIdentifier());
        outputTables.add(target);
        if (ctx.viewColumnList != null) {
            for (StarRocksParser.ViewColumnDefinitionContext column : ctx.viewColumnList.viewColumnDefinition()) {
                insertTargetColumns.add(cleanIdentifier(column.identifier()));
            }
        }
        visitPositionalTargetQuery(ctx.query());
        refreshColumnLineage();
        retargetColumnLineage(target);
        if (ctx.IF() == null || temporaryRelationName(target) == null) {
            registerTemporaryRelation(target);
        }
        if (ctx.MATERIALIZED() != null) {
            addMaterializedViewModelColumnUsages(target, ctx.materializedViewOption());
        }
        addMaterializedViewOrderByUsages(ctx.materializedViewOption());
        result.setInputTables(new ArrayList<>(inputTables));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitAlterViewStmt(StarRocksParser.AlterViewStmtContext ctx) {
        result.setStatementType(StatementType.ALTER_VIEW);
        return visitChildren(ctx);
    }

    @Override
    public Void visitAlterViewStatement(StarRocksParser.AlterViewStatementContext ctx) {
        TableRef target = tableRef(ctx.multipartIdentifier());
        outputTables.add(target);
        if (ctx.query() == null) {
            result.setOutputTables(new ArrayList<>(outputTables));
            return null;
        }
        if (ctx.alterViewColumnList() != null) {
            for (StarRocksParser.AlterViewColumnContext column : ctx.alterViewColumnList().alterViewColumn()) {
                insertTargetColumns.add(cleanIdentifier(column.identifier()));
            }
        }
        visitPositionalTargetQuery(ctx.query());
        refreshColumnLineage();
        retargetColumnLineage(target);
        result.setInputTables(new ArrayList<>(inputTables));
        result.setOutputTables(new ArrayList<>(outputTables));
        registerTemporaryRelation(target);
        return null;
    }

    @Override
    public Void visitDropTableStmt(StarRocksParser.DropTableStmtContext ctx) {
        result.setStatementType(StatementType.DROP_TABLE);
        return visitChildren(ctx);
    }

    @Override
    public Void visitDropIndexStmt(StarRocksParser.DropIndexStmtContext ctx) {
        result.setStatementType(StatementType.ALTER_TABLE);
        return visitChildren(ctx);
    }

    @Override
    public Void visitDropIndexStatement(StarRocksParser.DropIndexStatementContext ctx) {
        outputTables.add(tableRef(ctx.multipartIdentifier()));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitDropDatabaseStmt(StarRocksParser.DropDatabaseStmtContext ctx) {
        result.setStatementType(StatementType.DROP_SCHEMA);
        return null;
    }

    @Override
    public Void visitDropTableStatement(StarRocksParser.DropTableStatementContext ctx) {
        TableRef target = tableRef(ctx.multipartIdentifier());
        forgetRelation(target);
        outputTables.add(target);
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitDropViewStmt(StarRocksParser.DropViewStmtContext ctx) {
        result.setStatementType(StatementType.DROP_VIEW);
        return visitChildren(ctx);
    }

    @Override
    public Void visitDropViewStatement(StarRocksParser.DropViewStatementContext ctx) {
        TableRef target = tableRef(ctx.multipartIdentifier());
        forgetRelation(target);
        outputTables.add(target);
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitTruncateTableStmt(StarRocksParser.TruncateTableStmtContext ctx) {
        result.setStatementType(StatementType.TRUNCATE_TABLE);
        return visitChildren(ctx);
    }

    @Override
    public Void visitTruncateTableStatement(StarRocksParser.TruncateTableStatementContext ctx) {
        outputTables.add(tableRef(ctx.multipartIdentifier()));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitRefreshExternalTableStmt(StarRocksParser.RefreshExternalTableStmtContext ctx) {
        result.setStatementType(StatementType.READ_METADATA);
        return visitChildren(ctx);
    }

    @Override
    public Void visitRefreshExternalTableStatement(StarRocksParser.RefreshExternalTableStatementContext ctx) {
        inputTables.add(tableRef(ctx.multipartIdentifier()));
        result.setInputTables(new ArrayList<>(inputTables));
        return null;
    }

    @Override
    public Void visitRefreshMaterializedViewStmt(StarRocksParser.RefreshMaterializedViewStmtContext ctx) {
        result.setStatementType(StatementType.ALTER_TABLE);
        return visitChildren(ctx);
    }

    @Override
    public Void visitRefreshMaterializedViewStatement(StarRocksParser.RefreshMaterializedViewStatementContext ctx) {
        outputTables.add(tableRef(ctx.multipartIdentifier()));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitAlterMaterializedViewStmt(StarRocksParser.AlterMaterializedViewStmtContext ctx) {
        result.setStatementType(StatementType.ALTER_TABLE);
        return visitChildren(ctx);
    }

    @Override
    public Void visitAlterMaterializedViewStatement(StarRocksParser.AlterMaterializedViewStatementContext ctx) {
        TableRef view = tableRef(ctx.multipartIdentifier());
        if (ctx.alterMaterializedViewAction() != null
                && ctx.alterMaterializedViewAction().RENAME() != null
                && ctx.alterMaterializedViewAction().multipartIdentifier() != null) {
            result.setStatementType(StatementType.RENAME_TABLE);
            inputTables.add(view);
            outputTables.add(tableInSourceNamespace(view, ctx.alterMaterializedViewAction().multipartIdentifier()));
            result.setInputTables(new ArrayList<>(inputTables));
        } else if (ctx.alterMaterializedViewAction() != null
                && ctx.alterMaterializedViewAction().SWAP() != null
                && ctx.alterMaterializedViewAction().multipartIdentifier() != null) {
            outputTables.add(view);
            outputTables.add(tableInSourceNamespace(view, ctx.alterMaterializedViewAction().multipartIdentifier()));
        } else {
            outputTables.add(view);
        }
        if (ctx.alterMaterializedViewAction() != null
                && ctx.alterMaterializedViewAction().SET() != null) {
            addBloomFilterColumnUsages(view, firstPropertyList(ctx.alterMaterializedViewAction()));
        }
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitAlterDatabaseStmt(StarRocksParser.AlterDatabaseStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return null;
    }

    @Override
    public Void visitAlterTableStmt(StarRocksParser.AlterTableStmtContext ctx) {
        result.setStatementType(StatementType.ALTER_TABLE);
        return visitChildren(ctx);
    }

    @Override
    public Void visitAlterTableRename(StarRocksParser.AlterTableRenameContext ctx) {
        List<StarRocksParser.MultipartIdentifierContext> ids = ctx.multipartIdentifier();
        result.setStatementType(StatementType.RENAME_TABLE);
        TableRef source = tableRef(ids.get(0));
        inputTables.add(source);
        TableRef target = tableInSourceNamespace(source, ids.get(1));
        outputTables.add(target);
        renameKnownRelation(source, target);
        result.setInputTables(new ArrayList<>(inputTables));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitAlterTableSwap(StarRocksParser.AlterTableSwapContext ctx) {
        List<StarRocksParser.MultipartIdentifierContext> ids = ctx.multipartIdentifier();
        TableRef source = tableRef(ids.get(0));
        TableRef target = tableInSourceNamespace(source, ids.get(1));
        outputTables.add(source);
        outputTables.add(target);
        LineageResult knownSource = forgetRelation(source);
        LineageResult knownTarget = forgetRelation(target);
        registerReboundRelation(knownSource, source, target);
        registerReboundRelation(knownTarget, target, source);
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitAlterTableOther(StarRocksParser.AlterTableOtherContext ctx) {
        TableRef table = tableRef(ctx.multipartIdentifier());
        outputTables.add(table);
        result.setOutputTables(new ArrayList<>(outputTables));
        for (StarRocksParser.AlterTableActionContext action : ctx.alterTableAction()) {
            collectAlterTableActionLineage(table, action);
            if (action.RENAME() != null && action.COLUMN() != null && action.identifier().size() == 2) {
                updateKnownColumn(table, cleanIdentifier(action.identifier(0)), cleanIdentifier(action.identifier(1)));
            } else if (action.DROP() != null && action.COLUMN() != null
                    && action.rollupSource() == null && !action.identifier().isEmpty()) {
                updateKnownColumn(table, cleanIdentifier(action.identifier(0)), null);
            } else if (action.ADD() != null && action.MODIFY() == null && action.dataType() != null
                    && action.rollupTarget() == null) {
                addKnownColumn(table, cleanIdentifier(action.identifier(0)), action.columnPosition(),
                        action.generatedColumn());
            } else if (action.ADD() != null && action.tableElementList() != null && action.rollupTarget() == null) {
                for (StarRocksParser.TableElementContext element : action.tableElementList().tableElement()) {
                    if (element.identifier() != null) {
                        addKnownColumn(table, cleanIdentifier(element.identifier()), null, element.generatedColumn());
                    }
                }
            } else if (action.MODIFY() != null && action.fieldPath() == null
                    && action.rollupSource() == null && action.columnPosition() != null
                    && action.generatedColumn() == null) {
                repositionKnownColumn(table, cleanIdentifier(action.identifier(0)), action.columnPosition());
            }
        }
        return null;
    }

    private void collectAlterTableActionLineage(TableRef table, StarRocksParser.AlterTableActionContext action) {
        if (action == null) {
            return;
        }
        if (action.partitionSpecChange() != null) {
            LineageModelUtils.addColumnUsages(result, ColumnUsageType.TABLE_MODEL,
                    tableModelRefs(table, sourceColumns(action.partitionSpecChange())));
        }
        StarRocksParser.TableMaintenanceOperationContext maintenance = action.tableMaintenanceOperation();
        if (maintenance != null && maintenance.selection != null) {
            LineageModelUtils.addColumnUsages(result, ColumnUsageType.WHERE,
                    tableModelRefs(table, sourceColumns(maintenance.selection)));
        }
        if (action.columnCommentChange() != null) {
            String column = cleanIdentifier(action.columnCommentChange().identifier());
            LineageModelUtils.addColumnUsages(result, ColumnUsageType.TABLE_MODEL,
                    Collections.singletonList(new ColumnRef(table, column)));
        }
        if (action.fieldPath() != null && !action.identifier().isEmpty()) {
            String column = cleanIdentifier(action.identifier(0));
            LineageModelUtils.addColumnUsages(result, ColumnUsageType.TABLE_MODEL,
                    Collections.singletonList(new ColumnRef(table, column)));
        }
        if (action.ADD() != null
                && action.INDEX() != null
                && !action.identifierList().isEmpty()) {
            addIndexColumnUsages(table, action.identifierList().get(0));
        }
        if (action.ADD() != null
                && action.ROLLUP() != null) {
            addRollupColumnUsages(table, action.rollupDefinition());
        }
        if (action.ADD() != null
                && action.generatedColumn() != null
                && !action.identifier().isEmpty()) {
            appendColumnLineage(readGeneratedColumnLineage(
                    table,
                    action.identifier().get(0),
                    action.generatedColumn()));
        }
        if (action.tableElementList() != null) {
            appendColumnLineage(readGeneratedColumnLineage(action.tableElementList(), table));
            addTableElementIndexColumnUsages(table, action.tableElementList());
        }
        if (action.MODIFY() != null
                && action.generatedColumn() != null
                && !action.identifier().isEmpty()) {
            appendColumnLineage(readGeneratedColumnLineage(
                    table,
                    action.identifier().get(0),
                    action.generatedColumn()));
        }
        if (action.dictionaryColumns != null) {
            addColumnUsages(table, action.dictionaryColumns, ColumnUsageType.TABLE_MODEL);
        }
        if (action.ORDER() != null
                && !action.identifierList().isEmpty()) {
            addColumnUsages(table, action.identifierList().get(0), ColumnUsageType.TABLE_MODEL);
        }
        if (action.DISTRIBUTED() != null
                && action.HASH() != null
                && !action.identifierList().isEmpty()) {
            List<StarRocksParser.IdentifierListContext> lists = action.identifierList();
            addColumnUsages(table, lists.get(lists.size() - 1), ColumnUsageType.TABLE_MODEL);
        }
        if (action.distributionDesc() != null) {
            addDistributionColumnUsages(table, action.distributionDesc());
        }
        if (action.DROP() != null
                && action.PARTITIONS() != null
                && action.WHERE() != null
                && !action.expression().isEmpty()) {
            List<ColumnRef> refs = tableModelRefs(
                    table,
                    sourceColumns(action.expression().get(action.expression().size() - 1)));
            LineageModelUtils.addColumnUsages(result, ColumnUsageType.TABLE_MODEL, refs);
        }
        if (action.SET() != null) {
            addBloomFilterColumnUsages(table, firstPropertyList(action));
        }
    }

    private void appendColumnLineage(List<ColumnLineage> lineages) {
        if (lineages == null || lineages.isEmpty()) {
            return;
        }
        List<ColumnLineage> allLineages = new ArrayList<>(result.getColumnLineage());
        allLineages.addAll(lineages);
        result.setColumnLineage(allLineages);
    }

    @Override
    public Void visitAnalyzeTableStmt(StarRocksParser.AnalyzeTableStmtContext ctx) {
        result.setStatementType(StatementType.READ_METADATA);
        return visitChildren(ctx);
    }

    @Override
    public Void visitAnalyzeTableStatement(StarRocksParser.AnalyzeTableStatementContext ctx) {
        TableRef table = tableRef(ctx.multipartIdentifier());
        inputTables.add(table);
        result.setInputTables(new ArrayList<>(inputTables));
        addMetadataColumnUsages(table, ctx.identifierList());
        if (ctx.analyzeHistogramClause() != null) {
            addMetadataColumnUsages(table, ctx.analyzeHistogramClause().identifierList());
        }
        return null;
    }

    @Override
    public Void visitShowStmt(StarRocksParser.ShowStmtContext ctx) {
        result.setStatementType(StatementType.READ_METADATA);
        return visitChildren(ctx);
    }

    @Override
    public Void visitShowStatement(StarRocksParser.ShowStatementContext ctx) {
        TableRef metadataTable = null;
        if (ctx.PROC() != null && !ctx.string().isEmpty()) {
            metadataTable = showProcMetadataRef(ctx.string(0).getText());
            if (metadataTable != null) {
                inputTables.add(metadataTable);
                result.setInputTables(new ArrayList<>(inputTables));
            }
        } else if (ctx.multipartIdentifier() != null && ctx.EXPORT() == null) {
            metadataTable = showMetadataTable(ctx);
            inputTables.add(metadataTable);
            result.setInputTables(new ArrayList<>(inputTables));
        }
        addShowMetadataColumnUsages(metadataTable, ctx);
        return null;
    }

    @Override
    public Void visitDescribeStmt(StarRocksParser.DescribeStmtContext ctx) {
        result.setStatementType(StatementType.READ_METADATA);
        return visitChildren(ctx);
    }

    @Override
    public Void visitTransactionControlStmt(StarRocksParser.TransactionControlStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return null;
    }

    @Override
    public Void visitPreparedStmt(StarRocksParser.PreparedStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        if (ctx.preparedStatement().query() != null) {
            return visit(ctx.preparedStatement().query());
        }
        return null;
    }

    @Override
    public Void visitUseStmt(StarRocksParser.UseStmtContext ctx) {
        result.setStatementType(StatementType.USE_SCHEMA);
        StarRocksParser.UseStatementContext use = ctx.useStatement();
        if (use.catalogCommand != null) {
            String[] command = stringLiteralValue(use.catalogCommand.getText()).split("\\s+");
            if (command.length != 2 || !"catalog".equalsIgnoreCase(command[0])) {
                result.setStatementType(StatementType.UNKNOWN);
                result.getDiagnostics().add(Diagnostic.error(
                        "STARROCKS_INVALID_CATALOG_USE", "Expected USE 'CATALOG catalog_name'."));
                return null;
            }
            switchCatalog(command[1]);
        } else if (use.catalog != null) {
            switchCatalog(cleanIdentifier(use.catalog));
        } else if (context != null) {
            if (use.second == null) {
                context.setDefaultSchema(cleanIdentifier(use.first));
            } else {
                context.setDefaultCatalog(cleanIdentifier(use.first));
                context.setDefaultSchema(cleanIdentifier(use.second));
            }
        }
        return null;
    }

    @Override
    public Void visitSetCatalogStmt(StarRocksParser.SetCatalogStmtContext ctx) {
        result.setStatementType(StatementType.USE_SCHEMA);
        StarRocksParser.SetCatalogStatementContext set = ctx.setCatalogStatement();
        switchCatalog(set.string() == null ? cleanIdentifier(set.identifier()) : stringLiteralValue(set.string().getText()));
        return null;
    }

    private void switchCatalog(String catalog) {
        if (context != null) {
            context.setDefaultCatalog(catalog);
            context.setDefaultSchema(null);
        }
    }

    @Override
    public Void visitSetStmt(StarRocksParser.SetStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        StarRocksParser.SetStatementContext set = ctx.setStatement();
        if (context != null && set.GLOBAL() == null) {
            String scope = set.identifier() == null ? "" : cleanIdentifier(set.identifier());
            if (scope.isEmpty() || "session".equalsIgnoreCase(scope) || "local".equalsIgnoreCase(scope)) {
                updateBooleanQuerySettings(set.setAssignment());
            }
        }
        return null;
    }

    private void updateBooleanQuerySettings(List<StarRocksParser.SetAssignmentContext> assignments) {
        Map<String, String> settings = context.getSessionStringVariables(SqlDialect.STARROCKS);
        for (StarRocksParser.SetAssignmentContext assignment : assignments) {
            StarRocksParser.IdentifierContext variable = assignment.identifier();
            if (assignment.systemVariable() != null) {
                List<StarRocksParser.IdentifierContext> parts = assignment.systemVariable().identifier();
                if (parts.size() == 2 && !"session".equalsIgnoreCase(cleanIdentifier(parts.get(0)))
                        && !"local".equalsIgnoreCase(cleanIdentifier(parts.get(0)))) {
                    continue;
                }
                variable = parts.get(parts.size() - 1);
            }
            String key = variable == null ? "" : cleanIdentifier(variable).toLowerCase(Locale.ROOT);
            if (!GROUPING_ALIAS_SETTING.equals(key) && !STRICT_ORDER_SETTING.equals(key)) {
                continue;
            }
            String value = assignment.expression().getText();
            if (value.startsWith("'") || value.startsWith("\"")) {
                value = stringLiteralValue(value);
            }
            value = value.toLowerCase(Locale.ROOT);
            if ("default".equals(value)) {
                settings.remove(key);
            } else if (value.matches("true|false|on|off|1|0")) {
                settings.put(key, Boolean.toString(isTrueSetting(value)));
            }
        }
    }

    private static boolean isTrueSetting(String value) {
        return "true".equalsIgnoreCase(value) || "on".equalsIgnoreCase(value) || "1".equals(value);
    }

    @Override
    public Void visitDescribeStatement(StarRocksParser.DescribeStatementContext ctx) {
        if (ctx.multipartIdentifier() != null) {
            inputTables.add(tableRef(ctx.multipartIdentifier()));
            result.setInputTables(new ArrayList<>(inputTables));
        }
        if (ctx.propertyList() != null) {
            warnAboutFilesSchema(ctx.propertyList(), "DESC FILES");
        }
        return null;
    }

    @Override
    public Void visitCommentStmt(StarRocksParser.CommentStmtContext ctx) {
        result.setStatementType(StatementType.ALTER_TABLE);
        return visitChildren(ctx);
    }

    @Override
    public Void visitCommentStatement(StarRocksParser.CommentStatementContext ctx) {
        StarRocksParser.MultipartIdentifierContext id = ctx.multipartIdentifier();
        if (id == null) {
            return null;
        }
        List<String> parts = identifierParts(id);
        if (ctx.COLUMN() != null && parts.size() > 1) {
            outputTables.add(LineageModelUtils.tableRefFromParts(parts.subList(0, parts.size() - 1)));
        } else if (ctx.TABLE() != null) {
            outputTables.add(tableRef(id));
        }
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    // ============ Query traversal ============

    @Override
    public Void visitCtes(StarRocksParser.CtesContext ctx) {
        for (StarRocksParser.NamedQueryContext namedQuery : ctx.namedQuery()) {
            String cteName = cleanIdentifier(namedQuery.name).toLowerCase(Locale.ROOT);
            List<String> aliases = cteColumnAliases(namedQuery);
            if (ctx.RECURSIVE() != null) {
                cteNames.add(cteName);
                seedRecursiveRelation(cteName, namedQuery.query(), aliases);
            }
            registerDerivedRelation(cteName, namedQuery.query(), aliases);
            cteNames.add(cteName);
        }
        return null;
    }

    private void seedRecursiveRelation(String name, StarRocksParser.QueryContext query, List<String> aliases) {
        if (query.ctes() != null || !(query.queryTerm() instanceof StarRocksParser.SetOperationContext)) {
            return;
        }
        StarRocksParser.SetOperationContext union = (StarRocksParser.SetOperationContext) query.queryTerm();
        if (union.UNION() == null) {
            return;
        }
        List<ColumnLineage> anchor = lineageForQueryTerm(union.left, false).getColumnLineage();
        if (aliases.isEmpty() || aliases.size() == anchor.size()) {
            LineageModelUtils.registerRecursiveColumnSources(derivedColumnLineage, name, anchor, aliases,
                    () -> lineageForQueryTerm(union.right, false).getColumnLineage());
        }
    }

    @Override
    public Void visitSetOperation(StarRocksParser.SetOperationContext ctx) {
        boolean preserveExclusionPositions = preserveSetExclusionPositions || hasSetWildcardExclusion(ctx);
        LineageResult leftResult = lineageForQueryTerm(ctx.left, preserveExclusionPositions);
        LineageResult rightResult = lineageForQueryTerm(ctx.right, preserveExclusionPositions);
        for (TableRef table : leftResult.getInputTables()) {
            addInputTable(table, false);
        }
        for (TableRef table : rightResult.getInputTables()) {
            addInputTable(table, false);
        }
        LineageModelUtils.mergeColumnUsages(result, leftResult);
        LineageModelUtils.mergeColumnUsages(result, rightResult);
        List<ColumnLineage> merged = LineageModelUtils.mergeSetColumnLineage(leftResult, rightResult);
        List<ColumnLineage> left = leftResult.getColumnLineage();
        List<ColumnLineage> right = rightResult.getColumnLineage();
        int leftWildcard = firstWildcardPosition(left);
        int rightWildcard = firstWildcardPosition(right);
        boolean unknownWidth = leftWildcard >= 0 || rightWildcard >= 0;
        int prefix = Math.min(leftWildcard < 0 ? left.size() : leftWildcard,
                rightWildcard < 0 ? right.size() : rightWildcard);
        if (unknownWidth || left.size() == right.size()) {
            knownSetOutputPrefixes.put(ctx, prefix);
        }
        boolean onlyWildcards = leftWildcard == 0 && left.size() == 1 && rightWildcard == 0 && right.size() == 1;
        if (unknownWidth && !onlyWildcards) {
            // An unexpanded wildcard can occupy several positions. Only the preceding columns can be paired.
            merged = new ArrayList<>(merged.subList(0, prefix));
            List<ColumnRef> unassigned = new ArrayList<>();
            appendColumnSources(unassigned, left, prefix);
            appendColumnSources(unassigned, right, prefix);
            merged.add(symbolicColumn(null, unassigned));
            if (leftWildcard >= 0) {
                setWildcardSources.put(ctx, knownLeftWildcardSource(left, leftWildcard));
            }
        }
        result.setColumnLineage(merged);
        return null;
    }

    private static List<ColumnRef> knownLeftWildcardSource(List<ColumnLineage> columns, int wildcardIndex) {
        List<ColumnRef> sources = columns.get(wildcardIndex).getSources();
        if (sources.size() != 1 || ColumnSources.isIncomplete(sources)
                || sources.get(0).getTable() == null || !"*".equals(sources.get(0).getName())
                || columns.subList(wildcardIndex + 1, columns.size()).stream()
                    .anyMatch(column -> "*".equals(column.getTarget().getName()))) {
            return Collections.emptyList();
        }
        return sources;
    }

    private boolean hasSetWildcardExclusion(StarRocksParser.QueryTermContext term) {
        StarRocksParser.QueryTermContext query = unwrapQueryTerm(term);
        if (query instanceof StarRocksParser.SetOperationContext) {
            StarRocksParser.SetOperationContext set = (StarRocksParser.SetOperationContext) query;
            return hasSetWildcardExclusion(set.left) || hasSetWildcardExclusion(set.right);
        }
        StarRocksParser.SelectClauseContext select = selectClause(query);
        return select != null && select.selectItemList().selectItem().stream().anyMatch(item ->
                (item instanceof StarRocksParser.SelectStarContext
                        && ((StarRocksParser.SelectStarContext) item).excludeClause() != null)
                || (item instanceof StarRocksParser.SelectQualifiedStarContext
                        && ((StarRocksParser.SelectQualifiedStarContext) item).excludeClause() != null));
    }

    @Override
    public Void visitTableName(StarRocksParser.TableNameContext ctx) {
        String cte = cteReference(ctx.multipartIdentifier());
        if (cte != null) {
            addDerivedReference(cte, ctx.tableAlias());
            return null;
        }
        TableRef table = tableRef(ctx.multipartIdentifier());
        String temporaryRelationName = temporaryRelationName(table);
        if (temporaryRelationName != null) {
            addTemporaryRelationReference(temporaryRelationName, ctx.tableAlias());
            return null;
        }
        addInputTable(table, ctx.tableAlias(), true);
        return null;
    }

    @Override
    public Void visitFilesTableFunction(StarRocksParser.FilesTableFunctionContext ctx) {
        String filesName = "$files" + (visibleRelationCount + 1);
        Map<String, List<ColumnRef>> columns = new LinkedHashMap<>();
        List<String> names = tableAliasColumns(ctx.tableAlias());
        if (names.isEmpty()) {
            names = filesSchemaNames(ctx.propertyList());
        }
        for (String name : names) {
            columns.put(name, Collections.singletonList(new ColumnRef(null, filesName + "." + name)));
        }
        if (columns.isEmpty()) {
            columns.put("*", Collections.singletonList(new ColumnRef(null, filesName + ".*")));
        }
        String alias = tableAlias(ctx.tableAlias());
        String derivedName = alias == null ? filesName : alias.toLowerCase(Locale.ROOT);
        derivedColumnLineage.put(derivedName, columns);
        addDerivedReference(derivedName, ctx.tableAlias());
        return null;
    }

    private void warnAboutFilesSchema(StarRocksParser.PropertyListContext properties, String statement) {
        for (StarRocksParser.PropertyContext property : properties.property()) {
            if ("schema".equalsIgnoreCase(cleanPropertyValue(property.getChild(0).getText()))) {
                result.getDiagnostics().add(Diagnostic.warning("STARROCKS_FILES_SCHEMA_UNSUPPORTED",
                        "'schema' is not supported in " + statement + " on StarRocks 4.1.4."));
                return;
            }
        }
    }

    private List<String> filesSchemaNames(StarRocksParser.PropertyListContext properties) {
        String schema = null;
        String pathFields = null;
        for (StarRocksParser.PropertyContext property : properties.property()) {
            String name = cleanPropertyValue(property.getChild(0).getText());
            String value = cleanPropertyValue(property.getChild(2).getText());
            if ("list_files_only".equalsIgnoreCase(name) && "true".equalsIgnoreCase(value)) {
                return Arrays.asList("PATH", "SIZE", "IS_DIR", "MODIFICATION_TIME");
            }
            if ("schema".equalsIgnoreCase(name)) {
                schema = value;
            } else if ("columns_from_path".equalsIgnoreCase(name)) {
                pathFields = value;
            }
        }
        if (schema == null) {
            return Collections.emptyList();
        }
        List<String> names = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (String name : StarRocksDialectParser.filesSchemaNames(schema)) {
            String column = cleanIdentifier(name);
            if (!seen.add(column.toLowerCase(Locale.ROOT))) {
                return Collections.emptyList();
            }
            names.add(column);
        }
        if (!names.isEmpty() && pathFields != null && !pathFields.trim().isEmpty()) {
            for (String name : pathFields.split(",", -1)) {
                String column = name.trim();
                if (column.isEmpty() || !seen.add(column.toLowerCase(Locale.ROOT))) {
                    return Collections.emptyList();
                }
                names.add(column);
            }
        }
        return names;
    }

    @Override
    public Void visitTableFunction(StarRocksParser.TableFunctionContext ctx) {
        List<StarRocksParser.ExpressionContext> arguments = ctx.expressionList() == null
                ? Collections.emptyList() : ctx.expressionList().expression();
        addTableFunction(identifierParts(ctx.multipartIdentifier()), arguments, ctx.tableAlias());
        return null;
    }

    @Override
    public Void visitNormalizedTableFunction(StarRocksParser.NormalizedTableFunctionContext ctx) {
        StarRocksParser.TableFunctionArgumentsContext arguments = ctx.tableFunctionArguments();
        List<StarRocksParser.ExpressionContext> expressions = new ArrayList<>();
        if (arguments.expressionList() != null) {
            expressions.addAll(arguments.expressionList().expression());
        } else {
            for (StarRocksParser.NamedTableFunctionArgumentContext argument : arguments.namedTableFunctionArgument()) {
                expressions.add(argument.expression());
            }
        }
        addTableFunction(identifierParts(ctx.multipartIdentifier()), expressions, ctx.tableAlias());
        return null;
    }

    private void addTableFunction(List<String> name, List<StarRocksParser.ExpressionContext> arguments,
                                  StarRocksParser.TableAliasContext aliasCtx) {
        String functionName = name.get(name.size() - 1).toLowerCase(Locale.ROOT);
        boolean builtIn = name.size() == 1;
        boolean builtinUnnest = builtIn && "unnest".equals(functionName);
        Set<SourceColumn> argumentColumns = new LinkedHashSet<>();
        for (StarRocksParser.ExpressionContext argument : arguments) {
            collectSourceColumns(argument, argumentColumns);
        }
        List<SourceColumn> input = new ArrayList<>(argumentColumns);
        List<ColumnRef> sources = columnRefs(input, new LinkedHashSet<>());
        if (builtIn && "json_each".equals(functionName) && arguments.size() == 1) {
            addKnownTableFunctionColumns(functionName, Arrays.asList("key", "value"), input, sources, aliasCtx);
            return;
        }
        if (builtIn && "generate_series".equals(functionName) && (arguments.size() == 2 || arguments.size() == 3)) {
            addKnownTableFunctionColumns(functionName, Collections.singletonList(functionName), input, sources, aliasCtx);
            return;
        }
        if (sources == null || (sources.isEmpty()
                && (!builtinUnnest || arguments.isEmpty() || ColumnSources.isIncomplete(sources)))) {
            addOpaqueTableFunction(functionName, aliasCtx);
            return;
        }
        String alias = tableAlias(aliasCtx);
        String derivedName = alias == null ? functionName : alias.toLowerCase(Locale.ROOT);
        Map<String, List<ColumnRef>> columns = new LinkedHashMap<>();
        List<String> aliasColumns = tableAliasColumns(aliasCtx);
        boolean positional = builtinUnnest && (aliasColumns.isEmpty() || aliasColumns.size() == arguments.size());
        if (positional) {
            List<ColumnLineage> positions = new ArrayList<>();
            for (int i = 0; i < arguments.size(); i++) {
                String output = aliasColumns.isEmpty() ? functionName : aliasColumns.get(i).toLowerCase(Locale.ROOT);
                List<SourceColumn> argument = sourceColumns(arguments.get(i));
                List<ColumnRef> columnSources = columnRefs(argument, new LinkedHashSet<>());
                if (columnSources == null) {
                    columnSources = resolveProjectionSources(argument);
                }
                columns.merge(output, columnSources,
                        (first, duplicate) -> ColumnSources.incomplete(Collections.emptyList()));
                positions.add(LineageModelUtils.columnLineage(null, output, columnSources, null));
            }
            derivedOutputPositions.put(columns, positions);
        } else {
            if (!builtinUnnest || aliasColumns.isEmpty()) {
                columns.put("unnest", sources);
                columns.put(functionName, sources);
            }
            for (String column : aliasColumns) {
                columns.put(column.toLowerCase(Locale.ROOT), sources);
            }
        }
        derivedColumnLineage.put(derivedName, columns);
        addDerivedReference(derivedName, aliasCtx);
    }

    private void addKnownTableFunctionColumns(String functionName, List<String> defaultColumns, List<SourceColumn> input,
                                              List<ColumnRef> refs, StarRocksParser.TableAliasContext aliasCtx) {
        List<String> aliases = tableAliasColumns(aliasCtx);
        if (!aliases.isEmpty() && aliases.size() != defaultColumns.size()) {
            addOpaqueTableFunction(functionName, aliasCtx);
            return;
        }
        String alias = tableAlias(aliasCtx);
        String name = alias == null ? functionName : alias.toLowerCase(Locale.ROOT);
        List<ColumnRef> sources = refs == null ? resolveProjectionSources(input) : ColumnSources.complete(refs);
        List<String> outputs = aliases.isEmpty() ? defaultColumns : aliases;
        Map<String, List<ColumnRef>> columns = new LinkedHashMap<>();
        List<ColumnLineage> positions = new ArrayList<>();
        for (String output : outputs) {
            String key = output.toLowerCase(Locale.ROOT);
            columns.merge(key, sources, (first, duplicate) -> ColumnSources.incomplete(Collections.emptyList()));
            positions.add(LineageModelUtils.columnLineage(null, key, sources, null));
        }
        derivedOutputPositions.put(columns, positions);
        derivedColumnLineage.put(name, columns);
        addDerivedReference(name, aliasCtx);
    }

    private void addOpaqueTableFunction(String functionName, StarRocksParser.TableAliasContext aliasCtx) {
        String alias = tableAlias(aliasCtx);
        String derivedName = alias == null ? functionName : alias.toLowerCase(Locale.ROOT);
        String functionRelationName = "$" + functionName + (visibleRelationCount + 1);
        Map<String, List<ColumnRef>> columns = new LinkedHashMap<>();
        for (String aliasColumn : tableAliasColumns(aliasCtx)) {
            columns.put(aliasColumn.toLowerCase(Locale.ROOT),
                    Collections.singletonList(new ColumnRef(null, functionRelationName + "." + aliasColumn)));
        }
        derivedColumnLineage.put(derivedName, columns);
        addDerivedReference(derivedName, aliasCtx);
    }

    @Override
    public Void visitInlineValues(StarRocksParser.InlineValuesContext ctx) {
        String alias = tableAlias(ctx.tableAlias());
        String relation = alias == null ? "$values" + visibleRelationCount : alias.toLowerCase(Locale.ROOT);
        List<String> aliases = tableAliasColumns(ctx.tableAlias());
        List<StarRocksParser.ValuesClauseContext> rows = ctx.valuesClause();
        int width = rows.get(0).expressionList().expression().size();
        Map<String, List<ColumnRef>> columns = new LinkedHashMap<>();
        for (int i = 0; i < width; i++) {
            Set<SourceColumn> sources = new LinkedHashSet<>();
            for (StarRocksParser.ValuesClauseContext row : rows) {
                List<StarRocksParser.ExpressionContext> values = row.expressionList().expression();
                if (i < values.size()) {
                    collectSourceColumns(values.get(i), sources);
                    collectSubqueryInputs(values.get(i));
                }
            }
            List<ColumnRef> refs = columnRefs(new ArrayList<>(sources), new LinkedHashSet<>());
            String name = i < aliases.size() ? aliases.get(i) : "column_" + i;
            columns.put(name, refs == null ? Collections.emptyList() : refs);
        }
        derivedColumnLineage.put(relation, columns);
        addDerivedReference(relation, ctx.tableAlias());
        return null;
    }

    @Override
    public Void visitAliasedQuery(StarRocksParser.AliasedQueryContext ctx) {
        String alias = tableAlias(ctx.tableAlias());
        String relationName = alias == null ? "$subquery" + derivedColumnLineage.size() : alias;
        registerDerivedRelation(relationName.toLowerCase(Locale.ROOT), ctx.query(), tableAliasColumns(ctx.tableAlias()));
        addDerivedReference(relationName, ctx.tableAlias());
        return null;
    }

    @Override
    public Void visitLateralQuery(StarRocksParser.LateralQueryContext ctx) {
        String alias = tableAlias(ctx.tableAlias());
        String relationName = alias == null ? "$lateral" + derivedColumnLineage.size() : alias;
        registerDerivedRelation(relationName.toLowerCase(Locale.ROOT), ctx.query(), tableAliasColumns(ctx.tableAlias()));
        addDerivedReference(relationName, ctx.tableAlias());
        return null;
    }

    @Override
    public Void visitAliasedRelation(StarRocksParser.AliasedRelationContext ctx) {
        int relationStart = visibleRelations.size();
        visit(ctx.relation());
        String alias = tableAlias(ctx.tableAlias());
        if (alias == null) {
            return null;
        }
        List<VisibleRelation> addedRelations = visibleRelations.subList(relationStart, visibleRelations.size());
        if (addedRelations.size() != 1) {
            return null;
        }
        VisibleRelation relation = addedRelations.get(0);
        if (relation.table != null) {
            tableAliases.put(alias.toLowerCase(Locale.ROOT), relation.table);
        } else if (relation.derivedName != null) {
            derivedAliases.put(alias.toLowerCase(Locale.ROOT), relation.derivedName);
        }
        refreshColumnLineage();
        return null;
    }

    @Override
    public Void visitFromClause(StarRocksParser.FromClauseContext ctx) {
        if (ctx.relationList() == null) {
            return null;
        }
        visit(ctx.relationList());
        List<StarRocksParser.RelationContext> relations = ctx.relationList().relation();
        usingJoinColumns = relations.size() == 1
                ? usingKeysByRelation.getOrDefault(relations.get(0), Collections.emptyMap())
                : Collections.emptyMap();
        wildcardJoinRelation = relations.size() == 1 ? relations.get(0) : null;
        for (StarRocksParser.PivotClauseContext pivot : ctx.pivotClause()) {
            visit(pivot);
        }
        if (!joinedPivotInputColumns.isEmpty() && !usingJoinColumns.isEmpty()) {
            usingJoinColumns = new LinkedHashMap<>(usingJoinColumns);
            usingJoinColumns.keySet().removeAll(joinedPivotInputColumns);
        }
        return null;
    }

    private static boolean isUsingProjectionJoin(StarRocksParser.JoinRelationContext join) {
        StarRocksParser.JoinTypeContext type = join.joinType();
        return join.joinCriteria() != null && join.joinCriteria().identifierList() != null
                && (type == null || (type.SEMI_JOIN() == null && type.ANTI() == null
                        && type.CROSS() == null && type.ASOF() == null));
    }

    private void addJoinPredicateUsages(ParseTree predicate, Map<String, List<ColumnRef>> joinKeys) {
        List<SourceColumn> sources = sourceColumns(predicate);
        if (joinKeys.isEmpty()) {
            addColumnUsages(ColumnUsageType.JOIN_ON, sources, false);
            return;
        }
        List<SourceColumn> resolved = new ArrayList<>();
        for (SourceColumn source : sources) {
            List<ColumnRef> key = source.resolvedRef == null && source.qualifier == null
                    ? joinKeys.get(source.name.toLowerCase(Locale.ROOT)) : null;
            if (key == null) {
                resolved.add(source);
            } else {
                for (ColumnRef ref : key) {
                    resolved.add(SourceColumn.resolved(ref));
                }
            }
        }
        addColumnUsages(ColumnUsageType.JOIN_ON, resolved, false);
    }

    @Override
    public Void visitRelation(StarRocksParser.RelationContext ctx) {
        int relationStart = visibleRelations.size();
        JoinOutputScope enclosing = ctx.joinRelation().stream().map(StarRocksParser.JoinRelationContext::joinType)
                .anyMatch(StarRocksLineageVisitor::isRightOnlyJoin) ? new JoinOutputScope() : null;
        visit(ctx.relationPrimary());
        Map<String, List<ColumnRef>> joinedKeys = relationUsingKeys(ctx.relationPrimary());
        for (StarRocksParser.PivotClauseContext pivot : ctx.pivotClause()) {
            hasNonConcatenatingProjection = true;
            hasRestrictedRelationOutput = true;
            visit(pivot);
            joinedKeys = Collections.emptyMap();
        }
        for (StarRocksParser.JoinRelationContext join : ctx.joinRelation()) {
            StarRocksParser.JoinTypeContext type = join.joinType();
            boolean oneSided = isOneSidedJoin(type);
            boolean rightOnly = isRightOnlyJoin(type);
            JoinOutputScope leftOutput = oneSided ? new JoinOutputScope() : null;
            int rightStart = visibleRelations.size();
            if (rightOnly) {
                enclosing.restoreFlags();
            }
            visit(join.relationPrimary());
            JoinOutputScope joinOutput = leftOutput;
            if (rightOnly) {
                joinOutput = new JoinOutputScope(enclosing, leftOutput);
                hasNonConcatenatingProjection |= leftOutput.nonConcatenating;
                hasRestrictedRelationOutput |= leftOutput.restricted;
            }
            StarRocksParser.JoinCriteriaContext criteria = join.joinCriteria();
            Map<String, List<ColumnRef>> rightKeys = relationUsingKeys(join.relationPrimary());
            if (criteria != null && criteria.identifierList() != null) {
                hasNonConcatenatingProjection = true;
                collectJoinColumnUsages(criteria, relationStart);
                if (!oneSided) {
                    joinedKeys = joinUsingOutput(join, joinedKeys, relationStart, rightStart);
                }
            } else {
                Map<String, List<ColumnRef>> predicateKeys = combineJoinKeys(joinedKeys, rightKeys);
                if (criteria != null) {
                    addJoinPredicateUsages(criteria.expression(), predicateKeys);
                }
                if (!oneSided) {
                    joinedKeys = predicateKeys;
                }
            }
            if (joinOutput != null) {
                joinOutput.restore();
                hasOneSidedJoinOutput = true;
                if (rightOnly) {
                    joinedKeys = rightKeys;
                }
            }
        }
        if (!joinedKeys.isEmpty()) {
            usingKeysByRelation.put(ctx, joinedKeys);
        }
        return null;
    }

    private static boolean isOneSidedJoin(StarRocksParser.JoinTypeContext type) {
        return type != null && (type.SEMI_JOIN() != null || type.ANTI() != null);
    }

    private static boolean isRightOnlyJoin(StarRocksParser.JoinTypeContext type) {
        return isOneSidedJoin(type) && type.RIGHT() != null;
    }

    private static Map<String, List<ColumnRef>> combineJoinKeys(Map<String, List<ColumnRef>> leftKeys,
                                                                Map<String, List<ColumnRef>> rightKeys) {
        if (leftKeys.isEmpty()) {
            return rightKeys;
        }
        if (rightKeys.isEmpty()) {
            return leftKeys;
        }
        Map<String, List<ColumnRef>> keys = new LinkedHashMap<>(leftKeys);
        for (Map.Entry<String, List<ColumnRef>> right : rightKeys.entrySet()) {
            if (keys.containsKey(right.getKey())) {
                keys.remove(right.getKey());
            } else {
                keys.put(right.getKey(), right.getValue());
            }
        }
        return keys;
    }

    private Map<String, List<ColumnRef>> relationUsingKeys(StarRocksParser.RelationPrimaryContext relation) {
        if (!(relation instanceof StarRocksParser.AliasedRelationContext)) {
            return Collections.emptyMap();
        }
        StarRocksParser.RelationContext inner = ((StarRocksParser.AliasedRelationContext) relation).relation();
        return usingKeysByRelation.getOrDefault(inner, Collections.emptyMap());
    }

    private Map<String, List<ColumnRef>> joinUsingOutput(StarRocksParser.JoinRelationContext join,
                                                        Map<String, List<ColumnRef>> leftKeys,
                                                        int leftStart, int rightStart) {
        Map<String, List<ColumnRef>> rightKeys = relationUsingKeys(join.relationPrimary());
        Map<String, List<ColumnRef>> joinedKeys = new LinkedHashMap<>();
        boolean rightJoin = join.joinType() != null && join.joinType().RIGHT() != null;
        boolean fullJoin = join.joinType() != null && join.joinType().FULL() != null;
        for (String name : identifierNames(join.joinCriteria().identifierList())) {
            String key = name.toLowerCase(Locale.ROOT);
            List<ColumnRef> refs = rightJoin
                    ? usingKeySources(rightKeys, rightStart, visibleRelations.size(), name, key)
                    : usingKeySources(leftKeys, leftStart, rightStart, name, key);
            if (fullJoin && refs != null) {
                List<ColumnRef> rightRefs = usingKeySources(rightKeys, rightStart, visibleRelations.size(), name, key);
                refs = rightRefs == null ? null : LineageModelUtils.mergeColumnRefs(refs, rightRefs);
            }
            if (refs != null) {
                joinedKeys.put(key, refs);
            }
        }
        return joinedKeys;
    }

    private List<ColumnRef> usingKeySources(Map<String, List<ColumnRef>> knownKeys, int start, int end,
                                            String name, String key) {
        List<ColumnRef> refs = knownKeys.get(key);
        if (refs != null) {
            return refs;
        }
        return end - start == 1 ? usingColumnRefs(visibleRelations.get(start), name) : null;
    }

    @Override
    public Void visitPivotClause(StarRocksParser.PivotClauseContext ctx) {
        boolean joinedInput = visibleRelations.size() > 1 && ctx.getParent() instanceof StarRocksParser.FromClauseContext;
        List<ColumnLineage> orderedInput = joinedInput && joinedPivotInputColumns.isEmpty() && pivotColumnLineage.isEmpty()
                ? orderedJoinedPivotInput() : null;
        registerPivotColumnLineage(ctx);
        List<SourceColumn> pivotKeys = pivotColumnSourceColumns(ctx.pivotColumn());
        addColumnUsages(ColumnUsageType.GROUP_BY, pivotKeys);
        hasNonConcatenatingProjection = true;
        hasRestrictedRelationOutput = true;
        Set<String> consumed = new LinkedHashSet<>();
        for (StarRocksParser.PivotAggregateContext aggregate : ctx.pivotAggregate()) {
            for (SourceColumn column : sourceColumns(aggregate.expressionList())) {
                consumed.add(column.name.toLowerCase(Locale.ROOT));
            }
        }
        for (SourceColumn key : pivotKeys) {
            consumed.add(key.name.toLowerCase(Locale.ROOT));
        }
        long expected = (long) ctx.pivotAggregate().size() * ctx.pivotValueList().pivotValue().size();
        if (visibleRelations.size() == 1) {
            VisibleRelation input = visibleRelations.get(0);
            boolean knownMeasures = input.pivotInputColumns.isEmpty() && pivotColumnLineage.size() == expected;
            consumed.addAll(input.pivotInputColumns);
            visibleRelations.set(0, new VisibleRelation(input.table, input.derivedName, consumed, knownMeasures));
        } else if (joinedInput) {
            // StarRocks removes consumed field names from the complete joined input.
            joinedPivotInputColumns.addAll(consumed);
            joinedPivotOutputColumns = pivotColumnLineage.size() == expected
                    ? pivotOutputColumns(orderedInput, joinedPivotInputColumns) : null;
        }
        return null;
    }

    @Override
    public Void visitScalarSubquery(StarRocksParser.ScalarSubqueryContext ctx) {
        mergeSubqueryDependencies(ctx.query());
        return null;
    }

    @Override
    public Void visitExistsExpr(StarRocksParser.ExistsExprContext ctx) {
        mergeSubqueryDependencies(ctx.query());
        return null;
    }

    @Override
    public Void visitPredicate(StarRocksParser.PredicateContext ctx) {
        if (ctx.query() == null) {
            return visitChildren(ctx);
        }
        mergeSubqueryDependencies(ctx.query());
        return null;
    }

    private void mergeSubqueryDependencies(StarRocksParser.QueryContext query) {
        LineageResult inner = lineageForQuery(query);
        inputTables.addAll(inner.getInputTables());
        result.setInputTables(new ArrayList<>(inputTables));
        LineageModelUtils.mergeColumnUsages(result, inner);
    }

    @Override
    public Void visitQuerySpecification(StarRocksParser.QuerySpecificationContext ctx) {
        boolean positional = ctx.selectClause() == positionalTargetSelect
                && result.getStatementType() == StatementType.INSERT;
        if (ctx.fromClause() == null || (!positional && !containsSubquery(ctx.selectClause()))) {
            return visitChildren(ctx);
        }
        // Resolve enclosing references while preserving the source order of ordinary projections.
        Set<TableRef> previousInputs = new LinkedHashSet<>(inputTables);
        visit(ctx.fromClause());
        Set<TableRef> fromInputs = new LinkedHashSet<>(inputTables);
        if (!positional) {
            inputTables.retainAll(previousInputs);
        }
        for (ParseTree child : ctx.children) {
            if (child != ctx.fromClause()) {
                visit(child);
            } else if (!positional) {
                inputTables.addAll(fromInputs);
                result.setInputTables(new ArrayList<>(inputTables));
            }
        }
        return null;
    }

    @Override
    public Void visitSelectClause(StarRocksParser.SelectClauseContext ctx) {
        List<StarRocksParser.SelectItemContext> items = ctx.selectItemList().selectItem();
        boolean expandedTarget = ctx == positionalTargetSelect && hasWildcardSelectItem(items);
        for (int i = 0; i < items.size(); i++) {
            StarRocksParser.SelectItemContext item = items.get(i);
            if (item instanceof StarRocksParser.SelectExpressionContext) {
                StarRocksParser.SelectExpressionContext selected = (StarRocksParser.SelectExpressionContext) item;
                boolean positional = ctx == positionalTargetSelect && i < insertTargetColumns.size();
                boolean includesSubquery = containsSubquery(selected.expression());
                if (!includesSubquery) {
                    referenceCandidates.addAll(sourceColumns(selected.expression()));
                }
                Projection projection = projection(selected, i, positional);
                outputColumnNames.add(projection == null ? selected.expression().getText() : projection.targetColumn);
                if (projection == null && (preserveDerivedPositions || ctx == setBranchSelect
                        || result.getStatementType() == StatementType.SELECT || (positional && expandedTarget))) {
                    StarRocksParser.ExpressionContext expression = selected.expression();
                    projection = new Projection(sourceColumns(expression), expression.getText(), expression.getText(), i);
                }
                if (projection != null) {
                    projection.incompleteExpression = includesSubquery && incompleteSubqueryProjection(
                            selected.expression(), projection.sourceColumns.isEmpty());
                    projections.add(projection);
                }
            } else if (item instanceof StarRocksParser.SelectQualifiedStarContext) {
                StarRocksParser.SelectQualifiedStarContext star = (StarRocksParser.SelectQualifiedStarContext) item;
                projections.add(wildcardProjection(
                        qualifiedName(star.qualifiedName()),
                        star.getText(),
                        excludedColumnNames(star.excludeClause()),
                        i));
            } else if (item instanceof StarRocksParser.SelectStarContext) {
                StarRocksParser.SelectStarContext star = (StarRocksParser.SelectStarContext) item;
                projections.add(wildcardProjection(null, item.getText(), excludedColumnNames(star.excludeClause()), i));
            }
        }
        return visitChildren(ctx);
    }

    private boolean hasWildcardSelectItem(List<StarRocksParser.SelectItemContext> items) {
        return items.stream().anyMatch(item -> item instanceof StarRocksParser.SelectStarContext
                || item instanceof StarRocksParser.SelectQualifiedStarContext);
    }

    @Override
    public Void visitWhereClause(StarRocksParser.WhereClauseContext ctx) {
        addColumnUsages(ColumnUsageType.WHERE, sourceColumns(ctx.expression()), false);
        collectSubqueryInputs(ctx.expression());
        return null;
    }

    @Override
    public Void visitJoinCriteria(StarRocksParser.JoinCriteriaContext ctx) {
        collectJoinColumnUsages(ctx);
        return visitChildren(ctx);
    }

    @Override
    public Void visitGroupByClause(StarRocksParser.GroupByClauseContext ctx) {
        StarRocksParser.SelectClauseContext select =
                ((StarRocksParser.QuerySpecificationContext) ctx.getParent()).selectClause();
        for (StarRocksParser.GroupingElementContext element : ctx.groupingElement()) {
            int ordinal = projectionOrdinal(element.expression());
            if (ordinal >= 0) {
                addProjectionUsage(select, ordinal, ColumnUsageType.GROUP_BY);
            } else {
                addColumnUsages(ColumnUsageType.GROUP_BY, groupingReferences(sourceColumns(element), select));
            }
        }
        return visitChildren(ctx);
    }

    @Override
    public Void visitHavingClause(StarRocksParser.HavingClauseContext ctx) {
        StarRocksParser.SelectClauseContext select =
                ((StarRocksParser.QuerySpecificationContext) ctx.getParent()).selectClause();
        addColumnUsages(ColumnUsageType.HAVING, groupingReferences(sourceColumns(ctx.expression()), select));
        collectSubqueryInputs(ctx.expression());
        return null;
    }

    private List<SourceColumn> groupingReferences(List<SourceColumn> sources, StarRocksParser.SelectClauseContext select) {
        if (hasRestrictedRelationOutput || visibleRelationCount != visibleRelations.size()) {
            return sources;
        }
        boolean preferAlias = prefersGroupingAlias(select);
        List<SourceColumn> resolved = new ArrayList<>();
        for (SourceColumn source : sources) {
            if (source.qualifier != null || source.resolvedRef != null || "*".equals(source.name)) {
                resolved.add(source);
                continue;
            }
            StarRocksParser.SelectExpressionContext alias = groupingAlias(source.name, select);
            if (alias == null || (preferAlias && !isAggregateOrWindowAlias(alias))) {
                resolved.add(source);
                continue;
            }
            List<ColumnRef> input = knownGroupingInput(source.name);
            if (input == null || ColumnSources.isIncomplete(input)) {
                resolved.add(source);
            } else {
                for (ColumnRef ref : input) {
                    resolved.add(SourceColumn.resolved(ref));
                }
            }
        }
        return resolved;
    }

    private boolean prefersGroupingAlias(StarRocksParser.SelectClauseContext select) {
        return booleanQuerySetting(select, GROUPING_ALIAS_SETTING, false);
    }

    private boolean booleanQuerySetting(StarRocksParser.SelectClauseContext select, String setting,
                                        boolean defaultValue) {
        if (select != null) {
            int start = select.getStart().getStopIndex() + 1;
            int end = select.selectItemList().getStart().getStartIndex() - 1;
            if (start <= end) {
                String prefix = select.getStart().getInputStream().getText(Interval.of(start, end));
                String hinted = booleanQueryHint(prefix, setting);
                if (hinted != null) {
                    return isTrueSetting(hinted);
                }
            }
        }
        String value = context == null ? null : context.getSessionStringVariables(SqlDialect.STARROCKS).get(setting);
        return value == null ? defaultValue : isTrueSetting(value);
    }

    private static String booleanQueryHint(String prefix, String setting) {
        Matcher hints = QUERY_SETTING_HINT.matcher(prefix);
        Matcher option = QUERY_SETTING_OPTION.matcher(prefix);
        while (hints.find()) {
            if (hints.group(1) == null) {
                continue;
            }
            int end = prefix.indexOf("*/", hints.end());
            if (end < 0) {
                return null;
            }
            String match = null;
            int start = hints.end();
            while (option.region(start, end).lookingAt()) {
                if (setting.equalsIgnoreCase(option.group(1))) {
                    String value = option.group(2);
                    if (value.startsWith("'") || value.startsWith("\"")) {
                        value = stringLiteralValue(value);
                    }
                    value = value.toLowerCase(Locale.ROOT);
                    if (value.matches("true|false|on|off|1|0")) {
                        match = value;
                    }
                }
                if (")".equals(option.group(3))) {
                    if (match != null) {
                        return match;
                    }
                    break;
                }
                start = option.end();
            }
            hints.region(end + 2, prefix.length());
        }
        return null;
    }

    private List<ColumnRef> knownGroupingInput(String name) {
        List<ColumnRef> using = usingJoinColumns.get(name.toLowerCase(Locale.ROOT));
        if (using != null) {
            return using;
        }
        if (visibleRelations.stream().allMatch(relation -> relation.table != null)) {
            ColumnRef ref = resolvePhysicalJoinColumn(name);
            return ref == null ? null : Collections.singletonList(ref);
        }
        return knownJoinedColumnRefs(name);
    }

    private static StarRocksParser.SelectExpressionContext groupingAlias(
            String name, StarRocksParser.SelectClauseContext select) {
        for (StarRocksParser.SelectItemContext item : select.selectItemList().selectItem()) {
            if (item instanceof StarRocksParser.SelectExpressionContext) {
                StarRocksParser.SelectExpressionContext output = (StarRocksParser.SelectExpressionContext) item;
                if (name.equalsIgnoreCase(explicitAlias(output.alias, output.quotedAlias))) {
                    return output;
                }
            }
        }
        return null;
    }

    private static boolean isAggregateOrWindowAlias(StarRocksParser.SelectExpressionContext output) {
        ParseTree expression = output.expression();
        while (expression instanceof StarRocksParser.ParenthesizedExpressionContext || expression.getChildCount() == 1) {
            expression = expression instanceof StarRocksParser.ParenthesizedExpressionContext
                    ? ((StarRocksParser.ParenthesizedExpressionContext) expression).expression() : expression.getChild(0);
        }
        if (expression instanceof StarRocksParser.FunctionCallContext) {
            return ((StarRocksParser.FunctionCallContext) expression).windowSpec() != null
                    || isAggregateExpression(expression.getText());
        }
        if (expression instanceof StarRocksParser.FunctionCallStarContext) {
            return ((StarRocksParser.FunctionCallStarContext) expression).windowSpec() != null
                    || isAggregateExpression(expression.getText());
        }
        return expression instanceof StarRocksParser.FunctionCallEmptyContext
                && ((StarRocksParser.FunctionCallEmptyContext) expression).windowSpec() != null;
    }

    @Override
    public Void visitQualifyClause(StarRocksParser.QualifyClauseContext ctx) {
        addColumnUsages(ColumnUsageType.WHERE, sourceColumns(ctx.expression()));
        collectWindowUsages(ctx.expression());
        collectSubqueryInputs(ctx.expression());
        return null;
    }

    @Override
    public Void visitWindowSpec(StarRocksParser.WindowSpecContext ctx) {
        if (ctx.expressionList() != null) {
            for (StarRocksParser.ExpressionContext expression : ctx.expressionList().expression()) {
                pendingColumnUsages.add(new PendingColumnUsage(
                        ColumnUsageType.WINDOW_PARTITION_BY,
                        sourceColumns(expression)));
            }
        }
        for (StarRocksParser.SortItemContext sortItem : ctx.sortItem()) {
            pendingColumnUsages.add(new PendingColumnUsage(
                    ColumnUsageType.WINDOW_ORDER_BY,
                    sourceColumns(sortItem.expression())));
        }
        return visitChildren(ctx);
    }

    @Override
    public Void visitQueryOrganization(StarRocksParser.QueryOrganizationContext ctx) {
        StarRocksParser.QueryTermContext term = ctx.getParent() instanceof StarRocksParser.QueryContext
                ? ((StarRocksParser.QueryContext) ctx.getParent()).queryTerm() : null;
        StarRocksParser.QueryTermContext unwrappedTerm = term == null ? null : unwrapQueryTerm(term);
        boolean setQuery = unwrappedTerm instanceof StarRocksParser.SetOperationContext;
        StarRocksParser.SelectClauseContext select = selectClause(unwrappedTerm);
        boolean strictOrder = !setQuery && !ctx.sortItem().isEmpty()
                && booleanQuerySetting(select, STRICT_ORDER_SETTING, true);
        if (ctx.orderByAll() != null && term != null) {
            if (!setQuery) {
                refreshColumnLineage();
            }
            for (ColumnLineage lineage : result.getColumnLineage()) {
                LineageModelUtils.addColumnUsages(result, ColumnUsageType.ORDER_BY, lineage.getSources());
            }
        }
        for (StarRocksParser.SortItemContext sortItem : ctx.sortItem()) {
            if (setQuery) {
                String key = sortItem.expression().getText();
                int ordinal = projectionOrdinal(sortItem.expression());
                List<ColumnLineage> lineages = result.getColumnLineage();
                int knownPrefix = knownSetOutputPrefixes.getOrDefault(unwrappedTerm, 0);
                if (ordinal >= 0 && ordinal < knownPrefix && ordinal < lineages.size()) {
                    LineageModelUtils.addColumnUsages(result, ColumnUsageType.ORDER_BY, lineages.get(ordinal).getSources());
                } else if (ordinal < 0) {
                    LineageModelUtils.addSetOrderByUsage(result, cleanIdentifier(key));
                }
            } else {
                int ordinal = term == null ? -1 : projectionOrdinal(sortItem.expression());
                if (ordinal >= 0) {
                    addProjectionUsage(select, ordinal, ColumnUsageType.ORDER_BY);
                } else {
                    List<ColumnRef> refs = columnUsageRefs(sourceColumns(sortItem.expression()), true, strictOrder);
                    LineageModelUtils.addColumnUsages(result, ColumnUsageType.ORDER_BY, refs);
                }
            }
        }
        return visitChildren(ctx);
    }

    private void addProjectionUsage(StarRocksParser.SelectClauseContext select, int ordinal, ColumnUsageType usage) {
        if (select == null) {
            return;
        }
        Map<Integer, Projection> byPosition = new LinkedHashMap<>();
        for (Projection projection : projections) {
            byPosition.put(projection.ordinal, projection);
        }
        List<StarRocksParser.SelectItemContext> items = select.selectItemList().selectItem();
        for (int i = 0; i < items.size(); i++) {
            Projection projection = byPosition.get(i);
            if (items.get(i) instanceof StarRocksParser.SelectExpressionContext) {
                if (ordinal-- == 0) {
                    if (projection != null) {
                        addProjectionUsageSources(usage, columnRefs(projection));
                    }
                    return;
                }
                continue;
            }
            List<ColumnLineage> columns = projection == null ? null : wildcardProjectionColumns(projection, true);
            if (columns == null || columns.isEmpty()) {
                return;
            }
            for (ColumnLineage column : columns) {
                String name = column.getTarget().getName();
                if ("*".equals(name)) {
                    // The unresolved wildcard has unknown width, including for subsequent items.
                    return;
                }
                if (!isExcluded(projection, name) && ordinal-- == 0) {
                    addProjectionUsageSources(usage, column.getSources());
                    return;
                }
            }
        }
    }

    private void addProjectionUsageSources(ColumnUsageType usage, List<ColumnRef> sources) {
        if (sources != null) {
            LineageModelUtils.addColumnUsages(result, usage, sources);
        }
    }

    private static int projectionOrdinal(ParseTree expression) {
        ParseTree node = expression;
        boolean negative = false;
        while (node != null) {
            if (node instanceof StarRocksParser.NumberLiteralContext) {
                try {
                    int ordinal = Integer.parseInt(node.getText());
                    return !negative && ordinal > 0 ? ordinal - 1 : -1;
                } catch (NumberFormatException ignored) {
                    return -1;
                }
            }
            if (node instanceof StarRocksParser.ParenthesizedExpressionContext) {
                node = ((StarRocksParser.ParenthesizedExpressionContext) node).expression();
            } else if (node instanceof StarRocksParser.UnaryExpressionContext) {
                StarRocksParser.UnaryExpressionContext unary = (StarRocksParser.UnaryExpressionContext) node;
                int operator = unary.operator.getType();
                if (operator != StarRocksParser.PLUS && operator != StarRocksParser.MINUS) {
                    return -1;
                }
                negative ^= operator == StarRocksParser.MINUS;
                node = unary.valueExpression();
            } else if (node.getChildCount() == 1) {
                node = node.getChild(0);
            } else {
                return -1;
            }
        }
        return -1;
    }

    @Override
    public Void visitFunctionCallStar(StarRocksParser.FunctionCallStarContext ctx) {
        addFunctionFilterUsage(ctx.functionFilterClause());
        return visitChildren(ctx);
    }

    @Override
    public Void visitFunctionCall(StarRocksParser.FunctionCallContext ctx) {
        addFunctionFilterUsage(ctx.functionFilterClause());
        return visitChildren(ctx);
    }

    @Override
    public Void visitAggregateOrderBy(StarRocksParser.AggregateOrderByContext ctx) {
        for (StarRocksParser.SortItemContext item : ctx.sortItem()) {
            pendingColumnUsages.add(new PendingColumnUsage(ColumnUsageType.ORDER_BY, sourceColumns(item.expression())));
        }
        return visitChildren(ctx);
    }

    @Override
    public Void visitFunctionCallEmpty(StarRocksParser.FunctionCallEmptyContext ctx) {
        addFunctionFilterUsage(ctx.functionFilterClause());
        return visitChildren(ctx);
    }

    // ============ Internal helpers ============

    void finalizeResult() {
        refreshColumnLineage();
        flushPendingColumnUsages();
        reportIncompleteDerivedOutputs();
        if (result.getInputTables().isEmpty()) {
            result.setInputTables(new ArrayList<>(inputTables));
        }
        if (result.getOutputTables().isEmpty()) {
            result.setOutputTables(new ArrayList<>(outputTables));
        }
        LineageModelUtils.recordProjectionReferences(result, referenceCandidates, outputColumnNames,
                source -> columnRefs(Collections.singletonList(source), new LinkedHashSet<String>()),
                source -> source.qualifier == null ? source.name : source.qualifier + "." + source.name);
    }

    private void reportIncompleteDerivedOutputs() {
        boolean incomplete = false;
        Set<String> names = new LinkedHashSet<>();
        List<ColumnLineage> outputs = new ArrayList<>(result.getColumnLineage());
        outputs.addAll(result.getUnresolvedColumns());
        for (ColumnLineage column : outputs) {
            if (ColumnSources.isIncomplete(column.getSources())) {
                incomplete = true;
                String name = column.getTarget().getName();
                if (names.size() < 10 && name.length() <= 80 && name.matches("[\\p{L}_][\\p{L}\\p{N}_$]*")) {
                    names.add(name);
                }
            }
        }
        if (incomplete) {
            String message = "StarRocks column lineage was partially extracted.";
            if (!names.isEmpty()) {
                message += " Output columns with unresolved sources include: " + String.join(", ", names) + ".";
            }
            result.getDiagnostics().add(Diagnostic.warning("COLUMN_LINEAGE_PARTIAL", message));
        }
    }

    private void addInputTable(TableRef table, boolean visibleRelation) {
        addInputTable(table, null, visibleRelation);
    }

    private void addInputTable(TableRef table, StarRocksParser.TableAliasContext aliasCtx, boolean visibleRelation) {
        if (visibleRelation) {
            visibleRelationCount++;
            visibleRelations.add(VisibleRelation.table(table));
        }
        inputTables.add(table);
        if (visibleRelation) {
            bindTable(table, tableAlias(aliasCtx));
        } else {
            tableAliases.put(table.getName().toLowerCase(Locale.ROOT), table);
        }
        result.setInputTables(new ArrayList<>(inputTables));
        refreshColumnLineage();
    }

    private void bindTable(TableRef table, String alias) {
        tableAliases.put(table.getName().toLowerCase(Locale.ROOT), table);
        if (alias != null) {
            tableAliases.put(alias.toLowerCase(Locale.ROOT), table);
        } else if (table.getSchema() != null) {
            tableAliases.put(qualifiedTableKey(Arrays.asList(table.getSchema(), table.getName())), table);
            if (table.getCatalog() != null) {
                tableAliases.put(qualifiedTableKey(Arrays.asList(table.getCatalog(), table.getSchema(), table.getName())),
                        table);
            }
        }
    }

    private static String qualifiedTableKey(List<String> parts) {
        return ("\0" + String.join("\0", parts)).toLowerCase(Locale.ROOT);
    }

    private void addDerivedReference(String rawName, StarRocksParser.TableAliasContext aliasCtx) {
        visibleRelationCount++;
        String derivedName = rawName.toLowerCase(Locale.ROOT);
        visibleRelations.add(VisibleRelation.derived(derivedName));
        derivedReferences.add(derivedName);
        derivedAliases.put(derivedName, derivedName);
        String alias = tableAlias(aliasCtx);
        if (alias != null) {
            derivedAliases.put(alias.toLowerCase(Locale.ROOT), derivedName);
        }
        addDerivedInputTables(derivedName);
        refreshColumnLineage();
    }

    private void addDerivedInputTables(String derivedName) {
        Map<String, List<ColumnRef>> columns = derivedColumnLineage.get(derivedName);
        if (columns == null) {
            return;
        }
        for (List<ColumnRef> refs : columns.values()) {
            for (ColumnRef ref : refs) {
                if (ref.getTable() != null) {
                    addInputTable(ref.getTable(), false);
                }
            }
        }
    }

    private void registerDerivedRelation(String name, StarRocksParser.QueryContext query, List<String> columnAliases) {
        LineageResult relationResult = new LineageResult();
        StarRocksLineageVisitor relationVisitor = new StarRocksLineageVisitor(relationResult);
        relationVisitor.setContext(context);
        relationVisitor.preserveDerivedPositions = true;
        relationVisitor.cteNames.addAll(cteNames);
        relationVisitor.derivedColumnLineage.putAll(derivedColumnLineage);
        relationVisitor.derivedOutputPositions.putAll(derivedOutputPositions);
        relationVisitor.derivedWildcardExclusions.putAll(derivedWildcardExclusions);
        relationVisitor.derivedSetWildcardSources.putAll(derivedSetWildcardSources);
        relationVisitor.derivedAliases.putAll(derivedAliases);
        relationVisitor.visit(query);
        relationVisitor.refreshColumnLineage();

        Map<String, List<ColumnRef>> columns = new LinkedHashMap<>();
        List<ColumnLineage> positions = new ArrayList<>();
        Map<String, String> names = new LinkedHashMap<>();
        boolean knownPosition = true;
        for (ColumnLineage column : relationResult.getColumnLineage()) {
            String columnName = column.getTarget().getName();
            List<ColumnRef> sources = column.getSources();
            if (!columnAliases.isEmpty()) {
                knownPosition &= !"*".equals(columnName);
                if (!knownPosition) {
                    // A symbolic star has unknown width. Later projections cannot be renamed by ordinal.
                    break;
                }
                if (positions.size() < columnAliases.size()) {
                    columnName = columnAliases.get(positions.size());
                }
            }
            positions.add(LineageModelUtils.columnLineage(null, columnName, sources, column.getExpression()));
            if ("*".equals(columnName)) {
                columns.merge(columnName, sources, LineageModelUtils::mergeColumnRefs);
            } else {
                String previousName = names.putIfAbsent(columnName.toLowerCase(Locale.ROOT), columnName);
                if (previousName == null) {
                    columns.put(columnName, sources);
                } else {
                    columns.put(previousName, ColumnSources.incomplete(Collections.emptyList()));
                }
            }
        }
        if (!knownPosition) {
            for (int i = positions.size(); i < columnAliases.size(); i++) {
                String alias = columnAliases.get(i);
                List<ColumnRef> unresolved = ColumnSources.incomplete(Collections.emptyList());
                positions.add(LineageModelUtils.columnLineage(null, alias, unresolved, null));
                columns.put(alias, unresolved);
            }
        }
        derivedOutputPositions.put(columns, positions);
        if (columnAliases.isEmpty() && columns.containsKey("*")) {
            Set<String> excluded = relationVisitor.commonWildcardExclusions();
            if (!excluded.isEmpty()) {
                derivedWildcardExclusions.put(columns, excluded);
            }
            List<ColumnRef> setSources = relationVisitor.setWildcardSources.get(unwrapQueryTerm(query.queryTerm()));
            if (setSources == null) {
                setSources = relationVisitor.inheritedSetWildcardSources();
            }
            if (setSources != null) {
                derivedSetWildcardSources.put(columns, setSources);
            }
        }
        derivedColumnLineage.put(name, columns);
        for (TableRef table : relationResult.getInputTables()) {
            addInputTable(table, false);
        }
        LineageModelUtils.mergeColumnUsages(result, relationResult);
    }

    private LineageResult lineageForQueryTerm(StarRocksParser.QueryTermContext queryTerm,
                                              boolean preserveExclusionPositions) {
        LineageResult queryResult = new LineageResult();
        StarRocksLineageVisitor queryVisitor = new StarRocksLineageVisitor(queryResult);
        queryVisitor.setContext(context);
        // Derived set branches need output ordinals even when a wildcard obscures the syntactic width.
        queryVisitor.preserveDerivedPositions = preserveDerivedPositions || preserveExclusionPositions;
        queryVisitor.preserveSetExclusionPositions = preserveExclusionPositions;
        queryVisitor.cteNames.addAll(cteNames);
        queryVisitor.tableAliases.putAll(tableAliases);
        queryVisitor.derivedColumnLineage.putAll(derivedColumnLineage);
        queryVisitor.derivedOutputPositions.putAll(derivedOutputPositions);
        queryVisitor.derivedWildcardExclusions.putAll(derivedWildcardExclusions);
        queryVisitor.derivedSetWildcardSources.putAll(derivedSetWildcardSources);
        queryVisitor.derivedAliases.putAll(derivedAliases);
        queryVisitor.derivedReferences.addAll(derivedReferences);
        queryVisitor.setBranchSelect = selectClause(unwrapQueryTerm(queryTerm));
        queryVisitor.visit(queryTerm);
        queryVisitor.finalizeResult();
        return queryResult;
    }

    private static StarRocksParser.QueryTermContext unwrapQueryTerm(StarRocksParser.QueryTermContext term) {
        while (term instanceof StarRocksParser.QueryTermDefaultContext) {
            StarRocksParser.QueryPrimaryContext primary =
                    ((StarRocksParser.QueryTermDefaultContext) term).queryPrimary();
            if (!(primary instanceof StarRocksParser.SubqueryPrimaryContext)) {
                break;
            }
            term = ((StarRocksParser.SubqueryPrimaryContext) primary).query().queryTerm();
        }
        return term;
    }

    private static StarRocksParser.SelectClauseContext selectClause(StarRocksParser.QueryTermContext term) {
        if (!(term instanceof StarRocksParser.QueryTermDefaultContext)) {
            return null;
        }
        StarRocksParser.QueryPrimaryContext primary =
                ((StarRocksParser.QueryTermDefaultContext) term).queryPrimary();
        if (!(primary instanceof StarRocksParser.QueryPrimaryDefaultContext)) {
            return null;
        }
        return ((StarRocksParser.QueryPrimaryDefaultContext) primary).querySpecification().selectClause();
    }

    private void addColumnUsages(ColumnUsageType type, List<SourceColumn> sourceColumns) {
        addColumnUsages(type, sourceColumns, true);
    }

    private void addColumnUsages(ColumnUsageType type, List<SourceColumn> sourceColumns, boolean allowProjectionAliases) {
        LineageModelUtils.addColumnUsages(result, type, columnUsageRefs(sourceColumns, allowProjectionAliases, false));
    }

    private void addExternalColumnUsages(ColumnUsageType type, List<SourceColumn> sourceColumns, String sourcePrefix) {
        LineageModelUtils.addColumnUsages(result, type, externalColumnRefs(sourceColumns, sourcePrefix));
    }

    private List<ColumnRef> externalColumnRefs(List<SourceColumn> sourceColumns, String sourcePrefix) {
        List<ColumnRef> refs = new ArrayList<>();
        for (SourceColumn source : sourceColumns) {
            refs.add(new ColumnRef(null, sourcePrefix + "." + source.name));
        }
        return refs;
    }

    private void addMetadataColumnUsages(TableRef table, StarRocksParser.IdentifierListContext ctx) {
        addColumnUsages(table, ctx, ColumnUsageType.READ_METADATA);
    }

    private void addShowMetadataColumnUsages(TableRef table, StarRocksParser.ShowStatementContext ctx) {
        List<ColumnRef> refs = new ArrayList<>();
        if (ctx.whereClause() != null) {
            refs.addAll(metadataColumnRefs(table, sourceColumns(ctx.whereClause().expression())));
        }
        if (ctx.expression() != null) {
            refs.addAll(metadataColumnRefs(table, sourceColumns(ctx.expression())));
        }
        if (ctx.queryOrganization() != null) {
            for (StarRocksParser.SortItemContext sortItem : ctx.queryOrganization().sortItem()) {
                refs.addAll(metadataColumnRefs(table, sourceColumns(sortItem.expression())));
            }
        }
        LineageModelUtils.addColumnUsages(result, ColumnUsageType.READ_METADATA, refs);
    }

    private static List<ColumnRef> metadataColumnRefs(TableRef table, List<SourceColumn> sourceColumns) {
        List<ColumnRef> refs = new ArrayList<>();
        for (SourceColumn source : sourceColumns) {
            String columnName = source.qualifier == null ? source.name : source.qualifier + "." + source.name;
            refs.add(new ColumnRef(table, columnName));
        }
        return refs;
    }

    private void addIndexColumnUsages(TableRef table, StarRocksParser.IdentifierListContext ctx) {
        addColumnUsages(table, ctx, ColumnUsageType.INDEX);
    }

    private void addBloomFilterColumnUsages(TableRef table, StarRocksParser.PropertyListContext ctx) {
        if (table == null || ctx == null) {
            return;
        }
        List<ColumnRef> refs = new ArrayList<>();
        for (StarRocksParser.PropertyContext property : ctx.property()) {
            String key = cleanPropertyValue(property.getChild(0).getText());
            if (!"bloom_filter_columns".equalsIgnoreCase(key)) {
                continue;
            }
            String value = cleanPropertyValue(property.getChild(2).getText());
            for (String columnName : value.split(",")) {
                String cleaned = cleanIdentifier(columnName.trim());
                if (!cleaned.isEmpty()) {
                    refs.add(new ColumnRef(table, cleaned));
                }
            }
        }
        LineageModelUtils.addColumnUsages(result, ColumnUsageType.INDEX, refs);
    }

    private StarRocksParser.PropertyListContext firstPropertyList(ParseTree tree) {
        if (tree instanceof StarRocksParser.PropertyListContext) {
            return (StarRocksParser.PropertyListContext) tree;
        }
        for (int i = 0; i < tree.getChildCount(); i++) {
            StarRocksParser.PropertyListContext found = firstPropertyList(tree.getChild(i));
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    private void addTableModelColumnUsages(TableRef table,
                                           StarRocksParser.KeyDescContext keyDesc,
                                           StarRocksParser.DistributionDescContext distributionDesc,
                                           StarRocksParser.OrderByDescContext orderByDesc) {
        if (keyDesc != null) {
            addColumnUsages(table, keyDesc.identifierList(), ColumnUsageType.TABLE_MODEL);
        }
        if (distributionDesc != null && distributionDesc.identifierList() != null) {
            addDistributionColumnUsages(table, distributionDesc);
        }
        if (orderByDesc != null) {
            addColumnUsages(table, orderByDesc.identifierList(), ColumnUsageType.TABLE_MODEL);
        }
    }

    private void addDistributionColumnUsages(TableRef table, StarRocksParser.DistributionDescContext ctx) {
        if (ctx != null && ctx.identifierList() != null) {
            addColumnUsages(table, ctx.identifierList(), ColumnUsageType.TABLE_MODEL);
        }
    }

    private void addPartitionColumnUsages(TableRef table, StarRocksParser.PartitionDescContext ctx) {
        if (table == null || ctx == null) {
            return;
        }
        if (ctx.identifierList() != null) {
            addColumnUsages(table, ctx.identifierList(), ColumnUsageType.TABLE_MODEL);
            return;
        }
        List<ColumnRef> refs = new ArrayList<>();
        if (ctx.expressionList() != null) {
            for (StarRocksParser.ExpressionContext expression : ctx.expressionList().expression()) {
                refs.addAll(tableModelRefs(table, sourceColumns(expression)));
            }
        } else if (ctx.expression() != null) {
            refs.addAll(tableModelRefs(table, sourceColumns(ctx.expression())));
        }
        LineageModelUtils.addColumnUsages(result, ColumnUsageType.TABLE_MODEL, refs);
    }

    private void addColumnUsages(TableRef table, StarRocksParser.IdentifierListContext ctx, ColumnUsageType type) {
        if (table == null || ctx == null) {
            return;
        }
        List<ColumnRef> refs = new ArrayList<>();
        for (String columnName : identifierNames(ctx)) {
            refs.add(new ColumnRef(table, columnName));
        }
        LineageModelUtils.addColumnUsages(result, type, refs);
    }

    private static List<ColumnRef> tableModelRefs(TableRef table, List<SourceColumn> sourceColumns) {
        List<ColumnRef> refs = new ArrayList<>();
        for (SourceColumn source : sourceColumns) {
            refs.add(new ColumnRef(table, source.name));
        }
        return refs;
    }

    private void addTableElementIndexColumnUsages(TableRef table, StarRocksParser.TableElementListContext ctx) {
        if (table == null || ctx == null) {
            return;
        }
        for (StarRocksParser.TableElementContext element : ctx.tableElement()) {
            if (element.indexDefinition() != null) {
                addIndexColumnUsages(table, element.indexDefinition().identifierList());
            }
        }
    }

    private void addRollupColumnUsages(TableRef table, StarRocksParser.RollupClauseContext ctx) {
        if (ctx == null) {
            return;
        }
        addRollupColumnUsages(table, ctx.rollupDefinition());
    }

    private void addRollupColumnUsages(TableRef table, List<StarRocksParser.RollupDefinitionContext> definitions) {
        if (table == null || definitions == null) {
            return;
        }
        for (StarRocksParser.RollupDefinitionContext definition : definitions) {
            addColumnUsages(table, definition.identifierList(), ColumnUsageType.TABLE_MODEL);
        }
    }

    private void addMaterializedViewModelColumnUsages(TableRef target,
                                                      List<StarRocksParser.MaterializedViewOptionContext> options) {
        if (target == null || options == null) {
            return;
        }
        for (StarRocksParser.MaterializedViewOptionContext option : options) {
            addPartitionColumnUsages(target, option.partitionDesc());
            addDistributionColumnUsages(target, option.distributionDesc());
            if (option.orderByDesc() != null) {
                addColumnUsages(target, option.orderByDesc().identifierList(), ColumnUsageType.TABLE_MODEL);
            }
            if (option.propertiesClause() != null) {
                addBloomFilterColumnUsages(target, option.propertiesClause().propertyList());
            }
        }
    }

    private void addFunctionFilterUsage(StarRocksParser.FunctionFilterClauseContext ctx) {
        if (ctx != null) {
            pendingColumnUsages.add(new PendingColumnUsage(ColumnUsageType.WHERE, sourceColumns(ctx.expression())));
        }
    }

    private void addMaterializedViewOrderByUsages(List<StarRocksParser.MaterializedViewOptionContext> options) {
        for (StarRocksParser.MaterializedViewOptionContext option : options) {
            if (option.orderByDesc() == null) {
                continue;
            }
            List<ColumnRef> refs = new ArrayList<>();
            for (StarRocksParser.IdentifierContext identifier : option.orderByDesc().identifierList().identifier()) {
                String sortColumn = cleanIdentifier(identifier);
                for (ColumnLineage lineage : result.getColumnLineage()) {
                    ColumnRef target = lineage.getTarget();
                    if (target != null && target.getName() != null && target.getName().equalsIgnoreCase(sortColumn)) {
                        refs.addAll(lineage.getSources());
                    }
                }
            }
            if (refs.isEmpty()) {
                addColumnUsages(ColumnUsageType.ORDER_BY, sourceColumns(option.orderByDesc()));
            } else {
                LineageModelUtils.addColumnUsages(result, ColumnUsageType.ORDER_BY, refs);
            }
        }
    }

    private List<ColumnRef> columnUsageRefs(List<SourceColumn> sourceColumns, boolean allowProjectionAliases,
                                            boolean strictOrder) {
        List<ColumnRef> refs = new ArrayList<>();
        for (SourceColumn sourceColumn : sourceColumns) {
            List<ColumnRef> projectionRefs = allowProjectionAliases ? projectionAliasColumnRefs(sourceColumn, strictOrder) : null;
            if (projectionRefs != null) {
                refs.addAll(projectionRefs);
                continue;
            }
            List<SourceColumn> singleton = new ArrayList<>();
            singleton.add(sourceColumn);
            List<ColumnRef> resolved = columnRefs(singleton, new LinkedHashSet<String>());
            if (resolved != null) {
                refs.addAll(resolved);
            }
        }
        return refs;
    }

    private List<ColumnRef> projectionAliasColumnRefs(SourceColumn sourceColumn, boolean strictOrder) {
        if (sourceColumn.resolvedRef != null || sourceColumn.qualifier != null) {
            return null;
        }
        Projection selected = null;
        for (Projection projection : projections) {
            if (!projection.targetColumn.equalsIgnoreCase(sourceColumn.name)) {
                continue;
            }
            if (!strictOrder) {
                return columnRefs(projection.sourceColumns, new LinkedHashSet<String>());
            }
            if (selected != null && (!selected.targetColumn.equals(projection.targetColumn)
                    || !selected.expression.equals(projection.expression))) {
                // The name is present in the ORDER BY output scope but identifies multiple expressions.
                String code = "COLUMN_LINEAGE_ORDER_BY_UNRESOLVED";
                if (result.getDiagnostics().stream().noneMatch(diagnostic -> code.equals(diagnostic.getCode()))) {
                    result.getDiagnostics().add(Diagnostic.warning(code,
                            "An ORDER BY name matches multiple StarRocks output expressions."));
                }
                return Collections.emptyList();
            }
            selected = projection;
        }
        return selected == null ? null : columnRefs(selected.sourceColumns, new LinkedHashSet<String>());
    }

    private void collectJoinColumnUsages(StarRocksParser.JoinCriteriaContext ctx) {
        collectJoinColumnUsages(ctx, 0);
    }

    private void collectJoinColumnUsages(StarRocksParser.JoinCriteriaContext ctx, int relationStart) {
        if (ctx.expression() != null) {
            addColumnUsages(ColumnUsageType.JOIN_ON, sourceColumns(ctx.expression()), false);
        } else {
            addUsingColumnUsages(ctx.identifierList(), relationStart);
        }
    }

    private void addUsingColumnUsages(StarRocksParser.IdentifierListContext ctx, int relationStart) {
        List<VisibleRelation> relations = visibleRelationsSince(relationStart);
        if (ctx == null || relations.size() < 2) {
            return;
        }
        List<ColumnRef> refs = new ArrayList<>();
        for (String columnName : identifierNames(ctx)) {
            for (VisibleRelation relation : relations) {
                List<ColumnRef> usingRefs = usingColumnRefs(relation, columnName);
                if (usingRefs != null) {
                    refs.addAll(usingRefs);
                }
            }
        }
        LineageModelUtils.addColumnUsages(result, ColumnUsageType.JOIN_ON, refs);
    }

    private List<VisibleRelation> visibleRelationsSince(int relationStart) {
        List<VisibleRelation> relations = new ArrayList<>();
        for (int i = Math.max(0, relationStart); i < visibleRelations.size(); i++) {
            relations.add(visibleRelations.get(i));
        }
        return relations;
    }

    private List<ColumnRef> usingColumnRefs(VisibleRelation relation, String columnName) {
        if (relation.table != null) {
            List<ColumnRef> refs = new ArrayList<>();
            refs.add(new ColumnRef(relation.table, columnName));
            return refs;
        }
        Map<String, List<ColumnRef>> columns = derivedColumnLineage.get(relation.derivedName);
        if (columns == null) {
            return null;
        }
        List<ColumnRef> refs = caseInsensitiveColumnRefs(columns, columnName);
        if (refs != null) {
            return refs;
        }
        if (derivedWildcardExcludes(columns, columnName)) {
            return ColumnSources.incomplete(Collections.emptyList());
        }
        List<ColumnRef> positional = derivedSetWildcardColumn(columns, columnName);
        if (positional != null) {
            return positional;
        }
        List<ColumnRef> wildcard = columns.get("*");
        if (wildcard != null && wildcard.size() == 1 && wildcard.get(0).getTable() != null) {
            List<ColumnRef> fallback = new ArrayList<>();
            fallback.add(new ColumnRef(wildcard.get(0).getTable(), columnName));
            return fallback;
        }
        return null;
    }

    private void refreshColumnLineage() {
        refreshColumnLineage(outputTables.size() == 1 ? outputTables.iterator().next() : null);
    }

    private void refreshColumnLineage(TableRef targetTable) {
        if (suppressColumnLineage || projections.isEmpty()) {
            return;
        }
        List<ColumnLineage> columnLineage = new ArrayList<>();
        List<ColumnLineage> unresolved = new ArrayList<>();
        boolean positionalExclusion = targetTable != null && !insertTargetColumns.isEmpty()
                && projections.stream().anyMatch(this::requiresExclusionPositions);
        boolean positional = preserveDerivedPositions || setBranchSelect != null || !insertTargetColumns.isEmpty();
        boolean followsWildcard = false;
        int nextOrdinal = 0;
        int provenPositions = Integer.MAX_VALUE;
        for (Projection projection : projections) {
            if (projection.ordinal != nextOrdinal++) {
                provenPositions = Math.min(provenPositions, columnLineage.size());
            }
            followsWildcard |= projection.wildcard;
            if (projection.wildcard && expandWildcardProjectionLineage(targetTable, projection, columnLineage,
                    positionalExclusion)) {
                continue;
            }
            if (projection.wildcard && !positional) {
                addPivotGeneratedColumnLineage(targetTable, projection, columnLineage);
            }
            List<ColumnRef> sources = columnRefs(projection);
            boolean failedToResolve = sources == null;
            if (projection.wildcard && !projection.excludedColumns.isEmpty()) {
                sources = ColumnSources.incomplete(sources == null ? Collections.emptyList() : sources);
            }
            if (!projection.wildcard) {
                if (sources == null) {
                    sources = resolveProjectionSources(projection.sourceColumns);
                } else if (projection.incompleteExpression) {
                    sources = ColumnSources.incomplete(sources);
                } else {
                    sources = ColumnSources.complete(sources);
                }
            } else if (sources == null) {
                if (!positionalExclusion && !preserveDerivedPositions && setBranchSelect == null) {
                    if (positional) {
                        addPivotGeneratedColumnLineage(targetTable, projection, columnLineage);
                    }
                    continue;
                }
                sources = Collections.emptyList();
            }
            String targetColumn = followsWildcard ? projection.targetColumn : targetColumn(projection, projection.ordinal);
            ColumnLineage column = LineageModelUtils.columnLineage(targetTable, targetColumn, sources, projection.expression);
            if (failedToResolve && sources.isEmpty() && !projection.wildcard
                    && !positionalExclusion && !preserveDerivedPositions && setBranchSelect == null) {
                unresolved.add(column);
            } else {
                columnLineage.add(column);
            }
            if (projection.wildcard && positional) {
                addPivotGeneratedColumnLineage(targetTable, projection, columnLineage);
            }
        }
        if (hasFullyExpandedTargetPositions(columnLineage)) {
            columnLineage = LineageModelUtils.retargetColumnLineage(columnLineage, targetTable, insertTargetColumns);
        } else if (positionalExclusion) {
            int firstWildcard = firstWildcardPosition(columnLineage);
            if (firstWildcard >= 0) {
                columnLineage = bindKnownWritePrefix(columnLineage, targetTable,
                        Math.min(provenPositions, firstWildcard));
            }
        }
        result.setColumnLineage(columnLineage);
        result.setUnresolvedColumns(unresolved);
    }

    private List<ColumnRef> resolveProjectionSources(List<SourceColumn> columns) {
        List<ColumnRef> known = new ArrayList<>();
        for (SourceColumn column : columns) {
            List<ColumnRef> sources = columnRefs(Collections.singletonList(column), new LinkedHashSet<>());
            if (sources != null) {
                known.addAll(sources);
            }
        }
        return ColumnSources.incomplete(distinctColumnRefs(known));
    }

    private boolean requiresExclusionPositions(Projection projection) {
        if (!projection.wildcard) {
            return false;
        }
        if (!projection.excludedColumns.isEmpty()) {
            return true;
        }
        List<ColumnLineage> columns = wildcardProjectionColumns(projection);
        return columns != null && firstWildcardPosition(columns) >= 0;
    }

    private static int firstWildcardPosition(List<ColumnLineage> columns) {
        for (int i = 0; i < columns.size(); i++) {
            if ("*".equals(columns.get(i).getTarget().getName())) {
                return i;
            }
        }
        return -1;
    }

    private List<ColumnLineage> bindKnownWritePrefix(List<ColumnLineage> columns, TableRef target, int prefix) {
        int width = Math.min(prefix, insertTargetColumns.size());
        List<ColumnLineage> result = LineageModelUtils.retargetColumnLineage(
                columns.subList(0, width), target, insertTargetColumns);
        for (int i = width; i < insertTargetColumns.size(); i++) {
            result.add(LineageModelUtils.columnLineage(target, insertTargetColumns.get(i),
                    ColumnSources.incomplete(Collections.emptyList()), null));
        }
        // Preserve source evidence beyond the known prefix without inventing a destination column.
        List<ColumnRef> unassigned = new ArrayList<>();
        appendColumnSources(unassigned, columns, width);
        result.add(symbolicColumn(target, unassigned));
        return result;
    }

    private static void appendColumnSources(List<ColumnRef> refs, List<ColumnLineage> columns, int start) {
        for (int i = start; i < columns.size(); i++) {
            refs.addAll(columns.get(i).getSources());
        }
    }

    private static ColumnLineage symbolicColumn(TableRef target, List<ColumnRef> sources) {
        return LineageModelUtils.columnLineage(target, "*",
                ColumnSources.incomplete(distinctColumnRefs(sources)), null);
    }

    private boolean hasFullyExpandedTargetPositions(List<ColumnLineage> lineages) {
        if (insertTargetColumns.isEmpty() || lineages.size() != insertTargetColumns.size()) {
            return false;
        }
        boolean expanded = false;
        int width = 0;
        for (int i = 0; i < projections.size(); i++) {
            Projection projection = projections.get(i);
            if (projection.ordinal != i) {
                return false;
            }
            if (!projection.wildcard) {
                width++;
                continue;
            }
            List<ColumnLineage> columns = wildcardProjectionColumns(projection);
            if (columns == null || columns.isEmpty()) {
                return false;
            }
            for (ColumnLineage column : columns) {
                String name = column.getTarget().getName();
                if ("*".equals(name)) {
                    return false;
                }
                if (!isExcluded(projection, name)) {
                    width++;
                }
            }
            expanded = true;
        }
        return expanded && width == lineages.size();
    }

    private boolean expandWildcardProjectionLineage(
            TableRef targetTable,
            Projection projection,
            List<ColumnLineage> columnLineage,
            boolean preserveWritePositions) {
        List<ColumnLineage> columns = wildcardProjectionColumns(projection);
        if (columns == null || columns.isEmpty()) {
            return false;
        }
        if (!preserveWritePositions && !preserveDerivedPositions && projection.excludedColumns.isEmpty()

                && columns.size() == 1 && "*".equals(columns.get(0).getTarget().getName())
                && !(ColumnSources.isIncomplete(columns.get(0).getSources()))) {
            return false;
        }
        for (ColumnLineage column : columns) {
            String name = column.getTarget().getName();
            List<ColumnRef> sources = column.getSources();
            if ("*".equals(name)) {
                if (!projection.excludedColumns.isEmpty()) {
                    sources = ColumnSources.incomplete(sources);
                } else if (!preserveWritePositions && !preserveDerivedPositions
                        && !(ColumnSources.isIncomplete(sources))) {
                    continue;
                }
            }
            if (!isExcluded(projection, name)) {
                columnLineage.add(LineageModelUtils.columnLineage(targetTable, name, sources,
                        projection.expression));
            }
        }
        return true;
    }

    private Set<String> commonWildcardExclusions() {
        Set<String> common = null;
        for (Projection projection : projections) {
            if (!projection.wildcard) {
                continue;
            }
            Set<String> excluded = new LinkedHashSet<>(projection.excludedColumns);
            SourceColumn wildcard = projection.sourceColumns.get(0);
            excluded.addAll(pivotInputColumns(wildcard.qualifier));
            String name = wildcardDerivedName(wildcard);
            Map<String, List<ColumnRef>> inherited = derivedColumnLineage.get(name);
            excluded.addAll(derivedWildcardExclusions.getOrDefault(inherited, Collections.emptySet()));
            if (common == null) {
                common = excluded;
            } else {
                common.retainAll(excluded);
            }
        }
        return common == null ? Collections.emptySet() : common;
    }

    private List<ColumnRef> inheritedSetWildcardSources() {
        List<Projection> wildcards = projections.stream().filter(projection -> projection.wildcard)
                .collect(Collectors.toList());
        if (wildcards.size() != 1) {
            return null;
        }
        String name = wildcardDerivedName(wildcards.get(0).sourceColumns.get(0));
        return derivedSetWildcardSources.get(derivedColumnLineage.get(name));
    }

    private List<ColumnRef> derivedSetWildcardColumn(Map<String, List<ColumnRef>> columns, String name) {
        List<ColumnRef> wildcard = derivedSetWildcardSources.get(columns);
        if (wildcard == null) {
            return null;
        }
        List<ColumnRef> known = wildcardDerivedColumnRefs(wildcard, name);
        return ColumnSources.incomplete(known == null ? Collections.emptyList() : known);
    }

    private Set<String> pivotInputColumns(String qualifier) {
        if (!joinedPivotInputColumns.isEmpty()) {
            return joinedPivotInputColumns;
        }
        if (visibleRelations.size() != 1) {
            return Collections.emptySet();
        }
        VisibleRelation relation = visibleRelations.get(0);
        if (qualifier == null || relation.pivotInputColumns.isEmpty()) {
            return relation.pivotInputColumns;
        }
        String key = qualifier.toLowerCase(Locale.ROOT);
        boolean sameInput = relation.table != null ? relation.table.equals(tableAliases.get(key))
                : relation.derivedName.equals(derivedAliases.get(key));
        return sameInput ? relation.pivotInputColumns : Collections.emptySet();
    }

    private String wildcardDerivedName(SourceColumn wildcard) {
        if (wildcard.qualifier != null) {
            return derivedAliases.get(wildcard.qualifier.toLowerCase(Locale.ROOT));
        }
        return visibleRelations.size() == 1 ? visibleRelations.get(0).derivedName : null;
    }

    private boolean derivedWildcardExcludes(Map<String, List<ColumnRef>> columns, String name) {
        return derivedWildcardExclusions.getOrDefault(columns, Collections.emptySet())
                .contains(name.toLowerCase(Locale.ROOT));
    }

    private List<ColumnLineage> wildcardProjectionColumns(Projection projection) {
        return wildcardProjectionColumns(projection, preserveDerivedPositions);
    }

    private List<ColumnLineage> wildcardProjectionColumns(Projection projection, boolean requirePositions) {
        if (projection.sourceColumns.size() != 1) {
            return null;
        }
        SourceColumn wildcard = projection.sourceColumns.get(0);
        if (!"*".equals(wildcard.name)) {
            return null;
        }
        if (wildcard.qualifier == null && !joinedPivotInputColumns.isEmpty()) {
            return joinedPivotOutputColumns;
        }
        if (wildcard.qualifier == null && visibleRelations.size() == 1
                && !visibleRelations.get(0).pivotInputColumns.isEmpty()) {
            return pivotWildcardColumns(visibleRelations.get(0));
        }
        String derivedName = wildcardDerivedName(wildcard);
        if (derivedName != null) {
            return withoutPivotInputColumns(derivedWildcardColumns(derivedName), pivotInputColumns(wildcard.qualifier));
        }
        if (wildcard.qualifier == null && wildcardJoinRelation != null) {
            List<ColumnLineage> joined = usingJoinWildcardColumns(wildcardJoinRelation);
            if (joined != null) {
                return joined;
            }
            if (requirePositions || !insertTargetColumns.isEmpty() || !projection.excludedColumns.isEmpty()) {
                List<ColumnLineage> prefix = knownUsingWildcardPrefix(wildcardJoinRelation);
                if (prefix != null) {
                    return prefix;
                }
            }
        }
        if (!requirePositions && projection.excludedColumns.isEmpty()) {
            return null;
        }
        if (wildcard.qualifier != null) {
            List<ColumnLineage> fields = physicalWildcardColumns(tableAliases.get(wildcard.qualifier.toLowerCase(Locale.ROOT)));
            return withoutPivotInputColumns(fields, pivotInputColumns(wildcard.qualifier));
        }
        if (hasNonConcatenatingProjection || visibleRelations.isEmpty()) {
            return null;
        }
        List<ColumnLineage> combined = new ArrayList<>();
        for (VisibleRelation relation : visibleRelations) {
            List<ColumnLineage> columns = relationWildcardColumns(relation);
            if (columns == null || columns.isEmpty()) {
                List<ColumnRef> symbolic = relation.table == null ? new ArrayList<>()
                        : Collections.singletonList(new ColumnRef(relation.table, "*"));
                if (relation.table == null) {
                    addDerivedWildcardRefs(symbolic, relation.derivedName);
                }
                combined.add(LineageModelUtils.columnLineage(null, "*", symbolic, null));
            } else {
                combined.addAll(columns);
            }
        }
        return combined;
    }

    private List<ColumnLineage> usingJoinWildcardColumns(StarRocksParser.RelationContext relation) {
        List<StarRocksParser.JoinRelationContext> joins = relation.joinRelation();
        if (joins.isEmpty() || !relation.pivotClause().isEmpty() || visibleRelations.size() != joins.size() + 1
                || !joins.stream().allMatch(StarRocksLineageVisitor::isUsingProjectionJoin)) {
            return null;
        }
        List<ColumnLineage> output = relationWildcardColumns(visibleRelations.get(0));
        for (int index = 0; index < joins.size(); index++) {
            List<ColumnLineage> right = relationWildcardColumns(visibleRelations.get(index + 1));
            output = mergeUsingWildcardColumns(output, right, joins.get(index));
            if (output == null) {
                return null;
            }
        }
        return output;
    }

    // Merged keys lead the output even when the remaining physical columns are unknown.
    private List<ColumnLineage> knownUsingWildcardPrefix(StarRocksParser.RelationContext relation) {
        if (relation.joinRelation().size() != 1 || !relation.pivotClause().isEmpty()
                || visibleRelations.size() != 2 || visibleRelations.stream().anyMatch(input -> input.table == null)) {
            return null;
        }
        StarRocksParser.JoinRelationContext join = relation.joinRelation(0);
        if (!isUsingProjectionJoin(join)) {
            return null;
        }
        List<String> names = identifierNames(join.joinCriteria().identifierList());
        if (names.size() != usingJoinColumns.size()) {
            return null;
        }
        List<ColumnLineage> prefix = new ArrayList<>();
        for (String name : names) {
            String key = name.toLowerCase(Locale.ROOT);
            List<ColumnRef> sources = usingJoinColumns.get(key);
            if (sources == null || ColumnSources.isIncomplete(sources)
                    || visibleRelations.stream().anyMatch(input -> missingFromKnownPhysicalSchema(input.table, name))) {
                return null;
            }
            prefix.add(LineageModelUtils.columnLineage(null, key, sources, null));
        }
        prefix.add(symbolicColumn(null, wildcardColumnRefs(null)));
        return prefix;
    }

    private List<ColumnLineage> mergeUsingWildcardColumns(List<ColumnLineage> left, List<ColumnLineage> right,
                                                         StarRocksParser.JoinRelationContext join) {
        if (left == null || right == null || left.stream().anyMatch(column -> "*".equals(column.getTarget().getName()))
                || right.stream().anyMatch(column -> "*".equals(column.getTarget().getName()))) {
            return null;
        }
        StarRocksParser.JoinTypeContext type = join.joinType();
        boolean fullJoin = type != null && type.FULL() != null;
        boolean rightJoin = type != null && type.RIGHT() != null;
        List<ColumnLineage> output = new ArrayList<>();
        Set<String> keys = new LinkedHashSet<>();
        for (String name : identifierNames(join.joinCriteria().identifierList())) {
            ColumnLineage leftKey = uniqueWildcardColumn(left, name);
            ColumnLineage rightKey = uniqueWildcardColumn(right, name);
            String key = name.toLowerCase(Locale.ROOT);
            if (leftKey == null || rightKey == null || !keys.add(key)) {
                return null;
            }
            List<ColumnRef> sources = fullJoin
                    ? LineageModelUtils.mergeColumnRefs(leftKey.getSources(), rightKey.getSources())
                    : (rightJoin ? rightKey.getSources() : leftKey.getSources());
            if (ColumnSources.isIncomplete(sources)) {
                return null;
            }
            output.add(LineageModelUtils.columnLineage(null, key, sources, null));
        }
        for (List<ColumnLineage> input : Arrays.asList(left, right)) {
            for (ColumnLineage column : input) {
                if (!keys.contains(column.getTarget().getName().toLowerCase(Locale.ROOT))) {
                    output.add(column);
                }
            }
        }
        return output;
    }

    private static ColumnLineage uniqueWildcardColumn(List<ColumnLineage> columns, String name) {
        ColumnLineage match = null;
        for (ColumnLineage column : columns) {
            if (name.equalsIgnoreCase(column.getTarget().getName())) {
                if (match != null) {
                    return null;
                }
                match = column;
            }
        }
        return match;
    }

    private List<ColumnLineage> relationWildcardColumns(VisibleRelation relation) {
        return relation.table == null ? derivedWildcardColumns(relation.derivedName)
                : physicalWildcardColumns(relation.table);
    }

    private List<ColumnLineage> derivedWildcardColumns(String derivedName) {
        Map<String, List<ColumnRef>> columns = derivedColumnLineage.get(derivedName);
        List<ColumnLineage> positions = derivedOutputPositions.get(columns);
        if (positions != null || columns == null) {
            return positions;
        }
        List<ColumnLineage> result = new ArrayList<>();
        for (Map.Entry<String, List<ColumnRef>> column : columns.entrySet()) {
            result.add(LineageModelUtils.columnLineage(null, column.getKey(), column.getValue(), null));
        }
        return result;
    }

    private List<ColumnLineage> orderedJoinedPivotInput() {
        if (hasNonConcatenatingProjection) {
            return wildcardJoinRelation == null || hasRestrictedRelationOutput
                    ? null : usingJoinWildcardColumns(wildcardJoinRelation);
        }
        List<ColumnLineage> fields = new ArrayList<>();
        for (VisibleRelation relation : visibleRelations) {
            List<ColumnLineage> relationFields = relationWildcardColumns(relation);
            if (relationFields == null || relationFields.isEmpty()) {
                return null;
            }
            fields.addAll(relationFields);
        }
        return fields;
    }

    private List<ColumnLineage> pivotWildcardColumns(VisibleRelation input) {
        return input.knownPivotMeasures ? pivotOutputColumns(relationWildcardColumns(input), input.pivotInputColumns)
                : null;
    }

    private List<ColumnLineage> pivotOutputColumns(List<ColumnLineage> input, Set<String> consumed) {
        if (input == null) {
            return null;
        }
        Set<String> names = input.stream().map(field -> field.getTarget().getName().toLowerCase(Locale.ROOT))
                .collect(Collectors.toSet());
        if (names.contains("*") || !names.containsAll(consumed)) {
            return null;
        }
        List<ColumnLineage> output = new ArrayList<>(withoutPivotInputColumns(input, consumed));
        pivotColumnLineage.forEach((name, sources) ->
                output.add(LineageModelUtils.columnLineage(null, name, sources, null)));
        return output;
    }

    private static List<ColumnLineage> withoutPivotInputColumns(List<ColumnLineage> fields, Set<String> consumed) {
        if (fields == null || consumed.isEmpty()) {
            return fields;
        }
        return fields.stream().filter(field -> !consumed.contains(field.getTarget().getName().toLowerCase(Locale.ROOT)))
                .collect(Collectors.toCollection(ArrayList::new));
    }

    private List<ColumnLineage> physicalWildcardColumns(TableRef table) {
        Set<String> schema = physicalColumnNames(table);
        if (!(schema instanceof LinkedHashSet) || schema.isEmpty()) {
            return null;
        }
        List<ColumnLineage> result = new ArrayList<>();
        for (String name : schema) {
            result.add(LineageModelUtils.columnLineage(null, name,
                    ColumnSources.complete(Collections.singletonList(new ColumnRef(table, name))), null));
        }
        return result;
    }


    private static boolean isExcluded(Projection projection, String column) {
        return projection.excludedColumns.contains(column.toLowerCase(Locale.ROOT));
    }

    private void addPivotGeneratedColumnLineage(
            TableRef targetTable,
            Projection projection,
            List<ColumnLineage> columnLineage) {
        if (pivotColumnLineage.isEmpty() || projection.sourceColumns.size() != 1) {
            return;
        }
        SourceColumn wildcard = projection.sourceColumns.get(0);
        if (!"*".equals(wildcard.name) || wildcard.qualifier != null) {
            return;
        }
        for (Map.Entry<String, List<ColumnRef>> entry : pivotColumnLineage.entrySet()) {
            if (isExcluded(projection, entry.getKey())) {
                continue;
            }
            columnLineage.add(LineageModelUtils.columnLineage(
                    targetTable,
                    entry.getKey(),
                    entry.getValue(),
                    projection.expression));
        }
    }

    private void flushPendingColumnUsages() {
        for (PendingColumnUsage usage : pendingColumnUsages) {
            addColumnUsages(usage.type, usage.sourceColumns);
        }
    }

    private void retargetColumnLineage(TableRef targetTable) {
        if (!projections.isEmpty()) {
            refreshColumnLineage(targetTable);
            return;
        }
        List<ColumnLineage> columns = result.getColumnLineage();
        int wildcard = firstWildcardPosition(columns);
        if (!insertTargetColumns.isEmpty() && wildcard >= 0
                && ColumnSources.isIncomplete(columns.get(wildcard).getSources())) {
            result.setColumnLineage(bindKnownWritePrefix(columns, targetTable, wildcard));
        } else {
            result.setColumnLineage(LineageModelUtils.retargetColumnLineage(columns, targetTable, insertTargetColumns));
        }
    }

    private String targetColumn(Projection projection, int index) {
        if (index >= 0 && index < insertTargetColumns.size()) {
            return insertTargetColumns.get(index);
        }
        return projection.targetColumn;
    }

    private List<ColumnRef> columnRefs(Projection projection) {
        return columnRefs(projection.sourceColumns, new LinkedHashSet<>());
    }

    private List<ColumnRef> columnRefs(List<SourceColumn> sourceColumns, Set<String> resolving) {
        TableRef defaultTable = singleVisiblePhysicalTable();
        boolean physicalJoin = visibleRelations.size() > 1 && visibleRelationCount == visibleRelations.size()
                && visibleRelations.stream().allMatch(relation -> relation.table != null);
        List<ColumnRef> refs = new ArrayList<>();
        boolean incomplete = false;
        for (SourceColumn rawSourceColumn : sourceColumns) {
            if (rawSourceColumn.resolvedRef != null) {
                refs.add(rawSourceColumn.resolvedRef);
                continue;
            }
            SourceColumn sourceColumn = scopedSourceColumn(rawSourceColumn);
            if ("*".equals(sourceColumn.name)) {
                List<ColumnRef> wildcardRefs = wildcardColumnRefs(sourceColumn.qualifier);
                if (wildcardRefs == null) {
                    return null;
                }
                refs.addAll(wildcardRefs);
                continue;
            }
            if (sourceColumn.qualifier == null) {
                List<ColumnRef> joinedRefs = usingJoinColumns.get(sourceColumn.name.toLowerCase(Locale.ROOT));
                if (joinedRefs != null) {
                    incomplete |= ColumnSources.isIncomplete(joinedRefs);
                    refs.addAll(joinedRefs);
                    continue;
                }
            }
            if (pivotInputColumns(sourceColumn.qualifier).contains(sourceColumn.name.toLowerCase(Locale.ROOT))) {
                List<ColumnRef> generated = sourceColumn.qualifier == null
                        ? caseInsensitiveColumnRefs(pivotColumnLineage, sourceColumn.name) : null;
                if (generated == null) {
                    incomplete = true;
                } else {
                    incomplete |= ColumnSources.isIncomplete(generated);
                    refs.addAll(generated);
                }
                continue;
            }
            List<ColumnRef> derivedRefs = derivedColumnRefs(sourceColumn);
            if (derivedRefs != null) {
                incomplete |= ColumnSources.isIncomplete(derivedRefs);
                refs.addAll(derivedRefs);
                continue;
            }
            if (sourceColumn.qualifier == null) {
                List<ColumnRef> pivotRefs = caseInsensitiveColumnRefs(pivotColumnLineage, sourceColumn.name);
                if (pivotRefs != null) {
                    refs.addAll(pivotRefs);
                    continue;
                }
            }
            TableRef table = defaultTable;
            if (sourceColumn.qualifier != null) {
                String qualifierKey = sourceColumn.qualifier.toLowerCase(Locale.ROOT);
                table = tableAliases.get(qualifierKey);
                if (table == null && (derivedAliases.containsKey(qualifierKey)
                        || (hiddenJoinAliases.contains(qualifierKey)
                            && !hasKnownPhysicalColumn(defaultTable, sourceColumn.qualifier)))) {
                    return null;
                }
                if (table == null && defaultTable != null) {
                    refs.add(new ColumnRef(defaultTable, sourceColumn.qualifier + "." + sourceColumn.name));
                    continue;
                }
            } else if (physicalJoin) {
                // PIVOT and semi/anti joins can hide input names from the output scope.
                ColumnRef match = hasRestrictedRelationOutput ? null : resolvePhysicalJoinColumn(sourceColumn.name);
                if (match == null) {
                    return null;
                }
                refs.add(match);
                continue;
            } else if (currentDmlTarget != null && visibleRelationCount <= 1) {
                table = currentDmlTarget;
            }
            if (table == null || (hasOneSidedJoinOutput && sourceColumn.qualifier == null
                    && missingFromKnownPhysicalSchema(table, sourceColumn.name))) {
                return null;
            }
            refs.add(new ColumnRef(table, sourceColumn.name));
        }
        return incomplete ? ColumnSources.incomplete(refs) : refs;
    }

    private ColumnRef resolvePhysicalJoinColumn(String name) {
        ColumnRef match = null;
        for (VisibleRelation relation : visibleRelations) {
            Set<String> schema = physicalColumnNames(relation.table);
            if (schema == null || schema.isEmpty()) {
                return null;
            }
            for (String column : schema) {
                if (name.equalsIgnoreCase(column)) {
                    if (match != null) {
                        return null;
                    }
                    match = new ColumnRef(relation.table, column);
                }
            }
        }
        return match;
    }

    private Set<String> physicalColumnNames(TableRef table) {
        return table == null || context == null ? null : context.getTableColumns().get(relationKey(table));
    }

    private boolean missingFromKnownPhysicalSchema(TableRef table, String name) {
        Set<String> schema = physicalColumnNames(table);
        return schema != null && !schema.isEmpty() && schema.stream().noneMatch(name::equalsIgnoreCase);
    }

    private boolean hasKnownPhysicalColumn(TableRef table, String name) {
        Set<String> schema = physicalColumnNames(table);
        return schema != null && schema.stream().anyMatch(name::equalsIgnoreCase);
    }

    private List<ColumnRef> wildcardColumnRefs(String qualifier) {
        List<ColumnRef> refs = new ArrayList<>();
        if (qualifier != null) {
            String key = qualifier.toLowerCase(Locale.ROOT);
            String derivedName = derivedAliases.get(key);
            if (derivedName != null) {
                addDerivedWildcardRefs(refs, derivedName);
                return refs.isEmpty() ? null : distinctColumnRefs(refs);
            }
            TableRef table = tableAliases.get(key);
            if (table != null) {
                refs.add(new ColumnRef(table, "*"));
                return refs;
            }
            return null;
        }
        for (VisibleRelation relation : visibleRelations) {
            if (relation.table != null) {
                refs.add(new ColumnRef(relation.table, "*"));
            } else {
                addDerivedWildcardRefs(refs, relation.derivedName);
            }
        }
        if (refs.isEmpty() && inputTables.size() == 1) {
            refs.add(new ColumnRef(inputTables.iterator().next(), "*"));
        }
        return refs.isEmpty() ? null : distinctColumnRefs(refs);
    }

    private void addDerivedWildcardRefs(List<ColumnRef> refs, String derivedName) {
        Map<String, List<ColumnRef>> columns = derivedColumnLineage.get(derivedName);
        if (columns == null) {
            return;
        }
        List<ColumnRef> wildcard = columns.get("*");
        if (wildcard != null) {
            refs.addAll(wildcard);
            return;
        }
        for (List<ColumnRef> columnRefs : columns.values()) {
            refs.addAll(columnRefs);
        }
    }

    private static List<ColumnRef> distinctColumnRefs(List<ColumnRef> refs) {
        return LineageModelUtils.mergeColumnRefs(Collections.emptyList(), refs);
    }

    private TableRef singleVisiblePhysicalTable() {
        TableRef table = null;
        for (VisibleRelation relation : visibleRelations) {
            if (relation.table == null) {
                continue;
            }
            if (table != null && !sameTable(table, relation.table)) {
                return null;
            }
            table = relation.table;
        }
        return table;
    }

    private static boolean sameTable(TableRef left, TableRef right) {
        return java.util.Objects.equals(left.getCatalog(), right.getCatalog())
                && java.util.Objects.equals(left.getSchema(), right.getSchema())
                && java.util.Objects.equals(left.getName(), right.getName());
    }

    private SourceColumn scopedSourceColumn(SourceColumn sourceColumn) {
        if (sourceColumn.resolvedRef != null) {
            return sourceColumn;
        }
        String qualifier = sourceColumn.qualifier;
        if (qualifier != null && qualifier.startsWith("\0") && !"*".equals(sourceColumn.name)
                && !tableAliases.containsKey(qualifier) && !hiddenJoinAliases.contains(qualifier)) {
            // Keep the existing field dereference fallback when this is not a bound table prefix.
            return new SourceColumn(qualifier.substring(qualifier.lastIndexOf('\0') + 1), sourceColumn.name);
        }
        if (sourceColumn.qualifier != null || !sourceColumn.name.contains(".")) {
            return sourceColumn;
        }
        int dot = sourceColumn.name.indexOf('.');
        String possibleQualifier = sourceColumn.name.substring(0, dot).toLowerCase(Locale.ROOT);
        if (tableAliases.containsKey(possibleQualifier) || derivedAliases.containsKey(possibleQualifier)) {
            return new SourceColumn(sourceColumn.name.substring(0, dot), sourceColumn.name.substring(dot + 1));
        }
        return sourceColumn;
    }

    private List<ColumnRef> derivedColumnRefs(SourceColumn sourceColumn) {
        String derivedName = null;
        if (sourceColumn.qualifier != null) {
            derivedName = derivedAliases.get(sourceColumn.qualifier.toLowerCase(Locale.ROOT));
        } else if (visibleRelationCount == 1 && derivedReferences.size() == 1) {
            derivedName = derivedReferences.iterator().next();
        }
        if (derivedName == null) {
            if (sourceColumn.qualifier != null) {
                return null;
            }
            List<ColumnRef> refs = knownJoinedColumnRefs(sourceColumn.name);
            if (refs != null) {
                return refs;
            }
            return hasAmbiguousJoinedDerivedColumn(sourceColumn.name)
                    ? ColumnSources.incomplete(Collections.emptyList()) : null;
        }
        Map<String, List<ColumnRef>> columns = derivedColumnLineage.get(derivedName);
        if (columns == null) {
            return null;
        }
        List<ColumnRef> refs = caseInsensitiveColumnRefs(columns, sourceColumn.name);
        if (refs != null) {
            return refs;
        }
        if (derivedWildcardExcludes(columns, sourceColumn.name)) {
            return ColumnSources.incomplete(Collections.emptyList());
        }
        List<ColumnRef> positional = derivedSetWildcardColumn(columns, sourceColumn.name);
        return positional == null ? wildcardDerivedColumnRefs(columns.get("*"), sourceColumn.name) : positional;
    }

    private List<ColumnRef> knownJoinedColumnRefs(String name) {
        if (hasRestrictedRelationOutput || visibleRelationCount != visibleRelations.size()
                || visibleRelations.stream().noneMatch(relation -> relation.derivedName != null)) {
            return null;
        }
        List<ColumnRef> found = null;
        boolean hasPhysicalInput = false;
        for (VisibleRelation relation : visibleRelations) {
            if (relation.table != null) {
                hasPhysicalInput = true;
                Set<String> schema = physicalColumnNames(relation.table);
                if (schema == null || schema.isEmpty()) {
                    return null;
                }
                for (String column : schema) {
                    if (name.equalsIgnoreCase(column)) {
                        if (found != null) {
                            return ColumnSources.incomplete(Collections.emptyList());
                        }
                        found = Collections.singletonList(new ColumnRef(relation.table, column));
                    }
                }
                continue;
            }
            Map<String, List<ColumnRef>> columns = derivedColumnLineage.get(relation.derivedName);
            List<ColumnLineage> positions = derivedOutputPositions.get(columns);
            if (positions == null || columns.containsKey("*")) {
                return null;
            }
            for (ColumnLineage position : positions) {
                if (!name.equalsIgnoreCase(position.getTarget().getName())) {
                    continue;
                }
                if (found != null) {
                    return ColumnSources.incomplete(Collections.emptyList());
                }
                found = position.getSources();
            }
        }
        return found == null && hasPhysicalInput ? ColumnSources.incomplete(Collections.emptyList()) : found;
    }

    private boolean hasAmbiguousJoinedDerivedColumn(String name) {
        boolean matchedDerived = false;
        boolean matchedPhysical = false;
        for (VisibleRelation relation : visibleRelations) {
            if (relation.derivedName != null) {
                Map<String, List<ColumnRef>> columns = derivedColumnLineage.get(relation.derivedName);
                if (!derivedOutputPositions.containsKey(columns)) {
                    continue;
                }
                List<ColumnRef> refs = caseInsensitiveColumnRefs(columns, name);
                if (ColumnSources.isIncomplete(refs) || (refs != null && matchedDerived)) {
                    return true;
                }
                matchedDerived |= refs != null;
            } else if (context != null && relation.table != null && !matchedPhysical) {
                Set<String> schema = physicalColumnNames(relation.table);
                matchedPhysical = schema != null && schema.stream().anyMatch(name::equalsIgnoreCase);
            }
        }
        return matchedDerived && matchedPhysical;
    }

    private static List<ColumnRef> wildcardDerivedColumnRefs(List<ColumnRef> wildcardRefs, String columnName) {
        if (wildcardRefs == null || wildcardRefs.isEmpty()) {
            return null;
        }
        List<ColumnRef> refs = new ArrayList<>();
        for (ColumnRef wildcardRef : wildcardRefs) {
            if (wildcardRef.getTable() == null) {
                String external = wildcardRef.getName();
                if (external.startsWith("$files") && external.endsWith(".*")) {
                    refs.add(new ColumnRef(null, external.substring(0, external.length() - 1) + columnName));
                }
                continue;
            }
            if ("*".equals(wildcardRef.getName())) {
                refs.add(new ColumnRef(wildcardRef.getTable(), columnName));
            } else if (wildcardRef.getName().equalsIgnoreCase(columnName)) {
                refs.add(wildcardRef);
            }
        }
        return refs.isEmpty() ? null : refs;
    }

    private void registerLikeSchema(TableRef source, TableRef target, boolean ifNotExists) {
        if (context == null) {
            return;
        }
        Map<String, LineageResult> known = context.getTemporaryRelations();
        String targetKey = relationKey(target);
        if (ifNotExists && known.containsKey(targetKey)) {
            return;
        }
        LineageResult definition = known.get(relationKey(source));
        known.remove(targetKey);
        if (definition == null || definition.getColumnLineage().isEmpty()) {
            return;
        }
        if (definition.getStatementType() == StatementType.CREATE_TABLE) {
            registerReboundRelation(definition, source, target);
            return;
        }
        LineageResult schema = new LineageResult();
        schema.setDialect(result.getDialect());
        schema.setDialectConfidence(result.getDialectConfidence());
        schema.setStatementType(StatementType.CREATE_TABLE);
        schema.setInputTables(Collections.singletonList(target));
        schema.setOutputTables(Collections.singletonList(target));
        List<ColumnLineage> columns = new ArrayList<>();
        for (ColumnLineage projection : definition.getColumnLineage()) {
            String name = projection.getTarget().getName();
            columns.add(LineageModelUtils.columnLineage(
                    target, name, Collections.singletonList(new ColumnRef(target, name)), name));
        }
        schema.setColumnLineage(columns);
        known.put(targetKey, schema);
    }

    private LineageResult forgetRelation(TableRef table) {
        return context == null ? null : context.getTemporaryRelations().remove(relationKey(table));
    }

    private void renameKnownRelation(TableRef source, TableRef target) {
        LineageResult previous = forgetRelation(source);
        forgetRelation(target);
        registerReboundRelation(previous, source, target);
    }

    private void registerReboundRelation(LineageResult previous, TableRef source, TableRef target) {
        if (previous == null) {
            return;
        }
        LineageResult renamed = copyResult(previous);
        List<TableRef> inputs = new ArrayList<>();
        for (TableRef input : previous.getInputTables()) {
            inputs.add(source.equals(input) ? target : input);
        }
        renamed.setInputTables(inputs);
        renamed.setOutputTables(Collections.singletonList(target));
        List<ColumnLineage> columns = new ArrayList<>();
        for (ColumnLineage lineage : previous.getColumnLineage()) {
            List<ColumnRef> sources = new ArrayList<>();
            for (ColumnRef column : lineage.getSources()) {
                sources.add(rebindColumn(column, source, target));
            }
            columns.add(LineageModelUtils.columnLineage(
                    target, lineage.getTarget().getName(), sources, lineage.getExpression()));
        }
        renamed.setColumnLineage(columns);
        List<ColumnUsage> usages = new ArrayList<>();
        for (ColumnUsage usage : previous.getColumnUsages()) {
            usages.add(new ColumnUsage(usage.getType(), rebindColumn(usage.getColumn(), source, target)));
        }
        renamed.setColumnUsages(usages);
        context.getTemporaryRelations().put(relationKey(target), renamed);
    }

    private static ColumnRef rebindColumn(ColumnRef column, TableRef source, TableRef target) {
        return source.equals(column.getTable()) ? new ColumnRef(target, column.getName()) : column;
    }

    private void addKnownColumn(TableRef table, String name, StarRocksParser.ColumnPositionContext position,
                                StarRocksParser.GeneratedColumnContext generated) {
        if (context == null) {
            return;
        }
        String key = relationKey(table);
        LineageResult previous = context.getTemporaryRelations().get(key);
        if (previous == null || previous.getColumnLineage().isEmpty()) {
            return;
        }
        List<ColumnLineage> columns = new ArrayList<>(previous.getColumnLineage());
        int index = position == null ? columns.size() : 0;
        String after = position == null || position.identifier() == null ? null : cleanIdentifier(position.identifier());
        boolean matched = after == null;
        for (int i = 0; i < columns.size(); i++) {
            String column = columns.get(i).getTarget().getName();
            if ("*".equals(column) || name.equalsIgnoreCase(column)) {
                return;
            }
            if (after != null && after.equalsIgnoreCase(column)) {
                matched = true;
                index = i + 1;
            }
        }
        if (!matched) {
            return;
        }
        List<ColumnRef> sources = generated == null
                ? Collections.singletonList(new ColumnRef(table, name))
                : resolveAddedGeneratedColumn(table, generated, columns);
        columns.add(index, LineageModelUtils.columnLineage(table, name, sources, name));
        LineageResult updated = copyResult(previous);
        updated.setColumnLineage(columns);
        if (!updated.getInputTables().contains(table) && sources.stream().anyMatch(ref -> table.equals(ref.getTable()))) {
            updated.getInputTables().add(table);
        }
        context.getTemporaryRelations().put(key, updated);
    }

    private void repositionKnownColumn(TableRef table, String name, StarRocksParser.ColumnPositionContext position) {
        if (context == null) {
            return;
        }
        String key = relationKey(table);
        LineageResult previous = context.getTemporaryRelations().get(key);
        if (previous == null) {
            return;
        }
        List<ColumnLineage> columns = new ArrayList<>(previous.getColumnLineage());
        ColumnLineage moved = null;
        for (ColumnLineage column : columns) {
            if ("*".equals(column.getTarget().getName())) {
                return;
            }
            if (name.equalsIgnoreCase(column.getTarget().getName())) {
                moved = column;
            }
        }
        if (moved == null) {
            return;
        }
        columns.remove(moved);
        int index = 0;
        if (position.identifier() != null) {
            String after = cleanIdentifier(position.identifier());
            while (index < columns.size() && !after.equalsIgnoreCase(columns.get(index).getTarget().getName())) {
                index++;
            }
            if (index == columns.size()) {
                return;
            }
            index++;
        }
        columns.add(index, moved);
        LineageResult updated = copyResult(previous);
        updated.setColumnLineage(columns);
        context.getTemporaryRelations().put(key, updated);
    }

    private List<ColumnRef> resolveAddedGeneratedColumn(
            TableRef table, StarRocksParser.GeneratedColumnContext generated, List<ColumnLineage> columns) {
        Set<ColumnRef> sources = new LinkedHashSet<>();
        for (ColumnRef ref : generatedColumnSources(generated.expression(), table)) {
            ColumnLineage known = null;
            if (table.equals(ref.getTable())) {
                for (ColumnLineage column : columns) {
                    if (column.getTarget().getName().equalsIgnoreCase(ref.getName())) {
                        known = column;
                        break;
                    }
                }
            }
            if (known == null) {
                sources.add(ref);
            } else {
                sources.addAll(known.getSources());
            }
        }
        return new ArrayList<>(sources);
    }

    private void updateKnownColumn(TableRef table, String oldName, String newName) {
        if (context == null) {
            return;
        }
        String key = relationKey(table);
        LineageResult previous = context.getTemporaryRelations().get(key);
        if (previous == null) {
            return;
        }
        LineageResult updated = copyResult(previous);
        List<ColumnLineage> columns = new ArrayList<>();
        for (ColumnLineage lineage : previous.getColumnLineage()) {
            boolean matches = oldName.equalsIgnoreCase(lineage.getTarget().getName());
            if (matches && newName == null) {
                continue;
            }
            List<ColumnRef> sources = new ArrayList<>();
            for (ColumnRef source : lineage.getSources()) {
                sources.add(renamePhysicalColumn(source, table, oldName, newName));
            }
            String targetName = matches ? newName : lineage.getTarget().getName();
            columns.add(LineageModelUtils.columnLineage(table, targetName, sources, lineage.getExpression()));
        }
        updated.setColumnLineage(columns);
        List<ColumnUsage> usages = new ArrayList<>();
        for (ColumnUsage usage : previous.getColumnUsages()) {
            usages.add(new ColumnUsage(usage.getType(), renamePhysicalColumn(usage.getColumn(), table, oldName, newName)));
        }
        updated.setColumnUsages(usages);
        context.getTemporaryRelations().put(key, updated);
    }

    private static ColumnRef renamePhysicalColumn(ColumnRef ref, TableRef table, String oldName, String newName) {
        if (newName != null && ref.getTable() != null && relationKey(table).equals(relationKey(ref.getTable()))
                && oldName.equalsIgnoreCase(ref.getName())) {
            return new ColumnRef(table, newName);
        }
        return ref;
    }

    private void registerTemporaryRelation(TableRef table) {
        if (context == null) {
            return;
        }
        context.getTemporaryRelations().put(relationKey(table), copyResult(result));
    }

    private void registerTableSchema(TableRef table, StarRocksParser.TableElementListContext tableElements) {
        if (context == null || tableElements == null) {
            return;
        }
        LineageResult schema = new LineageResult();
        schema.setDialect(result.getDialect());
        schema.setDialectConfidence(result.getDialectConfidence());
        schema.setStatementType(StatementType.CREATE_TABLE);
        List<TableRef> input = new ArrayList<>();
        input.add(table);
        schema.setInputTables(input);
        List<ColumnLineage> columns = new ArrayList<>();
        for (StarRocksParser.TableElementContext element : tableElements.tableElement()) {
            if (element.identifier() == null) {
                continue;
            }
            String name = cleanIdentifier(element.identifier());
            List<ColumnRef> sources = element.generatedColumn() == null
                    ? Collections.singletonList(new ColumnRef(table, name))
                    : generatedColumnSources(element.generatedColumn().expression(), table);
            columns.add(LineageModelUtils.columnLineage(table, name, sources, name));
        }
        if (!columns.isEmpty()) {
            schema.setColumnLineage(columns);
            context.getTemporaryRelations().put(relationKey(table), schema);
        }
    }

    private String temporaryRelationName(TableRef table) {
        if (context == null) {
            return null;
        }
        String key = relationKey(table);
        return context.getTemporaryRelations().containsKey(key) ? key : null;
    }

    private void addTemporaryRelationReference(String relationName, StarRocksParser.TableAliasContext aliasCtx) {
        LineageResult relation = context.getTemporaryRelations().get(relationName);
        if (relation == null) {
            return;
        }
        visibleRelationCount++;
        visibleRelations.add(VisibleRelation.derived(relationName));
        derivedReferences.add(relationName);
        derivedAliases.put(relationName, relationName);
        String alias = tableAlias(aliasCtx);
        if (alias != null) {
            derivedAliases.put(alias.toLowerCase(Locale.ROOT), relationName);
        }
        Map<String, List<ColumnRef>> columns = new LinkedHashMap<>();
        List<String> aliasColumns = tableAliasColumns(aliasCtx);
        List<ColumnLineage> lineages = relation.getColumnLineage();
        for (int i = 0; i < lineages.size(); i++) {
            ColumnLineage lineage = lineages.get(i);
            String columnName = i < aliasColumns.size() ? aliasColumns.get(i) : lineage.getTarget().getName();
            columns.put(columnName, lineage.getSources());
        }
        if (columns.isEmpty() && relation.getInputTables().size() == 1) {
            List<ColumnRef> wildcard = new ArrayList<>();
            wildcard.add(new ColumnRef(relation.getInputTables().get(0), "*"));
            columns.put("*", wildcard);
        }
        derivedColumnLineage.put(relationName, columns);
        for (TableRef table : relation.getInputTables()) {
            addInputTable(table, false);
        }
        LineageModelUtils.mergeColumnUsages(result, relation);
        refreshColumnLineage();
    }

    private static LineageResult copyResult(LineageResult source) {
        LineageResult copy = new LineageResult();
        copy.setDialect(source.getDialect());
        copy.setDialectConfidence(source.getDialectConfidence());
        copy.setStatementType(source.getStatementType());
        copy.setInputTables(new ArrayList<>(source.getInputTables()));
        copy.setOutputTables(new ArrayList<>(source.getOutputTables()));
        copy.setColumnLineage(new ArrayList<>(source.getColumnLineage()));
        copy.setColumnUsages(new ArrayList<>(source.getColumnUsages()));
        copy.setDiagnostics(new ArrayList<>(source.getDiagnostics()));
        return copy;
    }

    private static List<ColumnRef> caseInsensitiveColumnRefs(Map<String, List<ColumnRef>> columns, String columnName) {
        List<ColumnRef> refs = columns.get(columnName);
        if (refs != null) {
            return refs;
        }
        for (Map.Entry<String, List<ColumnRef>> entry : columns.entrySet()) {
            if (entry.getKey().equalsIgnoreCase(columnName)) {
                return entry.getValue();
            }
        }
        return null;
    }

    private String cteReference(StarRocksParser.MultipartIdentifierContext identifier) {
        List<String> parts = identifierParts(identifier);
        if (parts.size() != 1) {
            return null;
        }
        String name = parts.get(0);
        return cteNames.contains(name.toLowerCase(Locale.ROOT)) ? name : null;
    }

    private List<ColumnLineage> readGeneratedColumnLineage(StarRocksParser.TableElementListContext ctx, TableRef target) {
        List<ColumnLineage> lineages = new ArrayList<>();
        if (ctx == null) {
            return lineages;
        }
        for (StarRocksParser.TableElementContext element : ctx.tableElement()) {
            if (element.generatedColumn() == null) {
                continue;
            }
            String columnName = cleanIdentifier(element.identifier());
            List<ColumnRef> sources = generatedColumnSources(element.generatedColumn().expression(), target);
            if (!sources.isEmpty()) {
                lineages.add(LineageModelUtils.columnLineage(target, columnName, sources, null));
            }
        }
        return lineages;
    }

    private List<ColumnLineage> readGeneratedColumnLineage(TableRef target,
                                                           StarRocksParser.IdentifierContext identifier,
                                                           StarRocksParser.GeneratedColumnContext generatedColumn) {
        List<ColumnLineage> lineages = new ArrayList<>();
        if (target == null || identifier == null || generatedColumn == null) {
            return lineages;
        }
        List<ColumnRef> sources = generatedColumnSources(generatedColumn.expression(), target);
        if (!sources.isEmpty()) {
            lineages.add(LineageModelUtils.columnLineage(target, cleanIdentifier(identifier), sources, null));
        }
        return lineages;
    }

    private List<ColumnRef> generatedColumnSources(StarRocksParser.ExpressionContext expression, TableRef target) {
        List<ColumnRef> refs = new ArrayList<>();
        for (SourceColumn source : sourceColumns(expression)) {
            if (source.resolvedRef != null) {
                refs.add(source.resolvedRef);
            } else {
                refs.add(new ColumnRef(target, source.name));
            }
        }
        return refs;
    }

    private List<ColumnLineage> readAssignments(StarRocksParser.AssignmentListContext ctx, TableRef defaultTarget) {
        List<ColumnLineage> lineages = new ArrayList<>();
        for (StarRocksParser.AssignmentContext assignment : ctx.assignment()) {
            ColumnLineage lineage = readAssignment(assignment, defaultTarget);
            if (lineage != null) {
                lineages.add(lineage);
            }
        }
        return lineages;
    }

    private List<ColumnLineage> readMergeInsertValues(StarRocksParser.MergeNotMatchedActionContext ctx,
                                                      TableRef target) {
        List<ColumnLineage> lineages = new ArrayList<>();
        if (ctx.identifierList() == null || ctx.expressionList() == null) {
            return lineages;
        }
        List<String> targetColumns = identifierNames(ctx.identifierList());
        List<StarRocksParser.ExpressionContext> expressions = ctx.expressionList().expression();
        int count = Math.min(targetColumns.size(), expressions.size());
        for (int i = 0; i < count; i++) {
            StarRocksParser.ExpressionContext expression = expressions.get(i);
            List<ColumnRef> sources = resolveSources(sourceColumns(expression));
            if (sources == null) {
                sources = new ArrayList<>();
            }
            ColumnLineage lineage = new ColumnLineage();
            lineage.setTarget(new ColumnRef(target, targetColumns.get(i)));
            lineage.setSources(sources);
            lineage.setExpression(expression.getText());
            lineages.add(lineage);
        }
        return lineages;
    }

    private ColumnLineage readAssignment(StarRocksParser.AssignmentContext assignment, TableRef defaultTarget) {
        List<String> parts = identifierParts(assignment.multipartIdentifier());
        String columnName = parts.get(parts.size() - 1);
        TableRef table = defaultTarget;
        if (parts.size() >= 2) {
            List<String> qualifier = parts.subList(0, parts.size() - 1);
            String key = qualifier.size() == 1 ? qualifier.get(0).toLowerCase(Locale.ROOT)
                    : qualifiedTableKey(qualifier);
            TableRef resolved = tableAliases.get(key);
            if (resolved != null) {
                table = resolved;
            }
        }
        StarRocksParser.ExpressionContext expression = assignment.expression();
        List<SourceColumn> sourceColumns = sourceColumns(expression);
        if (result.getStatementType() == StatementType.UPDATE && visibleRelationCount > 1) {
            List<ColumnRef> sources = columnRefs(sourceColumns, new LinkedHashSet<>());
            if (sources == null) {
                sources = resolveProjectionSources(sourceColumns);
            } else if (sourceColumns.isEmpty() && containsSubquery(expression)) {
                sources = ColumnSources.incomplete(sources);
            } else {
                sources = ColumnSources.complete(sources);
            }
            return LineageModelUtils.columnLineage(new ColumnRef(table, columnName), sources, null);
        }
        List<ColumnRef> sources = resolveSources(sourceColumns);
        if (sources == null) {
            return null;
        }
        ColumnLineage lineage = new ColumnLineage();
        lineage.setTarget(new ColumnRef(table, columnName));
        lineage.setSources(sources);
        return lineage;
    }

    private List<ColumnRef> resolveSources(List<SourceColumn> sourceColumns) {
        List<ColumnRef> refs = new ArrayList<>();
        for (SourceColumn sc : sourceColumns) {
            if (sc.resolvedRef != null) {
                refs.add(sc.resolvedRef);
                continue;
            }
            SourceColumn col = scopedSourceColumn(sc);
            List<ColumnRef> derivedRefs = derivedColumnRefs(col);
            if (derivedRefs != null) {
                refs.addAll(derivedRefs);
                continue;
            }
            TableRef table = null;
            if (col.qualifier != null) {
                table = tableAliases.get(col.qualifier.toLowerCase(Locale.ROOT));
            } else if (currentDmlTarget != null) {
                table = currentDmlTarget;
            } else if (inputTables.size() == 1) {
                table = inputTables.iterator().next();
            }
            if (table == null) {
                return null;
            }
            refs.add(new ColumnRef(table, col.name));
        }
        return refs;
    }

    private void collectSubqueryInputs(ParseTree tree) {
        if (tree instanceof StarRocksParser.ScalarSubqueryContext) {
            StarRocksParser.ScalarSubqueryContext subquery = (StarRocksParser.ScalarSubqueryContext) tree;
            LineageResult subResult = lineageForQuery(subquery.query());
            inputTables.addAll(subResult.getInputTables());
            result.setInputTables(new ArrayList<>(inputTables));
            return;
        }
        if (tree instanceof StarRocksParser.ExistsExprContext) {
            StarRocksParser.ExistsExprContext exists = (StarRocksParser.ExistsExprContext) tree;
            LineageResult subResult = lineageForQuery(exists.query());
            inputTables.addAll(subResult.getInputTables());
            result.setInputTables(new ArrayList<>(inputTables));
            return;
        }
        if (tree instanceof StarRocksParser.PredicateContext) {
            StarRocksParser.PredicateContext predicate = (StarRocksParser.PredicateContext) tree;
            if (predicate.query() != null) {
                LineageResult subResult = lineageForQuery(predicate.query());
                inputTables.addAll(subResult.getInputTables());
                result.setInputTables(new ArrayList<>(inputTables));
            }
        }
        for (int i = 0; i < tree.getChildCount(); i++) {
            collectSubqueryInputs(tree.getChild(i));
        }
    }

    private void collectWindowUsages(ParseTree tree) {
        if (tree == null) {
            return;
        }
        if (tree instanceof StarRocksParser.WindowSpecContext) {
            visitWindowSpec((StarRocksParser.WindowSpecContext) tree);
            return;
        }
        for (int i = 0; i < tree.getChildCount(); i++) {
            collectWindowUsages(tree.getChild(i));
        }
    }

    private boolean containsSubquery(ParseTree tree) {
        if (tree instanceof StarRocksParser.ScalarSubqueryContext) {
            return true;
        }
        if (tree instanceof StarRocksParser.ExistsExprContext) {
            return true;
        }
        if (tree instanceof StarRocksParser.PredicateContext) {
            StarRocksParser.PredicateContext predicate = (StarRocksParser.PredicateContext) tree;
            if (predicate.query() != null) {
                return true;
            }
        }
        for (int i = 0; i < tree.getChildCount(); i++) {
            if (containsSubquery(tree.getChild(i))) {
                return true;
            }
        }
        return false;
    }

    private boolean incompleteSubqueryProjection(ParseTree tree, boolean projectionHasNoSources) {
        if (tree instanceof StarRocksParser.ScalarSubqueryContext) {
            LineageResult result = lineageForQuery(((StarRocksParser.ScalarSubqueryContext) tree).query());
            if (result.getColumnLineage().size() != 1 || !result.getUnresolvedColumns().isEmpty()) {
                return true;
            }
            ColumnLineage output = result.getColumnLineage().get(0);
            ColumnSourceStatus status = output.getSourceStatus();
            if (status == ColumnSourceStatus.SOURCE_FREE) {
                return !output.getSources().isEmpty();
            }
            return status != ColumnSourceStatus.RESOLVED || output.getSources().isEmpty()
                    || output.getSources().stream().anyMatch(source -> source.getTable() == null || "*".equals(source.getName()));
        }
        if (tree instanceof StarRocksParser.ExistsExprContext
                || (tree instanceof StarRocksParser.PredicateContext
                    && ((StarRocksParser.PredicateContext) tree).query() != null)) {
            return projectionHasNoSources;
        }
        for (int i = 0; i < tree.getChildCount(); i++) {
            if (incompleteSubqueryProjection(tree.getChild(i), projectionHasNoSources)) {
                return true;
            }
        }
        return false;
    }

    private LineageResult lineageForQuery(StarRocksParser.QueryContext query) {
        return subqueryVisitor(query).result;
    }

    private StarRocksLineageVisitor subqueryVisitor(StarRocksParser.QueryContext query) {
        return analyzedSubqueries.computeIfAbsent(query, this::analyzeSubquery);
    }

    private StarRocksLineageVisitor analyzeSubquery(StarRocksParser.QueryContext query) {
        LineageResult queryResult = new LineageResult();
        StarRocksLineageVisitor queryVisitor = new StarRocksLineageVisitor(queryResult);
        queryVisitor.setContext(context);
        queryVisitor.cteNames.addAll(cteNames);
        queryVisitor.tableAliases.putAll(tableAliases);
        queryVisitor.derivedColumnLineage.putAll(derivedColumnLineage);
        queryVisitor.derivedOutputPositions.putAll(derivedOutputPositions);
        queryVisitor.derivedWildcardExclusions.putAll(derivedWildcardExclusions);
        queryVisitor.derivedSetWildcardSources.putAll(derivedSetWildcardSources);
        queryVisitor.derivedAliases.putAll(derivedAliases);
        queryVisitor.derivedReferences.addAll(derivedReferences);
        queryVisitor.visit(query);
        queryVisitor.collectTopLevelQueryProjections(query);
        queryVisitor.finalizeResult();
        return queryVisitor;
    }

    private void collectTopLevelQueryProjections(StarRocksParser.QueryContext query) {
        if (!projections.isEmpty()) {
            return;
        }
        StarRocksParser.QuerySpecificationContext specification = topLevelQuerySpecification(query);
        if (specification == null || specification.selectClause() == null) {
            return;
        }
        List<StarRocksParser.SelectItemContext> items = specification.selectClause().selectItemList().selectItem();
        for (int i = 0; i < items.size(); i++) {
            StarRocksParser.SelectItemContext item = items.get(i);
            if (item instanceof StarRocksParser.SelectExpressionContext) {
                StarRocksParser.SelectExpressionContext selected = (StarRocksParser.SelectExpressionContext) item;
                StarRocksParser.ExpressionContext expression = selected.expression();
                Projection projection = projection(selected, i, false);
                if (projection == null) {
                    projection = new Projection(sourceColumns(expression), expression.getText(), expression.getText(), i);
                }
                projection.incompleteExpression = incompleteSubqueryProjection(expression, projection.sourceColumns.isEmpty());
                projections.add(projection);
            } else if (item instanceof StarRocksParser.SelectQualifiedStarContext) {
                StarRocksParser.SelectQualifiedStarContext star = (StarRocksParser.SelectQualifiedStarContext) item;
                projections.add(wildcardProjection(
                        qualifiedName(star.qualifiedName()),
                        star.getText(),
                        excludedColumnNames(star.excludeClause()),
                        i));
            } else if (item instanceof StarRocksParser.SelectStarContext) {
                StarRocksParser.SelectStarContext star = (StarRocksParser.SelectStarContext) item;
                projections.add(wildcardProjection(null, item.getText(), excludedColumnNames(star.excludeClause()), i));
            }
        }
    }

    private static StarRocksParser.QuerySpecificationContext topLevelQuerySpecification(StarRocksParser.QueryContext query) {
        if (!(query.queryTerm() instanceof StarRocksParser.QueryTermDefaultContext)) {
            return null;
        }
        StarRocksParser.QueryPrimaryContext primary =
                ((StarRocksParser.QueryTermDefaultContext) query.queryTerm()).queryPrimary();
        if (!(primary instanceof StarRocksParser.QueryPrimaryDefaultContext)) {
            return null;
        }
        return ((StarRocksParser.QueryPrimaryDefaultContext) primary).querySpecification();
    }

    private Projection projection(StarRocksParser.SelectExpressionContext ctx, int ordinal, boolean positionalTarget) {
        String expression = ctx.expression().getText();
        List<SourceColumn> sourceColumns = sourceColumns(ctx.expression());
        String directColumn = null;
        if (sourceColumns.size() == 1 && isDirectColumnExpression(expression, sourceColumns.get(0))) {
            List<String> identifierParts = splitIdentifier(expression);
            directColumn = identifierParts.get(identifierParts.size() - 1);
        }
        String alias = ctx.alias == null ? null : cleanIdentifier(ctx.alias);
        if (ctx.quotedAlias != null) {
            alias = MySqlPreparedSql.decodeLiteral(ctx.quotedAlias.getText());
        }
        if (sourceColumns.isEmpty() && alias == null) {
            if (containsSystemVariable(ctx.expression())) {
                return new Projection(sourceColumns, expression, expression, ordinal);
            }
            return null;
        }
        String targetColumn = alias == null
                ? inferredSingleSourceTarget(directColumn, sourceColumns, ctx.expression())
                : alias;
        if (positionalTarget && !sourceColumns.isEmpty() && targetColumn == null) {
            targetColumn = expression;
        }
        if (targetColumn == null) {
            return null;
        }
        return new Projection(sourceColumns, targetColumn, expression, ordinal);
    }

    private static boolean containsSystemVariable(ParseTree tree) {
        if (tree instanceof StarRocksParser.SystemVariableReferenceContext) {
            return true;
        }
        for (int i = 0; i < tree.getChildCount(); i++) {
            if (containsSystemVariable(tree.getChild(i))) return true;
        }
        return false;
    }

    private String inferredSingleSourceTarget(
            String directColumn,
            List<SourceColumn> sourceColumns,
            StarRocksParser.ExpressionContext expression) {
        if (directColumn != null) {
            return directColumn;
        }
        if (containsSubquery(expression) || isAggregateExpression(expression.getText())) {
            return null;
        }
        if (sourceColumns.size() == 1) {
            return unqualifiedName(sourceColumns.get(0).name);
        }
        return null;
    }

    private static boolean isAggregateExpression(String expression) {
        if (expression == null) {
            return false;
        }
        String normalized = expression.trim().toUpperCase(Locale.ROOT);
        return normalized.startsWith("COUNT(")
                || normalized.startsWith("SUM(")
                || normalized.startsWith("AVG(")
                || normalized.startsWith("MIN(")
                || normalized.startsWith("MAX(")
                || normalized.startsWith("GROUP_CONCAT(")
                || normalized.startsWith("ARRAY_AGG(")
                || normalized.startsWith("BITMAP_UNION(")
                || normalized.startsWith("HLL_UNION(");
    }

    private static Projection wildcardProjection(String qualifier, String expression, Set<String> excludedColumns, int ordinal) {
        List<SourceColumn> sourceColumns = new ArrayList<>();
        sourceColumns.add(new SourceColumn(qualifier, "*"));
        return new Projection(sourceColumns, "*", expression, true, excludedColumns, ordinal);
    }

    private static Set<String> excludedColumnNames(StarRocksParser.ExcludeClauseContext ctx) {
        Set<String> excluded = new LinkedHashSet<>();
        if (ctx == null || ctx.identifierList() == null) {
            return excluded;
        }
        for (StarRocksParser.IdentifierContext identifier : ctx.identifierList().identifier()) {
            excluded.add(cleanIdentifier(identifier).toLowerCase(Locale.ROOT));
        }
        return excluded;
    }

    private static boolean isDirectColumnExpression(String expression, SourceColumn column) {
        String raw = column.qualifier != null ? column.qualifier + "." + column.name : column.name;
        String normalizedExpression = normalizedIdentifierExpression(expression);
        String normalizedRaw = normalizedIdentifierExpression(raw);
        String normalizedName = normalizedIdentifierExpression(column.name);
        return normalizedExpression.equals(normalizedRaw) || normalizedExpression.endsWith("." + normalizedName);
    }

    private static String normalizedIdentifierExpression(String expression) {
        return String.join(".", splitIdentifier(expression));
    }

    private static List<String> splitIdentifier(String raw) {
        List<String> parts = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '`') {
                quoted = !quoted;
                current.append(c);
            } else if (c == '.' && !quoted) {
                parts.add(cleanIdentifier(current.toString()));
                current.setLength(0);
            } else {
                current.append(c);
            }
        }
        if (current.length() > 0) {
            parts.add(cleanIdentifier(current.toString()));
        }
        return parts;
    }

    private static String unqualifiedName(String raw) {
        int dot = raw.lastIndexOf('.');
        return dot >= 0 ? raw.substring(dot + 1) : raw;
    }

    private List<SourceColumn> sourceColumns(ParseTree tree) {
        Set<SourceColumn> columns = new LinkedHashSet<>();
        collectSourceColumns(tree, columns);
        return new ArrayList<>(columns);
    }

    private List<SourceColumn> pivotColumnSourceColumns(StarRocksParser.PivotColumnContext ctx) {
        List<SourceColumn> columns = new ArrayList<>();
        if (ctx == null) {
            return columns;
        }
        if (ctx.identifierList() != null) {
            for (StarRocksParser.IdentifierContext identifier : ctx.identifierList().identifier()) {
                columns.add(new SourceColumn(null, cleanIdentifier(identifier)));
            }
        } else if (ctx.identifier() != null) {
            columns.add(new SourceColumn(null, cleanIdentifier(ctx.identifier())));
        }
        return columns;
    }

    private void registerPivotColumnLineage(StarRocksParser.PivotClauseContext ctx) {
        List<StarRocksParser.PivotAggregateContext> aggregates = ctx.pivotAggregate();
        Map<String, List<ColumnRef>> aggregateSources = new LinkedHashMap<>();
        for (StarRocksParser.PivotAggregateContext aggregate : aggregates) {
            String name = explicitAlias(aggregate.identifier(), aggregate.string());
            if (aggregates.size() > 1 && name == null) {
                name = simplePivotAggregateName(ctx, aggregate);
                if (name == null) {
                    continue;
                }
            }
            List<SourceColumn> sources = aggregate.expressionList() == null
                    ? pivotColumnSourceColumns(ctx.pivotColumn())
                    : sourceColumns(aggregate.expressionList());
            List<ColumnRef> refs = columnRefs(sources, new LinkedHashSet<>());
            if (refs != null) {
                aggregateSources.put(name, refs);
            }
        }
        for (StarRocksParser.PivotValueContext value : ctx.pivotValueList().pivotValue()) {
            String valueName = pivotValueName(value);
            for (Map.Entry<String, List<ColumnRef>> aggregate : aggregateSources.entrySet()) {
                String name = aggregates.size() == 1 ? valueName : valueName + "_" + aggregate.getKey();
                pivotColumnLineage.put(name, aggregate.getValue());
            }
        }
    }

    private String simplePivotAggregateName(
            StarRocksParser.PivotClauseContext pivot, StarRocksParser.PivotAggregateContext aggregate) {
        String function = cleanIdentifier(aggregate.functionName().getText()).toLowerCase(Locale.ROOT);
        if (aggregate.STAR() != null && "count".equals(function)) {
            return "count(*)";
        }
        if (aggregate.expressionList() == null || aggregate.expressionList().expression().size() != 1) {
            return null;
        }
        ParseTree expression = aggregate.expressionList().expression(0);
        while (expression.getChildCount() == 1 && !(expression instanceof StarRocksParser.ColumnReferenceContext)) {
            expression = expression.getChild(0);
        }
        if (!(expression instanceof StarRocksParser.ColumnReferenceContext)
                && !(expression instanceof StarRocksParser.DereferenceContext)) {
            return null;
        }
        List<SourceColumn> columns = sourceColumns(expression);
        if (columns.size() != 1) {
            return null;
        }
        String qualifier = pivotInputQualifier(pivot);
        if (qualifier == null) {
            return null;
        }
        String distinct = aggregate.setQuantifier() != null && aggregate.setQuantifier().DISTINCT() != null
                ? "DISTINCT " : "";
        return function + "(" + distinct + qualifier + "." + columns.get(0).name + ")";
    }

    private String pivotInputQualifier(StarRocksParser.PivotClauseContext pivot) {
        if (pivot.getParent() instanceof StarRocksParser.RelationContext) {
            StarRocksParser.RelationContext input = (StarRocksParser.RelationContext) pivot.getParent();
            return pivotInputQualifier(input.relationPrimary());
        }
        StarRocksParser.FromClauseContext from = (StarRocksParser.FromClauseContext) pivot.getParent();
        List<StarRocksParser.RelationContext> relations = from.relationList().relation();
        if (relations.size() != 1 || !relations.get(0).joinRelation().isEmpty()) {
            return null;
        }
        return pivotInputQualifier(relations.get(0).relationPrimary());
    }

    private String pivotInputQualifier(StarRocksParser.RelationPrimaryContext input) {
        if (input instanceof StarRocksParser.TableNameContext) {
            StarRocksParser.TableNameContext tableInput = (StarRocksParser.TableNameContext) input;
            TableRef table = tableRef(tableInput.multipartIdentifier());
            String alias = tableAlias(tableInput.tableAlias());
            String name = alias == null ? table.getName() : alias;
            if (cteReference(tableInput.multipartIdentifier()) != null) {
                return name;
            }
            return table.getSchema() == null ? null : table.getSchema() + "." + name;
        }
        if (input instanceof StarRocksParser.AliasedQueryContext) {
            return tableAlias(((StarRocksParser.AliasedQueryContext) input).tableAlias());
        }
        return null;
    }

    private static String explicitAlias(StarRocksParser.IdentifierContext identifier, StarRocksParser.StringContext string) {
        if (identifier != null) {
            return cleanIdentifier(identifier);
        }
        return string == null ? null : stringLiteralValue(string.getText());
    }

    private static String pivotValueName(StarRocksParser.PivotValueContext ctx) {
        String alias = explicitAlias(ctx.identifier(), ctx.string());
        if (alias != null) {
            return alias;
        }
        if (ctx.single != null) {
            return ctx.single.getText();
        }
        List<String> values = new ArrayList<>();
        values.add(ctx.first.getText());
        for (StarRocksParser.ExpressionContext expression : ctx.expressionList().expression()) {
            values.add(expression.getText());
        }
        return "{" + String.join(",", values) + "}";
    }

    private void addScalarSubquerySourceColumns(StarRocksParser.QueryContext query, Set<SourceColumn> columns) {
        LineageResult subResult = lineageForQuery(query);
        int before = columns.size();
        for (ColumnLineage lineage : subResult.getColumnLineage()) {
            for (ColumnRef source : lineage.getSources()) {
                if (source.getTable() != null) {
                    columns.add(SourceColumn.resolved(source));
                }
            }
        }
        if (columns.size() > before) {
            return;
        }
        for (ColumnRef source : scalarSubqueryProjectionRefs(query)) {
            if (source.getTable() != null) {
                columns.add(SourceColumn.resolved(source));
            }
        }
    }

    private List<ColumnRef> scalarSubqueryProjectionRefs(StarRocksParser.QueryContext query) {
        StarRocksLineageVisitor queryVisitor = subqueryVisitor(query);
        StarRocksParser.QuerySpecificationContext specification = topLevelQuerySpecification(query);
        if (specification == null || specification.selectClause() == null) {
            return new ArrayList<>();
        }
        List<ColumnRef> refs = new ArrayList<>();
        for (StarRocksParser.SelectItemContext item : specification.selectClause().selectItemList().selectItem()) {
            if (item instanceof StarRocksParser.SelectExpressionContext) {
                List<ColumnRef> itemRefs = queryVisitor.columnRefs(
                        queryVisitor.sourceColumns(((StarRocksParser.SelectExpressionContext) item).expression()),
                        new LinkedHashSet<>());
                if (itemRefs != null) {
                    refs.addAll(itemRefs);
                }
            }
        }
        return refs;
    }

    private void collectSourceColumns(ParseTree tree, Set<SourceColumn> columns) {
        if (tree == null) {
            return;
        }
        if (tree instanceof StarRocksParser.TypedStringLiteralContext) {
            return;
        }
        if (tree instanceof StarRocksParser.DefaultLiteralContext) {
            return;
        }
        if (tree instanceof StarRocksParser.LambdaExpressionContext) {
            StarRocksParser.LambdaExpressionContext lambda = (StarRocksParser.LambdaExpressionContext) tree;
            Set<String> parameters = new LinkedHashSet<>();
            parameters.add(cleanIdentifier(lambda.identifier()).toLowerCase(Locale.ROOT));
            collectLambdaBody(lambda.expression(), parameters, columns);
            return;
        }
        if (tree instanceof StarRocksParser.LambdaExpressionListContext) {
            StarRocksParser.LambdaExpressionListContext lambda = (StarRocksParser.LambdaExpressionListContext) tree;
            Set<String> parameters = new LinkedHashSet<>();
            for (StarRocksParser.IdentifierContext identifier : lambda.identifierList().identifier()) {
                parameters.add(cleanIdentifier(identifier).toLowerCase(Locale.ROOT));
            }
            collectLambdaBody(lambda.expression(), parameters, columns);
            return;
        }
        if (tree instanceof StarRocksParser.FunctionCallContext) {
            StarRocksParser.FunctionCallContext function = (StarRocksParser.FunctionCallContext) tree;
            if (isFunction(function, "dict_mapping")) {
                collectDictMappingSourceColumns(function, columns);
                return;
            }
        }
        if (tree instanceof StarRocksParser.JsonArrowColumnContext) {
            StarRocksParser.JsonArrowColumnContext arrow = (StarRocksParser.JsonArrowColumnContext) tree;
            String columnName = cleanIdentifier(arrow.identifier());
            if (!isLambdaParameter(columnName) && !isConstantLambdaArgument(arrow)) {
                columns.add(new SourceColumn(null, columnName));
            }
            return;
        }
        if (tree instanceof StarRocksParser.ColumnReferenceContext) {
            StarRocksParser.ColumnReferenceContext colRef = (StarRocksParser.ColumnReferenceContext) tree;
            int tokenType = colRef.identifier().getStart().getType();
            if (tokenType == StarRocksParser.DEFAULT || tokenType == StarRocksParser.NULL
                    || tokenType == StarRocksParser.TRUE || tokenType == StarRocksParser.FALSE) {
                return;
            }
            String columnName = cleanIdentifier(colRef.identifier());
            if (!isLambdaParameter(columnName)) {
                columns.add(new SourceColumn(null, columnName));
            }
            return;
        }
        if (tree instanceof StarRocksParser.DereferenceContext) {
            StarRocksParser.DereferenceContext deref = (StarRocksParser.DereferenceContext) tree;
            List<String> parts = collectDereferenceParts(deref);
            if (parts.size() >= 2 && !isLambdaParameter(parts.get(0))) {
                String qualifier = parts.size() == 2 ? parts.get(0)
                        : qualifiedTableKey(parts.subList(0, parts.size() - 1));
                String name = parts.get(parts.size() - 1);
                columns.add(new SourceColumn(qualifier, name));
            } else if (parts.isEmpty()) {
                collectSourceColumns(deref.primaryExpression(), columns);
            }
            return;
        }
        if (tree instanceof StarRocksParser.ScalarSubqueryContext) {
            StarRocksParser.ScalarSubqueryContext subquery = (StarRocksParser.ScalarSubqueryContext) tree;
            addScalarSubquerySourceColumns(subquery.query(), columns);
            return;
        }
        if (tree instanceof StarRocksParser.ExistsExprContext) {
            StarRocksParser.ExistsExprContext exists = (StarRocksParser.ExistsExprContext) tree;
            LineageResult subResult = lineageForQuery(exists.query());
            for (io.github.linesql.core.model.ColumnUsage usage : subResult.getColumnUsages()) {
                if (usage.getColumn() != null && usage.getColumn().getTable() != null) {
                    columns.add(SourceColumn.resolved(usage.getColumn()));
                }
            }
            return;
        }
        if (tree instanceof StarRocksParser.PredicateContext) {
            StarRocksParser.PredicateContext predicate = (StarRocksParser.PredicateContext) tree;
            if (predicate.query() != null) {
                LineageResult subResult = lineageForQuery(predicate.query());
                for (io.github.linesql.core.model.ColumnUsage usage : subResult.getColumnUsages()) {
                    if (usage.getColumn() != null && usage.getColumn().getTable() != null) {
                        columns.add(SourceColumn.resolved(usage.getColumn()));
                    }
                }
                for (int i = 0; i < tree.getChildCount(); i++) {
                    ParseTree child = tree.getChild(i);
                    if (child != predicate.query()) {
                        collectSourceColumns(child, columns);
                    }
                }
                for (ColumnRef source : scalarSubqueryProjectionRefs(predicate.query())) {
                    if (source.getTable() != null) {
                        columns.add(SourceColumn.resolved(source));
                    }
                }
                return;
            }
        }
        for (int i = 0; i < tree.getChildCount(); i++) {
            collectSourceColumns(tree.getChild(i), columns);
        }
    }

    private void collectDictMappingSourceColumns(StarRocksParser.FunctionCallContext ctx, Set<SourceColumn> columns) {
        List<StarRocksParser.ExpressionContext> args = ctx.expressionList().expression();
        if (args.isEmpty()) {
            return;
        }
        TableRef dictionaryTable = tableRefFromLiteral(args.get(0).getText());
        if (dictionaryTable != null) {
            inputTables.add(dictionaryTable);
            result.setInputTables(new ArrayList<>(inputTables));
        }
        for (int i = 1; i < args.size(); i++) {
            StarRocksParser.ExpressionContext arg = args.get(i);
            String text = arg.getText();
            String literal = stringLiteralValue(text);
            if (dictionaryTable != null && i > 1 && literal != null && !literal.isEmpty()) {
                columns.add(SourceColumn.resolved(new ColumnRef(dictionaryTable, literal)));
            } else if (isScalarLiteralArgument(text)) {
                continue;
            } else {
                collectSourceColumns(arg, columns);
            }
        }
    }

    private static boolean isFunction(StarRocksParser.FunctionCallContext ctx, String name) {
        return ctx.functionName().getText().equalsIgnoreCase(name);
    }

    private static boolean isScalarLiteralArgument(String text) {
        String value = text.trim();
        if (value.equalsIgnoreCase("true") || value.equalsIgnoreCase("false") || value.equalsIgnoreCase("null")) {
            return true;
        }
        return value.matches("[+-]?\\d+(\\.\\d+)?");
    }

    private boolean isConstantLambdaArgument(StarRocksParser.JsonArrowColumnContext arrow) {
        ParseTree value = arrow.getParent();
        ParseTree predicate = value.getParent();
        ParseTree expression = predicate.getParent();
        if (!(value instanceof StarRocksParser.ValueExpressionDefaultContext)
                || !(predicate instanceof StarRocksParser.PredicatedExprContext)
                || ((StarRocksParser.PredicatedExprContext) predicate).predicate() != null
                || !(expression instanceof StarRocksParser.ExpressionContext)
                || !(expression.getParent() instanceof StarRocksParser.ExpressionListContext)
                || !(expression.getParent().getParent() instanceof StarRocksParser.FunctionCallContext)) {
            return false;
        }
        StarRocksParser.FunctionCallContext call =
                (StarRocksParser.FunctionCallContext) expression.getParent().getParent();
        // StarRocks accepts a single-parameter lambda with a string body in ARRAY_MAP.
        List<StarRocksParser.ExpressionContext> args = call.expressionList().expression();
        return (isFunction(call, "array_map") || isFunction(call, "transform"))
                && args.size() > 1 && (args.get(0) == expression || args.get(args.size() - 1) == expression)
                && args.stream().noneMatch(arg -> arg != expression && isLambdaArgument(arg));
    }

    private boolean isLambdaArgument(StarRocksParser.ExpressionContext expression) {
        ParseTree tree = expression;
        while (tree.getChildCount() == 1) {
            tree = tree.getChild(0);
        }
        return tree instanceof StarRocksParser.LambdaExpressionContext
                || tree instanceof StarRocksParser.LambdaExpressionListContext;
    }

    private void collectLambdaBody(ParseTree body, Set<String> parameters, Set<SourceColumn> columns) {
        lambdaParameterScopes.push(parameters);
        try {
            collectSourceColumns(body, columns);
        } finally {
            lambdaParameterScopes.pop();
        }
    }

    private boolean isLambdaParameter(String columnName) {
        String normalized = columnName.toLowerCase(Locale.ROOT);
        for (Set<String> scope : lambdaParameterScopes) {
            if (scope.contains(normalized)) {
                return true;
            }
        }
        return false;
    }

    private List<String> collectDereferenceParts(StarRocksParser.DereferenceContext ctx) {
        List<String> parts = new ArrayList<>();
        if (collectPrimaryParts(ctx.primaryExpression(), parts)) {
            parts.add(cleanIdentifier(ctx.identifier()));
        }
        return parts;
    }

    private boolean collectPrimaryParts(ParseTree tree, List<String> parts) {
        if (tree instanceof StarRocksParser.DereferenceContext) {
            StarRocksParser.DereferenceContext deref = (StarRocksParser.DereferenceContext) tree;
            if (!collectPrimaryParts(deref.primaryExpression(), parts)) {
                return false;
            }
            parts.add(cleanIdentifier(deref.identifier()));
            return true;
        }
        if (tree instanceof StarRocksParser.ColumnReferenceContext) {
            StarRocksParser.ColumnReferenceContext colRef = (StarRocksParser.ColumnReferenceContext) tree;
            parts.add(cleanIdentifier(colRef.identifier()));
            return true;
        }
        return false;
    }

    // ============ Utility ============

    private TableRef tableInSourceNamespace(TableRef source, StarRocksParser.MultipartIdentifierContext name) {
        return name.identifier().size() == 1
                ? new TableRef(source.getCatalog(), source.getSchema(), cleanIdentifier(name.identifier(0)))
                : tableRef(name);
    }

    private TableRef tableRef(StarRocksParser.MultipartIdentifierContext ctx) {
        List<String> parts = identifierParts(ctx);
        if (parts.size() == 1 && context != null
                && (context.getDefaultSchema() != null || context.getDefaultCatalog() != null)) {
            return new TableRef(context.getDefaultCatalog(), context.getDefaultSchema(), parts.get(0));
        }
        if (parts.size() == 2 && context != null && context.getDefaultCatalog() != null) {
            return new TableRef(context.getDefaultCatalog(), parts.get(0), parts.get(1));
        }
        return LineageModelUtils.tableRefFromParts(parts);
    }

    private TableRef routineLoadTargetTable(StarRocksParser.MultipartIdentifierContext job,
                                            StarRocksParser.MultipartIdentifierContext target) {
        List<String> targetParts = identifierParts(target);
        if (targetParts.size() != 1) {
            return tableRef(target);
        }
        List<String> jobParts = identifierParts(job);
        if (jobParts.size() >= 2) {
            String catalog = jobParts.size() >= 3 ? jobParts.get(jobParts.size() - 3)
                    : (context == null ? null : context.getDefaultCatalog());
            return new TableRef(catalog, jobParts.get(jobParts.size() - 2), targetParts.get(0));
        }
        return tableRef(target);
    }

    private TableRef showMetadataTable(StarRocksParser.ShowStatementContext ctx) {
        TableRef table = tableRef(ctx.multipartIdentifier());
        if (ctx.INDEX() == null
                && ctx.INDEXES() == null
                && ctx.KEY() == null
                && ctx.KEYS() == null
                && ctx.COLUMNS() == null) {
            return table;
        }
        List<String> parts = identifierParts(ctx.multipartIdentifier());
        if (parts.size() != 1 || ctx.identifier() == null) {
            return table;
        }
        String schema = cleanIdentifier(ctx.identifier());
        String catalog = context == null ? null : context.getDefaultCatalog();
        return new TableRef(catalog, schema, parts.get(0));
    }

    private TableRef showProcMetadataRef(String text) {
        String path = stringLiteralValue(text);
        if (path == null) {
            return null;
        }
        String normalized = path.trim();
        if (!normalized.startsWith("/dbs/")) {
            return null;
        }
        List<String> parts = new ArrayList<>();
        for (String part : normalized.substring("/dbs/".length()).split("/")) {
            if (!part.trim().isEmpty()) {
                parts.add(cleanIdentifier(part.trim()));
            }
        }
        if (parts.isEmpty()) {
            return null;
        }
        String catalog = context == null ? null : context.getDefaultCatalog();
        if (parts.size() == 1) {
            return new TableRef(catalog, null, parts.get(0));
        }
        return new TableRef(catalog, parts.get(0), parts.get(1));
    }

    private static String relationKey(TableRef table) {
        List<String> parts = new ArrayList<>();
        if (table.getCatalog() != null) {
            parts.add(table.getCatalog());
        }
        if (table.getSchema() != null) {
            parts.add(table.getSchema());
        }
        parts.add(table.getName());
        return String.join(".", parts).toLowerCase(Locale.ROOT);
    }

    private static List<String> identifierParts(StarRocksParser.MultipartIdentifierContext ctx) {
        List<String> parts = new ArrayList<>();
        for (StarRocksParser.IdentifierContext id : ctx.identifier()) {
            parts.add(cleanIdentifier(id));
        }
        return parts;
    }

    private static String qualifiedName(StarRocksParser.QualifiedNameContext ctx) {
        List<String> parts = new ArrayList<>();
        for (StarRocksParser.IdentifierContext id : ctx.identifier()) {
            parts.add(cleanIdentifier(id));
        }
        return parts.size() == 1 ? parts.get(0) : qualifiedTableKey(parts);
    }

    private static TableRef tableRefFromLiteral(String text) {
        String literal = stringLiteralValue(text);
        if (literal == null || literal.trim().isEmpty()) {
            return null;
        }
        List<String> parts = new ArrayList<>();
        for (String part : literal.split("\\.")) {
            if (!part.trim().isEmpty()) {
                parts.add(cleanIdentifier(part.trim()));
            }
        }
        return parts.isEmpty() ? null : LineageModelUtils.tableRefFromParts(parts);
    }

    private static String stringLiteralValue(String text) {
        String value = text.trim();
        if (value.length() < 2) {
            return null;
        }
        char quote = value.charAt(0);
        if ((quote != '\'' && quote != '"') || value.charAt(value.length() - 1) != quote) {
            return null;
        }
        String body = value.substring(1, value.length() - 1);
        String doubled = String.valueOf(quote) + quote;
        return body.replace(doubled, String.valueOf(quote));
    }

    private static String cleanPropertyValue(String text) {
        String literal = stringLiteralValue(text);
        return literal == null ? cleanIdentifier(text) : literal;
    }

    private static String tableAlias(StarRocksParser.TableAliasContext ctx) {
        if (ctx == null || ctx.strictIdentifier() == null) {
            return null;
        }
        return cleanIdentifier(ctx.strictIdentifier().getText());
    }

    private static List<String> tableAliasColumns(StarRocksParser.TableAliasContext ctx) {
        if (ctx == null || ctx.identifierList() == null) {
            return Collections.emptyList();
        }
        List<String> aliases = new ArrayList<>();
        for (StarRocksParser.IdentifierContext id : ctx.identifierList().identifier()) {
            aliases.add(cleanIdentifier(id));
        }
        return aliases;
    }

    private static List<String> cteColumnAliases(StarRocksParser.NamedQueryContext ctx) {
        List<String> aliases = new ArrayList<>();
        if (ctx.columnAliases != null) {
            for (StarRocksParser.IdentifierContext id : ctx.columnAliases.identifier()) {
                aliases.add(cleanIdentifier(id));
            }
        }
        return aliases;
    }

    private static List<String> identifierNames(StarRocksParser.IdentifierListContext ctx) {
        List<String> names = new ArrayList<>();
        for (StarRocksParser.IdentifierContext id : ctx.identifier()) {
            names.add(cleanIdentifier(id));
        }
        return names;
    }

    private static List<String> ctasElementNames(StarRocksParser.CtasElementListContext ctx) {
        List<String> names = new ArrayList<>();
        for (StarRocksParser.CtasElementContext element : ctx.ctasElement()) {
            if (element.identifier() != null) {
                names.add(cleanIdentifier(element.identifier()));
            }
        }
        return names;
    }

    private static String cleanIdentifier(StarRocksParser.IdentifierContext ctx) {
        return cleanIdentifier(ctx.getText());
    }

    private static String cleanIdentifier(String text) {
        String value = text.trim();
        if (value.length() >= 2 && value.startsWith("`") && value.endsWith("`")) {
            return value.substring(1, value.length() - 1).replace("``", "`");
        }
        return value;
    }

    private static class Projection {
        final List<SourceColumn> sourceColumns;
        final String targetColumn;
        final String expression;
        final boolean wildcard;
        final Set<String> excludedColumns;
        boolean incompleteExpression;
        final int ordinal;

        Projection(List<SourceColumn> sourceColumns, String targetColumn, String expression) {
            this(sourceColumns, targetColumn, expression, -1);
        }

        Projection(List<SourceColumn> sourceColumns, String targetColumn, String expression, int ordinal) {
            this(sourceColumns, targetColumn, expression, false, Collections.emptySet(), ordinal);
        }

        Projection(List<SourceColumn> sourceColumns, String targetColumn, String expression, boolean wildcard) {
            this(sourceColumns, targetColumn, expression, wildcard, Collections.emptySet(), -1);
        }

        Projection(
                List<SourceColumn> sourceColumns,
                String targetColumn,
                String expression,
                boolean wildcard,
                Set<String> excludedColumns,
                int ordinal) {
            this.sourceColumns = sourceColumns;
            this.targetColumn = targetColumn;
            this.expression = expression;
            this.wildcard = wildcard;
            this.excludedColumns = excludedColumns;
            this.ordinal = ordinal;
        }
    }

    private static class PendingColumnUsage {
        final ColumnUsageType type;
        final List<SourceColumn> sourceColumns;

        PendingColumnUsage(ColumnUsageType type, List<SourceColumn> sourceColumns) {
            this.type = type;
            this.sourceColumns = sourceColumns;
        }
    }

    static class SourceColumn {
        final ColumnRef resolvedRef;
        final String qualifier;
        final String name;

        SourceColumn(String qualifier, String name) {
            this(null, qualifier, name);
        }

        private SourceColumn(ColumnRef resolvedRef, String qualifier, String name) {
            this.resolvedRef = resolvedRef;
            this.qualifier = qualifier;
            this.name = name;
        }

        static SourceColumn resolved(ColumnRef ref) {
            return new SourceColumn(ref, null, ref.getName());
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) {
                return true;
            }
            if (!(other instanceof SourceColumn)) {
                return false;
            }
            SourceColumn that = (SourceColumn) other;
            return java.util.Objects.equals(resolvedRef, that.resolvedRef)
                    && java.util.Objects.equals(qualifier, that.qualifier)
                    && java.util.Objects.equals(name, that.name);
        }

        @Override
        public int hashCode() {
            return java.util.Objects.hash(resolvedRef, qualifier, name);
        }
    }

    private final class JoinOutputScope {
        private final Map<String, TableRef> tables;
        private final Map<String, String> aliases;
        private final Set<String> references;
        private final List<VisibleRelation> relations;
        private final Map<String, List<ColumnRef>> pivotColumns;
        private final int relationCount;
        private final boolean nonConcatenating = hasNonConcatenatingProjection;
        private final boolean restricted = hasRestrictedRelationOutput;

        private JoinOutputScope() {
            tables = new LinkedHashMap<>(tableAliases);
            aliases = new LinkedHashMap<>(derivedAliases);
            references = new LinkedHashSet<>(derivedReferences);
            relations = new ArrayList<>(visibleRelations);
            pivotColumns = new LinkedHashMap<>(pivotColumnLineage);
            relationCount = visibleRelationCount;
        }

        private JoinOutputScope(JoinOutputScope enclosing, JoinOutputScope left) {
            tables = retainedRightBindings(enclosing.tables, left.tables, tableAliases);
            aliases = retainedRightBindings(enclosing.aliases, left.aliases, derivedAliases);
            pivotColumns = retainedRightBindings(enclosing.pivotColumns, left.pivotColumns, pivotColumnLineage);
            references = new LinkedHashSet<>(enclosing.references);
            relations = new ArrayList<>(enclosing.relations);
            List<VisibleRelation> rightRelations = visibleRelations.subList(left.relations.size(), visibleRelations.size());
            for (VisibleRelation relation : rightRelations) {
                if (relation.derivedName != null) {
                    references.add(relation.derivedName);
                    aliases.putIfAbsent(relation.derivedName, relation.derivedName);
                }
            }
            relations.addAll(rightRelations);
            relationCount = enclosing.relationCount + visibleRelationCount - left.relationCount;
        }

        private void restoreFlags() {
            hasNonConcatenatingProjection = nonConcatenating;
            hasRestrictedRelationOutput = restricted;
        }

        private void restore() {
            tableAliases.keySet().stream().filter(name -> !tables.containsKey(name)).forEach(hiddenJoinAliases::add);
            derivedAliases.keySet().stream().filter(name -> !aliases.containsKey(name)).forEach(hiddenJoinAliases::add);
            tableAliases.clear();
            tableAliases.putAll(tables);
            derivedAliases.clear();
            derivedAliases.putAll(aliases);
            derivedReferences.clear();
            derivedReferences.addAll(references);
            visibleRelations.clear();
            visibleRelations.addAll(relations);
            pivotColumnLineage.clear();
            pivotColumnLineage.putAll(pivotColumns);
            visibleRelationCount = relationCount;
            restoreFlags();
        }
    }

    private static <T> Map<String, T> retainedRightBindings(Map<String, T> enclosing, Map<String, T> left,
                                                            Map<String, T> current) {
        Map<String, T> retained = new LinkedHashMap<>(enclosing);
        current.forEach((name, binding) -> {
            if (left.get(name) != binding) {
                retained.put(name, binding);
            }
        });
        return retained;
    }

    private static class VisibleRelation {
        final TableRef table;
        final String derivedName;
        final Set<String> pivotInputColumns;
        final boolean knownPivotMeasures;

        private VisibleRelation(TableRef table, String derivedName) {
            this(table, derivedName, Collections.emptySet(), false);
        }

        private VisibleRelation(TableRef table, String derivedName, Set<String> pivotInputColumns,
                                boolean knownPivotMeasures) {
            this.table = table;
            this.derivedName = derivedName;
            this.pivotInputColumns = pivotInputColumns;
            this.knownPivotMeasures = knownPivotMeasures;
        }

        static VisibleRelation table(TableRef table) {
            return new VisibleRelation(table, null);
        }

        static VisibleRelation derived(String derivedName) {
            return new VisibleRelation(null, derivedName);
        }
    }
}
