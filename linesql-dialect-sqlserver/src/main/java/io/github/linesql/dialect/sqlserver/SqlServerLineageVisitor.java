package io.github.linesql.dialect.sqlserver;

import io.github.linesql.core.model.ColumnLineage;
import io.github.linesql.core.model.ColumnRef;
import io.github.linesql.core.model.ColumnSources;
import io.github.linesql.core.model.ColumnUsage;
import io.github.linesql.core.model.ColumnUsageType;
import io.github.linesql.core.model.Diagnostic;
import io.github.linesql.core.model.DiagnosticSeverity;
import io.github.linesql.core.model.LineageResult;
import io.github.linesql.core.model.ParseContext;
import io.github.linesql.core.model.ParseOptions;
import io.github.linesql.core.model.StatementType;
import io.github.linesql.core.model.TableRef;
import io.github.linesql.core.util.LineageModelUtils;
import io.github.linesql.dialect.sqlserver.antlr.SqlServerLineageLexer;
import io.github.linesql.dialect.sqlserver.antlr.SqlServerParser;
import io.github.linesql.dialect.sqlserver.antlr.SqlServerParserBaseVisitor;
import org.antlr.v4.runtime.CharStreams;
import org.antlr.v4.runtime.ParserRuleContext;
import org.antlr.v4.runtime.Token;
import org.antlr.v4.runtime.misc.Interval;
import org.antlr.v4.runtime.tree.ParseTree;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

class SqlServerLineageVisitor extends SqlServerParserBaseVisitor<Void> {
    private static final String ROUTINE_QUOTED_IDENTIFIER = "(?:\\[(?:\\]\\]|[^\\]])+\\]|\"(?:\"\"|[^\"])+\")";
    private static final String ROUTINE_IDENTIFIER_PART = "(?:" + ROUTINE_QUOTED_IDENTIFIER + "|[A-Za-z_#@][A-Za-z0-9_@$#]*)";
    private static final Pattern ROUTINE_IDENTIFIER_PART_PATTERN = Pattern.compile(ROUTINE_IDENTIFIER_PART);
    private static final String ROUTINE_IDENTIFIER = ROUTINE_IDENTIFIER_PART
            + "(?:\\s*\\.\\s*" + ROUTINE_IDENTIFIER_PART + "){0,3}";
    private static final Pattern ROUTINE_INPUT_TABLE_PATTERN = Pattern.compile(
            "(?i)" + ROUTINE_QUOTED_IDENTIFIER + "|\\b(?:FROM|JOIN|USING)\\s+(" + ROUTINE_IDENTIFIER + ")");
    private static final Pattern ROUTINE_INSERT_TARGET_PATTERN = Pattern.compile(
            "(?i)" + ROUTINE_QUOTED_IDENTIFIER + "|\\bINSERT\\s+(?:INTO\\s+)?(" + ROUTINE_IDENTIFIER + ")");
    private static final Pattern ROUTINE_UPDATE_TARGET_PATTERN = Pattern.compile(
            "(?i)" + ROUTINE_QUOTED_IDENTIFIER + "|\\bUPDATE\\s+(" + ROUTINE_IDENTIFIER + ")");
    private static final Pattern ROUTINE_DELETE_TARGET_PATTERN = Pattern.compile(
            "(?i)" + ROUTINE_QUOTED_IDENTIFIER + "|\\bDELETE\\s+FROM\\s+(" + ROUTINE_IDENTIFIER + ")");
    private static final Pattern ROUTINE_MERGE_TARGET_PATTERN = Pattern.compile(
            "(?i)" + ROUTINE_QUOTED_IDENTIFIER + "|\\bMERGE\\s+(?:INTO\\s+)?(" + ROUTINE_IDENTIFIER + ")");
    private static final Set<String> METADATA_EXEC_ROUTINES = new LinkedHashSet<>();
    private static final Pattern DBCC_TABLE_STRING_ARGUMENT_PATTERN = Pattern.compile(
            "(?i)\\bDBCC\\s+(?:CHECKIDENT|SHOW_STATISTICS)\\s*\\(\\s*'([^']+)'");

    static {
        Collections.addAll(METADATA_EXEC_ROUTINES,
                "sp_help",
                "sp_helptext",
                "sp_columns",
                "sp_tables",
                "sp_spaceused",
                "sp_helpindex",
                "sp_helpconstraint",
                "sp_helpdb",
                "sp_helpserver",
                "sp_who",
                "sp_describe_first_result_set");
    }

    private final LineageResult result;
    private final Set<ParseTree> incompleteScalarExpressions = new LinkedHashSet<>();
    private boolean preserveDerivedPositions;
    private final List<SourceColumn> referenceCandidates = new ArrayList<>();
    private final List<String> outputColumnNames = new ArrayList<>();
    private final ParseContext context;
    private final Set<TableRef> inputTables = new LinkedHashSet<>();
    private final Set<TableRef> outputTables = new LinkedHashSet<>();
    private final Map<String, TableRef> tableAliases = new LinkedHashMap<>();
    private final Set<String> cteNames = new LinkedHashSet<>();
    private final Set<String> xmlNodeRelations = new LinkedHashSet<>();
    private final Set<String> documentTableRelations = new LinkedHashSet<>();
    private final Map<String, Map<String, List<ColumnRef>>> derivedColumnLineage = new LinkedHashMap<>();
    private final Set<Map<String, List<ColumnRef>>> knownDerivedOutputs =
            Collections.newSetFromMap(new IdentityHashMap<>());
    private final Map<String, String> derivedAliases = new LinkedHashMap<>();
    private final Set<String> derivedReferences = new LinkedHashSet<>();
    private final Map<SqlServerParser.QueryContext, LineageResult> subqueryResults = new IdentityHashMap<>();
    private boolean correlatedScope;
    private final List<Projection> projections = new ArrayList<>();
    private final List<String> insertTargetColumns = new ArrayList<>();
    private final List<VisibleRelation> visibleRelations = new ArrayList<>();
    private final List<PendingColumnUsage> pendingColumnUsages = new ArrayList<>();
    private final List<Set<String>> mergeUpdateColumns = new ArrayList<>();
    private boolean outputHasInsertedRows = true;
    private boolean outputHasDeletedRows = true;
    private TableRef currentDmlTarget;
    private int visibleRelationCount;
    private boolean hasTransformedJoinInput;
    private boolean suppressColumnLineage;
    private SqlServerParser.SelectClauseContext setBranchSelect;
    private SqlServerParser.SelectClauseContext positionalInsertSelect;
    private LineageResult executedSelect;

    SqlServerLineageVisitor(LineageResult result, ParseContext context) {
        this.result = result;
        this.context = context;
    }

    void setExecutedSelect(LineageResult executedSelect) {
        this.executedSelect = executedSelect;
    }

    void visitExecutedSelect(SqlServerParser.StatementDefaultContext statement, int targetWidth) {
        SqlServerParser.QueryContext query = statement.query();
        SqlServerParser.QueryTermContext term = query.queryTerm();
        SqlServerParser.SelectClauseContext select = explicitBranchSelect(term);
        if (select != null && select.selectItemList().selectItem().stream()
                .map(item -> ((SqlServerParser.SelectExpressionContext) item).expression().getText())
                .anyMatch(SqlServerLineageVisitor::isVariableAssignmentExpression)) {
            return;
        }
        boolean explicitMapping = query.queryOrganization().forOutputClause() == null
                && targetWidth > 0 && explicitOutputWidth(term) == targetWidth;
        if (explicitMapping) {
            setBranchSelect = select;
        }
        visit(statement);
        finalizeResult();
        if (!explicitMapping || result.getColumnLineage().size() != targetWidth) {
            result.setColumnLineage(Collections.emptyList());
        }
    }

    @Override
    public Void visitStatementDefault(SqlServerParser.StatementDefaultContext ctx) {
        result.setStatementType(StatementType.SELECT);
        return visitChildren(ctx);
    }

    @Override
    public Void visitInsertStmt(SqlServerParser.InsertStmtContext ctx) {
        result.setStatementType(StatementType.INSERT);
        return visitChildren(ctx);
    }

    @Override
    public Void visitInsertStatement(SqlServerParser.InsertStatementContext ctx) {
        if (ctx.ctes() != null) {
            visit(ctx.ctes());
        }
        TableRef target = tableRef(ctx.multipartIdentifier());
        outputTables.add(target);
        addOutputIntoTable(ctx.outputClause());
        if (ctx.columnList != null) {
            for (SqlServerParser.IdentifierContext id : ctx.columnList.identifier()) {
                insertTargetColumns.add(cleanIdentifier(id));
            }
        }
        if (ctx.query() != null) {
            positionalInsertSelect = insertTargetColumns.isEmpty()
                    ? null : explicitBranchSelect(ctx.query().queryTerm());
            try {
                visit(ctx.query());
            } finally {
                positionalInsertSelect = null;
            }
            refreshColumnLineage();
            retargetColumnLineage(target);
        } else if (executedSelect != null) {
            inputTables.addAll(executedSelect.getInputTables());
            for (ColumnUsage usage : executedSelect.getColumnUsages()) {
                LineageModelUtils.addColumnUsages(result, usage.getType(), Collections.singletonList(usage.getColumn()));
            }
            result.setColumnLineage(LineageModelUtils.retargetColumnLineage(
                    executedSelect.getColumnLineage(), target, insertTargetColumns));
            suppressColumnLineage = true;
        } else {
            result.setColumnLineage(readInsertValues(ctx.valuesClause(), target));
            suppressColumnLineage = true;
        }
        List<ColumnLineage> lineages = new ArrayList<>(result.getColumnLineage());
        appendOutputResultLineage(ctx.outputClause(), target, lineages);
        result.setColumnLineage(lineages);
        result.setInputTables(new ArrayList<>(inputTables));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitBulkInsertStmt(SqlServerParser.BulkInsertStmtContext ctx) {
        result.setStatementType(StatementType.LOAD_DATA);
        return visitChildren(ctx);
    }

    @Override
    public Void visitBulkInsertStatement(SqlServerParser.BulkInsertStatementContext ctx) {
        outputTables.add(tableRef(ctx.multipartIdentifier()));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitUpdateStmt(SqlServerParser.UpdateStmtContext ctx) {
        result.setStatementType(StatementType.UPDATE);
        return visitChildren(ctx);
    }

    @Override
    public Void visitUpdateStatement(SqlServerParser.UpdateStatementContext ctx) {
        if (ctx.ctes() != null) {
            visit(ctx.ctes());
        }
        TableRef declaredTarget = tableRef(ctx.multipartIdentifier());
        TableRef target = declaredTarget;
        inputTables.add(declaredTarget);
        tableAliases.put(declaredTarget.getName().toLowerCase(Locale.ROOT), declaredTarget);
        String alias = tableAlias(ctx.tableAlias());
        if (alias != null) {
            tableAliases.put(alias.toLowerCase(Locale.ROOT), declaredTarget);
        } else {
            bindQualifiedTable(declaredTarget);
        }

        // Visit FROM clause if present (SQL Server UPDATE ... FROM syntax)
        if (ctx.fromClause() != null) {
            visitRelationListForInputs(ctx.fromClause().relationList());
            target = resolveDmlTarget(ctx.multipartIdentifier(), declaredTarget);
            if (!target.equals(declaredTarget)) {
                inputTables.remove(declaredTarget);
            }
        }
        currentDmlTarget = target;
        inputTables.add(target);
        outputTables.add(target);
        addOutputIntoTable(ctx.outputClause());
        tableAliases.put(target.getName().toLowerCase(Locale.ROOT), target);
        if (alias != null) {
            tableAliases.put(alias.toLowerCase(Locale.ROOT), target);
        }

        if (ctx.whereClause() != null) {
            addColumnUsages(ColumnUsageType.WHERE, sourceColumns(ctx.whereClause().expression()));
            collectSubqueryInputs(ctx.whereClause());
        }
        List<ColumnLineage> lineages = readAssignments(ctx.assignmentList(), target);
        appendOutputResultLineage(ctx.outputClause(), target, lineages);
        result.setColumnLineage(lineages);

        result.setInputTables(new ArrayList<>(inputTables));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    private TableRef resolveDmlTarget(SqlServerParser.MultipartIdentifierContext name, TableRef declared) {
        if (name.identifier().size() != 1) {
            return declared;
        }
        return tableAliases.getOrDefault(declared.getName().toLowerCase(Locale.ROOT), declared);
    }

    @Override
    public Void visitDeleteStmt(SqlServerParser.DeleteStmtContext ctx) {
        result.setStatementType(StatementType.DELETE);
        return visitChildren(ctx);
    }

    @Override
    public Void visitDeleteSimple(SqlServerParser.DeleteSimpleContext ctx) {
        if (ctx.ctes() != null) {
            visit(ctx.ctes());
        }
        TableRef target = tableRef(ctx.multipartIdentifier());
        currentDmlTarget = target;
        inputTables.add(target);
        outputTables.add(target);
        addOutputIntoTable(ctx.outputClause());
        tableAliases.put(target.getName().toLowerCase(Locale.ROOT), target);
        String alias = tableAlias(ctx.tableAlias());
        if (alias != null) {
            tableAliases.put(alias.toLowerCase(Locale.ROOT), target);
        }
        if (ctx.whereClause() != null) {
            addColumnUsages(ColumnUsageType.WHERE, sourceColumns(ctx.whereClause().expression()));
            collectSubqueryInputs(ctx.whereClause());
        }
        List<ColumnLineage> lineages = new ArrayList<>();
        appendOutputResultLineage(ctx.outputClause(), target, lineages);
        result.setColumnLineage(lineages);
        result.setInputTables(new ArrayList<>(inputTables));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitDeleteFromJoin(SqlServerParser.DeleteFromJoinContext ctx) {
        if (ctx.ctes() != null) {
            visit(ctx.ctes());
        }
        SqlServerParser.MultipartIdentifierContext name = ctx.multipartIdentifier();
        visitRelationListForInputs(ctx.relationList());
        TableRef target = resolveDmlTarget(name, tableRef(name));
        inputTables.add(target);
        outputTables.add(target);
        bindQualifiedTable(target);
        addOutputIntoTable(ctx.outputClause());
        if (ctx.whereClause() != null) {
            addColumnUsages(ColumnUsageType.WHERE, sourceColumns(ctx.whereClause().expression()));
        }
        List<ColumnLineage> lineages = new ArrayList<>();
        appendOutputResultLineage(ctx.outputClause(), target, lineages);
        result.setColumnLineage(lineages);
        result.setInputTables(new ArrayList<>(inputTables));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitMergeStmt(SqlServerParser.MergeStmtContext ctx) {
        result.setStatementType(StatementType.MERGE);
        return visitChildren(ctx);
    }

    @Override
    public Void visitMergeStatement(SqlServerParser.MergeStatementContext ctx) {
        if (ctx.ctes() != null) {
            visit(ctx.ctes());
        }
        TableRef target = tableRef(ctx.multipartIdentifier());
        inputTables.add(target);
        outputTables.add(target);
        tableAliases.put(target.getName().toLowerCase(Locale.ROOT), target);
        String targetAlias = tableAlias(ctx.tableAlias());
        if (targetAlias != null) {
            tableAliases.put(targetAlias.toLowerCase(Locale.ROOT), target);
        }

        visit(ctx.relation());

        addColumnUsages(ColumnUsageType.MERGE_ON, sourceColumns(ctx.expression()));

        List<ColumnLineage> lineages = new ArrayList<>();
        outputHasInsertedRows = false;
        outputHasDeletedRows = false;
        for (SqlServerParser.MergeClauseContext clause : ctx.mergeClause()) {
            if (clause.matchedCondition != null) {
                addColumnUsages(ColumnUsageType.MERGE_WHEN, sourceColumns(clause.matchedCondition));
            }
            if (clause.bySourceCondition != null) {
                addColumnUsages(ColumnUsageType.MERGE_WHEN, sourceColumns(clause.bySourceCondition));
            }
            if (clause.notMatchedCondition != null) {
                addColumnUsages(ColumnUsageType.MERGE_WHEN, sourceColumns(clause.notMatchedCondition));
            }
            if (clause.mergeMatchedAction() != null) {
                SqlServerParser.MergeMatchedActionContext action = clause.mergeMatchedAction();
                outputHasDeletedRows = true;
                if (action.assignmentList() != null) {
                    addMergeUpdateLineage(action.assignmentList(), target, lineages);
                }
                if (action.whereClause() != null) {
                    addColumnUsages(ColumnUsageType.MERGE_WHEN, sourceColumns(action.whereClause().expression()));
                }
            }
            if (clause.mergeNotMatchedAction() != null) {
                SqlServerParser.MergeNotMatchedActionContext action = clause.mergeNotMatchedAction();
                outputHasInsertedRows = true;
                lineages.addAll(readMergeInsertValues(action, target));
                if (action.whereClause() != null) {
                    addColumnUsages(ColumnUsageType.MERGE_WHEN, sourceColumns(action.whereClause().expression()));
                }
            }
            if (clause.mergeMatchedBySourceAction() != null) {
                SqlServerParser.MergeMatchedBySourceActionContext action = clause.mergeMatchedBySourceAction();
                outputHasDeletedRows = true;
                if (action.assignmentList() != null) {
                    addMergeUpdateLineage(action.assignmentList(), target, lineages);
                }
                if (action.whereClause() != null) {
                    addColumnUsages(ColumnUsageType.MERGE_WHEN, sourceColumns(action.whereClause().expression()));
                }
            }
        }
        addOutputIntoTable(ctx.outputClause());
        appendOutputResultLineage(ctx.outputClause(), target, lineages);
        result.setColumnLineage(lineages);
        result.setInputTables(new ArrayList<>(inputTables));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    private void addMergeUpdateLineage(SqlServerParser.AssignmentListContext assignments,
                                       TableRef target,
                                       List<ColumnLineage> lineages) {
        outputHasInsertedRows = true;
        List<ColumnLineage> branch = readAssignments(assignments, target);
        Set<String> updated = new LinkedHashSet<>();
        for (ColumnLineage lineage : branch) {
            updated.add(lineage.getTarget().getName().toLowerCase(Locale.ROOT));
        }
        mergeUpdateColumns.add(updated);
        lineages.addAll(branch);
    }

    @Override
    public Void visitCreateStatisticsStmt(SqlServerParser.CreateStatisticsStmtContext ctx) {
        result.setStatementType(StatementType.ALTER_TABLE);
        return visitChildren(ctx);
    }

    @Override
    public Void visitCreateStatisticsStatement(SqlServerParser.CreateStatisticsStatementContext ctx) {
        List<SqlServerParser.MultipartIdentifierContext> identifiers = ctx.multipartIdentifier();
        if (identifiers.size() > 1) {
            TableRef table = tableRef(identifiers.get(1));
            outputTables.add(table);
            currentDmlTarget = table;
            tableAliases.put(table.getName().toLowerCase(Locale.ROOT), table);
            addMetadataColumnUsages(table, ctx.identifierList());
            if (ctx.whereClause() != null) {
                addColumnUsages(ColumnUsageType.WHERE, sourceColumns(ctx.whereClause().expression()));
            }
        }
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitUpdateStatisticsStmt(SqlServerParser.UpdateStatisticsStmtContext ctx) {
        result.setStatementType(StatementType.READ_METADATA);
        return visitChildren(ctx);
    }

    @Override
    public Void visitUpdateStatisticsStatement(SqlServerParser.UpdateStatisticsStatementContext ctx) {
        inputTables.add(tableRef(ctx.tableName));
        result.setInputTables(new ArrayList<>(inputTables));
        return null;
    }

    @Override
    public Void visitDropStatisticsStmt(SqlServerParser.DropStatisticsStmtContext ctx) {
        result.setStatementType(StatementType.ALTER_TABLE);
        return visitChildren(ctx);
    }

    @Override
    public Void visitDropStatisticsStatement(SqlServerParser.DropStatisticsStatementContext ctx) {
        for (SqlServerParser.MultipartIdentifierContext statistic : ctx.multipartIdentifier()) {
            List<String> parts = identifierParts(statistic);
            if (parts.size() > 1) {
                outputTables.add(LineageModelUtils.tableRefFromParts(parts.subList(0, parts.size() - 1)));
            }
        }
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    private void addMetadataColumnUsages(TableRef table, SqlServerParser.IdentifierListContext identifierList) {
        if (identifierList == null) {
            return;
        }
        List<ColumnRef> refs = new ArrayList<>();
        for (String column : identifierNames(identifierList)) {
            refs.add(new ColumnRef(table, column));
        }
        LineageModelUtils.addColumnUsages(result, ColumnUsageType.READ_METADATA, refs);
    }

    private void addIndexColumnUsages(TableRef table, SqlServerParser.IdentifierListContext identifierList) {
        if (identifierList == null) {
            return;
        }
        List<ColumnRef> refs = new ArrayList<>();
        for (String column : identifierNames(identifierList)) {
            refs.add(new ColumnRef(table, column));
        }
        LineageModelUtils.addColumnUsages(result, ColumnUsageType.INDEX, refs);
    }

    private void addTableModelColumnUsages(TableRef table, SqlServerParser.IdentifierListContext identifierList) {
        if (identifierList == null) {
            return;
        }
        List<ColumnRef> refs = new ArrayList<>();
        for (String column : identifierNames(identifierList)) {
            refs.add(new ColumnRef(table, column));
        }
        LineageModelUtils.addColumnUsages(result, ColumnUsageType.TABLE_MODEL, refs);
    }

    private void visitRelationListForInputs(SqlServerParser.RelationListContext ctx) {
        for (SqlServerParser.RelationContext relation : ctx.relation()) {
            visitRelationPrimaryForDml(relation.relationPrimary());
            for (SqlServerParser.JoinRelationContext join : relation.joinRelation()) {
                visitRelationPrimaryForDml(join.relationPrimary());
                if (join.joinCriteria() != null) {
                    collectJoinColumnUsages(join.joinCriteria());
                }
            }
        }
    }

    private void addOutputIntoTable(SqlServerParser.OutputClauseContext outputClause) {
        if (outputClause != null && outputClause.multipartIdentifier() != null) {
            outputTables.add(tableRef(outputClause.multipartIdentifier()));
        }
    }

    private void appendOutputResultLineage(
            SqlServerParser.OutputClauseContext outputClause,
            TableRef target,
            List<ColumnLineage> lineages) {
        if (outputClause == null || target == null) {
            return;
        }
        TableRef outputTarget = outputClause.multipartIdentifier() == null
                ? null
                : tableRef(outputClause.multipartIdentifier());
        List<String> outputColumns = outputClause.identifierList() == null
                ? java.util.Collections.<String>emptyList()
                : identifierNames(outputClause.identifierList());
        Map<String, List<ColumnRef>> writtenSources = new LinkedHashMap<>();
        for (ColumnLineage lineage : lineages) {
            if (lineage.getTarget() != null && lineage.getTarget().getTable() != null) {
                writtenSources.merge(lineage.getTarget().getName().toLowerCase(Locale.ROOT),
                        lineage.getSources(), LineageModelUtils::mergeColumnRefs);
            }
        }
        appendOutputItems(outputClause.primaryOutput, target, outputTarget, outputColumns, writtenSources, lineages);
        if (outputClause.returnedOutput != null) {
            appendOutputItems(outputClause.returnedOutput, target, null, java.util.Collections.emptyList(),
                    writtenSources, lineages);
        }
        suppressColumnLineage = true;
    }

    private void appendOutputItems(SqlServerParser.OutputItemListContext output,
                                   TableRef target,
                                   TableRef outputTarget,
                                   List<String> outputColumns,
                                   Map<String, List<ColumnRef>> writtenSources,
                                   List<ColumnLineage> lineages) {
        List<SqlServerParser.OutputItemContext> outputItems = output.outputItem();
        for (int i = 0; i < outputItems.size(); i++) {
            SqlServerParser.OutputItemContext item = outputItems.get(i);
            if (item.expression() == null) {
                continue;
            }
            List<ColumnRef> sources = new ArrayList<>();
            for (SourceColumn source : sourceColumns(item.expression())) {
                String qualifier = source.qualifier == null ? "" : source.qualifier.toLowerCase(Locale.ROOT);
                if ("inserted".equals(qualifier)) {
                    if (outputHasInsertedRows) {
                        sources.addAll(insertedOutputSources(source.name, target, writtenSources));
                    }
                } else if ("deleted".equals(qualifier)) {
                    if (outputHasDeletedRows) {
                        sources.add(new ColumnRef(target, source.name));
                    }
                } else {
                    List<ColumnRef> resolved = resolveSources(java.util.Collections.singletonList(source));
                    if (resolved != null) {
                        sources.addAll(resolved);
                    }
                }
            }
            String outputName;
            if (i < outputColumns.size()) {
                outputName = outputColumns.get(i);
            } else if (outputTarget != null) {
                continue;
            } else {
                outputName = item.alias == null
                        ? unqualifiedName(item.expression().getText())
                        : cleanIdentifier(item.alias);
            }
            lineages.add(LineageModelUtils.columnLineage(
                    outputTarget, outputName, sources, item.expression().getText()));
        }
    }

    private List<ColumnRef> insertedOutputSources(String column, TableRef target,
                                                   Map<String, List<ColumnRef>> writtenSources) {
        String key = column.toLowerCase(Locale.ROOT);
        List<ColumnRef> written = writtenSources.get(key);
        if (written == null) {
            return Collections.singletonList(new ColumnRef(target, column));
        }
        if (mergeUpdateColumns.stream().anyMatch(columns -> !columns.contains(key))) {
            return LineageModelUtils.mergeColumnRefs(written, Collections.singletonList(new ColumnRef(target, column)));
        }
        return written;
    }

    private void visitRelationPrimaryForDml(SqlServerParser.RelationPrimaryContext primary) {
        if (primary instanceof SqlServerParser.TableNameContext) {
            SqlServerParser.TableNameContext tableName = (SqlServerParser.TableNameContext) primary;
            TableRef table = tableRef(tableName.multipartIdentifier());
            if (isCteReference(table)) {
                addDerivedReference(table.getName(), tableName.tableAlias());
                return;
            }
            inputTables.add(table);
            tableAliases.put(table.getName().toLowerCase(Locale.ROOT), table);
            String alias = tableAlias(tableName.tableAlias());
            if (alias != null) {
                tableAliases.put(alias.toLowerCase(Locale.ROOT), table);
            } else {
                bindQualifiedTable(table);
            }
            return;
        }
        if (primary instanceof SqlServerParser.AliasedQueryContext) {
            SqlServerParser.AliasedQueryContext query = (SqlServerParser.AliasedQueryContext) primary;
            String alias = tableAlias(query.tableAlias());
            String relationName = alias == null ? "$subquery" + derivedColumnLineage.size() : alias;
            registerDerivedRelation(relationName.toLowerCase(Locale.ROOT), query.query(), new ArrayList<>());
            addDerivedReference(relationName, query.tableAlias());
        }
    }

    @Override
    public Void visitCreateIndexStmt(SqlServerParser.CreateIndexStmtContext ctx) {
        result.setStatementType(StatementType.ALTER_TABLE);
        return visitChildren(ctx);
    }

    @Override
    public Void visitCreateIndexStatement(SqlServerParser.CreateIndexStatementContext ctx) {
        List<SqlServerParser.MultipartIdentifierContext> identifiers = ctx.multipartIdentifier();
        if (identifiers.size() > 1) {
            TableRef table = tableRef(identifiers.get(1));
            outputTables.add(table);
            currentDmlTarget = table;
            tableAliases.put(table.getName().toLowerCase(Locale.ROOT), table);
            if (ctx.indexElementList() != null) {
                addColumnUsages(ColumnUsageType.INDEX, sourceColumns(ctx.indexElementList()));
            }
            addIndexColumnUsages(table, ctx.identifierList());
            if (ctx.whereClause() != null) {
                addColumnUsages(ColumnUsageType.WHERE, sourceColumns(ctx.whereClause().expression()));
            }
        }
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitDropIndexStmt(SqlServerParser.DropIndexStmtContext ctx) {
        result.setStatementType(StatementType.ALTER_TABLE);
        return visitChildren(ctx);
    }

    @Override
    public Void visitDropIndexStatement(SqlServerParser.DropIndexStatementContext ctx) {
        List<SqlServerParser.MultipartIdentifierContext> identifiers = ctx.multipartIdentifier();
        if (identifiers.size() > 1) {
            outputTables.add(tableRef(identifiers.get(1)));
        }
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitAlterIndexStmt(SqlServerParser.AlterIndexStmtContext ctx) {
        result.setStatementType(StatementType.ALTER_TABLE);
        return visitChildren(ctx);
    }

    @Override
    public Void visitAlterIndexStatement(SqlServerParser.AlterIndexStatementContext ctx) {
        outputTables.add(tableRef(ctx.tableName));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitCreateSchemaStmt(SqlServerParser.CreateSchemaStmtContext ctx) {
        result.setStatementType(StatementType.CREATE_SCHEMA);
        return null;
    }

    @Override
    public Void visitDatabaseStmt(SqlServerParser.DatabaseStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return null;
    }

    @Override
    public Void visitPrincipalStmt(SqlServerParser.PrincipalStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return null;
    }

    @Override
    public Void visitAlterSchemaStmt(SqlServerParser.AlterSchemaStmtContext ctx) {
        result.setStatementType(StatementType.ALTER_TABLE);
        return visitChildren(ctx);
    }

    @Override
    public Void visitAlterSchemaStatement(SqlServerParser.AlterSchemaStatementContext ctx) {
        TableRef source = tableRef(ctx.source);
        inputTables.add(source);
        outputTables.add(tableInSchema(ctx.source, cleanIdentifier(ctx.targetSchema)));
        result.setInputTables(new ArrayList<>(inputTables));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitTypeStmt(SqlServerParser.TypeStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return null;
    }

    @Override
    public Void visitSequenceStmt(SqlServerParser.SequenceStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return null;
    }

    @Override
    public Void visitSecurityObjectStmt(SqlServerParser.SecurityObjectStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return null;
    }

    @Override
    public Void visitSecurityPolicyStmt(SqlServerParser.SecurityPolicyStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        collectSecurityPolicyTargets(ctx.securityPolicyStatement());
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    private void collectSecurityPolicyTargets(ParseTree tree) {
        if (tree instanceof SqlServerParser.SecurityPredicateContext) {
            outputTables.add(tableRef(((SqlServerParser.SecurityPredicateContext) tree).target));
            return;
        }
        if (tree instanceof SqlServerParser.SecurityPolicyAlterBodyContext) {
            SqlServerParser.SecurityPolicyAlterBodyContext alterBody = (SqlServerParser.SecurityPolicyAlterBodyContext) tree;
            if (alterBody.multipartIdentifier() != null) {
                outputTables.add(tableRef(alterBody.multipartIdentifier()));
            }
        }
        for (int i = 0; i < tree.getChildCount(); i++) {
            collectSecurityPolicyTargets(tree.getChild(i));
        }
    }

    @Override
    public Void visitCreateSynonymStmt(SqlServerParser.CreateSynonymStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return visitChildren(ctx);
    }

    @Override
    public Void visitCreateSynonymStatement(SqlServerParser.CreateSynonymStatementContext ctx) {
        List<SqlServerParser.MultipartIdentifierContext> identifiers = ctx.multipartIdentifier();
        outputTables.add(tableRef(identifiers.get(0)));
        inputTables.add(tableRef(identifiers.get(1)));
        result.setInputTables(new ArrayList<>(inputTables));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitExternalObjectStmt(SqlServerParser.ExternalObjectStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return null;
    }

    @Override
    public Void visitCreateProcedureStmt(SqlServerParser.CreateProcedureStmtContext ctx) {
        recordRoutineDefinition(ctx, StatementType.CREATE_ROUTINE);
        return null;
    }

    @Override
    public Void visitCreateFunctionStmt(SqlServerParser.CreateFunctionStmtContext ctx) {
        recordRoutineDefinition(ctx, StatementType.CREATE_ROUTINE);
        return null;
    }

    @Override
    public Void visitAlterFunctionStmt(SqlServerParser.AlterFunctionStmtContext ctx) {
        recordRoutineDefinition(ctx, StatementType.ALTER_ROUTINE);
        return null;
    }

    @Override
    public Void visitAlterProcedureStmt(SqlServerParser.AlterProcedureStmtContext ctx) {
        recordRoutineDefinition(ctx, StatementType.ALTER_ROUTINE);
        return null;
    }

    private void recordRoutineDefinition(ParserRuleContext ctx, StatementType type) {
        result.setStatementType(type);
        collectStaticRoutineBodyLineage(originalText(ctx));
        result.setInputTables(new ArrayList<>(inputTables));
        result.setOutputTables(new ArrayList<>(outputTables));
    }

    @Override
    public Void visitCreateTriggerStmt(SqlServerParser.CreateTriggerStmtContext ctx) {
        result.setStatementType(StatementType.CREATE_TRIGGER);
        return visitChildren(ctx);
    }

    @Override
    public Void visitCreateTriggerStatement(SqlServerParser.CreateTriggerStatementContext ctx) {
        List<SqlServerParser.MultipartIdentifierContext> identifiers = ctx.multipartIdentifier();
        if (identifiers.size() > 1) {
            outputTables.add(tableRef(identifiers.get(1)));
        }
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitCreateTableStmt(SqlServerParser.CreateTableStmtContext ctx) {
        return visitChildren(ctx);
    }

    @Override
    public Void visitCreateTableStatement(SqlServerParser.CreateTableStatementContext ctx) {
        if (ctx.source != null) {
            result.setStatementType(StatementType.CREATE_TABLE_LIKE);
            outputTables.add(tableRef(ctx.target));
            inputTables.add(tableRef(ctx.source));
            result.setInputTables(new ArrayList<>(inputTables));
            result.setOutputTables(new ArrayList<>(outputTables));
            return null;
        }
        TableRef target = tableRef(ctx.multipartIdentifier(0));
        outputTables.add(target);
        if (ctx.tableElementList() != null) {
            for (SqlServerParser.TableElementContext element : ctx.tableElementList().tableElement()) {
                if (element.temporalPeriodDefinition() != null) {
                    addTemporalPeriodUsages(target, element.temporalPeriodDefinition());
                }
            }
        }
        if (ctx.temporalTableOptions() != null) {
            addTemporalHistoryTable(ctx.temporalTableOptions().temporalSystemVersioning());
        }
        if (ctx.query() != null) {
            result.setStatementType(StatementType.CREATE_TABLE_AS_SELECT);
            visit(ctx.query());
            refreshColumnLineage();
            retargetColumnLineage(target);
        } else {
            result.setStatementType(StatementType.CREATE_TABLE);
        }
        result.setInputTables(new ArrayList<>(inputTables));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitDeclareTableVariableStmt(SqlServerParser.DeclareTableVariableStmtContext ctx) {
        return visitChildren(ctx);
    }

    @Override
    public Void visitDeclareTableVariableStatement(SqlServerParser.DeclareTableVariableStatementContext ctx) {
        result.setStatementType(StatementType.CREATE_TABLE);
        outputTables.add(LineageModelUtils.tableRefFromParts(Collections.singletonList(cleanIdentifier(ctx.identifier()))));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitDeclareScalarVariableStmt(SqlServerParser.DeclareScalarVariableStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return null;
    }

    @Override
    public Void visitCreateViewStmt(SqlServerParser.CreateViewStmtContext ctx) {
        result.setStatementType(StatementType.CREATE_VIEW);
        return visitChildren(ctx);
    }

    @Override
    public Void visitCreateViewStatement(SqlServerParser.CreateViewStatementContext ctx) {
        TableRef target = tableRef(ctx.multipartIdentifier());
        outputTables.add(target);
        if (ctx.viewColumnList != null) {
            for (SqlServerParser.IdentifierContext id : ctx.viewColumnList.identifier()) {
                insertTargetColumns.add(cleanIdentifier(id));
            }
        }
        visit(ctx.query());
        refreshColumnLineage();
        retargetColumnLineage(target);
        result.setInputTables(new ArrayList<>(inputTables));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitAlterViewStmt(SqlServerParser.AlterViewStmtContext ctx) {
        result.setStatementType(StatementType.ALTER_VIEW);
        return visitChildren(ctx);
    }

    @Override
    public Void visitAlterViewStatement(SqlServerParser.AlterViewStatementContext ctx) {
        TableRef target = tableRef(ctx.multipartIdentifier());
        outputTables.add(target);
        if (ctx.viewColumnList != null) {
            for (SqlServerParser.IdentifierContext id : ctx.viewColumnList.identifier()) {
                insertTargetColumns.add(cleanIdentifier(id));
            }
        }
        visit(ctx.query());
        refreshColumnLineage();
        retargetColumnLineage(target);
        result.setInputTables(new ArrayList<>(inputTables));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitDropTableStmt(SqlServerParser.DropTableStmtContext ctx) {
        result.setStatementType(StatementType.DROP_TABLE);
        return visitChildren(ctx);
    }

    @Override
    public Void visitDropTableStatement(SqlServerParser.DropTableStatementContext ctx) {
        for (SqlServerParser.MultipartIdentifierContext id : ctx.multipartIdentifier()) {
            outputTables.add(tableRef(id));
        }
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitDropViewStmt(SqlServerParser.DropViewStmtContext ctx) {
        result.setStatementType(StatementType.DROP_VIEW);
        return visitChildren(ctx);
    }

    @Override
    public Void visitDropViewStatement(SqlServerParser.DropViewStatementContext ctx) {
        for (SqlServerParser.MultipartIdentifierContext id : ctx.multipartIdentifier()) {
            outputTables.add(tableRef(id));
        }
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitDropSchemaStmt(SqlServerParser.DropSchemaStmtContext ctx) {
        result.setStatementType(StatementType.DROP_SCHEMA);
        return null;
    }

    @Override
    public Void visitDropSynonymStmt(SqlServerParser.DropSynonymStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return visitChildren(ctx);
    }

    @Override
    public Void visitDropSynonymStatement(SqlServerParser.DropSynonymStatementContext ctx) {
        outputTables.add(tableRef(ctx.multipartIdentifier()));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitDropProcedureStmt(SqlServerParser.DropProcedureStmtContext ctx) {
        result.setStatementType(StatementType.DROP_ROUTINE);
        return null;
    }

    @Override
    public Void visitDropFunctionStmt(SqlServerParser.DropFunctionStmtContext ctx) {
        result.setStatementType(StatementType.DROP_ROUTINE);
        return null;
    }

    @Override
    public Void visitDropTriggerStmt(SqlServerParser.DropTriggerStmtContext ctx) {
        result.setStatementType(StatementType.DROP_TRIGGER);
        return null;
    }

    @Override
    public Void visitTruncateTableStmt(SqlServerParser.TruncateTableStmtContext ctx) {
        result.setStatementType(StatementType.TRUNCATE_TABLE);
        return visitChildren(ctx);
    }

    @Override
    public Void visitTruncateTableStatement(SqlServerParser.TruncateTableStatementContext ctx) {
        outputTables.add(tableRef(ctx.multipartIdentifier()));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitAlterTableStmt(SqlServerParser.AlterTableStmtContext ctx) {
        result.setStatementType(StatementType.ALTER_TABLE);
        return visitChildren(ctx);
    }

    @Override
    public Void visitAlterTableRename(SqlServerParser.AlterTableRenameContext ctx) {
        List<SqlServerParser.MultipartIdentifierContext> ids = ctx.multipartIdentifier();
        result.setStatementType(StatementType.RENAME_TABLE);
        inputTables.add(tableRef(ids.get(0)));
        outputTables.add(tableRef(ids.get(1)));
        result.setInputTables(new ArrayList<>(inputTables));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitAlterTableAddColumn(SqlServerParser.AlterTableAddColumnContext ctx) {
        outputTables.add(tableRef(ctx.multipartIdentifier()));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitAlterTableAddPrimaryKeyConstraint(SqlServerParser.AlterTableAddPrimaryKeyConstraintContext ctx) {
        TableRef target = tableRef(ctx.multipartIdentifier());
        outputTables.add(target);
        addTableModelColumnUsages(target, ctx.identifierList());
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitAlterTableAddForeignKeyConstraint(SqlServerParser.AlterTableAddForeignKeyConstraintContext ctx) {
        TableRef target = tableRef(ctx.multipartIdentifier(0));
        outputTables.add(target);
        inputTables.add(tableRef(ctx.refTable));
        addTableModelColumnUsages(target, ctx.localColumns);
        result.setInputTables(new ArrayList<>(inputTables));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitAlterTableAddCheckConstraint(SqlServerParser.AlterTableAddCheckConstraintContext ctx) {
        TableRef target = tableRef(ctx.multipartIdentifier());
        outputTables.add(target);
        currentDmlTarget = target;
        List<ColumnRef> refs = resolveSources(sourceColumns(ctx.expression()));
        if (refs != null && !refs.isEmpty()) {
            LineageModelUtils.addColumnUsages(result, ColumnUsageType.TABLE_MODEL, refs);
        }
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitAlterTableDropConstraint(SqlServerParser.AlterTableDropConstraintContext ctx) {
        outputTables.add(tableRef(ctx.multipartIdentifier()));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitAlterTableAddTemporalPeriod(SqlServerParser.AlterTableAddTemporalPeriodContext ctx) {
        TableRef table = tableRef(ctx.multipartIdentifier());
        outputTables.add(table);
        addTemporalPeriodUsages(table, ctx.temporalPeriodDefinition());
        return null;
    }

    @Override
    public Void visitAlterTableDropTemporalPeriod(SqlServerParser.AlterTableDropTemporalPeriodContext ctx) {
        outputTables.add(tableRef(ctx.multipartIdentifier()));
        return null;
    }

    @Override
    public Void visitAlterTableSystemVersioning(SqlServerParser.AlterTableSystemVersioningContext ctx) {
        outputTables.add(tableRef(ctx.multipartIdentifier()));
        addTemporalHistoryTable(ctx.temporalSystemVersioning());
        return null;
    }

    private void addTemporalPeriodUsages(TableRef table, SqlServerParser.TemporalPeriodDefinitionContext period) {
        List<ColumnRef> columns = new ArrayList<>();
        for (SqlServerParser.IdentifierContext column : period.identifier()) {
            columns.add(new ColumnRef(table, cleanIdentifier(column)));
        }
        LineageModelUtils.addColumnUsages(result, ColumnUsageType.TABLE_MODEL, columns);
    }

    private void addTemporalHistoryTable(SqlServerParser.TemporalSystemVersioningContext versioning) {
        for (SqlServerParser.TemporalVersioningOptionContext option : versioning.temporalVersioningOption()) {
            if (option.multipartIdentifier() != null) {
                outputTables.add(tableRef(option.multipartIdentifier()));
            }
        }
    }

    @Override
    public Void visitAlterTableOther(SqlServerParser.AlterTableOtherContext ctx) {
        outputTables.add(tableRef(ctx.multipartIdentifier()));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitUseStmt(SqlServerParser.UseStmtContext ctx) {
        result.setStatementType(StatementType.USE_SCHEMA);
        if (context != null) {
            String database = cleanIdentifier(ctx.useStatement().identifier());
            if (!database.equals(context.getDefaultCatalog())) {
                context.setDefaultCatalog(database);
                context.setDefaultSchema(null);
            }
        }
        return null;
    }

    @Override
    public Void visitSetStmt(SqlServerParser.SetStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return visitChildren(ctx);
    }

    @Override
    public Void visitSetOptionStatement(SqlServerParser.SetOptionStatementContext ctx) {
        collectSubqueryInputs(ctx);
        result.setInputTables(new ArrayList<>(inputTables));
        return null;
    }

    @Override
    public Void visitSetIdentityInsertStatement(SqlServerParser.SetIdentityInsertStatementContext ctx) {
        if ("identity_insert".equalsIgnoreCase(cleanIdentifier(ctx.optionName))) {
            outputTables.add(tableRef(ctx.tableName));
            result.setOutputTables(new ArrayList<>(outputTables));
        }
        return null;
    }

    @Override
    public Void visitExecuteStmt(SqlServerParser.ExecuteStmtContext ctx) {
        SqlServerLineageLexer lexer = new SqlServerLineageLexer(CharStreams.fromString(originalText(ctx)));
        lexer.removeErrorListeners();
        List<? extends Token> tokens = lexer.getAllTokens();
        int routineEnd = executeRoutineEnd(tokens);
        String routine = routineEnd < 0 ? "" : cleanIdentifier(tokens.get(routineEnd).getText()).toLowerCase(Locale.ROOT);
        if (METADATA_EXEC_ROUTINES.contains(routine)) {
            result.setStatementType(StatementType.READ_METADATA);
            TableRef metadataObject = metadataExecObject(routine, tokens, routineEnd + 1);
            if (metadataObject != null) {
                inputTables.add(metadataObject);
                result.setInputTables(new ArrayList<>(inputTables));
                if ("sp_columns".equals(routine)) {
                    String column = executeLiteralArgument(tokens, routineEnd + 1, "@column_name", 3);
                    if (column != null && !column.isEmpty() && !column.contains("%")) {
                        LineageModelUtils.addColumnUsages(result, ColumnUsageType.READ_METADATA,
                                Collections.singletonList(new ColumnRef(metadataObject, column)));
                    }
                }
            }
            return null;
        }
        result.setStatementType(StatementType.CONTROL);
        return null;
    }

    @Override
    public Void visitTransactionStmt(SqlServerParser.TransactionStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return null;
    }

    @Override
    public Void visitBackupRestoreStmt(SqlServerParser.BackupRestoreStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return null;
    }

    @Override
    public Void visitDbccStmt(SqlServerParser.DbccStmtContext ctx) {
        SqlServerParser.DbccStatementContext statement = ctx.dbccStatement();
        if (statement.multipartIdentifier() != null) {
            result.setStatementType(StatementType.READ_METADATA);
            inputTables.add(tableRef(statement.multipartIdentifier()));
            result.setInputTables(new ArrayList<>(inputTables));
            return null;
        }
        TableRef dbccObject = dbccMetadataObject(originalText(ctx));
        if (dbccObject != null) {
            result.setStatementType(StatementType.READ_METADATA);
            inputTables.add(dbccObject);
            result.setInputTables(new ArrayList<>(inputTables));
            return null;
        }
        result.setStatementType(StatementType.CONTROL);
        return null;
    }

    @Override
    public Void visitExternalModelStmt(SqlServerParser.ExternalModelStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return null;
    }

    @Override
    public Void visitScriptControlStmt(SqlServerParser.ScriptControlStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        SqlServerParser.QueryContext cursorQuery = ctx.scriptControlStatement().cursorQuery;
        if (cursorQuery != null) {
            LineageResult queryResult = lineageForQuery(cursorQuery);
            inputTables.addAll(queryResult.getInputTables());
            result.setInputTables(new ArrayList<>(inputTables));
            result.setColumnLineage(queryResult.getColumnLineage());
            result.setColumnUsages(queryResult.getColumnUsages());
        }
        return null;
    }

    @Override
    public Void visitGrantStatement(SqlServerParser.GrantStatementContext ctx) {
        recordPermissionChange(ctx.permissionTarget(), ctx.permissionList());
        return null;
    }

    @Override
    public Void visitRevokeStatement(SqlServerParser.RevokeStatementContext ctx) {
        recordPermissionChange(ctx.permissionTarget(), ctx.permissionList());
        return null;
    }

    @Override
    public Void visitDenyStatement(SqlServerParser.DenyStatementContext ctx) {
        recordPermissionChange(ctx.permissionTarget(), ctx.permissionList());
        return null;
    }

    private void recordPermissionChange(SqlServerParser.PermissionTargetContext target,
                                        SqlServerParser.PermissionListContext permissions) {
        if (target.SCHEMA() != null) {
            result.setStatementType(StatementType.CONTROL);
            return;
        }
        result.setStatementType(StatementType.ALTER_TABLE);
        TableRef object = tableRef(target.multipartIdentifier());
        outputTables.add(object);
        result.setOutputTables(new ArrayList<>(outputTables));
        List<ColumnRef> columns = new ArrayList<>();
        for (SqlServerParser.PermissionItemContext permission : permissions.permissionItem()) {
            addPermissionColumns(columns, object, permission.permissionColumns());
        }
        addPermissionColumns(columns, object, target.permissionColumns());
        LineageModelUtils.addColumnUsages(result, ColumnUsageType.TABLE_MODEL, columns);
    }

    private static void addPermissionColumns(List<ColumnRef> refs, TableRef table,
                                             SqlServerParser.PermissionColumnsContext columns) {
        if (columns != null) {
            for (String column : identifierNames(columns.identifierList())) {
                refs.add(new ColumnRef(table, column));
            }
        }
    }

    @Override
    public Void visitShowStmt(SqlServerParser.ShowStmtContext ctx) {
        result.setStatementType(StatementType.READ_METADATA);
        return visitChildren(ctx);
    }

    @Override
    public Void visitShowStatement(SqlServerParser.ShowStatementContext ctx) {
        for (int i = 0; i < ctx.getChildCount(); i++) {
            ParseTree child = ctx.getChild(i);
            if (child instanceof SqlServerParser.MultipartIdentifierContext) {
                inputTables.add(tableRef((SqlServerParser.MultipartIdentifierContext) child));
                break;
            }
        }
        result.setInputTables(new ArrayList<>(inputTables));
        return null;
    }

    @Override
    public Void visitDescribeStmt(SqlServerParser.DescribeStmtContext ctx) {
        result.setStatementType(StatementType.READ_METADATA);
        return null;
    }

    @Override
    public Void visitCommentStmt(SqlServerParser.CommentStmtContext ctx) {
        result.setStatementType(StatementType.ALTER_TABLE);
        return visitChildren(ctx);
    }

    @Override
    public Void visitCommentStatement(SqlServerParser.CommentStatementContext ctx) {
        SqlServerParser.MultipartIdentifierContext id = ctx.multipartIdentifier();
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
    public Void visitCtes(SqlServerParser.CtesContext ctx) {
        for (SqlServerParser.NamedQueryContext namedQuery : ctx.namedQuery()) {
            String cteName = cleanIdentifier(namedQuery.name).toLowerCase(Locale.ROOT);
            cteNames.add(cteName);
            List<String> aliases = cteColumnAliases(namedQuery);
            seedRecursiveRelation(cteName, namedQuery.query(), aliases);
            registerDerivedRelation(cteName, namedQuery.query(), aliases);
        }
        return null;
    }

    private void seedRecursiveRelation(String name, SqlServerParser.QueryContext query, List<String> aliases) {
        if (query.ctes() != null || !(query.queryTerm() instanceof SqlServerParser.SetOperationContext)) {
            return;
        }
        List<SqlServerParser.QueryTermContext> members = new ArrayList<>();
        collectUnionAllMembers(query.queryTerm(), members);
        int firstRecursive = 0;
        while (firstRecursive < members.size() && !referencesRelation(members.get(firstRecursive), name)) {
            firstRecursive++;
        }
        if (firstRecursive == 0 || firstRecursive == members.size()) {
            return;
        }
        List<ColumnLineage> anchor = combinedCteMembers(members.subList(0, firstRecursive));
        if (!aliases.isEmpty() && aliases.size() != anchor.size()) {
            return;
        }
        List<SqlServerParser.QueryTermContext> recursive = members.subList(firstRecursive, members.size());
        LineageModelUtils.registerRecursiveColumnSources(derivedColumnLineage, name, anchor, aliases,
                () -> combinedCteMembers(recursive));
    }

    private static void collectUnionAllMembers(SqlServerParser.QueryTermContext term,
                                                List<SqlServerParser.QueryTermContext> members) {
        if (term instanceof SqlServerParser.SetOperationContext) {
            SqlServerParser.SetOperationContext set = (SqlServerParser.SetOperationContext) term;
            if (set.UNION() != null && set.setQuantifier() != null && set.setQuantifier().ALL() != null) {
                collectUnionAllMembers(set.left, members);
                collectUnionAllMembers(set.right, members);
                return;
            }
        }
        members.add(term);
    }

    private List<ColumnLineage> combinedCteMembers(List<SqlServerParser.QueryTermContext> members) {
        LineageResult combined = lineageForQueryTerm(members.get(0));
        for (int index = 1; index < members.size(); index++) {
            LineageResult member = lineageForQueryTerm(members.get(index));
            if (combined.getColumnLineage().size() != member.getColumnLineage().size()) {
                return Collections.emptyList();
            }
            combined.setColumnLineage(LineageModelUtils.mergeSetColumnLineage(combined, member));
        }
        return combined.getColumnLineage();
    }

    private static boolean referencesRelation(ParseTree tree, String name) {
        if (tree instanceof SqlServerParser.TableNameContext) {
            TableRef table = rawTableRef(((SqlServerParser.TableNameContext) tree).multipartIdentifier());
            return table.getCatalog() == null && table.getSchema() == null && name.equalsIgnoreCase(table.getName());
        }
        for (int index = 0; index < tree.getChildCount(); index++) {
            if (referencesRelation(tree.getChild(index), name)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public Void visitSetOperation(SqlServerParser.SetOperationContext ctx) {
        LineageResult leftResult = lineageForQueryTerm(ctx.left);
        LineageResult rightResult = lineageForQueryTerm(ctx.right);
        for (TableRef table : leftResult.getInputTables()) {
            addInputTable(table, false);
        }
        for (TableRef table : rightResult.getInputTables()) {
            addInputTable(table, false);
        }
        LineageModelUtils.mergeColumnUsages(result, leftResult);
        LineageModelUtils.mergeColumnUsages(result, rightResult);
        result.setColumnLineage(LineageModelUtils.mergeSetColumnLineage(leftResult, rightResult));
        return null;
    }

    @Override
    public Void visitTableName(SqlServerParser.TableNameContext ctx) {
        TableRef table = rawTableRef(ctx.multipartIdentifier());
        if (isCteReference(table)) {
            addDerivedReference(table.getName(), ctx.tableAlias());
            return null;
        }
        addInputTable(qualifyTable(table), ctx.tableAlias(), true);
        return null;
    }

    @Override
    public Void visitTemporalTableName(SqlServerParser.TemporalTableNameContext ctx) {
        TableRef table = tableRef(ctx.multipartIdentifier());
        addInputTable(table, ctx.tableAlias(), true);
        return null;
    }

    @Override
    public Void visitGenerateChunksRelation(SqlServerParser.GenerateChunksRelationContext ctx) {
        List<SourceColumn> sources = sourceColumns(ctx.textSource);
        if (ctx.chunkSize != null) {
            sources.addAll(sourceColumns(ctx.chunkSize));
        }
        if (ctx.overlap != null) {
            sources.addAll(sourceColumns(ctx.overlap));
        }
        List<ColumnRef> chunkSources = columnRefs(sources);
        if (chunkSources == null) {
            chunkSources = Collections.emptyList();
        }
        LineageModelUtils.addColumnUsages(result, ColumnUsageType.JOIN_ON, chunkSources);
        if (ctx.setId != null) {
            addColumnUsages(ColumnUsageType.JOIN_ON, sourceColumns(ctx.setId));
        }

        List<String> names = new ArrayList<>(Arrays.asList("chunk", "chunk_order", "chunk_offset", "chunk_length"));
        String setId = ctx.setId == null ? "0" : ctx.setId.getText();
        if (!"0".equals(setId) && !"NULL".equalsIgnoreCase(setId)) {
            names.add("chunk_set_id");
        }
        List<String> aliases = tableColumnAliases(ctx.tableAlias());
        Map<String, List<ColumnRef>> columns = new LinkedHashMap<>();
        for (int index = 0; index < names.size(); index++) {
            String name = index < aliases.size() ? aliases.get(index) : names.get(index);
            columns.put(name, "chunk_set_id".equals(names.get(index)) ? Collections.emptyList() : chunkSources);
        }
        String alias = tableAlias(ctx.tableAlias());
        String relation = (alias == null ? "ai_generate_chunks" : alias).toLowerCase(Locale.ROOT);
        documentTableRelations.add(relation);
        derivedColumnLineage.put(relation, columns);
        addDerivedReference(relation, ctx.tableAlias());
        return null;
    }

    @Override
    public Void visitVectorSearchRelation(SqlServerParser.VectorSearchRelationContext ctx) {
        TableRef table = tableRef(ctx.multipartIdentifier());
        addInputTable(table, ctx.sourceAlias, false);
        String alias = tableAlias(ctx.resultAlias);
        String relation = (alias == null ? "vector_search" : alias).toLowerCase(Locale.ROOT);

        List<ColumnRef> distanceSources = new ArrayList<>();
        distanceSources.add(new ColumnRef(table, cleanIdentifier(ctx.identifier())));
        List<ColumnRef> queryVectorSources = columnRefs(sourceColumns(ctx.queryVector));
        if (queryVectorSources != null) {
            distanceSources = LineageModelUtils.mergeColumnRefs(distanceSources, queryVectorSources);
        }
        LineageModelUtils.addColumnUsages(result, ColumnUsageType.JOIN_ON, distanceSources);
        Map<String, List<ColumnRef>> columns = new LinkedHashMap<>();
        columns.put("distance", distanceSources);
        derivedColumnLineage.put(relation, columns);
        addDerivedReference(relation, ctx.resultAlias);
        tableAliases.put(relation, table);
        return null;
    }

    @Override
    public Void visitTableValuedFunction(SqlServerParser.TableValuedFunctionContext ctx) {
        if (tryVisitXmlNodesFunction(ctx)) {
            return null;
        }
        if (tryVisitFullTextTableFunction(ctx)) {
            return null;
        }
        if (tryVisitDocumentTableFunction(ctx) || tryVisitExternalQueryFunction(ctx)) {
            return null;
        }
        TableRef function = tableRef(ctx.multipartIdentifier());
        addInputTable(function, ctx.tableAlias(), true);
        if (ctx.expressionList() != null) {
            for (SqlServerParser.ExpressionContext expression : ctx.expressionList().expression()) {
                addColumnUsages(ColumnUsageType.JOIN_ON, sourceColumns(expression));
            }
        }
        return null;
    }

    private boolean tryVisitDocumentTableFunction(SqlServerParser.TableValuedFunctionContext ctx) {
        List<String> parts = identifierParts(ctx.multipartIdentifier());
        if (parts.size() != 1 || ctx.expressionList() == null) {
            return false;
        }
        String functionName = parts.get(0).toLowerCase(Locale.ROOT);
        List<SqlServerParser.ExpressionContext> expressions = ctx.expressionList().expression();
        if (!"openjson".equals(functionName) && !"string_split".equals(functionName)) {
            return false;
        }

        List<ColumnRef> refs = new ArrayList<>();
        for (SqlServerParser.ExpressionContext expression : expressions) {
            collectSubqueryInputs(expression);
            List<SourceColumn> sources = sourceColumns(expression);
            List<ColumnRef> resolved = columnRefs(sources);
            if (resolved != null) {
                refs = LineageModelUtils.mergeColumnRefs(refs, resolved);
            }
        }
        LineageModelUtils.addColumnUsages(result, ColumnUsageType.JOIN_ON, refs);

        List<String> names = new ArrayList<>();
        if (ctx.tableFunctionSchema() != null) {
            for (SqlServerParser.TableFunctionColumnContext column : ctx.tableFunctionSchema().tableFunctionColumn()) {
                names.add(cleanIdentifier(column.identifier()));
            }
        } else if ("openjson".equals(functionName)) {
            names.add("key");
            names.add("value");
            names.add("type");
        } else {
            names.add("value");
            if (expressions.size() == 3 && "1".equals(expressions.get(2).getText())) {
                names.add("ordinal");
            }
        }
        List<String> aliases = tableColumnAliases(ctx.tableAlias());
        Map<String, List<ColumnRef>> columns = new LinkedHashMap<>();
        for (int i = 0; i < names.size(); i++) {
            String name = i < aliases.size() ? aliases.get(i) : names.get(i);
            columns.put(name, refs);
        }
        String alias = tableAlias(ctx.tableAlias());
        String relationName = (alias == null ? functionName : alias).toLowerCase(Locale.ROOT);
        documentTableRelations.add(relationName);
        derivedColumnLineage.put(relationName, columns);
        addDerivedReference(relationName, ctx.tableAlias());
        return true;
    }

    private boolean tryVisitFullTextTableFunction(SqlServerParser.TableValuedFunctionContext ctx) {
        List<String> parts = identifierParts(ctx.multipartIdentifier());
        if (parts.size() != 1 || ctx.expressionList() == null) {
            return false;
        }
        String functionName = parts.get(0).toLowerCase(Locale.ROOT);
        if (!"containstable".equals(functionName) && !"freetexttable".equals(functionName)) {
            return false;
        }
        List<SqlServerParser.ExpressionContext> expressions = ctx.expressionList().expression();
        if (expressions.size() < 2) {
            return false;
        }
        TableRef source = tableRefFromExpressionText(expressions.get(0).getText());
        if (source == null) {
            return false;
        }
        addInputTable(source, false);
        SqlServerParser.ExpressionContext searchTarget = expressions.get(1);
        List<SourceColumn> searchedColumns = fullTextSearchColumns(searchTarget, source);
        addColumnUsages(ColumnUsageType.WHERE, searchedColumns);
        List<ColumnRef> rankSources = columnRefs(searchedColumns);
        if (rankSources == null || rankSources.isEmpty()) {
            rankSources = ColumnSources.incomplete(Collections.emptyList());
        }
        registerFullTextTableRelation(functionName, ctx.tableAlias(), rankSources);
        refreshColumnLineage();
        return true;
    }

    @Override
    public Void visitFullTextWildcardTableFunction(SqlServerParser.FullTextWildcardTableFunctionContext ctx) {
        TableRef source = tableRef(ctx.multipartIdentifier());
        addInputTable(source, false);
        List<ColumnRef> rankSources = ColumnSources.incomplete(Collections.singletonList(new ColumnRef(source, "*")));
        registerFullTextTableRelation(ctx.name.getText().toLowerCase(Locale.ROOT), ctx.tableAlias(), rankSources);
        refreshColumnLineage();
        return null;
    }

    private void registerFullTextTableRelation(String functionName, SqlServerParser.TableAliasContext aliasCtx,
                                               List<ColumnRef> rankSources) {
        String alias = tableAlias(aliasCtx);
        String relationName = (alias == null ? functionName : alias).toLowerCase(Locale.ROOT);
        visibleRelationCount++;
        visibleRelations.add(VisibleRelation.derived(relationName));
        derivedReferences.add(relationName);
        derivedAliases.put(relationName, relationName);
        Map<String, List<ColumnRef>> columns = new LinkedHashMap<>();
        // Resolving KEY requires the full-text index's unique key column metadata.
        columns.put("key", ColumnSources.incomplete(Collections.emptyList()));
        columns.put("rank", rankSources);
        derivedColumnLineage.put(relationName, columns);
    }

    private List<SourceColumn> fullTextSearchColumns(SqlServerParser.ExpressionContext expression, TableRef source) {
        List<SourceColumn> columns = sourceColumns(expression);
        List<SourceColumn> scoped = new ArrayList<>();
        for (SourceColumn column : columns) {
            if (column.resolvedRef != null) {
                scoped.add(column);
            } else {
                scoped.add(SourceColumn.resolved(new ColumnRef(source, column.name)));
            }
        }
        return scoped;
    }

    private boolean tryVisitExternalQueryFunction(SqlServerParser.TableValuedFunctionContext ctx) {
        List<String> parts = identifierParts(ctx.multipartIdentifier());
        if (parts.size() != 1) {
            return false;
        }
        String functionName = parts.get(0).toLowerCase(Locale.ROOT);
        if (!"openquery".equals(functionName) && !"openrowset".equals(functionName)) {
            return false;
        }
        TableRef function = tableRef(ctx.multipartIdentifier());
        inputTables.add(function);

        LineageResult remote = parseExternalQuery(ctx, functionName);
        if (remote == null || hasErrors(remote)) {
            addInputTable(function, ctx.tableAlias(), true);
            return true;
        }

        inputTables.addAll(remote.getInputTables());
        result.setInputTables(new ArrayList<>(inputTables));
        LineageModelUtils.mergeColumnUsages(result, remote);
        registerExternalQueryRelation(function.getName().toLowerCase(Locale.ROOT), ctx.tableAlias(), remote);
        refreshColumnLineage();
        return true;
    }

    private LineageResult parseExternalQuery(SqlServerParser.TableValuedFunctionContext ctx, String functionName) {
        String remoteSql = externalQueryText(ctx, functionName);
        if (remoteSql == null || remoteSql.trim().isEmpty()) {
            return null;
        }
        return new SqlServerDialectParser().parse(remoteSql, ParseOptions.defaults(), new ParseContext());
    }

    private String externalQueryText(SqlServerParser.TableValuedFunctionContext ctx, String functionName) {
        if (ctx.expressionList() == null) {
            return null;
        }
        List<SqlServerParser.ExpressionContext> expressions = ctx.expressionList().expression();
        int queryIndex = "openquery".equals(functionName) ? 1 : expressions.size() - 1;
        if (queryIndex < 0 || queryIndex >= expressions.size()) {
            return null;
        }
        return stringLiteralValue(expressions.get(queryIndex).getText());
    }

    private static boolean hasErrors(LineageResult result) {
        return result.getDiagnostics().stream()
                .anyMatch(diagnostic -> diagnostic.getSeverity() == DiagnosticSeverity.ERROR);
    }

    private void registerExternalQueryRelation(
            String fallbackName,
            SqlServerParser.TableAliasContext aliasCtx,
            LineageResult remote) {
        String alias = tableAlias(aliasCtx);
        String relationName = (alias == null ? fallbackName : alias).toLowerCase(Locale.ROOT);
        visibleRelationCount++;
        visibleRelations.add(VisibleRelation.derived(relationName));
        derivedReferences.add(relationName);
        derivedAliases.put(relationName, relationName);
        if (alias != null) {
            derivedAliases.put(alias.toLowerCase(Locale.ROOT), relationName);
        }

        Map<String, List<ColumnRef>> columns = new LinkedHashMap<>();
        for (ColumnLineage lineage : remote.getColumnLineage()) {
            columns.put(lineage.getTarget().getName(), lineage.getSources());
        }
        derivedColumnLineage.put(relationName, columns);
    }

    private boolean tryVisitXmlNodesFunction(SqlServerParser.TableValuedFunctionContext ctx) {
        List<String> parts = identifierParts(ctx.multipartIdentifier());
        List<String> aliases = tableColumnAliases(ctx.tableAlias());
        String alias = tableAlias(ctx.tableAlias());
        int size = parts.size();
        if (size < 2 || !"nodes".equalsIgnoreCase(parts.get(size - 1)) || alias == null || aliases.size() != 1) {
            return false;
        }
        String receiver = parts.get(size - 2);
        String qualifier = size >= 3 ? parts.get(size - 3) : null;
        List<ColumnRef> sources = receiver.startsWith("@")
                ? Collections.emptyList()
                : columnRefs(Collections.singletonList(new SourceColumn(qualifier, receiver)));
        if (sources == null) {
            return false;
        }
        LineageModelUtils.addColumnUsages(result, ColumnUsageType.JOIN_ON, sources);
        String relationName = alias.toLowerCase(Locale.ROOT);
        xmlNodeRelations.add(relationName);
        derivedColumnLineage.put(relationName, Collections.singletonMap(aliases.get(0), sources));
        addDerivedReference(relationName, ctx.tableAlias());
        return true;
    }

    @Override
    public Void visitValuesTable(SqlServerParser.ValuesTableContext ctx) {
        String alias = tableAlias(ctx.tableAlias());
        String relationName = alias == null ? "$values" + derivedColumnLineage.size() : alias;
        registerValuesRelation(relationName.toLowerCase(Locale.ROOT), ctx.valuesClause(), tableColumnAliases(ctx.tableAlias()));
        addDerivedReference(relationName, ctx.tableAlias());
        result.setInputTables(new ArrayList<>(inputTables));
        return null;
    }

    @Override
    public Void visitAliasedQuery(SqlServerParser.AliasedQueryContext ctx) {
        String alias = tableAlias(ctx.tableAlias());
        String relationName = alias == null ? "$subquery" + derivedColumnLineage.size() : alias;
        registerDerivedRelation(relationName.toLowerCase(Locale.ROOT), ctx.query(), tableColumnAliases(ctx.tableAlias()));
        addDerivedReference(relationName, ctx.tableAlias());
        return null;
    }

    @Override
    public Void visitRelation(SqlServerParser.RelationContext ctx) {
        int relationStart = visibleRelations.size();
        visit(ctx.relationPrimary());
        hasTransformedJoinInput |= !ctx.tableOperator().isEmpty();
        for (SqlServerParser.TableOperatorContext operator : ctx.tableOperator()) {
            registerTableOperator(operator);
        }
        for (SqlServerParser.JoinRelationContext join : ctx.joinRelation()) {
            visit(join.relationPrimary());
            if (join.joinCriteria() != null) {
                collectJoinColumnUsages(join.joinCriteria(), relationStart);
            }
        }
        return null;
    }

    private void registerTableOperator(SqlServerParser.TableOperatorContext ctx) {
        if (ctx.pivotClause() != null) {
            registerPivotRelation(ctx.pivotClause());
        } else if (ctx.unpivotClause() != null) {
            registerUnpivotRelation(ctx.unpivotClause());
        }
    }

    private void registerPivotRelation(SqlServerParser.PivotClauseContext ctx) {
        String alias = tableAlias(ctx.tableAlias());
        if (alias == null) {
            return;
        }
        List<ColumnRef> aggregateRefs = resolveSources(sourceColumns(ctx.expression()));
        List<ColumnRef> pivotKeyRefs = resolveSources(sourceColumns(ctx.multipartIdentifier()));
        Map<String, List<ColumnRef>> columns = new LinkedHashMap<>();
        for (SqlServerParser.PivotInItemContext item : ctx.pivotInItem()) {
            columns.put(cleanIdentifier(item.getText()), mergeRefs(aggregateRefs, pivotKeyRefs));
        }
        registerOperatorRelation(alias.toLowerCase(Locale.ROOT), columns, ctx.tableAlias());
    }

    private void registerUnpivotRelation(SqlServerParser.UnpivotClauseContext ctx) {
        String alias = tableAlias(ctx.tableAlias());
        if (alias == null) {
            return;
        }
        List<ColumnRef> inputRefs = resolveSources(sourceColumns(ctx.identifierList()));
        Map<String, List<ColumnRef>> columns = new LinkedHashMap<>();
        List<String> valueParts = identifierParts(ctx.multipartIdentifier(0));
        List<String> labelParts = identifierParts(ctx.multipartIdentifier(1));
        columns.put(valueParts.get(valueParts.size() - 1), inputRefs == null ? new ArrayList<>() : inputRefs);
        columns.put(labelParts.get(labelParts.size() - 1), inputRefs == null ? new ArrayList<>() : inputRefs);
        registerOperatorRelation(alias.toLowerCase(Locale.ROOT), columns, ctx.tableAlias());
    }

    private void registerOperatorRelation(String alias, Map<String, List<ColumnRef>> columns, SqlServerParser.TableAliasContext aliasCtx) {
        derivedColumnLineage.put(alias, columns);
        addDerivedReference(alias, aliasCtx);
    }

    private List<ColumnRef> mergeRefs(List<ColumnRef> left, List<ColumnRef> right) {
        return LineageModelUtils.mergeColumnRefs(
                left == null ? Collections.emptyList() : left,
                right == null ? Collections.emptyList() : right);
    }

    private List<SourceColumn> sourceColumns(SqlServerParser.MultipartIdentifierContext ctx) {
        List<String> parts = identifierParts(ctx);
        if (parts.isEmpty()) {
            return new ArrayList<>();
        }
        String name = parts.get(parts.size() - 1);
        String qualifier = parts.size() >= 2 ? parts.get(parts.size() - 2) : null;
        List<SourceColumn> columns = new ArrayList<>();
        columns.add(new SourceColumn(qualifier, name));
        return columns;
    }

    private List<SourceColumn> sourceColumns(SqlServerParser.IdentifierListContext ctx) {
        List<SourceColumn> columns = new ArrayList<>();
        for (SqlServerParser.IdentifierContext identifier : ctx.identifier()) {
            columns.add(new SourceColumn(null, cleanIdentifier(identifier)));
        }
        return columns;
    }

    @Override
    public Void visitScalarSubquery(SqlServerParser.ScalarSubqueryContext ctx) {
        addSubqueryInputs(ctx.query(), true);
        return null;
    }

    @Override
    public Void visitExistsExpr(SqlServerParser.ExistsExprContext ctx) {
        addSubqueryInputs(ctx.query(), true);
        return null;
    }

    @Override
    public Void visitPredicate(SqlServerParser.PredicateContext ctx) {
        if (ctx.query() == null) {
            return visitChildren(ctx);
        }
        addSubqueryInputs(ctx.query(), true);
        return null;
    }

    @Override
    public Void visitQuerySpecification(SqlServerParser.QuerySpecificationContext ctx) {
        boolean positional = ctx.selectClause() == positionalInsertSelect;
        if (ctx.fromClause() == null || (!positional && !containsSubquery(ctx.selectClause()))) {
            return visitChildren(ctx);
        }
        Set<TableRef> priorInputs = new LinkedHashSet<>(inputTables);
        visit(ctx.fromClause());
        Set<TableRef> scopedInputs = new LinkedHashSet<>(inputTables);
        if (!positional) {
            inputTables.retainAll(priorInputs);
        }
        for (ParseTree child : ctx.children) {
            if (child == ctx.fromClause()) {
                inputTables.addAll(scopedInputs);
                result.setInputTables(new ArrayList<>(inputTables));
            } else {
                visit(child);
            }
        }
        return null;
    }

    @Override
    public Void visitSelectClause(SqlServerParser.SelectClauseContext ctx) {
        List<SqlServerParser.SelectItemContext> items = ctx.selectItemList().selectItem();
        for (int i = 0; i < items.size(); i++) {
            SqlServerParser.SelectItemContext item = items.get(i);
            if (item instanceof SqlServerParser.SelectExpressionContext) {
                SqlServerParser.SelectExpressionContext selected = (SqlServerParser.SelectExpressionContext) item;
                boolean positional = ctx == positionalInsertSelect && i < insertTargetColumns.size();
                if (!containsSubquery(selected.expression())) {
                    referenceCandidates.addAll(sourceColumns(selected.expression()));
                }
                Projection projection = projection(selected, i, positional);
                outputColumnNames.add(projection == null ? selected.expression().getText() : projection.targetColumn);
                if (projection == null && ctx == setBranchSelect) {
                    SqlServerParser.ExpressionContext expression = selected.expression();
                    projection = new Projection(sourceColumns(expression), "(No column name)", expression.getText(), i);
                }
                if (projection != null) {
                    projection.expressionTree = selected.expression();
                    projections.add(projection);
                }
            } else if (item instanceof SqlServerParser.SelectQualifiedStarContext) {
                SqlServerParser.SelectQualifiedStarContext star = (SqlServerParser.SelectQualifiedStarContext) item;
                List<String> parts = new ArrayList<>();
                for (SqlServerParser.IdentifierContext part : star.qualifiedName().identifier()) {
                    parts.add(cleanIdentifier(part));
                }
                SourceColumn wildcard = qualifiedSourceColumn(parts, "*");
                projections.add(new Projection(Collections.singletonList(wildcard),
                        "*", item.getText(), i));
            } else if (item instanceof SqlServerParser.SelectStarContext) {
                projections.add(new Projection(Collections.singletonList(new SourceColumn(null, "*")),
                        "*", item.getText(), i));
            }
        }
        return visitChildren(ctx);
    }

    @Override
    public Void visitSelectIntoClause(SqlServerParser.SelectIntoClauseContext ctx) {
        result.setStatementType(StatementType.CREATE_TABLE_AS_SELECT);
        outputTables.add(tableRef(ctx.multipartIdentifier()));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitWhereClause(SqlServerParser.WhereClauseContext ctx) {
        addColumnUsages(ColumnUsageType.WHERE, sourceColumns(ctx.expression()));
        return visitChildren(ctx);
    }

    @Override
    public Void visitJoinCriteria(SqlServerParser.JoinCriteriaContext ctx) {
        collectJoinColumnUsages(ctx);
        return visitChildren(ctx);
    }

    @Override
    public Void visitGroupByClause(SqlServerParser.GroupByClauseContext ctx) {
        for (SqlServerParser.GroupByItemContext item : ctx.groupByItem()) {
            addColumnUsages(ColumnUsageType.GROUP_BY, sourceColumns(item));
        }
        return visitChildren(ctx);
    }

    @Override
    public Void visitHavingClause(SqlServerParser.HavingClauseContext ctx) {
        addColumnUsages(ColumnUsageType.HAVING, sourceColumns(ctx.expression()));
        return visitChildren(ctx);
    }

    @Override
    public Void visitWindowSpec(SqlServerParser.WindowSpecContext ctx) {
        if (ctx.expressionList() != null) {
            for (SqlServerParser.ExpressionContext expression : ctx.expressionList().expression()) {
                pendingColumnUsages.add(new PendingColumnUsage(
                        ColumnUsageType.WINDOW_PARTITION_BY,
                        sourceColumns(expression)));
            }
        }
        for (SqlServerParser.SortItemContext sortItem : ctx.sortItem()) {
            pendingColumnUsages.add(new PendingColumnUsage(
                    ColumnUsageType.WINDOW_ORDER_BY,
                    sourceColumns(sortItem.expression())));
        }
        return visitChildren(ctx);
    }

    @Override
    public Void visitJsonAggregateOrderBy(SqlServerParser.JsonAggregateOrderByContext ctx) {
        for (SqlServerParser.SortItemContext item : ctx.sortItem()) {
            pendingColumnUsages.add(new PendingColumnUsage(ColumnUsageType.ORDER_BY, sourceColumns(item.expression())));
        }
        return visitChildren(ctx);
    }

    @Override
    public Void visitWithinGroupClause(SqlServerParser.WithinGroupClauseContext ctx) {
        for (SqlServerParser.SortItemContext sortItem : ctx.sortItem()) {
            pendingColumnUsages.add(new PendingColumnUsage(
                    ColumnUsageType.WINDOW_ORDER_BY,
                    sourceColumns(sortItem.expression())));
        }
        return visitChildren(ctx);
    }

    @Override
    public Void visitQueryOrganization(SqlServerParser.QueryOrganizationContext ctx) {
        SqlServerParser.QueryContext query = (SqlServerParser.QueryContext) ctx.getParent();
        SqlServerParser.QueryTermContext term = unwrapSetBranch(query.queryTerm());
        for (SqlServerParser.SortItemContext sortItem : ctx.sortItem()) {
            String sortKey = sortItem.expression().getText();
            if (term instanceof SqlServerParser.SetOperationContext) {
                addSetSortUsage(term, sortKey);
            } else if (sortKey.matches("[0-9]+")) {
                addSelectSortPositionUsage(term, sortPosition(sortKey));
            } else {
                addSelectSortExpressionUsage(sortItem.expression());
            }
        }
        return visitChildren(ctx);
    }

    private void addSelectSortPositionUsage(SqlServerParser.QueryTermContext term, int position) {
        SqlServerParser.SelectClauseContext select = selectClause(term);
        if (select == null || position <= 0) {
            return;
        }
        List<ColumnRef> refs = selectPositionSources(select.selectItemList().selectItem(), position);
        if (refs != null) {
            LineageModelUtils.addColumnUsages(result, ColumnUsageType.ORDER_BY, refs);
        }
    }

    private List<ColumnRef> selectPositionSources(List<SqlServerParser.SelectItemContext> items, int position) {
        for (SqlServerParser.SelectItemContext item : items) {
            if (item instanceof SqlServerParser.SelectExpressionContext) {
                if (position == 1) {
                    SqlServerParser.SelectExpressionContext selected = (SqlServerParser.SelectExpressionContext) item;
                    return columnRefs(sourceColumns(selected.expression()));
                }
                position--;
                continue;
            }
            String qualifier = null;
            if (item instanceof SqlServerParser.SelectQualifiedStarContext) {
                List<SqlServerParser.IdentifierContext> identifiers =
                        ((SqlServerParser.SelectQualifiedStarContext) item).qualifiedName().identifier();
                if (identifiers.size() != 1) {
                    return null;
                }
                qualifier = cleanIdentifier(identifiers.get(0));
            }
            Map<String, List<ColumnRef>> columns = documentWildcardColumns(qualifier);
            if (columns == null || columns.isEmpty()) {
                return null;
            }
            if (position <= columns.size()) {
                return new ArrayList<>(columns.values()).get(position - 1);
            }
            position -= columns.size();
        }
        return null;
    }

    private void addSelectSortExpressionUsage(SqlServerParser.ExpressionContext expression) {
        List<SourceColumn> columns = sourceColumns(expression);
        if (columns.size() == 1 && isDirectColumnExpression(expression)) {
            List<ColumnRef> refs = projectionAliasColumnRefs(columns.get(0));
            if (refs != null) {
                LineageModelUtils.addColumnUsages(result, ColumnUsageType.ORDER_BY, refs);
                return;
            }
        }
        addColumnUsages(ColumnUsageType.ORDER_BY, columns);
    }

    private void addSetSortUsage(SqlServerParser.QueryTermContext term, String sortKey) {
        List<ColumnLineage> columns = result.getColumnLineage();
        if (!sortKey.matches("[0-9]+")) {
            LineageModelUtils.addSetOrderByUsage(result, cleanIdentifier(sortKey));
            return;
        }
        if (columns.isEmpty() || columns.size() != explicitOutputWidth(term)) {
            return;
        }
        int position = sortPosition(sortKey);
        if (position > 0 && position <= columns.size()) {
            LineageModelUtils.addColumnUsages(result, ColumnUsageType.ORDER_BY,
                    columns.get(position - 1).getSources());
        }
    }

    private static int sortPosition(String sortKey) {
        try {
            return Integer.parseInt(sortKey);
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private static int explicitOutputWidth(SqlServerParser.QueryTermContext term) {
        term = unwrapSetBranch(term);
        if (term instanceof SqlServerParser.SetOperationContext) {
            SqlServerParser.SetOperationContext set = (SqlServerParser.SetOperationContext) term;
            int left = explicitOutputWidth(set.left);
            return left == explicitOutputWidth(set.right) ? left : 0;
        }
        SqlServerParser.SelectClauseContext select = explicitBranchSelect(term);
        return select == null ? 0 : select.selectItemList().selectItem().size();
    }

    private static SqlServerParser.SelectClauseContext explicitBranchSelect(SqlServerParser.QueryTermContext term) {
        SqlServerParser.SelectClauseContext select = selectClause(term);
        if (select != null && select.selectItemList().selectItem().stream()
                .allMatch(item -> item instanceof SqlServerParser.SelectExpressionContext)) {
            return select;
        }
        return null;
    }

    private static SqlServerParser.SelectClauseContext selectClause(SqlServerParser.QueryTermContext term) {
        term = unwrapSetBranch(term);
        if (!(term instanceof SqlServerParser.QueryTermDefaultContext)) {
            return null;
        }
        SqlServerParser.QueryPrimaryContext primary = ((SqlServerParser.QueryTermDefaultContext) term).queryPrimary();
        return primary instanceof SqlServerParser.QueryPrimaryDefaultContext
                ? ((SqlServerParser.QueryPrimaryDefaultContext) primary).querySpecification().selectClause() : null;
    }

    private static SqlServerParser.QueryTermContext unwrapSetBranch(SqlServerParser.QueryTermContext term) {
        while (term instanceof SqlServerParser.QueryTermDefaultContext) {
            SqlServerParser.QueryPrimaryContext primary =
                    ((SqlServerParser.QueryTermDefaultContext) term).queryPrimary();
            if (!(primary instanceof SqlServerParser.SubqueryPrimaryContext)) {
                break;
            }
            term = ((SqlServerParser.SubqueryPrimaryContext) primary).query().queryTerm();
        }
        return term;
    }

    // ============ Internal helpers ============

    void finalizeResult() {
        refreshColumnLineage();
        flushPendingColumnUsages();
        reportIncompleteOutputs();
        if (result.getInputTables().isEmpty()) {
            result.setInputTables(new ArrayList<>(inputTables));
        }
        if (result.getOutputTables().isEmpty()) {
            result.setOutputTables(new ArrayList<>(outputTables));
        }
        LineageModelUtils.recordProjectionReferences(result, referenceCandidates, outputColumnNames,
                source -> columnRefs(Collections.singletonList(source)),
                source -> source.qualifier == null ? source.name : source.qualifier + "." + source.name);
    }

    private void reportIncompleteOutputs() {
        List<ColumnLineage> outputs = new ArrayList<>(result.getColumnLineage());
        outputs.addAll(result.getUnresolvedColumns());
        boolean incomplete = false;
        Set<String> names = new LinkedHashSet<>();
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
            String message = "Some output column sources could not be resolved.";
            if (!names.isEmpty()) {
                message += " Affected columns include: " + String.join(", ", names) + ".";
            }
            result.getDiagnostics().add(Diagnostic.warning("COLUMN_LINEAGE_PARTIAL", message));
        }
    }

    private TableRef firstOutputTable() {
        return outputTables.isEmpty() ? null : outputTables.iterator().next();
    }

    private void addInputTable(TableRef table, boolean visibleRelation) {
        addInputTable(table, null, visibleRelation);
    }

    private void addInputTable(TableRef table, SqlServerParser.TableAliasContext aliasCtx, boolean visibleRelation) {
        if (visibleRelation) {
            visibleRelationCount++;
            visibleRelations.add(VisibleRelation.table(table));
        }
        inputTables.add(table);
        tableAliases.put(table.getName().toLowerCase(Locale.ROOT), table);
        String alias = tableAlias(aliasCtx);
        if (alias != null) {
            tableAliases.put(alias.toLowerCase(Locale.ROOT), table);
        } else if (visibleRelation) {
            bindQualifiedTable(table);
        }
        if (visibleRelation && correlatedScope) {
            derivedAliases.remove(table.getName().toLowerCase(Locale.ROOT));
            if (alias != null) {
                derivedAliases.remove(alias.toLowerCase(Locale.ROOT));
            }
        }
        result.setInputTables(new ArrayList<>(inputTables));
        refreshColumnLineage();
    }

    private void addDerivedReference(String rawName, SqlServerParser.TableAliasContext aliasCtx) {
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
        if (correlatedScope) {
            tableAliases.remove(derivedName);
            if (alias != null) {
                tableAliases.remove(alias.toLowerCase(Locale.ROOT));
            }
        }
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

    private void registerDerivedRelation(String name, SqlServerParser.QueryContext query, List<String> columnAliases) {
        LineageResult relationResult = new LineageResult();
        SqlServerLineageVisitor relationVisitor = new SqlServerLineageVisitor(relationResult, context);
        relationVisitor.correlatedScope = true;
        relationVisitor.cteNames.addAll(cteNames);
        relationVisitor.tableAliases.putAll(tableAliases);
        relationVisitor.derivedColumnLineage.putAll(derivedColumnLineage);
        relationVisitor.knownDerivedOutputs.addAll(knownDerivedOutputs);
        relationVisitor.derivedAliases.putAll(derivedAliases);
        if (cteNames.contains(name) && !columnAliases.isEmpty()
                && !relationVisitor.derivedColumnLineage.containsKey(name)) {
            Map<String, List<ColumnRef>> recursiveColumns = new LinkedHashMap<>();
            for (String columnAlias : columnAliases) {
                recursiveColumns.put(columnAlias, new ArrayList<>());
            }
            relationVisitor.derivedColumnLineage.put(name, recursiveColumns);
            relationVisitor.derivedAliases.put(name, name);
        }
        relationVisitor.preserveDerivedPositions = true;
        if (!columnAliases.isEmpty()) {
            relationVisitor.setBranchSelect = selectClause(query.queryTerm());
        }
        relationVisitor.visit(query);
        relationVisitor.refreshColumnLineage();

        Map<String, List<ColumnRef>> columns = new LinkedHashMap<>();
        List<ColumnLineage> lineages = relationResult.getColumnLineage();
        int width = explicitOutputWidth(query.queryTerm());
        if (columnAliases.isEmpty()) {
            for (ColumnLineage lineage : lineages) {
                columns.put(lineage.getTarget().getName(), lineage.getSources());
            }
        } else {
            SqlServerParser.SelectClauseContext select = relationVisitor.setBranchSelect;
            if (select != null && width == 0) {
                lineages = relationVisitor.positionalDerivedLineages(select);
            } else if (width == 0) {
                lineages = Collections.emptyList();
            }
            columns.putAll(LineageModelUtils.bindDerivedColumnAliases(lineages, columnAliases,
                    table -> context == null ? null : context.getTableColumns().get(catalogTableKey(table))));
            if (select != null && width == 0 && columns.values().stream().noneMatch(ColumnSources::isIncomplete)) {
                width = columns.size();
            }
        }
        derivedColumnLineage.put(name, columns);
        if (width > 0 && width == columns.size()
                && (!columnAliases.isEmpty() || width == lineages.size()) && !columns.containsKey("*")) {
            knownDerivedOutputs.add(columns);
        }
        for (TableRef table : relationResult.getInputTables()) {
            addInputTable(table, false);
        }
        LineageModelUtils.mergeColumnUsages(result, relationResult);
    }

    private List<ColumnLineage> positionalDerivedLineages(SqlServerParser.SelectClauseContext select) {
        if (projections.size() != select.selectItemList().selectItem().size()) {
            return Collections.emptyList();
        }
        SqlServerParser.QuerySpecificationContext query = (SqlServerParser.QuerySpecificationContext) select.getParent();
        List<SqlServerParser.RelationContext> relations = query.fromClause() == null ? Collections.emptyList()
                : query.fromClause().relationList().relation();
        TableRef table = singleDirectWildcardSource(relations);
        List<ColumnLineage> lineages = new ArrayList<>();
        for (Projection projection : projections) {
            List<ColumnRef> sources;
            if (projection.wildcard()) {
                SourceColumn wildcard = projection.sourceColumns.get(0);
                TableRef qualified = wildcard.qualifiedKey != null ? tableAliases.get(wildcard.qualifiedKey)
                        : wildcard.qualifier == null ? table
                        : tableAliases.get(wildcard.qualifier.toLowerCase(Locale.ROOT));
                sources = table != null && table.equals(qualified)
                        ? Collections.singletonList(new ColumnRef(table, "*"))
                        : ColumnSources.incomplete(Collections.emptyList());
            } else {
                sources = projectionSources(projection.sourceColumns, projection.expressionTree);
            }
            lineages.add(LineageModelUtils.columnLineage(
                    null, projection.targetColumn, sources, projection.expression));
        }
        return lineages;
    }

    private TableRef singleDirectWildcardSource(List<SqlServerParser.RelationContext> relations) {
        if (relations.size() != 1 || visibleRelations.size() != 1 || visibleRelationCount != 1) {
            return null;
        }
        SqlServerParser.RelationContext relation = relations.get(0);
        return relation.tableOperator().isEmpty() && relation.joinRelation().isEmpty()
                && (relation.relationPrimary() instanceof SqlServerParser.TableNameContext
                    || relation.relationPrimary() instanceof SqlServerParser.TemporalTableNameContext)
                ? visibleRelations.get(0).table : null;
    }

    private void registerValuesRelation(
            String name,
            List<SqlServerParser.ValuesClauseContext> rows,
            List<String> columnAliases) {
        Map<String, List<ColumnRef>> columns = new LinkedHashMap<>();
        if (!rows.isEmpty()) {
            int width = rows.get(0).expressionList().expression().size();
            List<List<ColumnRef>> sources = valuesColumnSources(rows, width);
            for (int i = 0; i < width; i++) {
                String column = i < columnAliases.size() ? columnAliases.get(i) : "column" + (i + 1);
                columns.put(column, sources.get(i));
            }
        }
        derivedColumnLineage.put(name, columns);
    }

    private LineageResult lineageForQueryTerm(SqlServerParser.QueryTermContext queryTerm) {
        LineageResult queryResult = new LineageResult();
        SqlServerLineageVisitor queryVisitor = new SqlServerLineageVisitor(queryResult, context);
        queryVisitor.cteNames.addAll(cteNames);
        queryVisitor.tableAliases.putAll(tableAliases);
        queryVisitor.derivedColumnLineage.putAll(derivedColumnLineage);
        queryVisitor.knownDerivedOutputs.addAll(knownDerivedOutputs);
        queryVisitor.derivedAliases.putAll(derivedAliases);
        queryVisitor.derivedReferences.addAll(derivedReferences);
        queryVisitor.correlatedScope = correlatedScope;
        queryVisitor.setBranchSelect = explicitBranchSelect(queryTerm);
        queryVisitor.visit(queryTerm);
        queryVisitor.finalizeResult();
        return queryResult;
    }

    private void addColumnUsages(ColumnUsageType type, List<SourceColumn> sourceColumns) {
        List<ColumnRef> refs = columnRefs(sourceColumns);
        if (refs == null && (type == ColumnUsageType.WHERE || type == ColumnUsageType.JOIN_ON)) {
            refs = new ArrayList<>();
            for (SourceColumn source : sourceColumns) {
                List<ColumnRef> known = columnRefs(Collections.singletonList(source));
                if (known != null) {
                    refs.addAll(known);
                }
            }
        }
        if (refs != null) {
            LineageModelUtils.addColumnUsages(result, type, refs);
        }
    }

    private List<ColumnRef> projectionAliasColumnRefs(SourceColumn sourceColumn) {
        if (sourceColumn.resolvedRef != null || sourceColumn.qualifier != null || sourceColumn.qualifiedKey != null) {
            return null;
        }
        for (Projection projection : projections) {
            if (projection.targetColumn.equalsIgnoreCase(sourceColumn.name)) {
                return columnRefs(projection.sourceColumns);
            }
        }
        return null;
    }

    private void collectJoinColumnUsages(SqlServerParser.JoinCriteriaContext ctx) {
        collectJoinColumnUsages(ctx, 0);
    }

    private void collectJoinColumnUsages(SqlServerParser.JoinCriteriaContext ctx, int relationStart) {
        if (ctx.expression() != null) {
            addColumnUsages(ColumnUsageType.JOIN_ON, sourceColumns(ctx.expression()));
        } else {
            addUsingColumnUsages(ctx.identifierList(), relationStart);
        }
    }

    private void addUsingColumnUsages(SqlServerParser.IdentifierListContext ctx, int relationStart) {
        List<VisibleRelation> relations = visibleRelationsSince(relationStart);
        if (ctx == null || relations.size() < 2) {
            return;
        }
        List<ColumnRef> refs = new ArrayList<>();
        for (String columnName : identifierNames(ctx)) {
            for (VisibleRelation relation : relations) {
                refs.addAll(usingColumnRefs(relation, columnName));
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
            return new ArrayList<>();
        }
        List<ColumnRef> refs = columns.get(columnName);
        if (refs != null) {
            return refs;
        }
        List<ColumnRef> wildcard = columns.get("*");
        if (wildcard != null && wildcard.size() == 1 && wildcard.get(0).getTable() != null) {
            List<ColumnRef> fallback = new ArrayList<>();
            fallback.add(new ColumnRef(wildcard.get(0).getTable(), columnName));
            return fallback;
        }
        return new ArrayList<>();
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
        int expandedColumns = 0;
        for (Projection projection : projections) {
            if (projection.wildcard()) {
                expandedColumns += expandDerivedWildcard(projection, targetTable, columnLineage, expandedColumns);
                continue;
            }
            List<ColumnRef> sources = projectionSources(projection.sourceColumns, projection.expressionTree);
            String targetColumn = targetColumn(projection.targetColumn, projection.ordinal + expandedColumns);
            ColumnLineage column = LineageModelUtils.columnLineage(
                    targetTable, targetColumn, sources, projection.expression);
            if (sources.isEmpty() && ColumnSources.isIncomplete(sources)
                    && setBranchSelect == null && !preserveDerivedPositions) {
                unresolved.add(column);
            } else {
                columnLineage.add(column);
            }
        }
        result.setColumnLineage(columnLineage);
        result.setUnresolvedColumns(unresolved);
    }

    private int expandDerivedWildcard(Projection projection, TableRef targetTable, List<ColumnLineage> lineage,
                                      int expandedColumns) {
        String qualifier = projection.sourceColumns.get(0).qualifier;
        Map<String, List<ColumnRef>> columns = documentWildcardColumns(qualifier);
        if (columns == null || columns.isEmpty()) {
            return 0;
        }
        int position = projection.ordinal + expandedColumns;
        for (Map.Entry<String, List<ColumnRef>> column : columns.entrySet()) {
            lineage.add(LineageModelUtils.columnLineage(
                    targetTable, targetColumn(column.getKey(), position++), column.getValue(), projection.expression));
        }
        return columns.size() - 1;
    }

    private Map<String, List<ColumnRef>> documentWildcardColumns(String qualifier) {
        String relation = qualifier == null
                ? visibleRelations.size() == 1 ? visibleRelations.get(0).derivedName : null
                : derivedAliases.get(qualifier.toLowerCase(Locale.ROOT));
        return documentTableRelations.contains(relation) ? derivedColumnLineage.get(relation) : null;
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
        result.setColumnLineage(LineageModelUtils.retargetColumnLineage(
                result.getColumnLineage(),
                targetTable,
                insertTargetColumns));
    }

    private String targetColumn(String name, int index) {
        if (index >= 0 && index < insertTargetColumns.size()) {
            return insertTargetColumns.get(index);
        }
        return name;
    }

    private List<ColumnRef> projectionSources(List<SourceColumn> columns, ParseTree expression) {
        List<ColumnRef> sources = columnRefs(columns);
        if (sources != null) {
            List<ColumnRef> distinct = sources.size() < 2
                    ? sources : LineageModelUtils.mergeColumnRefs(Collections.emptyList(), sources);
            return incompleteScalarExpressions.contains(expression)
                    ? ColumnSources.incomplete(distinct) : ColumnSources.complete(distinct);
        }
        List<ColumnRef> known = new ArrayList<>();
        for (SourceColumn column : columns) {
            List<ColumnRef> refs = columnRefs(Collections.singletonList(column));
            if (refs != null) {
                known.addAll(refs);
            }
        }
        return ColumnSources.incomplete(LineageModelUtils.mergeColumnRefs(Collections.emptyList(), known));
    }

    private List<ColumnRef> columnRefs(Projection projection) {
        List<ColumnRef> refs = columnRefs(projection.sourceColumns);
        return refs == null || refs.size() < 2
                ? refs
                : LineageModelUtils.mergeColumnRefs(Collections.emptyList(), refs);
    }

    private List<ColumnRef> columnRefs(List<SourceColumn> sourceColumns) {
        TableRef defaultTable = inputTables.size() == 1
                && (visibleRelationCount <= 1 || hasSingleTableWithXmlNodes())
                ? inputTables.iterator().next()
                : null;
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
            List<ColumnRef> derivedRefs = derivedColumnRefs(sourceColumn);
            if (derivedRefs == null && sourceColumn.qualifier == null && !sourceColumn.name.contains(".")
                    && currentDmlTarget == null && !physicalJoin && !hasTransformedJoinInput
                    && visibleRelations.size() > 1 && visibleRelationCount == visibleRelations.size()) {
                derivedRefs = knownMixedInputColumnRefs(sourceColumn);
            }
            if (derivedRefs != null) {
                incomplete |= ColumnSources.isIncomplete(derivedRefs);
                refs.addAll(derivedRefs);
                continue;
            }
            TableRef table = defaultTable;
            if (sourceColumn.qualifier != null) {
                table = tableAliases.get(sourceColumn.qualifier.toLowerCase(Locale.ROOT));
            } else if (currentDmlTarget != null) {
                table = currentDmlTarget;
            } else if (physicalJoin) {
                String name = hasTransformedJoinInput || sourceColumn.name.contains(".") ? null : sourceColumn.name;
                ColumnRef match = resolvePhysicalJoinColumn(name);
                if (match == null) {
                    return null;
                }
                refs.add(match);
                continue;
            }
            if (table == null) {
                return null;
            }
            refs.add(new ColumnRef(table, sourceColumn.name));
        }
        return incomplete ? ColumnSources.incomplete(refs) : refs;
    }

    private List<ColumnRef> knownMixedInputColumnRefs(SourceColumn sourceColumn) {
        if (context == null || visibleRelations.stream().noneMatch(relation -> relation.table != null)) {
            return null;
        }
        List<ColumnRef> found = null;
        for (VisibleRelation relation : visibleRelations) {
            List<ColumnRef> refs = null;
            if (relation.table != null) {
                Set<String> schema = context.getTableColumns().get(catalogTableKey(relation.table));
                if (schema == null || schema.isEmpty()) {
                    return null;
                }
                for (String column : schema) {
                    if (sourceColumn.name.equalsIgnoreCase(column)) {
                        if (refs != null || !sourceColumn.name.equals(column)) {
                            return ColumnSources.incomplete(Collections.emptyList());
                        }
                        refs = Collections.singletonList(new ColumnRef(relation.table, column));
                    }
                }
            } else {
                Map<String, List<ColumnRef>> columns = derivedColumnLineage.get(relation.derivedName);
                if (!knownDerivedOutputs.contains(columns)) {
                    return null;
                }
                for (Map.Entry<String, List<ColumnRef>> column : columns.entrySet()) {
                    if (sourceColumn.name.equalsIgnoreCase(column.getKey())) {
                        if (refs != null || !sourceColumn.name.equals(column.getKey())) {
                            return ColumnSources.incomplete(Collections.emptyList());
                        }
                        refs = column.getValue();
                    }
                }
            }
            if (refs != null) {
                if (found != null) {
                    return ColumnSources.incomplete(Collections.emptyList());
                }
                found = refs;
            }
        }
        return found == null ? ColumnSources.incomplete(Collections.emptyList()) : found;
    }

    private ColumnRef resolvePhysicalJoinColumn(String name) {
        if (context == null || name == null) {
            return null;
        }
        ColumnRef match = null;
        for (VisibleRelation relation : visibleRelations) {
            Set<String> schema = context.getTableColumns().get(catalogTableKey(relation.table));
            if (schema == null || schema.isEmpty()) {
                return null;
            }
            for (String column : schema) {
                if (name.equalsIgnoreCase(column)) {
                    // ParseContext does not supply the database's identifier collation.
                    if (match != null || !name.equals(column)) {
                        return null;
                    }
                    match = new ColumnRef(relation.table, column);
                }
            }
        }
        return match;
    }

    private static String catalogTableKey(TableRef table) {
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

    private SourceColumn scopedSourceColumn(SourceColumn sourceColumn) {
        if (sourceColumn.resolvedRef != null) {
            return sourceColumn;
        }
        if (sourceColumn.qualifiedKey != null && tableAliases.containsKey(sourceColumn.qualifiedKey)) {
            return new SourceColumn(sourceColumn.qualifiedKey, sourceColumn.name);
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

    private void bindQualifiedTable(TableRef table) {
        if (table.getSchema() == null) {
            return;
        }
        List<String> parts = new ArrayList<>();
        parts.add(table.getSchema());
        parts.add(table.getName());
        tableAliases.put(qualifiedBindingKey(parts), table);
        if (table.getCatalog() != null) {
            parts.add(0, table.getCatalog());
            tableAliases.put(qualifiedBindingKey(parts), table);
        }
    }

    private static SourceColumn qualifiedSourceColumn(List<String> path, String name) {
        String key = path.size() <= 1 ? null
                : qualifiedBindingKey(path.subList(Math.max(0, path.size() - 3), path.size()));
        return new SourceColumn(path.get(path.size() - 1), name, key);
    }

    private static String qualifiedBindingKey(List<String> parts) {
        // Keep bracketed identifier components distinct even when they contain dots.
        return ("\0" + String.join("\0", parts)).toLowerCase(Locale.ROOT);
    }

    private boolean hasSingleTableWithXmlNodes() {
        return !xmlNodeRelations.isEmpty()
                && visibleRelations.stream().filter(relation -> relation.table != null).count() == 1
                && visibleRelations.stream().allMatch(
                    relation -> relation.table != null || xmlNodeRelations.contains(relation.derivedName));
    }

    private List<ColumnRef> derivedColumnRefs(SourceColumn sourceColumn) {
        String derivedName = null;
        if (sourceColumn.qualifier != null) {
            derivedName = derivedAliases.get(sourceColumn.qualifier.toLowerCase(Locale.ROOT));
        } else if (visibleRelationCount == 1 && derivedReferences.size() == 1) {
            derivedName = derivedReferences.iterator().next();
        }
        if (sourceColumn.qualifier == null && derivedName == null) {
            List<ColumnRef> match = null;
            for (String relation : xmlNodeRelations) {
                List<ColumnRef> refs = derivedColumnLineage.get(relation).get(sourceColumn.name);
                if (refs != null) {
                    if (match != null) {
                        return Collections.emptyList();
                    }
                    match = refs;
                }
            }
            return match;
        }
        if (derivedName == null) {
            return null;
        }
        Map<String, List<ColumnRef>> columns = derivedColumnLineage.get(derivedName);
        if (columns == null) {
            return null;
        }
        return columns.get(sourceColumn.name);
    }

    private boolean isCteReference(TableRef table) {
        return table.getCatalog() == null
                && table.getSchema() == null
                && cteNames.contains(table.getName().toLowerCase(Locale.ROOT));
    }

    private List<ColumnLineage> readAssignments(SqlServerParser.AssignmentListContext ctx, TableRef defaultTarget) {
        List<ColumnLineage> lineages = new ArrayList<>();
        for (SqlServerParser.AssignmentContext assignment : ctx.assignment()) {
            collectSubqueryInputs(assignment.expression(), true);
            List<String> parts = identifierParts(assignment.multipartIdentifier());
            String columnName = parts.get(parts.size() - 1);
            TableRef table = defaultTarget;
            if (parts.size() >= 2) {
                String qualifier = parts.get(parts.size() - 2).toLowerCase(Locale.ROOT);
                TableRef resolved = tableAliases.get(qualifier);
                if (resolved != null) {
                    table = resolved;
                }
            }
            List<SourceColumn> sourceColumns = sourceColumns(assignment.expression());
            List<ColumnRef> sources = resolveSources(sourceColumns);
            if (sources == null) {
                sources = new ArrayList<>();
            }
            ColumnRef target = new ColumnRef(table, columnName);
            if (assignment.COMPOUND_ASSIGNMENT() != null) {
                sources = LineageModelUtils.mergeColumnRefs(Collections.singletonList(target), sources);
            }
            ColumnLineage lineage = new ColumnLineage();
            lineage.setTarget(target);
            lineage.setSources(sources);
            lineages.add(lineage);
        }
        return lineages;
    }

    private List<ColumnLineage> readInsertValues(List<SqlServerParser.ValuesClauseContext> rows, TableRef target) {
        if (rows.isEmpty()) {
            return Collections.emptyList();
        }
        List<List<ColumnRef>> sources = valuesColumnSources(rows, insertTargetColumns.size());
        List<ColumnLineage> lineages = new ArrayList<>();
        for (int index = 0; index < insertTargetColumns.size(); index++) {
            lineages.add(LineageModelUtils.columnLineage(
                    target, insertTargetColumns.get(index), sources.get(index), null));
        }
        return lineages;
    }

    private List<List<ColumnRef>> valuesColumnSources(List<SqlServerParser.ValuesClauseContext> rows, int width) {
        List<List<ColumnRef>> sources = new ArrayList<>();
        for (int index = 0; index < width; index++) {
            sources.add(Collections.emptyList());
        }
        for (SqlServerParser.ValuesClauseContext row : rows) {
            collectSubqueryInputs(row);
            List<SqlServerParser.ExpressionContext> expressions = row.expressionList().expression();
            for (int index = 0; index < Math.min(width, expressions.size()); index++) {
                List<ColumnRef> refs = resolveSources(sourceColumns(expressions.get(index)));
                if (refs != null) {
                    sources.set(index, LineageModelUtils.mergeColumnRefs(sources.get(index), refs));
                }
            }
        }
        return sources;
    }

    private List<ColumnLineage> readMergeInsertValues(SqlServerParser.MergeNotMatchedActionContext ctx, TableRef target) {
        List<ColumnLineage> lineages = new ArrayList<>();
        if (ctx.identifierList() == null || ctx.expressionList() == null) {
            return lineages;
        }
        List<String> targetColumns = identifierNames(ctx.identifierList());
        List<SqlServerParser.ExpressionContext> expressions = ctx.expressionList().expression();
        int count = Math.min(targetColumns.size(), expressions.size());
        for (int i = 0; i < count; i++) {
            SqlServerParser.ExpressionContext expression = expressions.get(i);
            if (containsSubquery(expression)) {
                continue;
            }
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
        collectSubqueryInputs(tree, false);
    }

    private void collectSubqueryInputs(ParseTree tree, boolean includeColumnUsages) {
        if (tree instanceof SqlServerParser.ScalarSubqueryContext) {
            addSubqueryInputs(((SqlServerParser.ScalarSubqueryContext) tree).query(), includeColumnUsages);
            return;
        }
        if (tree instanceof SqlServerParser.ExistsExprContext) {
            addSubqueryInputs(((SqlServerParser.ExistsExprContext) tree).query(), includeColumnUsages);
            return;
        }
        SqlServerParser.QueryContext predicateQuery = tree instanceof SqlServerParser.PredicateContext
                ? ((SqlServerParser.PredicateContext) tree).query() : null;
        if (predicateQuery != null) {
            addSubqueryInputs(predicateQuery, includeColumnUsages);
        }
        for (int i = 0; i < tree.getChildCount(); i++) {
            collectSubqueryInputs(tree.getChild(i), includeColumnUsages);
        }
    }

    private void addSubqueryInputs(SqlServerParser.QueryContext query, boolean includeColumnUsages) {
        LineageResult nested = lineageForQuery(query);
        inputTables.addAll(nested.getInputTables());
        result.setInputTables(new ArrayList<>(inputTables));
        if (includeColumnUsages) {
            LineageModelUtils.mergeColumnUsages(result, nested);
        }
    }

    private boolean containsSubquery(ParseTree tree) {
        if (tree instanceof SqlServerParser.ScalarSubqueryContext) {
            return true;
        }
        if (tree instanceof SqlServerParser.ExistsExprContext) {
            return true;
        }
        if (tree instanceof SqlServerParser.PredicateContext) {
            SqlServerParser.PredicateContext predicate = (SqlServerParser.PredicateContext) tree;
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

    private LineageResult lineageForQuery(SqlServerParser.QueryContext query) {
        return subqueryResults.computeIfAbsent(query, this::analyzeSubquery);
    }

    private LineageResult analyzeSubquery(SqlServerParser.QueryContext query) {
        LineageResult queryResult = new LineageResult();
        SqlServerLineageVisitor queryVisitor = new SqlServerLineageVisitor(queryResult, context);
        queryVisitor.correlatedScope = true;
        queryVisitor.cteNames.addAll(cteNames);
        queryVisitor.tableAliases.putAll(tableAliases);
        queryVisitor.derivedColumnLineage.putAll(derivedColumnLineage);
        queryVisitor.knownDerivedOutputs.addAll(knownDerivedOutputs);
        queryVisitor.derivedAliases.putAll(derivedAliases);
        queryVisitor.setBranchSelect = explicitBranchSelect(query.queryTerm());
        queryVisitor.visit(query);
        queryVisitor.finalizeResult();
        return queryResult;
    }

    private Projection projection(SqlServerParser.SelectExpressionContext ctx, int ordinal, boolean positionalInsert) {
        String expression = ctx.expression().getText();
        if (isVariableAssignmentExpression(expression)) {
            return null;
        }
        List<SourceColumn> sourceColumns = sourceColumns(ctx.expression());
        String directColumn = sourceColumns.size() == 1 && isDirectColumnExpression(ctx.expression())
                ? sourceColumns.get(0).name
                : null;
        if (sourceColumns.isEmpty() && ctx.alias == null) {
            return null;
        }
        String targetColumn = directColumn;
        if (ctx.alias != null) {
            targetColumn = cleanIdentifier(ctx.alias);
        } else if (positionalInsert && !sourceColumns.isEmpty() && targetColumn == null) {
            targetColumn = expression;
        }
        if (targetColumn == null) {
            return null;
        }
        Projection projection = new Projection(sourceColumns, targetColumn, expression, ordinal);
        projection.expressionTree = ctx.expression();
        return projection;
    }

    private static boolean isVariableAssignmentExpression(String expression) {
        return expression != null && expression.startsWith("@") && expression.contains("=");
    }

    private static boolean isDirectColumnExpression(SqlServerParser.ExpressionContext expression) {
        if (!(expression.booleanExpression() instanceof SqlServerParser.PredicatedExprContext)) {
            return false;
        }
        SqlServerParser.PredicatedExprContext predicate =
                (SqlServerParser.PredicatedExprContext) expression.booleanExpression();
        if (predicate.predicate() != null
                || !(predicate.valueExpression() instanceof SqlServerParser.ValueExpressionDefaultContext)) {
            return false;
        }
        SqlServerParser.PrimaryExpressionContext primary =
                ((SqlServerParser.ValueExpressionDefaultContext) predicate.valueExpression()).primaryExpression();
        while (primary instanceof SqlServerParser.DereferenceContext) {
            primary = ((SqlServerParser.DereferenceContext) primary).primaryExpression();
        }
        return primary instanceof SqlServerParser.ColumnReferenceContext;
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

    private void addScalarSubquerySourceColumns(SqlServerParser.QueryContext query, Set<SourceColumn> columns) {
        LineageResult subResult = lineageForQuery(query);
        if (subResult.getColumnLineage().isEmpty() || LineageModelUtils.hasIncompleteColumnSources(subResult)) {
            ParseTree expression = query.getParent();
            while (expression != null && incompleteScalarExpressions.add(expression)) {
                expression = expression.getParent();
            }
        }
        for (ColumnLineage lineage : subResult.getColumnLineage()) {
            for (ColumnRef source : lineage.getSources()) {
                if (source.getTable() != null) {
                    columns.add(SourceColumn.resolved(source));
                }
            }
        }
    }

    private void collectSourceColumns(ParseTree tree, Set<SourceColumn> columns) {
        if (tree instanceof SqlServerParser.ColumnReferenceContext) {
            SqlServerParser.ColumnReferenceContext colRef = (SqlServerParser.ColumnReferenceContext) tree;
            String column = cleanIdentifier(colRef.identifier());
            if (!isSqlServerGeneratedExpression(column)) {
                columns.add(new SourceColumn(null, column));
            }
            return;
        }
        if (tree instanceof SqlServerParser.DereferenceContext) {
            SqlServerParser.DereferenceContext deref = (SqlServerParser.DereferenceContext) tree;
            List<String> parts = collectDereferenceParts(deref);
            if (parts.size() >= 2) {
                String name = parts.get(parts.size() - 1);
                if (!isSqlServerGeneratedExpression(name)) {
                    columns.add(qualifiedSourceColumn(parts.subList(0, parts.size() - 1), name));
                }
            } else if (parts.size() == 1) {
                String column = parts.get(0);
                if (!isSqlServerGeneratedExpression(column)) {
                    columns.add(new SourceColumn(null, column));
                }
            }
            return;
        }
        if (tree instanceof SqlServerParser.ScalarSubqueryContext) {
            SqlServerParser.ScalarSubqueryContext subquery = (SqlServerParser.ScalarSubqueryContext) tree;
            addScalarSubquerySourceColumns(subquery.query(), columns);
            return;
        }
        if (tree instanceof SqlServerParser.FunctionCallContext) {
            SqlServerParser.FunctionCallContext function = (SqlServerParser.FunctionCallContext) tree;
            if (isDatePartFunction(function) && function.expressionList() != null) {
                List<SqlServerParser.ExpressionContext> args = function.expressionList().expression();
                for (int i = 1; i < args.size(); i++) {
                    collectSourceColumns(args.get(i), columns);
                }
                if (function.windowSpec() != null) {
                    collectSourceColumns(function.windowSpec(), columns);
                }
                if (function.withinGroupClause() != null) {
                    collectSourceColumns(function.withinGroupClause(), columns);
                }
                return;
            }
        }
        if (tree instanceof SqlServerParser.FunctionCallContext) {
            SqlServerParser.FunctionCallContext function = (SqlServerParser.FunctionCallContext) tree;
            collectSourceColumns(function.expressionList(), columns);
            if (function.withinGroupClause() != null) {
                collectSourceColumns(function.withinGroupClause(), columns);
            }
            if (function.windowSpec() != null) {
                collectSourceColumns(function.windowSpec(), columns);
            }
            return;
        }
        if (tree instanceof SqlServerParser.FunctionCallEmptyContext) {
            SqlServerParser.FunctionCallEmptyContext function = (SqlServerParser.FunctionCallEmptyContext) tree;
            if (function.withinGroupClause() != null) {
                collectSourceColumns(function.withinGroupClause(), columns);
            }
            if (function.windowSpec() != null) {
                collectSourceColumns(function.windowSpec(), columns);
            }
            return;
        }
        if (tree instanceof SqlServerParser.FunctionCallStarContext) {
            SqlServerParser.FunctionCallStarContext function = (SqlServerParser.FunctionCallStarContext) tree;
            if (function.withinGroupClause() != null) {
                collectSourceColumns(function.withinGroupClause(), columns);
            }
            if (function.windowSpec() != null) {
                collectSourceColumns(function.windowSpec(), columns);
            }
            return;
        }
        if (tree instanceof SqlServerParser.CollateExpressionContext) {
            SqlServerParser.CollateExpressionContext collate = (SqlServerParser.CollateExpressionContext) tree;
            collectSourceColumns(collate.valueExpression(), columns);
            return;
        }
        if (tree instanceof SqlServerParser.ExistsExprContext) {
            SqlServerParser.ExistsExprContext exists = (SqlServerParser.ExistsExprContext) tree;
            LineageResult subResult = lineageForQuery(exists.query());
            for (io.github.linesql.core.model.ColumnUsage usage : subResult.getColumnUsages()) {
                if (usage.getColumn() != null && usage.getColumn().getTable() != null) {
                    columns.add(SourceColumn.resolved(usage.getColumn()));
                }
            }
            return;
        }
        if (tree instanceof SqlServerParser.PredicateContext) {
            SqlServerParser.PredicateContext predicate = (SqlServerParser.PredicateContext) tree;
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
                addScalarSubquerySourceColumns(predicate.query(), columns);
                return;
            }
        }
        for (int i = 0; i < tree.getChildCount(); i++) {
            collectSourceColumns(tree.getChild(i), columns);
        }
    }

    private static boolean isDatePartFunction(SqlServerParser.FunctionCallContext ctx) {
        String name = cleanIdentifier(ctx.functionName().getText()).toLowerCase(Locale.ROOT);
        return "dateadd".equals(name)
                || "datediff".equals(name)
                || "datediff_big".equals(name)
                || "datename".equals(name)
                || "datepart".equals(name)
                || "datetrunc".equals(name)
                || "date_bucket".equals(name);
    }

    private static boolean isSqlServerGeneratedExpression(String column) {
        String normalized = column.toLowerCase(Locale.ROOT);
        return normalized.startsWith("@")
                || "null".equals(normalized)
                || "true".equals(normalized)
                || "false".equals(normalized)
                || "default".equals(normalized)
                || "$action".equals(normalized)
                || "@@rowcount".equals(normalized)
                || "@@identity".equals(normalized)
                || "@@spid".equals(normalized);
    }

    private List<String> collectDereferenceParts(SqlServerParser.DereferenceContext ctx) {
        List<String> parts = new ArrayList<>();
        ParseTree base = ctx.primaryExpression();
        collectPrimaryParts(base, parts);
        parts.add(cleanIdentifier(ctx.identifier()));
        return parts;
    }

    private void collectPrimaryParts(ParseTree tree, List<String> parts) {
        if (tree instanceof SqlServerParser.DereferenceContext) {
            SqlServerParser.DereferenceContext deref = (SqlServerParser.DereferenceContext) tree;
            collectPrimaryParts(deref.primaryExpression(), parts);
            parts.add(cleanIdentifier(deref.identifier()));
        } else if (tree instanceof SqlServerParser.ColumnReferenceContext) {
            SqlServerParser.ColumnReferenceContext colRef = (SqlServerParser.ColumnReferenceContext) tree;
            parts.add(cleanIdentifier(colRef.identifier()));
        }
    }

    // ============ Utility ============

    private TableRef tableRef(SqlServerParser.MultipartIdentifierContext ctx) {
        return qualifyTable(rawTableRef(ctx));
    }

    private TableRef qualifyTable(TableRef table) {
        if (context == null || table.getCatalog() != null
                || table.getName().startsWith("#") || table.getName().startsWith("@")) {
            return table;
        }
        String schema = table.getSchema() == null ? context.getDefaultSchema() : table.getSchema();
        return new TableRef(context.getDefaultCatalog(), schema, table.getName());
    }

    private static TableRef rawTableRef(SqlServerParser.MultipartIdentifierContext ctx) {
        List<String> parts = identifierParts(ctx);
        return LineageModelUtils.tableRefFromParts(parts);
    }

    private TableRef tableRefFromExpressionText(String text) {
        String trimmed = text == null ? "" : text.trim();
        if (trimmed.isEmpty() || trimmed.contains("(") || trimmed.contains(")") || trimmed.contains(",")) {
            return null;
        }
        List<String> parts = new ArrayList<>();
        for (String part : trimmed.split("\\.")) {
            String cleaned = cleanIdentifier(part);
            if (cleaned.isEmpty()) {
                return null;
            }
            parts.add(cleaned);
        }
        return qualifyTable(LineageModelUtils.tableRefFromParts(parts));
    }

    private void collectStaticRoutineBodyLineage(String text) {
        if (text == null || text.trim().isEmpty()) {
            return;
        }
        String sql = routineSqlWithoutCommentsAndLiterals(text);
        collectRoutineTables(sql, ROUTINE_INPUT_TABLE_PATTERN, inputTables);
        collectRoutineTables(sql, ROUTINE_INSERT_TARGET_PATTERN, outputTables);
        collectRoutineTables(sql, ROUTINE_UPDATE_TARGET_PATTERN, outputTables);
        collectRoutineTables(sql, ROUTINE_DELETE_TARGET_PATTERN, outputTables);
        collectRoutineTables(sql, ROUTINE_MERGE_TARGET_PATTERN, outputTables);
    }

    private void collectRoutineTables(String text, Pattern pattern, Set<TableRef> tables) {
        Matcher matcher = pattern.matcher(text);
        while (matcher.find()) {
            TableRef table = routineTableRef(matcher.group(1));
            if (table != null) {
                tables.add(qualifyTable(table));
            }
        }
    }

    private static TableRef routineTableRef(String rawName) {
        if (rawName == null) {
            return null;
        }
        List<String> parts = new ArrayList<>();
        Matcher identifiers = ROUTINE_IDENTIFIER_PART_PATTERN.matcher(rawName);
        while (identifiers.find()) {
            String cleaned = cleanIdentifier(identifiers.group());
            if (cleaned.isEmpty() || isIgnoredRoutineObjectName(cleaned)) {
                return null;
            }
            parts.add(cleaned);
        }
        if (parts.isEmpty() || isIgnoredRoutineObjectName(parts.get(parts.size() - 1))) {
            return null;
        }
        return LineageModelUtils.tableRefFromParts(parts);
    }

    private static boolean isIgnoredRoutineObjectName(String name) {
        String normalized = name.toLowerCase(Locale.ROOT);
        return normalized.startsWith("@")
                || normalized.startsWith("#")
                || "select".equals(normalized)
                || "with".equals(normalized)
                || "deleted".equals(normalized)
                || "inserted".equals(normalized)
                || "openjson".equals(normalized)
                || "openquery".equals(normalized)
                || "openrowset".equals(normalized)
                || "string_split".equals(normalized);
    }

    private static String originalText(ParserRuleContext ctx) {
        return ctx.start.getInputStream().getText(Interval.of(ctx.start.getStartIndex(), ctx.stop.getStopIndex()));
    }

    private static int executeRoutineEnd(List<? extends Token> tokens) {
        int index = isNamedExecArgument(tokens, 1) ? 3 : 1;
        if (index >= tokens.size() || !isExecuteIdentifier(tokens.get(index))) {
            return -1;
        }
        while (index + 2 < tokens.size() && tokens.get(index + 1).getType() == SqlServerLineageLexer.DOT
                && isExecuteIdentifier(tokens.get(index + 2))) {
            index += 2;
        }
        return index;
    }

    private static boolean isExecuteIdentifier(Token token) {
        int type = token.getType();
        return type == SqlServerLineageLexer.IDENTIFIER || type == SqlServerLineageLexer.BACKQUOTED_IDENTIFIER
                || type == SqlServerLineageLexer.DOUBLE_QUOTED_IDENTIFIER;
    }

    private static boolean isNamedExecArgument(List<? extends Token> tokens, int index) {
        return index + 2 < tokens.size() && tokens.get(index).getType() == SqlServerLineageLexer.VARIABLE_IDENTIFIER
                && tokens.get(index + 1).getType() == SqlServerLineageLexer.EQ;
    }

    private static String executeLiteralArgument(List<? extends Token> tokens, int start, String parameter, int ordinal) {
        String positional = null;
        int position = 0;
        for (int i = start; i < tokens.size(); i++) {
            Token token = tokens.get(i);
            if (isNamedExecArgument(tokens, i)) {
                if (parameter.equalsIgnoreCase(token.getText())) {
                    return executeStringLiteral(tokens.get(i + 2));
                }
            } else if (position++ == ordinal) {
                positional = executeStringLiteral(token);
            }
            while (i < tokens.size() && tokens.get(i).getType() != SqlServerLineageLexer.COMMA) {
                i++;
            }
        }
        return positional;
    }

    private static String executeStringLiteral(Token token) {
        return token.getType() == SqlServerLineageLexer.STRING_LITERAL ? stringLiteralValue(token.getText()) : null;
    }

    private TableRef metadataExecObject(String routine, List<? extends Token> tokens, int start) {
        if ("sp_tables".equals(routine) || "sp_helpdb".equals(routine) || "sp_helpserver".equals(routine)
                || "sp_who".equals(routine) || "sp_describe_first_result_set".equals(routine)) {
            return null;
        }
        if ("sp_columns".equals(routine)) {
            String table = executeLiteralArgument(tokens, start, "@table_name", 0);
            if (table == null || table.isEmpty() || table.contains("%")) {
                return null;
            }
            String owner = executeLiteralArgument(tokens, start, "@table_owner", 1);
            String database = executeLiteralArgument(tokens, start, "@table_qualifier", 2);
            return qualifyTable(new TableRef(database, owner, table));
        }
        return tableRefFromExpressionText(executeLiteralArgument(tokens, start, "@objname", 0));
    }

    private TableRef dbccMetadataObject(String text) {
        Matcher matcher = DBCC_TABLE_STRING_ARGUMENT_PATTERN.matcher(text);
        if (!matcher.find()) {
            return null;
        }
        return tableRefFromExpressionText(matcher.group(1));
    }

    private static String routineSqlWithoutCommentsAndLiterals(String text) {
        SqlServerLineageLexer lexer = new SqlServerLineageLexer(CharStreams.fromString(text));
        lexer.removeErrorListeners();
        StringBuilder sql = new StringBuilder(text.length());
        int previousEnd = 0;
        for (Token token = lexer.nextToken(); token.getType() != Token.EOF; token = lexer.nextToken()) {
            boolean literal = token.getType() == SqlServerLineageLexer.STRING_LITERAL;
            if (token.getStartIndex() > previousEnd || literal) {
                sql.append(' ');
            }
            if (!literal) {
                sql.append(token.getText());
            }
            previousEnd = token.getStopIndex() + 1;
        }
        return sql.toString();
    }

    private static TableRef tableInSchema(SqlServerParser.MultipartIdentifierContext ctx, String schema) {
        List<String> parts = identifierParts(ctx);
        if (parts.isEmpty()) {
            return LineageModelUtils.tableRefFromParts(parts);
        }
        if (parts.size() == 1) {
            parts.add(0, schema);
        } else {
            parts.set(parts.size() - 2, schema);
        }
        return LineageModelUtils.tableRefFromParts(parts);
    }

    private static List<String> identifierParts(SqlServerParser.MultipartIdentifierContext ctx) {
        List<String> parts = new ArrayList<>();
        for (SqlServerParser.IdentifierContext id : ctx.identifier()) {
            parts.add(cleanIdentifier(id));
        }
        return parts;
    }

    private static String tableAlias(SqlServerParser.TableAliasContext ctx) {
        if (ctx == null || ctx.strictIdentifier() == null) {
            return null;
        }
        return cleanIdentifier(ctx.strictIdentifier().getText());
    }

    private static List<String> cteColumnAliases(SqlServerParser.NamedQueryContext ctx) {
        List<String> aliases = new ArrayList<>();
        if (ctx.columnAliases != null) {
            for (SqlServerParser.IdentifierContext id : ctx.columnAliases.identifier()) {
                aliases.add(cleanIdentifier(id));
            }
        }
        return aliases;
    }

    private static List<String> tableColumnAliases(SqlServerParser.TableAliasContext ctx) {
        List<String> aliases = new ArrayList<>();
        if (ctx != null && ctx.identifierList() != null) {
            for (SqlServerParser.IdentifierContext id : ctx.identifierList().identifier()) {
                aliases.add(cleanIdentifier(id));
            }
        }
        return aliases;
    }

    private static List<String> identifierNames(SqlServerParser.IdentifierListContext ctx) {
        List<String> names = new ArrayList<>();
        for (SqlServerParser.IdentifierContext id : ctx.identifier()) {
            names.add(cleanIdentifier(id));
        }
        return names;
    }

    private static String cleanIdentifier(SqlServerParser.IdentifierContext ctx) {
        return cleanIdentifier(ctx.getText());
    }

    private static String cleanIdentifier(String text) {
        String value = text.trim();
        if (value.length() >= 2 && value.startsWith("[") && value.endsWith("]")) {
            return value.substring(1, value.length() - 1).replace("]]", "]");
        }
        if (value.length() >= 2 && value.startsWith("`") && value.endsWith("`")) {
            return value.substring(1, value.length() - 1).replace("``", "`");
        }
        if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
            return value.substring(1, value.length() - 1).replace("\"\"", "\"");
        }
        return value;
    }

    private static String stringLiteralValue(String text) {
        String value = text == null ? "" : text.trim();
        if (value.regionMatches(true, 0, "N'", 0, 2)) {
            value = value.substring(1);
        }
        if (value.length() >= 2 && value.startsWith("'") && value.endsWith("'")) {
            return value.substring(1, value.length() - 1)
                    .replace("''", "'");
        }
        return null;
    }

    private static class Projection {
        final List<SourceColumn> sourceColumns;
        final String targetColumn;
        final String expression;
        final int ordinal;
        ParseTree expressionTree;

        Projection(List<SourceColumn> sourceColumns, String targetColumn, String expression, int ordinal) {
            this.sourceColumns = sourceColumns;
            this.targetColumn = targetColumn;
            this.expression = expression;
            this.ordinal = ordinal;
        }
        boolean wildcard() {
            return "*".equals(targetColumn) && sourceColumns.size() == 1 && "*".equals(sourceColumns.get(0).name);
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
        final String qualifiedKey;

        SourceColumn(String qualifier, String name) {
            this(qualifier, name, null);
        }

        SourceColumn(String qualifier, String name, String qualifiedKey) {
            this(null, qualifier, name, qualifiedKey);
        }

        private SourceColumn(ColumnRef resolvedRef, String qualifier, String name, String qualifiedKey) {
            this.resolvedRef = resolvedRef;
            this.qualifier = qualifier;
            this.name = name;
            this.qualifiedKey = qualifiedKey;
        }

        static SourceColumn resolved(ColumnRef ref) {
            return new SourceColumn(ref, null, ref.getName(), null);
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
            return Objects.equals(resolvedRef, that.resolvedRef)
                    && Objects.equals(qualifier, that.qualifier)
                    && Objects.equals(name, that.name)
                    && Objects.equals(qualifiedKey, that.qualifiedKey);
        }

        @Override
        public int hashCode() {
            return Objects.hash(resolvedRef, qualifier, name, qualifiedKey);
        }
    }

    private static class VisibleRelation {
        final TableRef table;
        final String derivedName;

        private VisibleRelation(TableRef table, String derivedName) {
            this.table = table;
            this.derivedName = derivedName;
        }

        static VisibleRelation table(TableRef table) {
            return new VisibleRelation(table, null);
        }

        static VisibleRelation derived(String derivedName) {
            return new VisibleRelation(null, derivedName);
        }
    }
}
