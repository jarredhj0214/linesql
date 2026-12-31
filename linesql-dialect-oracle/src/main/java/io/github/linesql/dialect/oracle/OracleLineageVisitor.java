package io.github.linesql.dialect.oracle;

import io.github.linesql.core.model.ColumnLineage;
import io.github.linesql.core.model.ColumnRef;
import io.github.linesql.core.model.ColumnSources;
import io.github.linesql.core.model.ColumnUsageType;
import io.github.linesql.core.model.Diagnostic;
import io.github.linesql.core.model.LineageResult;
import io.github.linesql.core.model.ParseContext;
import io.github.linesql.core.model.StatementType;
import io.github.linesql.core.model.TableRef;
import io.github.linesql.core.util.LineageModelUtils;
import io.github.linesql.core.util.OracleQuotedLiterals;
import io.github.linesql.dialect.oracle.antlr.OracleParser;
import io.github.linesql.dialect.oracle.antlr.OracleParserBaseVisitor;
import org.antlr.v4.runtime.tree.ParseTree;
import org.antlr.v4.runtime.misc.Interval;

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
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

class OracleLineageVisitor extends OracleParserBaseVisitor<Void> {
    private static final Pattern ANONYMOUS_INPUT_TABLE_PATTERN = Pattern.compile(
            "(?i)\\b(?:FROM|JOIN|USING|UPDATE)\\s+((?:\"[^\"]+\"|[A-Za-z_][A-Za-z0-9_$#]*)(?:\\s*\\.\\s*(?:\"[^\"]+\"|[A-Za-z_][A-Za-z0-9_$#]*)){0,2})");
    private static final Pattern ANONYMOUS_INSERT_TARGET_PATTERN = Pattern.compile(
            "(?i)\\bINSERT\\s+(?:/\\*\\+.*?\\*/\\s*)?(?:INTO\\s+)?((?:\"[^\"]+\"|[A-Za-z_][A-Za-z0-9_$#]*)(?:\\s*\\.\\s*(?:\"[^\"]+\"|[A-Za-z_][A-Za-z0-9_$#]*)){0,2})");
    private static final Pattern ANONYMOUS_DELETE_TARGET_PATTERN = Pattern.compile(
            "(?i)\\bDELETE\\s+FROM\\s+((?:\"[^\"]+\"|[A-Za-z_][A-Za-z0-9_$#]*)(?:\\s*\\.\\s*(?:\"[^\"]+\"|[A-Za-z_][A-Za-z0-9_$#]*)){0,2})");
    private static final Pattern DBMS_STATS_TABLE_CALL_PATTERN = Pattern.compile(
            "(?is)\\bDBMS_STATS\\s*\\.\\s*(?:GATHER|DELETE|LOCK|UNLOCK)_TABLE_STATS\\s*\\((.*?)\\)");
    private static final Pattern DBMS_STATS_OWNNAME_PATTERN = Pattern.compile("(?is)\\bownname\\s*=>\\s*'([^']+)'");
    private static final Pattern DBMS_STATS_TABNAME_PATTERN = Pattern.compile("(?is)\\btabname\\s*=>\\s*'([^']+)'");
    private static final String CATALOG_IDENTIFIER = "(?:\"(?:\"\"|[^\"])*\"|[A-Za-z_][A-Za-z0-9_$#]*)";
    private static final Pattern CATALOG_OUTPUT_COLUMN = Pattern.compile("(?:" + CATALOG_IDENTIFIER + "\\.)*(" + CATALOG_IDENTIFIER + ")");
    private static final Pattern STRING_ARGUMENT_PATTERN = Pattern.compile("'([^']*)'");

    private final LineageResult result;
    private final ParseContext context;
    private final Set<ParseTree> incompleteScalarExpressions = new LinkedHashSet<>();
    private boolean preserveDerivedPositions;
    private final List<SourceColumn> referenceCandidates = new ArrayList<>();
    private final List<String> outputColumnNames = new ArrayList<>();
    private final Set<TableRef> inputTables = new LinkedHashSet<>();
    private final Set<TableRef> outputTables = new LinkedHashSet<>();
    private final Map<String, TableRef> tableAliases = new LinkedHashMap<>();
    private final Set<String> cteNames = new LinkedHashSet<>();
    private final Set<String> documentTableRelations = new LinkedHashSet<>();
    private final Map<String, Map<String, List<ColumnRef>>> derivedColumnLineage = new LinkedHashMap<>();
    private final Map<Map<String, List<ColumnRef>>, Map<String, List<ColumnRef>>> knownDerivedOutputs =
            new IdentityHashMap<>();
    private final Map<String, String> derivedAliases = new LinkedHashMap<>();
    private final Set<String> derivedReferences = new LinkedHashSet<>();
    private final Map<OracleParser.QueryContext, OracleLineageVisitor> analyzedSubqueries = new IdentityHashMap<>();
    private final Set<String> matchPatternVariables = new LinkedHashSet<>();
    private final List<Projection> projections = new ArrayList<>();
    private final List<String> insertTargetColumns = new ArrayList<>();
    private final List<VisibleRelation> visibleRelations = new ArrayList<>();
    private Map<String, List<SourceColumn>> namedWindowSources = new LinkedHashMap<>();
    private final List<PendingColumnUsage> pendingColumnUsages = new ArrayList<>();
    private final Map<OracleParser.RelationContext, Map<String, List<ColumnRef>>> relationJoinKeys =
            new IdentityHashMap<>();
    private Map<String, List<ColumnRef>> usingJoinKeys = Collections.emptyMap();
    private TableRef currentDmlTarget;
    private int visibleRelationCount;
    private boolean hasTransformedJoinInput;
    private boolean suppressColumnLineage;
    private OracleParser.SelectClauseContext setBranchSelect;
    private OracleParser.SelectClauseContext positionalInsertSelect;

    OracleLineageVisitor(LineageResult result, ParseContext context) {
        this.result = result;
        this.context = context;
    }

    @Override
    public Void visitStatementDefault(OracleParser.StatementDefaultContext ctx) {
        result.setStatementType(StatementType.SELECT);
        return visitChildren(ctx);
    }

    @Override
    public Void visitInsertStmt(OracleParser.InsertStmtContext ctx) {
        result.setStatementType(StatementType.INSERT);
        return visitChildren(ctx);
    }

    @Override
    public Void visitInsertStatement(OracleParser.InsertStatementContext ctx) {
        if (!ctx.multiTableInsertClause().isEmpty()) {
            visit(ctx.query());
            refreshColumnLineage();
            List<ColumnLineage> lineages = new ArrayList<>();
            for (OracleParser.MultiTableInsertClauseContext clause : ctx.multiTableInsertClause()) {
                TableRef target = tableRef(clause.multipartIdentifier());
                outputTables.add(target);
                lineages.addAll(readMultiTableInsertValues(clause, target));
                if (clause.condition != null) {
                    addColumnUsages(ColumnUsageType.MERGE_WHEN, sourceColumns(clause.condition));
                }
            }
            suppressColumnLineage = true;
            result.setColumnLineage(lineages);
            result.setInputTables(new ArrayList<>(inputTables));
            result.setOutputTables(new ArrayList<>(outputTables));
            return null;
        }
        TableRef target = tableRef(ctx.multipartIdentifier());
        outputTables.add(target);
        if (ctx.columnList != null) {
            for (OracleParser.IdentifierContext id : ctx.columnList.identifier()) {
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
            List<ColumnLineage> lineages = new ArrayList<>(result.getColumnLineage());
            if (ctx.returningClause() != null) {
                currentDmlTarget = target;
                bindTable(target, null);
                appendReturningIntoLineage(ctx.returningClause(), target, lineages, StatementType.INSERT);
            }
            result.setColumnLineage(lineages);
        } else if (ctx.VALUES() != null) {
            List<ColumnLineage> lineages = readInsertedValueColumns(ctx.valuesClause(), target);
            if (ctx.returningClause() != null) {
                currentDmlTarget = target;
                bindTable(target, null);
                appendReturningIntoLineage(ctx.returningClause(), target, lineages, StatementType.INSERT);
            } else {
                suppressColumnLineage = true;
            }
            result.setColumnLineage(lineages);
        } else {
            suppressColumnLineage = true;
        }
        result.setInputTables(new ArrayList<>(inputTables));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitUpdateStmt(OracleParser.UpdateStmtContext ctx) {
        result.setStatementType(StatementType.UPDATE);
        return visitChildren(ctx);
    }

    @Override
    public Void visitUpdateStatement(OracleParser.UpdateStatementContext ctx) {
        TableRef table = tableRef(ctx.multipartIdentifier());
        currentDmlTarget = table;
        inputTables.add(table);
        outputTables.add(table);
        bindTable(table, tableAlias(ctx.tableAlias()));
        if (ctx.fromUsingClause() != null) {
            visit(ctx.fromUsingClause());
        }
        // Collect subquery inputs from assignments and where clause
        collectSubqueryInputs(ctx.assignmentList());
        if (ctx.whereClause() != null) {
            collectSubqueryInputs(ctx.whereClause());
            addColumnUsages(ColumnUsageType.WHERE, sourceColumns(ctx.whereClause().expression()));
        }
        List<ColumnLineage> assignments = readAssignments(ctx.assignmentList(), table);
        appendReturningIntoLineage(ctx.returningClause(), table, assignments, StatementType.UPDATE);
        result.setColumnLineage(assignments);
        result.setInputTables(new ArrayList<>(inputTables));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitDeleteStmt(OracleParser.DeleteStmtContext ctx) {
        result.setStatementType(StatementType.DELETE);
        return visitChildren(ctx);
    }

    @Override
    public Void visitDeleteStatement(OracleParser.DeleteStatementContext ctx) {
        TableRef target = tableRef(ctx.multipartIdentifier());
        currentDmlTarget = target;
        inputTables.add(target);
        outputTables.add(target);
        bindTable(target, tableAlias(ctx.tableAlias()));
        if (ctx.fromUsingClause() != null) {
            visit(ctx.fromUsingClause());
        }
        // Collect subquery inputs from where clause
        if (ctx.whereClause() != null) {
            collectSubqueryInputs(ctx.whereClause());
            addColumnUsages(ColumnUsageType.WHERE, sourceColumns(ctx.whereClause().expression()));
        }
        List<ColumnLineage> lineages = new ArrayList<>();
        appendReturningIntoLineage(ctx.returningClause(), target, lineages, StatementType.DELETE);
        result.setColumnLineage(lineages);
        result.setInputTables(new ArrayList<>(inputTables));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    private void appendReturningIntoLineage(
            OracleParser.ReturningClauseContext returning,
            TableRef target,
            List<ColumnLineage> lineages,
            StatementType statementType) {
        if (returning == null || target == null) {
            return;
        }
        Map<String, List<ColumnRef>> writtenSources = returningWriteSources(lineages);
        appendReturningRows(returning, lineages, statementType != StatementType.INSERT,
                statementType != StatementType.DELETE, source -> writtenSources.getOrDefault(
                        LineageModelUtils.columnKey(source), Collections.singletonList(source)));
    }

    private static Map<String, List<ColumnRef>> returningWriteSources(List<ColumnLineage> lineages) {
        Map<String, List<ColumnRef>> writtenSources = new LinkedHashMap<>();
        for (ColumnLineage lineage : lineages) {
            if (lineage.getTarget() != null && lineage.getTarget().getTable() != null) {
                writtenSources.merge(LineageModelUtils.columnKey(lineage.getTarget()), lineage.getSources(),
                        LineageModelUtils::mergeColumnRefs);
            }
        }
        return writtenSources;
    }

    private void appendReturningRows(OracleParser.ReturningClauseContext returning,
                                     List<ColumnLineage> lineages, boolean hasOldRow, boolean hasNewRow,
                                     Function<ColumnRef, List<ColumnRef>> newValueSources) {
        List<OracleParser.ReturningExpressionContext> expressions = returning.returningExpression();
        List<OracleParser.ReturningTargetContext> variables = returning.returningTarget();
        int count = Math.min(expressions.size(), variables.size());
        for (int i = 0; i < count; i++) {
            OracleParser.ReturningExpressionContext expression = expressions.get(i);
            boolean before = expression.OLD() != null || (expression.NEW() == null && !hasNewRow);
            boolean hasRow = before ? hasOldRow : hasNewRow;
            List<ColumnRef> sources = hasRow ? resolveSources(sourceColumns(expression.expression())) : null;
            List<ColumnRef> propagated = new ArrayList<>();
            if (sources != null) {
                for (ColumnRef source : sources) {
                    propagated.addAll(before ? Collections.singletonList(source) : newValueSources.apply(source));
                }
            }
            OracleParser.ReturningTargetContext variable = variables.get(i);
            String name = variable.identifier() == null
                    ? variable.getText()
                    : (variable.COLON() == null ? "" : ":") + cleanIdentifier(variable.identifier());
            lineages.add(LineageModelUtils.columnLineage(
                    null,
                    name,
                    propagated,
                    expression.getText()));
        }
        suppressColumnLineage = true;
    }

    @Override
    public Void visitMergeStmt(OracleParser.MergeStmtContext ctx) {
        result.setStatementType(StatementType.MERGE);
        return visitChildren(ctx);
    }

    @Override
    public Void visitMergeStatement(OracleParser.MergeStatementContext ctx) {
        TableRef target = tableRef(ctx.multipartIdentifier(0));
        currentDmlTarget = target;
        inputTables.add(target);
        outputTables.add(target);
        bindTable(target, tableAlias(ctx.tableAlias(0)));

        if (ctx.multipartIdentifier().size() > 1) {
            TableRef source = tableRef(ctx.multipartIdentifier(1));
            inputTables.add(source);
            bindTable(source, tableAlias(ctx.tableAlias(1)));
        }
        if (ctx.query() != null) {
            String alias = tableAlias(ctx.tableAlias(1));
            String relationName = alias == null ? "$merge_source" : alias;
            registerDerivedRelation(relationName.toLowerCase(Locale.ROOT), ctx.query(), new ArrayList<>());
            addDerivedReference(relationName, ctx.tableAlias(1));
        }

        addColumnUsages(ColumnUsageType.MERGE_ON, sourceColumns(ctx.expression()));

        List<ColumnLineage> lineages = new ArrayList<>();
        List<Map<String, List<ColumnRef>>> matchedWrites = new ArrayList<>();
        for (OracleParser.MergeClauseContext clause : ctx.mergeClause()) {
            if (clause.mergeMatchedAction() != null) {
                OracleParser.MergeMatchedActionContext action = clause.mergeMatchedAction();
                collectSubqueryInputs(action.assignmentList());
                List<ColumnLineage> assignments = readAssignments(action.assignmentList(), target);
                lineages.addAll(assignments);
                if (ctx.returningClause() != null) {
                    matchedWrites.add(returningWriteSources(assignments));
                }
                if (action.updateWhere != null) {
                    addColumnUsages(ColumnUsageType.MERGE_WHEN, sourceColumns(action.updateWhere.expression()));
                }
                if (action.deleteWhere != null) {
                    addColumnUsages(ColumnUsageType.MERGE_WHEN, sourceColumns(action.deleteWhere.expression()));
                }
            }
            if (clause.mergeNotMatchedAction() != null) {
                OracleParser.MergeNotMatchedActionContext action = clause.mergeNotMatchedAction();
                lineages.addAll(readMergeInsertValues(action, target));
                if (action.whereClause() != null) {
                    addColumnUsages(ColumnUsageType.MERGE_WHEN, sourceColumns(action.whereClause().expression()));
                }
            }
        }
        if (ctx.returningClause() != null) {
            Map<String, List<ColumnRef>> writtenSources = returningWriteSources(lineages);
            appendReturningRows(ctx.returningClause(), lineages, !matchedWrites.isEmpty(), true,
                    source -> mergeNewRowSources(source, target, writtenSources, matchedWrites));
        }
        result.setColumnLineage(lineages);
        result.setInputTables(new ArrayList<>(inputTables));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    private static List<ColumnRef> mergeNewRowSources(
            ColumnRef source, TableRef target, Map<String, List<ColumnRef>> writtenSources,
            List<Map<String, List<ColumnRef>>> matchedWrites) {
        if (!target.equals(source.getTable())) {
            return Collections.singletonList(source);
        }
        String column = LineageModelUtils.columnKey(source);
        List<ColumnRef> writes = writtenSources.getOrDefault(column, Collections.emptyList());
        if (matchedWrites.stream().anyMatch(branch -> !branch.containsKey(column))) {
            return LineageModelUtils.mergeColumnRefs(writes, Collections.singletonList(source));
        }
        return writes;
    }

    @Override
    public Void visitCreateIndexStmt(OracleParser.CreateIndexStmtContext ctx) {
        result.setStatementType(StatementType.ALTER_TABLE);
        return visitChildren(ctx);
    }

    @Override
    public Void visitCreateIndexStatement(OracleParser.CreateIndexStatementContext ctx) {
        List<OracleParser.MultipartIdentifierContext> identifiers = ctx.multipartIdentifier();
        if (identifiers.size() > 1) {
            TableRef table = tableRef(identifiers.get(1));
            outputTables.add(table);
            currentDmlTarget = table;
            tableAliases.put(table.getName().toLowerCase(Locale.ROOT), table);
            addColumnUsages(ColumnUsageType.INDEX, sourceColumns(ctx.indexElementList()));
            addIndexColumnUsages(table, ctx.identifierList());
            for (OracleParser.OracleIndexOptionContext option : ctx.oracleIndexOption()) {
                if (option.oraclePartitionClause() != null) {
                    addIndexColumnUsages(table, option.oraclePartitionClause().identifierList());
                }
            }
        }
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    private void addIndexColumnUsages(TableRef table, OracleParser.IdentifierListContext identifierList) {
        if (identifierList == null) {
            return;
        }
        List<ColumnRef> refs = new ArrayList<>();
        for (String column : identifierNames(identifierList)) {
            refs.add(new ColumnRef(table, column));
        }
        LineageModelUtils.addColumnUsages(result, ColumnUsageType.INDEX, refs);
    }

    private void addTableModelColumnUsages(TableRef table, OracleParser.IdentifierListContext identifierList) {
        if (identifierList == null) {
            return;
        }
        List<ColumnRef> refs = new ArrayList<>();
        for (String column : identifierNames(identifierList)) {
            refs.add(new ColumnRef(table, column));
        }
        LineageModelUtils.addColumnUsages(result, ColumnUsageType.TABLE_MODEL, refs);
    }

    @Override
    public Void visitAlterIndexStmt(OracleParser.AlterIndexStmtContext ctx) {
        result.setStatementType(StatementType.ALTER_TABLE);
        return null;
    }

    @Override
    public Void visitDropIndexStmt(OracleParser.DropIndexStmtContext ctx) {
        result.setStatementType(StatementType.ALTER_TABLE);
        return null;
    }

    @Override
    public Void visitCreateRoutineStmt(OracleParser.CreateRoutineStmtContext ctx) {
        result.setStatementType(StatementType.CREATE_ROUTINE);
        collectStaticAnonymousBlockLineage(ctx.start.getInputStream()
                .getText(Interval.of(ctx.start.getStartIndex(), ctx.stop.getStopIndex())));
        result.setInputTables(new ArrayList<>(inputTables));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitAlterRoutineStmt(OracleParser.AlterRoutineStmtContext ctx) {
        result.setStatementType(StatementType.ALTER_ROUTINE);
        return null;
    }

    @Override
    public Void visitAnonymousBlockStmt(OracleParser.AnonymousBlockStmtContext ctx) {
        boolean metadataOnly = collectStaticAnonymousBlockLineage(ctx.start.getInputStream()
                .getText(Interval.of(ctx.start.getStartIndex(), ctx.stop.getStopIndex())));
        result.setStatementType(metadataOnly && outputTables.isEmpty()
                ? StatementType.READ_METADATA
                : StatementType.CONTROL);
        result.setInputTables(new ArrayList<>(inputTables));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitCreateTriggerStmt(OracleParser.CreateTriggerStmtContext ctx) {
        result.setStatementType(StatementType.CREATE_TRIGGER);
        return visitChildren(ctx);
    }

    @Override
    public Void visitCreateTriggerStatement(OracleParser.CreateTriggerStatementContext ctx) {
        List<OracleParser.MultipartIdentifierContext> identifiers = ctx.multipartIdentifier();
        if (identifiers.size() > 1) {
            outputTables.add(tableRef(identifiers.get(1)));
        }
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitCreateTableStmt(OracleParser.CreateTableStmtContext ctx) {
        return visitChildren(ctx);
    }

    @Override
    public Void visitCreateTableStatement(OracleParser.CreateTableStatementContext ctx) {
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
    public Void visitCreateViewStmt(OracleParser.CreateViewStmtContext ctx) {
        result.setStatementType(StatementType.CREATE_VIEW);
        return visitChildren(ctx);
    }

    @Override
    public Void visitCreateViewStatement(OracleParser.CreateViewStatementContext ctx) {
        TableRef target = tableRef(ctx.multipartIdentifier());
        outputTables.add(target);
        if (ctx.viewColumnList != null) {
            for (OracleParser.IdentifierContext id : ctx.viewColumnList.identifier()) {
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
    public Void visitDropTableStmt(OracleParser.DropTableStmtContext ctx) {
        result.setStatementType(StatementType.DROP_TABLE);
        return visitChildren(ctx);
    }

    @Override
    public Void visitDropTableStatement(OracleParser.DropTableStatementContext ctx) {
        outputTables.add(tableRef(ctx.multipartIdentifier()));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitDropViewStmt(OracleParser.DropViewStmtContext ctx) {
        result.setStatementType(StatementType.DROP_VIEW);
        return visitChildren(ctx);
    }

    @Override
    public Void visitDropViewStatement(OracleParser.DropViewStatementContext ctx) {
        outputTables.add(tableRef(ctx.multipartIdentifier()));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitDropRoutineStmt(OracleParser.DropRoutineStmtContext ctx) {
        result.setStatementType(StatementType.DROP_ROUTINE);
        return null;
    }

    @Override
    public Void visitDropTriggerStmt(OracleParser.DropTriggerStmtContext ctx) {
        result.setStatementType(StatementType.DROP_TRIGGER);
        return null;
    }

    @Override
    public Void visitPrincipalStmt(OracleParser.PrincipalStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return null;
    }

    @Override
    public Void visitOracleSchemaObjectControlStmt(OracleParser.OracleSchemaObjectControlStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        List<OracleParser.MultipartIdentifierContext> identifiers = ctx.oracleSchemaObjectControlStatement().multipartIdentifier();
        if (ctx.oracleSchemaObjectControlStatement().SYNONYM() != null && !identifiers.isEmpty()) {
            outputTables.add(tableRef(identifiers.get(0)));
            if (ctx.oracleSchemaObjectControlStatement().CREATE() != null && identifiers.size() > 1) {
                inputTables.add(tableRef(identifiers.get(1)));
            }
            result.setInputTables(new ArrayList<>(inputTables));
            result.setOutputTables(new ArrayList<>(outputTables));
        }
        return null;
    }

    @Override
    public Void visitFlashbackTableStmt(OracleParser.FlashbackTableStmtContext ctx) {
        result.setStatementType(StatementType.ALTER_TABLE);
        OracleParser.FlashbackTableStatementContext statement = ctx.flashbackTableStatement();
        for (OracleParser.MultipartIdentifierContext identifier : statement.multipartIdentifier()) {
            outputTables.add(tableRef(identifier));
        }
        OracleParser.MultipartIdentifierContext restoredName = statement.flashbackTableTarget().multipartIdentifier();
        if (restoredName != null) {
            outputTables.add(tableRef(restoredName));
        }
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitTruncateTableStmt(OracleParser.TruncateTableStmtContext ctx) {
        result.setStatementType(StatementType.TRUNCATE_TABLE);
        return visitChildren(ctx);
    }

    @Override
    public Void visitTruncateTableStatement(OracleParser.TruncateTableStatementContext ctx) {
        outputTables.add(tableRef(ctx.multipartIdentifier()));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitLockTableStmt(OracleParser.LockTableStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return visitChildren(ctx);
    }

    @Override
    public Void visitLockTableStatement(OracleParser.LockTableStatementContext ctx) {
        for (OracleParser.MultipartIdentifierContext id : ctx.multipartIdentifier()) {
            inputTables.add(tableRef(id));
        }
        result.setInputTables(new ArrayList<>(inputTables));
        return null;
    }

    @Override
    public Void visitGrantStmt(OracleParser.GrantStmtContext ctx) {
        result.setStatementType(StatementType.ALTER_TABLE);
        return visitChildren(ctx);
    }

    @Override
    public Void visitGrantStatement(OracleParser.GrantStatementContext ctx) {
        outputTables.add(tableRef(ctx.multipartIdentifier()));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitRevokeStmt(OracleParser.RevokeStmtContext ctx) {
        result.setStatementType(StatementType.ALTER_TABLE);
        return visitChildren(ctx);
    }

    @Override
    public Void visitRevokeStatement(OracleParser.RevokeStatementContext ctx) {
        outputTables.add(tableRef(ctx.multipartIdentifier()));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitTransactionStmt(OracleParser.TransactionStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return null;
    }

    @Override
    public Void visitAlterSessionStmt(OracleParser.AlterSessionStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        OracleParser.AlterSessionStatementContext statement = ctx.alterSessionStatement();
        if (context != null && "current_schema".equalsIgnoreCase(cleanIdentifier(statement.identifier()))) {
            OracleParser.ExpressionContext expression = statement.expression();
            String name = expression.getText();
            if (expression.getStart() == expression.getStop()
                    && (name.matches("[\\p{L}_][\\p{L}\\p{N}_$#]*") || name.startsWith("\""))) {
                context.setDefaultSchema(cleanIdentifier(name));
            }
        }
        return null;
    }

    @Override
    public Void visitAlterSystemStmt(OracleParser.AlterSystemStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return null;
    }

    @Override
    public Void visitAlterMaterializedViewStmt(OracleParser.AlterMaterializedViewStmtContext ctx) {
        result.setStatementType(StatementType.ALTER_TABLE);
        outputTables.add(tableRef(ctx.alterMaterializedViewStatement().multipartIdentifier()));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitAlterTableStmt(OracleParser.AlterTableStmtContext ctx) {
        result.setStatementType(StatementType.ALTER_TABLE);
        return visitChildren(ctx);
    }

    @Override
    public Void visitAlterTableRename(OracleParser.AlterTableRenameContext ctx) {
        List<OracleParser.MultipartIdentifierContext> ids = ctx.multipartIdentifier();
        result.setStatementType(StatementType.RENAME_TABLE);
        TableRef source = tableRef(ids.get(0));
        TableRef target = rawTableRef(ids.get(1));
        if (target.getCatalog() == null && target.getSchema() == null) {
            target = new TableRef(source.getCatalog(), source.getSchema(), target.getName());
        }
        inputTables.add(source);
        outputTables.add(target);
        result.setInputTables(new ArrayList<>(inputTables));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitAlterTableAddColumn(OracleParser.AlterTableAddColumnContext ctx) {
        outputTables.add(tableRef(ctx.multipartIdentifier()));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitAlterTableAddPrimaryKeyConstraint(OracleParser.AlterTableAddPrimaryKeyConstraintContext ctx) {
        TableRef target = tableRef(ctx.multipartIdentifier());
        outputTables.add(target);
        addTableModelColumnUsages(target, ctx.identifierList());
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitAlterTableAddForeignKeyConstraint(OracleParser.AlterTableAddForeignKeyConstraintContext ctx) {
        TableRef target = tableRef(ctx.multipartIdentifier(0));
        outputTables.add(target);
        inputTables.add(tableRef(ctx.refTable));
        addTableModelColumnUsages(target, ctx.localColumns);
        result.setInputTables(new ArrayList<>(inputTables));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitAlterTableAddCheckConstraint(OracleParser.AlterTableAddCheckConstraintContext ctx) {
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
    public Void visitAlterTableDropConstraint(OracleParser.AlterTableDropConstraintContext ctx) {
        outputTables.add(tableRef(ctx.multipartIdentifier()));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitAlterTableExchangePartition(OracleParser.AlterTableExchangePartitionContext ctx) {
        outputTables.add(tableRef(ctx.target));
        inputTables.add(tableRef(ctx.source));
        result.setInputTables(new ArrayList<>(inputTables));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitAlterTableOther(OracleParser.AlterTableOtherContext ctx) {
        outputTables.add(tableRef(ctx.multipartIdentifier()));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitShowStmt(OracleParser.ShowStmtContext ctx) {
        result.setStatementType(StatementType.READ_METADATA);
        return visitChildren(ctx);
    }

    @Override
    public Void visitShowStatement(OracleParser.ShowStatementContext ctx) {
        for (int i = 0; i < ctx.getChildCount(); i++) {
            ParseTree child = ctx.getChild(i);
            if (child instanceof OracleParser.MultipartIdentifierContext) {
                inputTables.add(tableRef((OracleParser.MultipartIdentifierContext) child));
                break;
            }
        }
        result.setInputTables(new ArrayList<>(inputTables));
        return null;
    }

    @Override
    public Void visitDescribeStmt(OracleParser.DescribeStmtContext ctx) {
        result.setStatementType(StatementType.READ_METADATA);
        inputTables.add(tableRef(ctx.describeStatement().multipartIdentifier()));
        result.setInputTables(new ArrayList<>(inputTables));
        return null;
    }

    @Override
    public Void visitCommentStmt(OracleParser.CommentStmtContext ctx) {
        result.setStatementType(StatementType.ALTER_TABLE);
        return visitChildren(ctx);
    }

    @Override
    public Void visitCommentStatement(OracleParser.CommentStatementContext ctx) {
        OracleParser.MultipartIdentifierContext id = ctx.multipartIdentifier();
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

    @Override
    public Void visitAnalyzeTableStmt(OracleParser.AnalyzeTableStmtContext ctx) {
        result.setStatementType(StatementType.READ_METADATA);
        return visitChildren(ctx);
    }

    @Override
    public Void visitAnalyzeIndexStmt(OracleParser.AnalyzeIndexStmtContext ctx) {
        result.setStatementType(StatementType.READ_METADATA);
        return visitChildren(ctx);
    }

    @Override
    public Void visitExplainPlanStmt(OracleParser.ExplainPlanStmtContext ctx) {
        visit(ctx.explainPlanStatement());
        result.setStatementType(StatementType.READ_METADATA);
        return null;
    }

    @Override
    public Void visitExplainPlanStatement(OracleParser.ExplainPlanStatementContext ctx) {
        visit(ctx.statement());
        result.setStatementType(StatementType.READ_METADATA);
        return null;
    }

    @Override
    public Void visitAnalyzeTableStatement(OracleParser.AnalyzeTableStatementContext ctx) {
        inputTables.add(tableRef(ctx.multipartIdentifier()));
        result.setInputTables(new ArrayList<>(inputTables));
        return null;
    }

    @Override
    public Void visitAnalyzeIndexStatement(OracleParser.AnalyzeIndexStatementContext ctx) {
        inputTables.add(tableRef(ctx.multipartIdentifier()));
        result.setInputTables(new ArrayList<>(inputTables));
        return null;
    }

    // ============ Query traversal ============

    @Override
    public Void visitCtes(OracleParser.CtesContext ctx) {
        for (OracleParser.NamedQueryContext namedQuery : ctx.namedQuery()) {
            String cteName = cleanIdentifier(namedQuery.name).toLowerCase(Locale.ROOT);
            cteNames.add(cteName);
            List<String> identifiers = cteColumnAliasIdentifiers(namedQuery);
            List<String> aliases = new ArrayList<>(identifiers.size());
            for (String identifier : identifiers) {
                aliases.add(cleanIdentifier(identifier));
            }
            seedRecursiveRelation(cteName, namedQuery.query(), aliases);
            registerDerivedRelation(cteName, namedQuery.query(), identifiers);
            Map<String, List<ColumnRef>> columns = derivedColumnLineage.get(cteName);
            if (namedQuery.searchClause() != null || namedQuery.cycleClause() != null) {
                // These clauses add output columns beyond the declared aliases.
                knownDerivedOutputs.remove(columns);
            }
            if (namedQuery.searchClause() != null) {
                OracleParser.SearchClauseContext search = namedQuery.searchClause();
                columns.put(cleanIdentifier(search.orderColumn.getText()), cteKeySources(columns, search.identifierList()));
            }
            if (namedQuery.cycleClause() != null) {
                OracleParser.CycleClauseContext cycle = namedQuery.cycleClause();
                columns.put(cleanIdentifier(cycle.markColumn.getText()), cteKeySources(columns, cycle.identifierList()));
            }
        }
        return null;
    }

    private void seedRecursiveRelation(String name, OracleParser.QueryContext query, List<String> aliases) {
        if (aliases.isEmpty() || query.ctes() != null
                || !(query.queryTerm() instanceof OracleParser.SetOperationContext)) {
            return;
        }
        OracleParser.SetOperationContext union = (OracleParser.SetOperationContext) query.queryTerm();
        if (union.setOperator().UNION() == null || union.setOperator().ALL() == null
                || !referencesRelation(union.right, name)) {
            return;
        }
        List<ColumnLineage> anchor = lineageForQueryTerm(union.left).getColumnLineage();
        if (aliases.size() == anchor.size()) {
            LineageModelUtils.registerRecursiveColumnSources(derivedColumnLineage, name, anchor, aliases,
                    () -> lineageForQueryTerm(union.right).getColumnLineage());
        }
    }

    private static boolean referencesRelation(ParseTree tree, String name) {
        if (tree instanceof OracleParser.TableNameContext) {
            OracleParser.MultipartIdentifierContext identifier =
                    ((OracleParser.TableNameContext) tree).multipartIdentifier();
            TableRef table = rawTableRef(identifier);
            return identifier.dbLinkSuffix() == null && table.getCatalog() == null && table.getSchema() == null
                    && name.equalsIgnoreCase(table.getName());
        }
        for (int index = 0; index < tree.getChildCount(); index++) {
            if (referencesRelation(tree.getChild(index), name)) {
                return true;
            }
        }
        return false;
    }

    private static List<ColumnRef> cteKeySources(Map<String, List<ColumnRef>> columns,
                                                  OracleParser.IdentifierListContext keys) {
        List<ColumnRef> sources = new ArrayList<>();
        for (String key : identifierNames(keys)) {
            sources.addAll(columns.getOrDefault(key, Collections.emptyList()));
        }
        return LineageModelUtils.mergeColumnRefs(Collections.emptyList(), sources);
    }

    @Override
    public Void visitSetOperation(OracleParser.SetOperationContext ctx) {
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
    public Void visitTableName(OracleParser.TableNameContext ctx) {
        OracleParser.MultipartIdentifierContext identifier = ctx.multipartIdentifier();
        TableRef table = rawTableRef(identifier);
        if (isDualTable(table)) {
            return null;
        }
        if (identifier.dbLinkSuffix() == null) {
            if (isCteReference(table)) {
                addDerivedReference(table.getName(), ctx.tableAlias());
                return null;
            }
            table = withCurrentSchema(table);
        }
        addInputTable(table, ctx.tableAlias(), true);
        return null;
    }

    @Override
    public Void visitTableFunctionRelation(OracleParser.TableFunctionRelationContext ctx) {
        String functionName = ctx.XMLTABLE() == null ? tableRef(ctx.qualifiedName()).getName() : "xmltable";
        if (ctx.jsonTableArgumentList() != null && "json_table".equalsIgnoreCase(functionName)) {
            List<SourceColumn> sources = sourceColumns(ctx.jsonTableArgumentList().expression());
            addColumnUsages(ColumnUsageType.JOIN_ON, sources);
            List<ColumnRef> refs = columnUsageRefs(sources);
            Map<String, List<ColumnRef>> columns = new LinkedHashMap<>();
            collectJsonTableColumns(ctx.jsonTableArgumentList().jsonTableColumns(),
                    refs == null ? Collections.emptyList() : refs, columns);
            registerTableFunctionColumns(ctx.tableAlias(), functionName, columns);
            return null;
        }
        if (ctx.xmlTableArgumentList() != null) {
            OracleParser.XmlTableArgumentListContext xml = ctx.xmlTableArgumentList();
            List<SourceColumn> sources = new ArrayList<>();
            for (OracleParser.XmlPassingArgumentContext argument : xml.xmlPassingArgument()) {
                sources.addAll(sourceColumns(argument.expression()));
            }
            addColumnUsages(ColumnUsageType.JOIN_ON, sources);
            List<ColumnRef> refs = columnUsageRefs(sources);
            List<ColumnRef> passingRefs = refs == null ? Collections.emptyList() : refs;
            Map<String, List<ColumnRef>> columns = new LinkedHashMap<>();
            for (OracleParser.XmlTableColumnContext column : xml.xmlTableColumn()) {
                List<ColumnRef> columnRefs = new ArrayList<>();
                if (column.ORDINALITY() == null) {
                    columnRefs.addAll(passingRefs);
                    if (column.expression() != null) {
                        List<ColumnRef> defaultRefs = columnUsageRefs(sourceColumns(column.expression()));
                        if (defaultRefs != null) {
                            columnRefs.addAll(defaultRefs);
                        }
                    }
                }
                columns.put(cleanIdentifier(column.name), columnRefs);
            }
            if (columns.isEmpty()) {
                columns.put("column_value", passingRefs);
            }
            registerTableFunctionColumns(ctx.tableAlias(), functionName, columns);
            return null;
        }
        addInputTable(tableRef(ctx.qualifiedName()), ctx.tableAlias(), true);
        if (ctx.expressionList() != null) {
            for (OracleParser.ExpressionContext expression : ctx.expressionList().expression()) {
                addColumnUsages(ColumnUsageType.JOIN_ON, sourceColumns(expression));
            }
        }
        if (ctx.jsonTableArgumentList() != null) {
            addColumnUsages(ColumnUsageType.JOIN_ON, sourceColumns(ctx.jsonTableArgumentList().expression()));
        }
        return null;
    }

    private void registerTableFunctionColumns(OracleParser.TableAliasContext tableAlias, String functionName,
                                              Map<String, List<ColumnRef>> columns) {
        String alias = tableAlias(tableAlias);
        String name = alias == null ? functionName : alias;
        String normalizedName = name.toLowerCase(Locale.ROOT);
        documentTableRelations.add(normalizedName);
        derivedColumnLineage.put(normalizedName, columns);
        addDerivedReference(name, tableAlias);
    }

    private void collectJsonTableColumns(OracleParser.JsonTableColumnsContext ctx, List<ColumnRef> sources,
                                         Map<String, List<ColumnRef>> columns) {
        for (OracleParser.JsonTableColumnContext column : ctx.jsonTableColumn()) {
            if (column.jsonTableColumns() != null) {
                collectJsonTableColumns(column.jsonTableColumns(), sources, columns);
            } else {
                columns.put(cleanIdentifier(column.name),
                        column.ORDINALITY() == null ? sources : Collections.emptyList());
            }
        }
    }

    @Override
    public Void visitAliasedQuery(OracleParser.AliasedQueryContext ctx) {
        String alias = tableAlias(ctx.tableAlias());
        String relationName = alias == null ? "$subquery" + derivedColumnLineage.size() : alias;
        registerDerivedRelation(relationName.toLowerCase(Locale.ROOT), ctx.query(), new ArrayList<>());
        addDerivedReference(relationName, ctx.tableAlias());
        return null;
    }

    @Override
    public Void visitLateralQuery(OracleParser.LateralQueryContext ctx) {
        String alias = tableAlias(ctx.tableAlias());
        String relationName = alias == null ? "$lateral" + derivedColumnLineage.size() : alias;
        registerDerivedRelation(relationName.toLowerCase(Locale.ROOT), ctx.query(), new ArrayList<>(), true);
        addDerivedReference(relationName, ctx.tableAlias());
        return null;
    }

    @Override
    public Void visitRelationList(OracleParser.RelationListContext ctx) {
        visitChildren(ctx);
        usingJoinKeys = ctx.relation().size() == 1
                ? relationJoinKeys.getOrDefault(ctx.relation(0), Collections.emptyMap())
                : Collections.emptyMap();
        return null;
    }

    @Override
    public Void visitRelation(OracleParser.RelationContext ctx) {
        int relationStart = visibleRelations.size();
        visit(ctx.relationPrimary());
        hasTransformedJoinInput |= !ctx.pivotClause().isEmpty() || ctx.matchRecognizeClause() != null;
        registerPivotDerivedRelation(ctx.relationPrimary(), ctx.pivotClause());
        registerUnpivotDerivedRelation(ctx.relationPrimary(), ctx.pivotClause());
        if (ctx.matchRecognizeClause() != null) {
            visitMatchRecognizeRelation(ctx.relationPrimary(), ctx.matchRecognizeClause());
        }
        if (ctx.joinPartitionClause() != null) {
            visit(ctx.joinPartitionClause());
        }
        Map<String, List<ColumnRef>> keys = new LinkedHashMap<>(nestedJoinKeys(
                ctx.relationPrimary(), ctx.pivotClause(), ctx.matchRecognizeClause()));
        for (OracleParser.JoinRelationContext join : ctx.joinRelation()) {
            int rightStart = visibleRelations.size();
            visit(join.relationPrimary());
            hasTransformedJoinInput |= !join.pivotClause().isEmpty() || join.matchRecognizeClause() != null;
            registerPivotDerivedRelation(join.relationPrimary(), join.pivotClause());
            registerUnpivotDerivedRelation(join.relationPrimary(), join.pivotClause());
            if (join.matchRecognizeClause() != null) {
                visitMatchRecognizeRelation(join.relationPrimary(), join.matchRecognizeClause());
            }

            if (join.joinPartitionClause() != null) {
                visit(join.joinPartitionClause());
            }
            Map<String, List<ColumnRef>> rightKeys = nestedJoinKeys(
                    join.relationPrimary(), join.pivotClause(), join.matchRecognizeClause());
            OracleParser.JoinCriteriaContext criteria = join.joinCriteria();
            if (criteria != null && criteria.identifierList() != null) {
                Map<String, List<ColumnRef>> merged = mergedUsingKeys(join, keys, rightKeys, relationStart, rightStart);
                keys.putAll(rightKeys);
                keys.putAll(merged);
            } else {
                keys.putAll(rightKeys);
                if (criteria != null) {
                    Map<String, List<ColumnRef>> enclosingKeys = usingJoinKeys;
                    usingJoinKeys = keys;
                    try {
                        addColumnUsages(ColumnUsageType.JOIN_ON, sourceColumns(criteria.expression()), false);
                    } finally {
                        usingJoinKeys = enclosingKeys;
                    }
                }
            }
        }
        if (!keys.isEmpty()) {
            relationJoinKeys.put(ctx, keys);
        }
        return null;
    }

    @Override
    public Void visitJoinPartitionClause(OracleParser.JoinPartitionClauseContext ctx) {
        addColumnUsages(ColumnUsageType.JOIN_ON, sourceColumns(ctx.expressionList()));
        return null;
    }

    private Map<String, List<ColumnRef>> nestedJoinKeys(OracleParser.RelationPrimaryContext relation,
                                                        List<OracleParser.PivotClauseContext> pivots,
                                                        OracleParser.MatchRecognizeClauseContext pattern) {
        if (pivots.isEmpty() && pattern == null && relation instanceof OracleParser.AliasedRelationContext) {
            return relationJoinKeys.getOrDefault(
                    ((OracleParser.AliasedRelationContext) relation).relation(), Collections.emptyMap());
        }
        return Collections.emptyMap();
    }

    private Map<String, List<ColumnRef>> mergedUsingKeys(OracleParser.JoinRelationContext join,
                                                         Map<String, List<ColumnRef>> leftKeys,
                                                         Map<String, List<ColumnRef>> rightKeys,
                                                         int leftStart, int rightStart) {
        Map<String, List<ColumnRef>> keys = new LinkedHashMap<>();
        OracleParser.JoinTypeContext type = join.joinType();
        for (String name : identifierNames(join.joinCriteria().identifierList())) {
            String key = name.toLowerCase(Locale.ROOT);
            List<ColumnRef> left = usingKeySources(leftKeys, leftStart, rightStart, name, key);
            List<ColumnRef> right = usingKeySources(rightKeys, rightStart, visibleRelations.size(), name, key);
            List<ColumnRef> both = LineageModelUtils.mergeColumnRefs(left, right);
            LineageModelUtils.addColumnUsages(result, ColumnUsageType.JOIN_ON, both);
            List<ColumnRef> sources = both;
            if (type != null && type.LEFT() != null) {
                sources = left;
            } else if (type != null && type.RIGHT() != null) {
                sources = right;
            }
            keys.put(key, sources);
        }
        return keys;
    }

    private List<ColumnRef> usingKeySources(Map<String, List<ColumnRef>> keys, int start, int end,
                                           String column, String key) {
        List<ColumnRef> refs = keys.get(key);
        if (refs != null) {
            return refs;
        }
        refs = new ArrayList<>();
        for (int i = start; i < end; i++) {
            refs.addAll(usingColumnRefs(visibleRelations.get(i), column));
        }
        return refs;
    }

    private void registerMatchRecognizeDerivedRelation(
            OracleParser.RelationPrimaryContext relationPrimary,
            OracleParser.MatchRecognizeClauseContext matchRecognize) {
        if (matchRecognize == null || visibleRelations.isEmpty()) {
            return;
        }
        VisibleRelation baseRelation = visibleRelations.get(visibleRelations.size() - 1);
        Map<String, List<ColumnRef>> columns = new LinkedHashMap<>();
        if (baseRelation.table != null) {
            List<ColumnRef> wildcard = new ArrayList<>();
            wildcard.add(new ColumnRef(baseRelation.table, "*"));
            columns.put("*", wildcard);
        }
        for (OracleParser.MatchRecognizeOptionContext option : matchRecognize.matchRecognizeOption()) {
            for (OracleParser.MatchMeasureContext measure : option.matchMeasure()) {
                columns.put(cleanIdentifier(measure.identifier()), matchMeasureRefs(measure.expression(), baseRelation));
            }
        }
        if (columns.isEmpty()) {
            return;
        }
        String derivedName = "$match_recognize" + derivedColumnLineage.size();
        replaceVisibleRelationWithDerived(relationPrimary, columns, derivedName);
        String alias = tableAlias(matchRecognize.tableAlias());
        if (alias != null) {
            derivedAliases.put(alias.toLowerCase(Locale.ROOT), derivedName);
        }
    }

    private List<ColumnRef> matchMeasureRefs(ParseTree expression, VisibleRelation input) {
        List<ColumnRef> sources = new ArrayList<>();
        boolean incomplete = false;
        for (SourceColumn source : matchSourceColumns(expression)) {
            if (source.resolvedRef != null) {
                sources.add(source.resolvedRef);
                continue;
            }
            if (source.qualifier != null && (input.table == null
                    || !input.table.equals(tableAliases.get(source.qualifier.toLowerCase(Locale.ROOT))))) {
                incomplete = true;
                continue;
            }
            Map<String, List<ColumnRef>> columns = derivedColumnLineage.get(input.derivedName);
            List<ColumnRef> refs = columns == null ? null : columns.get(source.name);
            if (refs == null) {
                refs = usingColumnRefs(input, source.name);
                incomplete |= refs.isEmpty();
            }
            incomplete |= ColumnSources.isIncomplete(refs);
            sources.addAll(refs);
        }
        return incomplete ? ColumnSources.incomplete(sources) : ColumnSources.complete(sources);
    }

    private void registerPivotDerivedRelation(
            OracleParser.RelationPrimaryContext relationPrimary,
            List<OracleParser.PivotClauseContext> pivotClauses) {
        if (pivotClauses == null || pivotClauses.isEmpty() || visibleRelations.isEmpty()) {
            return;
        }
        OracleParser.PivotClauseContext pivot = null;
        for (OracleParser.PivotClauseContext clause : pivotClauses) {
            if (clause.PIVOT() != null) {
                pivot = clause;
            }
        }
        if (pivot == null) {
            return;
        }
        Map<String, List<ColumnRef>> columns = new LinkedHashMap<>();
        for (OracleParser.PivotAggregationContext aggregate : pivot.pivotAggregation()) {
            List<ColumnRef> refs = columnRefs(sourceColumns(aggregate.expression()));
            if (refs == null || refs.isEmpty()) {
                continue;
            }
            String aggregateName = pivotAggregateName(aggregate);
            for (OracleParser.PivotInItemContext item : pivot.pivotInItem()) {
                String valueName = pivotValueName(item);
                if (valueName.isEmpty()) {
                    continue;
                }
                columns.put(valueName, refs);
                columns.put(valueName + "_" + aggregateName, refs);
                columns.put(aggregateName + "_" + valueName, refs);
            }
        }
        addColumnUsages(ColumnUsageType.GROUP_BY, pivotForSourceColumns(pivot.pivotForExpression()));
        if (columns.isEmpty()) {
            return;
        }
        replaceVisibleRelationWithDerived(relationPrimary, columns, "$pivot" + derivedColumnLineage.size());
    }

    private void registerUnpivotDerivedRelation(
            OracleParser.RelationPrimaryContext relationPrimary,
            List<OracleParser.PivotClauseContext> pivotClauses) {
        if (pivotClauses == null || pivotClauses.isEmpty() || visibleRelations.isEmpty()) {
            return;
        }
        OracleParser.PivotClauseContext unpivot = null;
        for (OracleParser.PivotClauseContext clause : pivotClauses) {
            if (clause.UNPIVOT() != null) {
                unpivot = clause;
            }
        }
        if (unpivot == null) {
            return;
        }
        VisibleRelation baseRelation = visibleRelations.get(visibleRelations.size() - 1);

        Map<String, List<ColumnRef>> columns = new LinkedHashMap<>();
        List<String> valueColumns = unpivotValueColumnNames(unpivot.unpivotValueColumns());
        List<List<String>> sourceGroups = unpivotSourceGroups(unpivot.unpivotInItem());
        for (int i = 0; i < valueColumns.size(); i++) {
            List<ColumnRef> refs = new ArrayList<>();
            for (List<String> sourceGroup : sourceGroups) {
                if (i < sourceGroup.size()) {
                    refs.addAll(columnRefsForVisibleRelation(baseRelation, sourceGroup.get(i)));
                }
            }
            columns.put(valueColumns.get(i), refs);
        }
        columns.put(cleanIdentifier(unpivot.identifier()), new ArrayList<ColumnRef>());

        replaceVisibleRelationWithDerived(relationPrimary, columns, "$unpivot" + derivedColumnLineage.size());
        refreshColumnLineage();
    }

    private void replaceVisibleRelationWithDerived(
            OracleParser.RelationPrimaryContext relationPrimary,
            Map<String, List<ColumnRef>> columns,
            String derivedName) {
        VisibleRelation baseRelation = visibleRelations.get(visibleRelations.size() - 1);
        if (baseRelation.derivedName != null) {
            derivedReferences.remove(baseRelation.derivedName);
            removeDerivedAliasValues(baseRelation.derivedName);
        }
        derivedColumnLineage.put(derivedName, columns);
        visibleRelations.set(visibleRelations.size() - 1, VisibleRelation.derived(derivedName));
        derivedReferences.add(derivedName);
        derivedAliases.put(derivedName, derivedName);
        String alias = relationPrimary == null ? null : relationAlias(relationPrimary);
        if (alias != null) {
            derivedAliases.put(alias.toLowerCase(Locale.ROOT), derivedName);
        }
        refreshColumnLineage();
    }

    private void removeDerivedAliasValues(String derivedName) {
        List<String> aliases = new ArrayList<>();
        for (Map.Entry<String, String> entry : derivedAliases.entrySet()) {
            if (derivedName.equals(entry.getValue())) {
                aliases.add(entry.getKey());
            }
        }
        for (String alias : aliases) {
            derivedAliases.remove(alias);
        }
    }

    private List<ColumnRef> columnRefsForVisibleRelation(VisibleRelation relation, String columnName) {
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

    private static String pivotAggregateName(OracleParser.PivotAggregationContext ctx) {
        if (ctx.identifier() != null) {
            return cleanIdentifier(ctx.identifier());
        }
        return cleanIdentifier(ctx.functionName().getText());
    }

    private static List<SourceColumn> pivotForSourceColumns(OracleParser.PivotForExpressionContext ctx) {
        List<SourceColumn> columns = new ArrayList<>();
        if (ctx.identifierList() != null) {
            for (String name : identifierNames(ctx.identifierList())) {
                columns.add(new SourceColumn(null, name));
            }
        } else if (ctx.identifier() != null) {
            columns.add(new SourceColumn(null, cleanIdentifier(ctx.identifier())));
        }
        return columns;
    }

    private static String pivotValueName(OracleParser.PivotInItemContext ctx) {
        if (ctx.identifier() != null) {
            return cleanIdentifier(ctx.identifier());
        }
        if (ctx.expressionList() != null) {
            List<String> parts = new ArrayList<>();
            for (OracleParser.ExpressionContext expression : ctx.expressionList().expression()) {
                String part = cleanPivotGeneratedColumnPart(expression.getText());
                if (!part.isEmpty()) {
                    parts.add(part);
                }
            }
            return String.join("_", parts);
        }
        return cleanPivotGeneratedColumnPart(ctx.expression().getText());
    }

    private static String cleanPivotGeneratedColumnPart(String text) {
        String literal = stringLiteralValue(text);
        String value = literal == null ? text : literal;
        return cleanIdentifier(value).replaceAll("[^A-Za-z0-9_]+", "_").replaceAll("^_+|_+$", "");
    }

    private static String stringLiteralValue(String text) {
        if (text == null) {
            return null;
        }
        String value = text.trim();
        if (value.length() < 2 || !value.startsWith("'") || !value.endsWith("'")) {
            return null;
        }
        return value.substring(1, value.length() - 1).replace("''", "'");
    }

    private static List<String> unpivotValueColumnNames(OracleParser.UnpivotValueColumnsContext ctx) {
        if (ctx.identifierList() != null) {
            return identifierNames(ctx.identifierList());
        }
        List<String> names = new ArrayList<>();
        names.add(cleanIdentifier(ctx.identifier()));
        return names;
    }

    private static List<List<String>> unpivotSourceGroups(List<OracleParser.UnpivotInItemContext> items) {
        List<List<String>> groups = new ArrayList<>();
        for (OracleParser.UnpivotInItemContext item : items) {
            if (item.identifierList() != null) {
                groups.add(identifierNames(item.identifierList()));
            } else if (!item.identifier().isEmpty()) {
                List<String> group = new ArrayList<>();
                group.add(cleanIdentifier(item.identifier(0)));
                groups.add(group);
            }
        }
        return groups;
    }

    private static String relationAlias(OracleParser.RelationPrimaryContext ctx) {
        OracleParser.TableAliasContext aliasCtx = null;
        if (ctx instanceof OracleParser.TableNameContext) {
            aliasCtx = ((OracleParser.TableNameContext) ctx).tableAlias();
        } else if (ctx instanceof OracleParser.AliasedQueryContext) {
            aliasCtx = ((OracleParser.AliasedQueryContext) ctx).tableAlias();
        } else if (ctx instanceof OracleParser.AliasedRelationContext) {
            aliasCtx = ((OracleParser.AliasedRelationContext) ctx).tableAlias();
        }
        return tableAlias(aliasCtx);
    }

    @Override
    public Void visitScalarSubquery(OracleParser.ScalarSubqueryContext ctx) {
        mergeSubqueryDependencies(ctx.query());
        return null;
    }

    @Override
    public Void visitExistsExpr(OracleParser.ExistsExprContext ctx) {
        mergeSubqueryDependencies(ctx.query());
        return null;
    }

    @Override
    public Void visitPredicate(OracleParser.PredicateContext ctx) {
        if (ctx.query() == null) {
            return visitChildren(ctx);
        }
        mergeSubqueryDependencies(ctx.query());
        return null;
    }

    private void mergeSubqueryDependencies(OracleParser.QueryContext query) {
        LineageResult inner = lineageForQuery(query);
        inputTables.addAll(inner.getInputTables());
        result.setInputTables(new ArrayList<>(inputTables));
        LineageModelUtils.mergeColumnUsages(result, inner);
    }

    @Override
    public Void visitQuerySpecification(OracleParser.QuerySpecificationContext ctx) {
        Map<String, List<SourceColumn>> enclosingWindows = namedWindowSources;
        namedWindowSources = new LinkedHashMap<>();
        try {
            if (ctx.windowClause() != null) {
                for (OracleParser.NamedWindowContext window : ctx.windowClause().namedWindow()) {
                    namedWindowSources.put(cleanIdentifier(window.name).toLowerCase(Locale.ROOT),
                            sourceColumns(window.windowSpec()));
                }
            }
            boolean positionalInsert = ctx.selectClause() == positionalInsertSelect;
            if (ctx.fromClause() == null || (!positionalInsert && !containsSubquery(ctx.selectClause()))) {
                return visitChildren(ctx);
            }
            Set<TableRef> priorInputs = new LinkedHashSet<>(inputTables);
            visit(ctx.fromClause());
            Set<TableRef> fromInputs = new LinkedHashSet<>(inputTables);
            if (!positionalInsert) {
                inputTables.retainAll(priorInputs);
            }
            for (ParseTree child : ctx.children) {
                if (child != ctx.fromClause()) {
                    visit(child);
                } else if (!positionalInsert) {
                    inputTables.addAll(fromInputs);
                    result.setInputTables(new ArrayList<>(inputTables));
                }
            }
            return null;
        } finally {
            namedWindowSources = enclosingWindows;
        }
    }

    @Override
    public Void visitSelectClause(OracleParser.SelectClauseContext ctx) {
        List<OracleParser.SelectItemContext> items = ctx.selectItemList().selectItem();
        for (int i = 0; i < items.size(); i++) {
            OracleParser.SelectItemContext item = items.get(i);
            if (item instanceof OracleParser.SelectExpressionContext) {
                OracleParser.SelectExpressionContext selected = (OracleParser.SelectExpressionContext) item;
                boolean positional = ctx == positionalInsertSelect && i < insertTargetColumns.size();
                if (!containsSubquery(selected.expression())) {
                    referenceCandidates.addAll(sourceColumns(selected.expression()));
                }
                Projection projection = projection(selected, i, positional);
                outputColumnNames.add(projection == null ? selected.expression().getText() : projection.targetColumn);
                if (projection == null && ctx == setBranchSelect) {
                    OracleParser.ExpressionContext expression = selected.expression();
                    projection = new Projection(sourceColumns(expression), expression.getText(), expression.getText(), i);
                }
                if (projection != null) {
                    projection.expressionTree = selected.expression();
                    projections.add(projection);
                }
            } else if (item instanceof OracleParser.SelectQualifiedStarContext) {
                OracleParser.SelectQualifiedStarContext star = (OracleParser.SelectQualifiedStarContext) item;
                List<String> parts = new ArrayList<>();
                for (OracleParser.IdentifierContext part : star.qualifiedName().identifier()) {
                    parts.add(cleanIdentifier(part));
                }
                String qualifier = qualifierKey(parts);
                projections.add(new Projection(Collections.singletonList(new SourceColumn(qualifier, "*")),
                        "*", item.getText(), i));
            } else if (item instanceof OracleParser.SelectStarContext) {
                projections.add(new Projection(Collections.singletonList(new SourceColumn(null, "*")),
                        "*", item.getText(), i));
            }
        }
        return visitChildren(ctx);
    }

    @Override
    public Void visitSelectIntoClause(OracleParser.SelectIntoClauseContext ctx) {
        for (OracleParser.IdentifierContext id : ctx.identifierList().identifier()) {
            insertTargetColumns.add(cleanIdentifier(id));
        }
        refreshColumnLineage();
        return null;
    }

    @Override
    public Void visitWhereClause(OracleParser.WhereClauseContext ctx) {
        addColumnUsages(ColumnUsageType.WHERE, sourceColumns(ctx.expression()), false);
        return visitChildren(ctx);
    }

    @Override
    public Void visitJoinCriteria(OracleParser.JoinCriteriaContext ctx) {
        if (ctx.expression() != null) {
            addColumnUsages(ColumnUsageType.JOIN_ON, sourceColumns(ctx.expression()), false);
        } else {
            addUsingColumnUsages(ctx.identifierList());
        }
        return visitChildren(ctx);
    }

    @Override
    public Void visitStartWithClause(OracleParser.StartWithClauseContext ctx) {
        addColumnUsages(ColumnUsageType.WHERE, sourceColumns(ctx.expression()));
        return visitChildren(ctx);
    }

    @Override
    public Void visitConnectByClause(OracleParser.ConnectByClauseContext ctx) {
        addColumnUsages(ColumnUsageType.WHERE, sourceColumns(ctx.expression()));
        return visitChildren(ctx);
    }

    @Override
    public Void visitGroupByClause(OracleParser.GroupByClauseContext ctx) {
        for (OracleParser.GroupByItemContext item : ctx.groupByItem()) {
            addColumnUsages(ColumnUsageType.GROUP_BY, sourceColumns(item));
        }
        return visitChildren(ctx);
    }

    @Override
    public Void visitHavingClause(OracleParser.HavingClauseContext ctx) {
        addColumnUsages(ColumnUsageType.HAVING, sourceColumns(ctx.expression()));
        return visitChildren(ctx);
    }

    @Override
    public Void visitModelClause(OracleParser.ModelClauseContext ctx) {
        visitChildren(ctx);
        registerModelDerivedRelation(ctx);
        return null;
    }

    private void visitMatchRecognizeRelation(
            OracleParser.RelationPrimaryContext relation, OracleParser.MatchRecognizeClauseContext ctx) {
        Set<String> previous = new LinkedHashSet<>(matchPatternVariables);
        for (OracleParser.MatchRecognizeOptionContext option : ctx.matchRecognizeOption()) {
            for (OracleParser.MatchDefinitionContext definition : option.matchDefinition()) {
                matchPatternVariables.add(cleanIdentifier(definition.identifier()).toLowerCase(Locale.ROOT));
            }
            for (OracleParser.MatchPatternItemContext item : option.matchPatternItem()) {
                if (item.identifier() != null) {
                    matchPatternVariables.add(cleanIdentifier(item.identifier()).toLowerCase(Locale.ROOT));
                }
            }
        }
        try {
            visit(ctx);
            registerMatchRecognizeDerivedRelation(relation, ctx);
        } finally {
            matchPatternVariables.clear();
            matchPatternVariables.addAll(previous);
        }
    }

    @Override
    public Void visitMatchRecognizeOption(OracleParser.MatchRecognizeOptionContext ctx) {
        if (ctx.PARTITION() != null && ctx.expressionList() != null) {
            for (OracleParser.ExpressionContext expression : ctx.expressionList().expression()) {
                addColumnUsages(ColumnUsageType.WINDOW_PARTITION_BY, sourceColumns(expression));
            }
        }
        if (ctx.ORDER() != null) {
            for (OracleParser.SortItemContext sortItem : ctx.sortItem()) {
                addColumnUsages(ColumnUsageType.WINDOW_ORDER_BY, sourceColumns(sortItem.expression()));
            }
        }
        for (OracleParser.MatchMeasureContext measure : ctx.matchMeasure()) {
            addColumnUsages(ColumnUsageType.TABLE_MODEL, matchSourceColumns(measure.expression()));
        }
        for (OracleParser.MatchDefinitionContext definition : ctx.matchDefinition()) {
            addColumnUsages(ColumnUsageType.TABLE_MODEL, matchSourceColumns(definition.expression()));
        }
        return visitChildren(ctx);
    }

    private List<SourceColumn> matchSourceColumns(ParseTree tree) {
        List<SourceColumn> normalized = new ArrayList<>();
        for (SourceColumn source : sourceColumns(tree)) {
            if (source.qualifier != null
                    && matchPatternVariables.contains(source.qualifier.toLowerCase(Locale.ROOT))) {
                normalized.add(new SourceColumn(null, source.name));
                continue;
            }
            if (source.qualifier == null) {
                int dot = source.name.indexOf('.');
                if (dot > 0
                        && matchPatternVariables.contains(source.name.substring(0, dot).toLowerCase(Locale.ROOT))) {
                    normalized.add(new SourceColumn(null, source.name.substring(dot + 1)));
                    continue;
                }
            }
            normalized.add(source);
        }
        return normalized;
    }

    private void registerModelDerivedRelation(OracleParser.ModelClauseContext ctx) {
        if (ctx == null || visibleRelations.isEmpty()) {
            return;
        }
        VisibleRelation baseRelation = visibleRelations.get(visibleRelations.size() - 1);
        Map<String, List<ColumnRef>> columns = new LinkedHashMap<>();
        if (baseRelation.table != null) {
            List<ColumnRef> wildcard = new ArrayList<>();
            wildcard.add(new ColumnRef(baseRelation.table, "*"));
            columns.put("*", wildcard);
        }
        for (OracleParser.ModelOptionContext option : ctx.modelOption()) {
            for (OracleParser.ModelMeasureContext measure : option.modelMeasure()) {
                if (measure.identifier() == null) {
                    continue;
                }
                List<ColumnRef> refs = columnRefs(sourceColumns(measure.expression()));
                if (refs != null && !refs.isEmpty()) {
                    columns.put(cleanIdentifier(measure.identifier()), refs);
                }
            }
        }
        if (columns.isEmpty()) {
            return;
        }
        replaceVisibleRelationWithDerived(null, columns, "$model" + derivedColumnLineage.size());
    }

    @Override
    public Void visitModelOption(OracleParser.ModelOptionContext ctx) {
        if (ctx.expressionList() != null) {
            for (OracleParser.ExpressionContext expression : ctx.expressionList().expression()) {
                addColumnUsages(ColumnUsageType.TABLE_MODEL, sourceColumns(expression));
            }
        }
        for (OracleParser.ModelMeasureContext measure : ctx.modelMeasure()) {
            addColumnUsages(ColumnUsageType.TABLE_MODEL, sourceColumns(measure.expression()));
        }
        return visitChildren(ctx);
    }

    @Override
    public Void visitQualifyClause(OracleParser.QualifyClauseContext ctx) {
        addColumnUsages(ColumnUsageType.WHERE, sourceColumns(ctx.expression()));
        return visitChildren(ctx);
    }

    @Override
    public Void visitJsonAggregateOrderBy(OracleParser.JsonAggregateOrderByContext ctx) {
        for (OracleParser.SortItemContext sortItem : ctx.sortItem()) {
            pendingColumnUsages.add(new PendingColumnUsage(
                    ColumnUsageType.ORDER_BY,
                    sourceColumns(sortItem.expression())));
        }
        return visitChildren(ctx);
    }

    @Override
    public Void visitJsonAggregateFilter(OracleParser.JsonAggregateFilterContext ctx) {
        pendingColumnUsages.add(new PendingColumnUsage(
                ColumnUsageType.WHERE,
                sourceColumns(ctx.expression())));
        return visitChildren(ctx);
    }

    @Override
    public Void visitWindowSpec(OracleParser.WindowSpecContext ctx) {
        if (ctx.expressionList() != null) {
            for (OracleParser.ExpressionContext expression : ctx.expressionList().expression()) {
                pendingColumnUsages.add(new PendingColumnUsage(
                        ColumnUsageType.WINDOW_PARTITION_BY,
                        sourceColumns(expression)));
            }
        }
        for (OracleParser.SortItemContext sortItem : ctx.sortItem()) {
            pendingColumnUsages.add(new PendingColumnUsage(
                    ColumnUsageType.WINDOW_ORDER_BY,
                    sourceColumns(sortItem.expression())));
        }
        return visitChildren(ctx);
    }

    @Override
    public Void visitKeepClause(OracleParser.KeepClauseContext ctx) {
        for (OracleParser.SortItemContext sortItem : ctx.sortItem()) {
            pendingColumnUsages.add(new PendingColumnUsage(
                    ColumnUsageType.WINDOW_ORDER_BY,
                    sourceColumns(sortItem.expression())));
        }
        return visitChildren(ctx);
    }

    @Override
    public Void visitWithinGroupClause(OracleParser.WithinGroupClauseContext ctx) {
        for (OracleParser.SortItemContext sortItem : ctx.sortItem()) {
            pendingColumnUsages.add(new PendingColumnUsage(
                    ColumnUsageType.WINDOW_ORDER_BY,
                    sourceColumns(sortItem.expression())));
        }
        return visitChildren(ctx);
    }

    @Override
    public Void visitWindowFrameBound(OracleParser.WindowFrameBoundContext ctx) {
        if (ctx.expression() != null) {
            pendingColumnUsages.add(new PendingColumnUsage(
                    ColumnUsageType.WINDOW_ORDER_BY,
                    sourceColumns(ctx.expression())));
        }
        return visitChildren(ctx);
    }

    @Override
    public Void visitQueryOrganization(OracleParser.QueryOrganizationContext ctx) {
        OracleParser.QueryTermContext term = ctx.getParent() instanceof OracleParser.QueryContext
                ? ((OracleParser.QueryContext) ctx.getParent()).queryTerm() : null;
        for (OracleParser.SortItemContext sortItem : ctx.sortItem()) {
            String key = sortItem.expression().getText();
            if (term instanceof OracleParser.SetOperationContext) {
                addSetSortUsage(term, key);
            } else if (key.matches("[0-9]+")) {
                addSelectSortUsage(term, sortPosition(key));
            } else {
                addColumnUsages(ColumnUsageType.ORDER_BY, sourceColumns(sortItem.expression()));
            }
        }
        return visitChildren(ctx);
    }

    private void addSetSortUsage(OracleParser.QueryTermContext term, String sortKey) {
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

    private void addSelectSortUsage(OracleParser.QueryTermContext term, int position) {
        OracleParser.SelectClauseContext select = selectClause(term);
        if (select == null || position <= 0) {
            return;
        }
        List<OracleParser.SelectItemContext> items = select.selectItemList().selectItem();
        if (position > items.size()) {
            return;
        }
        for (int offset = 0; offset < position; offset++) {
            if (!(items.get(offset) instanceof OracleParser.SelectExpressionContext)) {
                // A wildcard can change every following projection position.
                return;
            }
        }
        OracleParser.ExpressionContext expression =
                ((OracleParser.SelectExpressionContext) items.get(position - 1)).expression();
        LineageModelUtils.addColumnUsages(result, ColumnUsageType.ORDER_BY,
                projectionSources(sourceColumns(expression), expression));
    }

    private static int sortPosition(String key) {
        try {
            return Integer.parseInt(key);
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private static int explicitOutputWidth(OracleParser.QueryTermContext term) {
        term = unwrapSetBranch(term);
        if (term instanceof OracleParser.SetOperationContext) {
            OracleParser.SetOperationContext set = (OracleParser.SetOperationContext) term;
            int left = explicitOutputWidth(set.left);
            return left == explicitOutputWidth(set.right) ? left : 0;
        }
        OracleParser.SelectClauseContext select = explicitBranchSelect(term);
        return select == null ? 0 : select.selectItemList().selectItem().size();
    }

    private static OracleParser.SelectClauseContext explicitBranchSelect(OracleParser.QueryTermContext term) {
        OracleParser.SelectClauseContext select = selectClause(term);
        if (select != null && select.selectItemList().selectItem().stream()
                .allMatch(item -> item instanceof OracleParser.SelectExpressionContext)) {
            return select;
        }
        return null;
    }

    private static OracleParser.SelectClauseContext selectClause(OracleParser.QueryTermContext term) {
        term = unwrapSetBranch(term);
        if (!(term instanceof OracleParser.QueryTermDefaultContext)) {
            return null;
        }
        OracleParser.QueryPrimaryContext primary = ((OracleParser.QueryTermDefaultContext) term).queryPrimary();
        return primary instanceof OracleParser.QueryPrimaryDefaultContext
                ? ((OracleParser.QueryPrimaryDefaultContext) primary).querySpecification().selectClause() : null;
    }

    private static OracleParser.QueryTermContext unwrapSetBranch(OracleParser.QueryTermContext term) {
        while (term instanceof OracleParser.QueryTermDefaultContext) {
            OracleParser.QueryPrimaryContext primary =
                    ((OracleParser.QueryTermDefaultContext) term).queryPrimary();
            if (!(primary instanceof OracleParser.SubqueryPrimaryContext)) {
                break;
            }
            term = ((OracleParser.SubqueryPrimaryContext) primary).query().queryTerm();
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

    private boolean isDualTable(TableRef table) {
        return table.getCatalog() == null
                && table.getSchema() == null
                && "dual".equalsIgnoreCase(table.getName());
    }

    private void addInputTable(TableRef table, boolean visibleRelation) {
        addInputTable(table, null, visibleRelation);
    }

    private void addInputTable(TableRef table, OracleParser.TableAliasContext aliasCtx, boolean visibleRelation) {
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
            String qualifier = qualifierKey(Arrays.asList(table.getSchema(), table.getName()));
            tableAliases.put(qualifier.toLowerCase(Locale.ROOT), table);
        }
    }

    private static String qualifierKey(List<String> parts) {
        return parts.size() == 1 ? parts.get(0) : "\0" + String.join("\0", parts);
    }

    private void addDerivedReference(String rawName, OracleParser.TableAliasContext aliasCtx) {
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

    private void registerDerivedRelation(String name, OracleParser.QueryContext query, List<String> aliasIdentifiers) {
        registerDerivedRelation(name, query, aliasIdentifiers, false);
    }

    private void registerDerivedRelation(
            String name,
            OracleParser.QueryContext query,
            List<String> aliasIdentifiers,
            boolean inheritOuterScope) {
        LineageResult relationResult = new LineageResult();
        OracleLineageVisitor relationVisitor = new OracleLineageVisitor(relationResult, context);
        relationVisitor.cteNames.addAll(cteNames);
        relationVisitor.derivedColumnLineage.putAll(derivedColumnLineage);
        relationVisitor.knownDerivedOutputs.putAll(knownDerivedOutputs);
        relationVisitor.derivedAliases.putAll(derivedAliases);
        if (cteNames.contains(name) && !aliasIdentifiers.isEmpty()
                && !relationVisitor.derivedColumnLineage.containsKey(name)) {
            Map<String, List<ColumnRef>> recursiveColumns = new LinkedHashMap<>();
            for (String identifier : aliasIdentifiers) {
                recursiveColumns.put(cleanIdentifier(identifier), new ArrayList<>());
            }
            relationVisitor.derivedColumnLineage.put(name, recursiveColumns);
            relationVisitor.derivedAliases.put(name, name);
        }
        if (inheritOuterScope) {
            relationVisitor.inputTables.addAll(inputTables);
            relationVisitor.tableAliases.putAll(tableAliases);
            relationVisitor.visibleRelations.addAll(visibleRelations);
            relationVisitor.visibleRelationCount = visibleRelationCount;
            relationVisitor.hasTransformedJoinInput = hasTransformedJoinInput;
        }
        relationVisitor.preserveDerivedPositions = true;
        if (!aliasIdentifiers.isEmpty()) {
            relationVisitor.setBranchSelect = selectClause(query.queryTerm());
        }
        relationVisitor.visit(query);
        relationVisitor.refreshColumnLineage();

        Map<String, List<ColumnRef>> columns = new LinkedHashMap<>();
        List<ColumnLineage> lineages = relationResult.getColumnLineage();
        int width = explicitOutputWidth(query.queryTerm());
        boolean provenWildcardWidth = false;
        if (aliasIdentifiers.isEmpty()) {
            for (ColumnLineage lineage : lineages) {
                columns.put(lineage.getTarget().getName(), lineage.getSources());
            }
        } else {
            List<String> aliases = new ArrayList<>();
            for (String identifier : aliasIdentifiers) {
                aliases.add(cleanIdentifier(identifier));
            }
            if (width == 0) {
                lineages = relationVisitor.positionalDerivedLineages(relationVisitor.setBranchSelect);
            }
            columns.putAll(LineageModelUtils.bindDerivedColumnAliases(lineages, aliases,
                    table -> context == null ? null : context.getTableColumns().get(catalogTableKey(table))));
            provenWildcardWidth = width == 0 && columns.size() == aliases.size()
                    && columns.values().stream().noneMatch(ColumnSources::isIncomplete);
        }
        derivedColumnLineage.put(name, columns);
        Map<String, List<ColumnRef>> catalogColumns = catalogOutputColumns(query.queryTerm(), lineages, aliasIdentifiers);
        if (provenWildcardWidth) {
            catalogColumns = new LinkedHashMap<>();
            for (String identifier : aliasIdentifiers) {
                catalogColumns.put(catalogColumnName(identifier), columns.get(cleanIdentifier(identifier)));
            }
        }
        if (catalogColumns != null) {
            knownDerivedOutputs.put(columns, catalogColumns);
        }
        for (TableRef table : relationResult.getInputTables()) {
            addInputTable(table, false);
        }
        LineageModelUtils.mergeColumnUsages(result, relationResult);
    }

    private List<ColumnLineage> positionalDerivedLineages(OracleParser.SelectClauseContext select) {
        if (select == null || projections.size() != select.selectItemList().selectItem().size()) {
            return Collections.emptyList();
        }
        OracleParser.QuerySpecificationContext query = (OracleParser.QuerySpecificationContext) select.getParent();
        TableRef table = singleDirectWildcardSource(query);
        List<ColumnLineage> lineages = new ArrayList<>();
        for (Projection projection : projections) {
            List<ColumnRef> sources;
            if (projection.wildcard()) {
                String qualifier = projection.sourceColumns.get(0).qualifier;
                TableRef qualified = qualifier == null ? table : tableAliases.get(qualifier.toLowerCase(Locale.ROOT));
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

    private TableRef singleDirectWildcardSource(OracleParser.QuerySpecificationContext query) {
        if (hasTransformedJoinInput || visibleRelations.size() != 1 || visibleRelationCount != 1
                || query.fromClause() == null || query.fromClause().relationList().relation().size() != 1) {
            return null;
        }
        OracleParser.RelationContext relation = query.fromClause().relationList().relation(0);
        return relation.joinRelation().isEmpty() && relation.relationPrimary() instanceof OracleParser.TableNameContext
                ? visibleRelations.get(0).table : null;
    }

    private static Map<String, List<ColumnRef>> catalogOutputColumns(
            OracleParser.QueryTermContext term, List<ColumnLineage> lineages, List<String> aliasIdentifiers) {
        int width = explicitOutputWidth(term);
        if (width == 0 || width != lineages.size() || (!aliasIdentifiers.isEmpty() && aliasIdentifiers.size() != width)) {
            return null;
        }
        if (!aliasIdentifiers.isEmpty()) {
            Map<String, List<ColumnRef>> columns = new LinkedHashMap<>();
            for (int i = 0; i < width; i++) {
                if (columns.put(catalogColumnName(aliasIdentifiers.get(i)), lineages.get(i).getSources()) != null) {
                    return null;
                }
            }
            return columns;
        }
        term = unwrapSetBranch(term);
        while (term instanceof OracleParser.SetOperationContext) {
            term = unwrapSetBranch(((OracleParser.SetOperationContext) term).left);
        }
        OracleParser.SelectClauseContext select = explicitBranchSelect(term);
        if (select == null) {
            return null;
        }
        Map<String, List<ColumnRef>> columns = new LinkedHashMap<>();
        List<OracleParser.SelectItemContext> items = select.selectItemList().selectItem();
        for (int ordinal = 0; ordinal < items.size(); ordinal++) {
            OracleParser.SelectExpressionContext item = (OracleParser.SelectExpressionContext) items.get(ordinal);
            String identifier;
            if (item.alias != null) {
                identifier = item.alias.getText();
            } else {
                Matcher direct = CATALOG_OUTPUT_COLUMN.matcher(item.expression().getText());
                if (!direct.matches()) {
                    return null;
                }
                identifier = direct.group(1);
            }
            if (columns.put(catalogColumnName(identifier), lineages.get(ordinal).getSources()) != null) {
                return null;
            }
        }
        return columns;
    }

    private static String catalogColumnName(String identifier) {
        return identifier.startsWith("\"") ? cleanIdentifier(identifier) : identifier.toUpperCase(Locale.ROOT);
    }

    private LineageResult lineageForQueryTerm(OracleParser.QueryTermContext queryTerm) {
        LineageResult queryResult = new LineageResult();
        OracleLineageVisitor queryVisitor = new OracleLineageVisitor(queryResult, context);
        queryVisitor.cteNames.addAll(cteNames);
        queryVisitor.tableAliases.putAll(tableAliases);
        queryVisitor.derivedColumnLineage.putAll(derivedColumnLineage);
        queryVisitor.knownDerivedOutputs.putAll(knownDerivedOutputs);
        queryVisitor.derivedAliases.putAll(derivedAliases);
        queryVisitor.derivedReferences.addAll(derivedReferences);
        queryVisitor.setBranchSelect = explicitBranchSelect(queryTerm);
        queryVisitor.visit(queryTerm);
        queryVisitor.finalizeResult();
        return queryResult;
    }

    private void addColumnUsages(ColumnUsageType type, List<SourceColumn> sourceColumns) {
        addColumnUsages(type, sourceColumns, true);
    }

    private void addColumnUsages(ColumnUsageType type, List<SourceColumn> sourceColumns,
                                 boolean allowProjectionAliases) {
        List<ColumnRef> refs = columnUsageRefs(sourceColumns, allowProjectionAliases);
        if (refs == null && (type == ColumnUsageType.WHERE || type == ColumnUsageType.JOIN_ON)) {
            refs = new ArrayList<>();
            for (SourceColumn source : sourceColumns) {
                List<ColumnRef> known = columnUsageRefs(Collections.singletonList(source), allowProjectionAliases);
                if (known != null) {
                    refs.addAll(known);
                }
            }
        }
        if (refs != null) {
            LineageModelUtils.addColumnUsages(result, type, refs);
        }
    }

    private List<ColumnRef> columnUsageRefs(List<SourceColumn> sourceColumns) {
        return columnUsageRefs(sourceColumns, true);
    }

    private List<ColumnRef> columnUsageRefs(List<SourceColumn> sourceColumns, boolean allowProjectionAliases) {
        List<ColumnRef> refs = new ArrayList<>();
        for (SourceColumn sourceColumn : sourceColumns) {
            List<ColumnRef> projectionRefs = allowProjectionAliases ? projectionAliasColumnRefs(sourceColumn) : null;
            if (projectionRefs != null) {
                refs.addAll(projectionRefs);
                continue;
            }
            List<SourceColumn> singleton = new ArrayList<>();
            singleton.add(sourceColumn);
            List<ColumnRef> resolved = columnRefs(singleton);
            if (resolved == null) {
                if (isUnresolvedRecursiveDerivedReference(sourceColumn)) {
                    continue;
                }
                return null;
            }
            refs.addAll(resolved);
        }
        return refs;
    }

    private boolean isUnresolvedRecursiveDerivedReference(SourceColumn sourceColumn) {
        if (sourceColumn.qualifier == null) {
            return false;
        }
        String derivedName = derivedAliases.get(sourceColumn.qualifier.toLowerCase(Locale.ROOT));
        return derivedName != null
                && cteNames.contains(derivedName.toLowerCase(Locale.ROOT))
                && !derivedColumnLineage.containsKey(derivedName);
    }

    private List<ColumnRef> projectionAliasColumnRefs(SourceColumn sourceColumn) {
        if (sourceColumn.resolvedRef != null || sourceColumn.qualifier != null) {
            return null;
        }
        for (Projection projection : projections) {
            if (projection.targetColumn.equalsIgnoreCase(sourceColumn.name)) {
                return columnRefs(projection.sourceColumns);
            }
        }
        return null;
    }

    private void addUsingColumnUsages(OracleParser.IdentifierListContext ctx) {
        addUsingColumnUsages(ctx, 0);
    }

    private void addUsingColumnUsages(OracleParser.IdentifierListContext ctx, int relationStart) {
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
                expandedColumns += expandWildcardProjection(projection, targetTable, columnLineage, expandedColumns);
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

    private int expandWildcardProjection(Projection projection, TableRef targetTable, List<ColumnLineage> lineage,
                                          int expandedColumns) {
        String qualifier = projection.sourceColumns.get(0).qualifier;
        if (qualifier != null && qualifier.startsWith("\0") && insertTargetColumns.isEmpty()) {
            TableRef table = tableAliases.get(qualifier.toLowerCase(Locale.ROOT));
            if (table != null) {
                lineage.add(LineageModelUtils.columnLineage(targetTable, "*",
                        Collections.singletonList(new ColumnRef(table, "*")), projection.expression));
                return 0;
            }
        }
        String relation = qualifier == null
                ? visibleRelations.size() == 1 ? visibleRelations.get(0).derivedName : null
                : derivedAliases.get(qualifier.toLowerCase(Locale.ROOT));
        if (!documentTableRelations.contains(relation)) {
            return 0;
        }
        Map<String, List<ColumnRef>> columns = derivedColumnLineage.get(relation);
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
            return incompleteScalarExpressions.contains(expression)
                    ? ColumnSources.incomplete(sources) : ColumnSources.complete(sources);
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
        return columnRefs(projection.sourceColumns);
    }

    private static String columnKey(ColumnRef column) {
        List<String> parts = new ArrayList<>();
        TableRef table = column.getTable();
        if (table != null) {
            if (table.getCatalog() != null) {
                parts.add(table.getCatalog());
            }
            if (table.getSchema() != null) {
                parts.add(table.getSchema());
            }
            parts.add(table.getName());
        }
        parts.add(column.getName());
        return String.join(".", parts).toLowerCase(Locale.ROOT);
    }

    private List<ColumnRef> columnRefs(List<SourceColumn> sourceColumns) {
        TableRef defaultTable = visibleRelations.size() == 1 ? visibleRelations.get(0).table : null;
        if (defaultTable == null && visibleRelationCount <= 1 && inputTables.size() == 1) {
            defaultTable = inputTables.iterator().next();
        }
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
            List<ColumnRef> usingRefs = sourceColumn.qualifier == null
                    ? usingJoinKeys.get(sourceColumn.name.toLowerCase(Locale.ROOT)) : null;
            if (usingRefs != null) {
                incomplete |= ColumnSources.isIncomplete(usingRefs);
                refs.addAll(usingRefs);
                continue;
            }
            List<ColumnRef> derivedRefs = derivedColumnRefs(sourceColumn);
            if (derivedRefs == null && sourceColumn.qualifier == null && sourceColumn.catalogName != null
                    && currentDmlTarget == null && !physicalJoin && !hasTransformedJoinInput
                    && visibleRelations.size() > 1 && visibleRelationCount == visibleRelations.size()) {
                derivedRefs = knownJoinedColumnRefs(sourceColumn);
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
                String name = hasTransformedJoinInput ? null : sourceColumn.catalogName;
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

    private List<ColumnRef> knownJoinedColumnRefs(SourceColumn sourceColumn) {
        List<ColumnRef> found = null;
        for (VisibleRelation relation : visibleRelations) {
            List<ColumnRef> refs = null;
            if (relation.table != null) {
                Set<String> schema = context == null ? null : context.getTableColumns().get(catalogTableKey(relation.table));
                if (schema == null || schema.isEmpty()) {
                    return null;
                }
                if (schema.contains(sourceColumn.catalogName)) {
                    refs = Collections.singletonList(new ColumnRef(relation.table, sourceColumn.catalogName));
                }
            } else {
                Map<String, List<ColumnRef>> derived = derivedColumnLineage.get(relation.derivedName);
                Map<String, List<ColumnRef>> columns = knownDerivedOutputs.get(derived);
                if (columns == null) {
                    return null;
                }
                refs = columns.get(sourceColumn.catalogName);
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
            if (schema.contains(name)) {
                if (match != null) {
                    return null;
                }
                match = new ColumnRef(relation.table, name);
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
        String qualifier = sourceColumn.qualifier;
        if (qualifier != null && qualifier.startsWith("\0") && !tableAliases.containsKey(qualifier.toLowerCase(Locale.ROOT))) {
            // Object attributes can also use multiple dereference components.
            sourceColumn = new SourceColumn(null, qualifier.substring(1).replace('\0', '.') + "." + sourceColumn.name);
        }
        if (sourceColumn.qualifier != null || !sourceColumn.name.contains(".")) {
            return sourceColumn;
        }
        int dot = sourceColumn.name.indexOf('.');
        String possibleQualifier = sourceColumn.name.substring(0, dot).toLowerCase(Locale.ROOT);
        if (tableAliases.containsKey(possibleQualifier) || derivedAliases.containsKey(possibleQualifier)) {
            return new SourceColumn(sourceColumn.name.substring(0, dot), sourceColumn.name.substring(dot + 1));
        }
        int lastDot = sourceColumn.name.lastIndexOf('.');
        if (lastDot > dot) {
            int previousDot = sourceColumn.name.lastIndexOf('.', lastDot - 1);
            String tableQualifier = sourceColumn.name.substring(previousDot + 1, lastDot);
            String tableKey = tableQualifier.toLowerCase(Locale.ROOT);
            if (tableAliases.containsKey(tableKey) || derivedAliases.containsKey(tableKey)) {
                return new SourceColumn(tableQualifier, sourceColumn.name.substring(lastDot + 1));
            }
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
            return null;
        }
        Map<String, List<ColumnRef>> columns = derivedColumnLineage.get(derivedName);
        if (columns == null) {
            return null;
        }
        List<ColumnRef> refs = columns.get(sourceColumn.name);
        if (refs == null) {
            int dot = sourceColumn.name.indexOf('.');
            if (dot > 0) {
                refs = columns.get(sourceColumn.name.substring(0, dot));
            }
        }
        return refs;
    }

    private boolean isCteReference(TableRef table) {
        return table.getCatalog() == null
                && table.getSchema() == null
                && cteNames.contains(table.getName().toLowerCase(Locale.ROOT));
    }

    private List<ColumnLineage> readAssignments(OracleParser.AssignmentListContext ctx, TableRef defaultTarget) {
        List<ColumnLineage> lineages = new ArrayList<>();
        for (OracleParser.AssignmentContext assignment : ctx.assignment()) {
            if (assignment.query() != null) {
                lineages.addAll(readRowAssignment(assignment, defaultTarget));
                continue;
            }
            List<String> parts = identifierParts(assignment.multipartIdentifier());
            String columnName = parts.get(parts.size() - 1);
            TableRef table = defaultTarget;
            if (parts.size() >= 2) {
                String qualifier = qualifierKey(parts.subList(0, parts.size() - 1)).toLowerCase(Locale.ROOT);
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
            ColumnLineage lineage = new ColumnLineage();
            lineage.setTarget(new ColumnRef(table, columnName));
            lineage.setSources(sources);
            lineages.add(lineage);
        }
        return lineages;
    }

    private List<ColumnLineage> readRowAssignment(OracleParser.AssignmentContext assignment, TableRef target) {
        OracleParser.QueryContext query = assignment.query();
        List<String> targets = identifierNames(assignment.identifierList());
        if (explicitOutputWidth(query.queryTerm()) != targets.size()) {
            return Collections.emptyList();
        }
        OracleLineageVisitor sourceVisitor = subqueryVisitor(query);
        OracleParser.SelectClauseContext select = explicitBranchSelect(query.queryTerm());
        List<ColumnLineage> lineages = new ArrayList<>();
        if (select != null) {
            List<OracleParser.SelectItemContext> items = select.selectItemList().selectItem();
            for (int i = 0; i < targets.size(); i++) {
                OracleParser.ExpressionContext expression =
                        ((OracleParser.SelectExpressionContext) items.get(i)).expression();
                List<ColumnRef> sources = sourceVisitor.columnRefs(sourceVisitor.sourceColumns(expression));
                lineages.add(LineageModelUtils.columnLineage(target, targets.get(i),
                        sources == null ? Collections.emptyList() : sources, expression.getText()));
            }
        } else {
            List<ColumnLineage> outputs = sourceVisitor.result.getColumnLineage();
            if (outputs.size() == targets.size()) {
                for (int i = 0; i < targets.size(); i++) {
                    ColumnLineage output = outputs.get(i);
                    lineages.add(LineageModelUtils.columnLineage(target, targets.get(i),
                            output.getSources(), output.getExpression()));
                }
            }
        }
        return lineages;
    }

    private List<ColumnLineage> readMergeInsertValues(OracleParser.MergeNotMatchedActionContext ctx, TableRef target) {
        List<ColumnLineage> lineages = new ArrayList<>();
        if (ctx.identifierList() == null || ctx.expressionList() == null) {
            return lineages;
        }
        List<String> targetColumns = identifierNames(ctx.identifierList());
        List<OracleParser.ExpressionContext> expressions = ctx.expressionList().expression();
        int count = Math.min(targetColumns.size(), expressions.size());
        for (int i = 0; i < count; i++) {
            OracleParser.ExpressionContext expression = expressions.get(i);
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

    private List<ColumnLineage> readInsertedValueColumns(
            List<OracleParser.ValuesClauseContext> rows,
            TableRef target) {
        List<ColumnLineage> lineages = new ArrayList<>();
        List<Map<String, ColumnRef>> sourcesByPosition = new ArrayList<>();
        for (int i = 0; i < insertTargetColumns.size(); i++) {
            sourcesByPosition.add(new LinkedHashMap<String, ColumnRef>());
        }
        for (OracleParser.ValuesClauseContext row : rows) {
            collectSubqueryInputs(row);
            List<OracleParser.ExpressionContext> expressions = row.expressionList().expression();
            for (int i = 0; i < expressions.size() && i < sourcesByPosition.size(); i++) {
                OracleParser.ExpressionContext expression = expressions.get(i);
                List<ColumnRef> sources = resolveSources(sourceColumns(expression));
                if (sources == null) {
                    continue;
                }
                for (ColumnRef source : sources) {
                    sourcesByPosition.get(i).put(columnKey(source), source);
                }
            }
        }
        for (int i = 0; i < insertTargetColumns.size(); i++) {
            lineages.add(LineageModelUtils.columnLineage(
                    target,
                    insertTargetColumns.get(i),
                    new ArrayList<>(sourcesByPosition.get(i).values()),
                    null));
        }
        return lineages;
    }

    private List<ColumnLineage> readMultiTableInsertValues(
            OracleParser.MultiTableInsertClauseContext ctx,
            TableRef target) {
        List<ColumnLineage> lineages = new ArrayList<>();
        if (ctx.expressionList() == null) {
            return lineages;
        }
        List<OracleParser.ExpressionContext> expressions = ctx.expressionList().expression();
        List<String> targetColumns = ctx.targetColumnList() == null
                ? defaultTargetColumns(expressions.size())
                : identifierNames(ctx.targetColumnList());
        int count = Math.min(targetColumns.size(), expressions.size());
        for (int i = 0; i < count; i++) {
            OracleParser.ExpressionContext expression = expressions.get(i);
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

    private static List<String> defaultTargetColumns(int count) {
        List<String> columns = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            columns.add("c" + (i + 1));
        }
        return columns;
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
        if (tree instanceof OracleParser.AssignmentContext) {
            OracleParser.QueryContext query = ((OracleParser.AssignmentContext) tree).query();
            if (query != null) {
                mergeSubqueryDependencies(query);
                return;
            }
        }
        if (tree instanceof OracleParser.ScalarSubqueryContext) {
            OracleParser.ScalarSubqueryContext subquery = (OracleParser.ScalarSubqueryContext) tree;
            mergeSubqueryDependencies(subquery.query());
            return;
        }
        if (tree instanceof OracleParser.ExistsExprContext) {
            OracleParser.ExistsExprContext exists = (OracleParser.ExistsExprContext) tree;
            mergeSubqueryDependencies(exists.query());
            return;
        }
        if (tree instanceof OracleParser.PredicateContext) {
            OracleParser.PredicateContext predicate = (OracleParser.PredicateContext) tree;
            if (predicate.query() != null) {
                mergeSubqueryDependencies(predicate.query());
                return;
            }
        }
        for (int i = 0; i < tree.getChildCount(); i++) {
            collectSubqueryInputs(tree.getChild(i));
        }
    }

    private boolean containsSubquery(ParseTree tree) {
        if (tree instanceof OracleParser.ScalarSubqueryContext) {
            return true;
        }
        if (tree instanceof OracleParser.ExistsExprContext) {
            return true;
        }
        if (tree instanceof OracleParser.PredicateContext) {
            OracleParser.PredicateContext predicate = (OracleParser.PredicateContext) tree;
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

    private LineageResult lineageForQuery(OracleParser.QueryContext query) {
        return subqueryVisitor(query).result;
    }

    private OracleLineageVisitor subqueryVisitor(OracleParser.QueryContext query) {
        return analyzedSubqueries.computeIfAbsent(query, this::analyzeSubquery);
    }

    private OracleLineageVisitor analyzeSubquery(OracleParser.QueryContext query) {
        LineageResult queryResult = new LineageResult();
        OracleLineageVisitor queryVisitor = new OracleLineageVisitor(queryResult, context);
        queryVisitor.cteNames.addAll(cteNames);
        queryVisitor.tableAliases.putAll(tableAliases);
        queryVisitor.derivedColumnLineage.putAll(derivedColumnLineage);
        queryVisitor.knownDerivedOutputs.putAll(knownDerivedOutputs);
        queryVisitor.derivedAliases.putAll(derivedAliases);
        queryVisitor.derivedReferences.addAll(derivedReferences);
        if (query.getParent() instanceof OracleParser.ScalarSubqueryContext) {
            queryVisitor.setBranchSelect = explicitBranchSelect(query.queryTerm());
        }
        queryVisitor.visit(query);
        queryVisitor.collectTopLevelQueryProjections(query);
        queryVisitor.finalizeResult();
        return queryVisitor;
    }

    private void collectTopLevelQueryProjections(OracleParser.QueryContext query) {
        if (!projections.isEmpty()) {
            return;
        }
        OracleParser.QuerySpecificationContext specification = topLevelQuerySpecification(query);
        if (specification == null || specification.selectClause() == null) {
            return;
        }
        List<OracleParser.SelectItemContext> items = specification.selectClause().selectItemList().selectItem();
        for (int i = 0; i < items.size(); i++) {
            OracleParser.SelectItemContext item = items.get(i);
            if (item instanceof OracleParser.SelectExpressionContext) {
                Projection projection = projection((OracleParser.SelectExpressionContext) item, i, false);
                if (projection != null) {
                    projections.add(projection);
                }
            }
        }
    }

    private static OracleParser.QuerySpecificationContext topLevelQuerySpecification(OracleParser.QueryContext query) {
        if (!(query.queryTerm() instanceof OracleParser.QueryTermDefaultContext)) {
            return null;
        }
        OracleParser.QueryPrimaryContext primary =
                ((OracleParser.QueryTermDefaultContext) query.queryTerm()).queryPrimary();
        if (!(primary instanceof OracleParser.QueryPrimaryDefaultContext)) {
            return null;
        }
        return ((OracleParser.QueryPrimaryDefaultContext) primary).querySpecification();
    }

    private Projection projection(OracleParser.SelectExpressionContext ctx, int ordinal, boolean positionalInsert) {
        String expression = ctx.expression().getText();
        List<SourceColumn> sourceColumns = sourceColumns(ctx.expression());
        String directColumn = sourceColumns.size() == 1 && isDirectColumnExpression(expression, sourceColumns.get(0))
                ? unqualifiedName(sourceColumns.get(0).name)
                : null;
        if (sourceColumns.isEmpty() && ctx.alias == null && ordinal >= insertTargetColumns.size()) {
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

    private static boolean isDirectColumnExpression(String expression, SourceColumn column) {
        String raw = column.qualifier != null ? column.qualifier + "." + column.name : column.name;
        return expression.equals(raw) || expression.endsWith("." + column.name);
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

    private void addScalarSubquerySourceColumns(OracleParser.QueryContext query, Set<SourceColumn> columns) {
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

    private List<ColumnRef> predicateSubqueryProjectionRefs(OracleParser.QueryContext query) {
        OracleLineageVisitor queryVisitor = subqueryVisitor(query);
        OracleParser.QuerySpecificationContext specification = topLevelQuerySpecification(query);
        if (specification == null || specification.selectClause() == null) {
            return new ArrayList<>();
        }
        List<ColumnRef> refs = new ArrayList<>();
        for (OracleParser.SelectItemContext item : specification.selectClause().selectItemList().selectItem()) {
            if (item instanceof OracleParser.SelectExpressionContext) {
                List<ColumnRef> itemRefs = queryVisitor.columnRefs(
                        queryVisitor.sourceColumns(((OracleParser.SelectExpressionContext) item).expression()));
                if (itemRefs != null) {
                    refs.addAll(itemRefs);
                }
            }
        }
        return refs;
    }

    private void collectSourceColumns(ParseTree tree, Set<SourceColumn> columns) {
        if (tree instanceof OracleParser.WindowSpecContext) {
            OracleParser.IdentifierContext base = ((OracleParser.WindowSpecContext) tree).base;
            if (base != null) {
                List<SourceColumn> sources = namedWindowSources.get(cleanIdentifier(base).toLowerCase(Locale.ROOT));
                if (sources != null) {
                    columns.addAll(sources);
                }
            }
        }
        if (tree instanceof OracleParser.ColumnReferenceContext) {
            OracleParser.ColumnReferenceContext colRef = (OracleParser.ColumnReferenceContext) tree;
            String identifier = colRef.identifier().getText();
            String column = cleanIdentifier(identifier);
            if (!isOracleGeneratedExpression(column)) {
                String catalogName = identifier.startsWith("\"") ? column : column.toUpperCase(Locale.ROOT);
                columns.add(new SourceColumn(null, null, column, catalogName));
            }
            return;
        }
        if (tree instanceof OracleParser.DereferenceContext) {
            OracleParser.DereferenceContext deref = (OracleParser.DereferenceContext) tree;
            List<String> parts = collectDereferenceParts(deref);
            if (!parts.isEmpty() && !isOracleGeneratedExpression(parts.get(parts.size() - 1))) {
                if (parts.size() < 3) {
                    columns.add(new SourceColumn(null, String.join(".", parts)));
                } else {
                    List<String> prefix = parts.subList(0, parts.size() - 1);
                    columns.add(new SourceColumn(qualifierKey(prefix), parts.get(parts.size() - 1)));
                }
            }
            return;
        }
        if (tree instanceof OracleParser.FunctionCallContext) {
            OracleParser.FunctionCallContext function = (OracleParser.FunctionCallContext) tree;
            collectSourceColumns(function.expressionList(), columns);
            if (function.keepClause() != null) {
                collectSourceColumns(function.keepClause(), columns);
            }
            if (function.withinGroupClause() != null) {
                collectSourceColumns(function.withinGroupClause(), columns);
            }
            if (function.windowSpec() != null) {
                collectSourceColumns(function.windowSpec(), columns);
            }
            return;
        }
        if (tree instanceof OracleParser.FunctionCallEmptyContext) {
            OracleParser.FunctionCallEmptyContext function = (OracleParser.FunctionCallEmptyContext) tree;
            if (function.keepClause() != null) {
                collectSourceColumns(function.keepClause(), columns);
            }
            if (function.withinGroupClause() != null) {
                collectSourceColumns(function.withinGroupClause(), columns);
            }
            if (function.windowSpec() != null) {
                collectSourceColumns(function.windowSpec(), columns);
            }
            return;
        }
        if (tree instanceof OracleParser.FunctionCallStarContext) {
            OracleParser.FunctionCallStarContext function = (OracleParser.FunctionCallStarContext) tree;
            if (function.keepClause() != null) {
                collectSourceColumns(function.keepClause(), columns);
            }
            if (function.withinGroupClause() != null) {
                collectSourceColumns(function.withinGroupClause(), columns);
            }
            if (function.windowSpec() != null) {
                collectSourceColumns(function.windowSpec(), columns);
            }
            return;
        }
        if (tree instanceof OracleParser.ScalarSubqueryContext) {
            OracleParser.ScalarSubqueryContext subquery = (OracleParser.ScalarSubqueryContext) tree;
            addScalarSubquerySourceColumns(subquery.query(), columns);
            return;
        }
        if (tree instanceof OracleParser.ExistsExprContext) {
            OracleParser.ExistsExprContext exists = (OracleParser.ExistsExprContext) tree;
            LineageResult subResult = lineageForQuery(exists.query());
            for (io.github.linesql.core.model.ColumnUsage usage : subResult.getColumnUsages()) {
                if (usage.getColumn() != null && usage.getColumn().getTable() != null) {
                    columns.add(SourceColumn.resolved(usage.getColumn()));
                }
            }
            return;
        }
        if (tree instanceof OracleParser.PredicateContext) {
            OracleParser.PredicateContext predicate = (OracleParser.PredicateContext) tree;
            if (predicate.query() != null) {
                for (ColumnRef source : predicateSubqueryProjectionRefs(predicate.query())) {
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

    private List<String> collectDereferenceParts(OracleParser.DereferenceContext ctx) {
        List<String> parts = new ArrayList<>();
        ParseTree base = ctx.primaryExpression();
        collectPrimaryParts(base, parts);
        parts.add(cleanIdentifier(ctx.identifier()));
        return parts;
    }

    private void collectPrimaryParts(ParseTree tree, List<String> parts) {
        if (tree instanceof OracleParser.DereferenceContext) {
            OracleParser.DereferenceContext deref = (OracleParser.DereferenceContext) tree;
            collectPrimaryParts(deref.primaryExpression(), parts);
            parts.add(cleanIdentifier(deref.identifier()));
        } else if (tree instanceof OracleParser.ColumnReferenceContext) {
            OracleParser.ColumnReferenceContext colRef = (OracleParser.ColumnReferenceContext) tree;
            parts.add(cleanIdentifier(colRef.identifier()));
        }
    }

    private static boolean isOracleGeneratedExpression(String column) {
        String normalized = column.toLowerCase(Locale.ROOT);
        return "rownum".equals(normalized)
                || "rowid".equals(normalized)
                || "ora_rowscn".equals(normalized)
                || "level".equals(normalized)
                || "nextval".equals(normalized)
                || "currval".equals(normalized)
                || "connect_by_isleaf".equals(normalized)
                || "connect_by_iscycle".equals(normalized)
                || "null".equals(normalized)
                || "true".equals(normalized)
                || "false".equals(normalized)
                || "default".equals(normalized)
                || "sysdate".equals(normalized)
                || "systimestamp".equals(normalized)
                || "current_date".equals(normalized)
                || "current_timestamp".equals(normalized)
                || "current_user".equals(normalized)
                || "user".equals(normalized);
    }

    // ============ Utility ============

    private TableRef tableRef(OracleParser.MultipartIdentifierContext ctx) {
        TableRef table = rawTableRef(ctx);
        return ctx.dbLinkSuffix() == null ? withCurrentSchema(table) : table;
    }

    private static TableRef rawTableRef(OracleParser.MultipartIdentifierContext ctx) {
        return LineageModelUtils.tableRefFromParts(identifierParts(ctx));
    }

    private TableRef withCurrentSchema(TableRef table) {
        if (context == null || context.getDefaultSchema() == null
                || table.getCatalog() != null || table.getSchema() != null) {
            return table;
        }
        return new TableRef(null, context.getDefaultSchema(), table.getName());
    }

    private boolean collectStaticAnonymousBlockLineage(String text) {
        String visibleSql = stripStringLiterals(text);
        boolean dbmsStatsMetadata = collectDbmsStatsMetadataTables(text, visibleSql);
        String normalized = visibleSql.replaceAll("\\s+", " ");
        collectAnonymousOutputTables(normalized, ANONYMOUS_INSERT_TARGET_PATTERN);
        collectAnonymousOutputTables(normalized, ANONYMOUS_DELETE_TARGET_PATTERN);
        collectAnonymousInputTables(normalized, ANONYMOUS_INPUT_TABLE_PATTERN);
        return dbmsStatsMetadata;
    }

    private boolean collectDbmsStatsMetadataTables(String text, String visibleSql) {
        boolean found = false;
        Matcher call = DBMS_STATS_TABLE_CALL_PATTERN.matcher(text);
        while (call.find()) {
            if (visibleSql.charAt(call.start()) == ' ') {
                continue;
            }
            TableRef table = dbmsStatsTableRef(call.group(1));
            if (table != null && !isDualTable(table)) {
                inputTables.add(table);
                found = true;
            }
        }
        return found;
    }

    private static TableRef dbmsStatsTableRef(String arguments) {
        Matcher tabname = DBMS_STATS_TABNAME_PATTERN.matcher(arguments);
        if (tabname.find()) {
            Matcher ownname = DBMS_STATS_OWNNAME_PATTERN.matcher(arguments);
            if (ownname.find()) {
                return anonymousTableRef(ownname.group(1) + "." + tabname.group(1));
            }
            return anonymousTableRef(tabname.group(1));
        }
        Matcher stringArg = STRING_ARGUMENT_PATTERN.matcher(arguments);
        List<String> values = new ArrayList<>();
        while (stringArg.find()) {
            values.add(stringArg.group(1));
        }
        if (values.size() >= 2) {
            return anonymousTableRef(values.get(0) + "." + values.get(1));
        }
        return null;
    }

    private void collectAnonymousInputTables(String text, Pattern pattern) {
        Matcher matcher = pattern.matcher(text);
        while (matcher.find()) {
            TableRef table = anonymousTableRef(matcher.group(1));
            if (table != null && !isDualTable(table)) {
                inputTables.add(table);
            }
        }
    }

    private void collectAnonymousOutputTables(String text, Pattern pattern) {
        Matcher matcher = pattern.matcher(text);
        while (matcher.find()) {
            TableRef table = anonymousTableRef(matcher.group(1));
            if (table != null && !isDualTable(table)) {
                outputTables.add(table);
            }
        }
    }

    private static TableRef anonymousTableRef(String rawName) {
        String cleaned = rawName.replaceAll("\\s*\\.\\s*", ".").trim();
        String normalized = cleaned.toLowerCase(Locale.ROOT);
        if (normalized.startsWith("(")
                || normalized.startsWith("select")
                || normalized.startsWith("with")
                || isGeneratedAnonymousObject(normalized)) {
            return null;
        }
        List<String> parts = new ArrayList<>();
        for (String part : cleaned.split("\\.")) {
            String identifier = cleanIdentifier(part);
            if (identifier.isEmpty()) {
                return null;
            }
            parts.add(identifier);
        }
        return LineageModelUtils.tableRefFromParts(parts);
    }

    private static boolean isGeneratedAnonymousObject(String normalized) {
        return "dual".equals(normalized)
                || "sys.dual".equals(normalized)
                || "dbms_output".equals(normalized)
                || "raise_application_error".equals(normalized);
    }

    private static String stripStringLiterals(String text) {
        StringBuilder builder = new StringBuilder(text.length());
        boolean inString = false;
        boolean inIdentifier = false;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (!inString && ch == '"') {
                inIdentifier = !inIdentifier;
                builder.append(ch);
                continue;
            }
            if (inIdentifier) {
                builder.append(ch);
                continue;
            }
            if (!inString && (ch == 'q' || ch == 'Q' || ch == 'n' || ch == 'N')) {
                int end = OracleQuotedLiterals.endOfLiteral(text, i);
                if (end > i) {
                    while (i < end) {
                        builder.append(' ');
                        i++;
                    }
                    i--;
                    continue;
                }
            }
            if (ch == '\'') {
                builder.append(' ');
                if (inString && i + 1 < text.length() && text.charAt(i + 1) == '\'') {
                    i++;
                    builder.append(' ');
                } else {
                    inString = !inString;
                }
                continue;
            }
            builder.append(inString ? ' ' : ch);
        }
        return builder.toString();
    }

    private static TableRef tableRef(OracleParser.QualifiedNameContext ctx) {
        List<String> parts = new ArrayList<>();
        for (OracleParser.IdentifierContext id : ctx.identifier()) {
            parts.add(cleanIdentifier(id));
        }
        return LineageModelUtils.tableRefFromParts(parts);
    }

    private static List<String> identifierParts(OracleParser.MultipartIdentifierContext ctx) {
        List<String> parts = new ArrayList<>();
        for (OracleParser.IdentifierContext id : ctx.identifier()) {
            parts.add(cleanIdentifier(id));
        }
        return parts;
    }

    private static String tableAlias(OracleParser.TableAliasContext ctx) {
        if (ctx == null || ctx.strictIdentifier() == null) {
            return null;
        }
        return cleanIdentifier(ctx.strictIdentifier().getText());
    }

    private static List<String> cteColumnAliasIdentifiers(OracleParser.NamedQueryContext ctx) {
        List<String> aliases = new ArrayList<>();
        if (ctx.columnAliases != null) {
            for (OracleParser.IdentifierContext id : ctx.columnAliases.identifier()) {
                aliases.add(id.getText());
            }
        }
        return aliases;
    }

    private static List<String> identifierNames(OracleParser.IdentifierListContext ctx) {
        List<String> names = new ArrayList<>();
        for (OracleParser.IdentifierContext id : ctx.identifier()) {
            names.add(cleanIdentifier(id));
        }
        return names;
    }

    private static List<String> identifierNames(OracleParser.TargetColumnListContext ctx) {
        List<String> names = new ArrayList<>();
        for (OracleParser.IdentifierContext id : ctx.identifier()) {
            names.add(cleanIdentifier(id));
        }
        return names;
    }

    private static String cleanIdentifier(OracleParser.IdentifierContext ctx) {
        return cleanIdentifier(ctx.getText());
    }

    private static String cleanIdentifier(String text) {
        String value = text.trim();
        if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
            return value.substring(1, value.length() - 1).replace("\"\"", "\"");
        }
        return value;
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
        final String catalogName;

        SourceColumn(String qualifier, String name) {
            this(null, qualifier, name, null);
        }

        private SourceColumn(ColumnRef resolvedRef, String qualifier, String name, String catalogName) {
            this.resolvedRef = resolvedRef;
            this.qualifier = qualifier;
            this.name = name;
            this.catalogName = catalogName;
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
                    && Objects.equals(catalogName, that.catalogName);
        }

        @Override
        public int hashCode() {
            return Objects.hash(resolvedRef, qualifier, name, catalogName);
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
