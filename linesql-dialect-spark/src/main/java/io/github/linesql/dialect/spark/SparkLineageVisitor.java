package io.github.linesql.dialect.spark;

import io.github.linesql.core.model.ColumnLineage;
import io.github.linesql.core.model.ColumnRef;
import io.github.linesql.core.model.ColumnSourceStatus;
import io.github.linesql.core.model.ColumnSources;
import io.github.linesql.core.model.ColumnUsageType;
import io.github.linesql.core.model.Diagnostic;
import io.github.linesql.core.model.LineageResult;
import io.github.linesql.core.model.ParseContext;
import io.github.linesql.core.model.SqlDialect;
import io.github.linesql.core.model.StatementType;
import io.github.linesql.core.model.TableRef;
import io.github.linesql.core.util.LineageModelUtils;
import io.github.linesql.dialect.spark.antlr.SqlBaseParser;
import io.github.linesql.dialect.spark.antlr.SqlBaseParserBaseVisitor;
import org.antlr.v4.runtime.tree.ParseTree;

import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

class SparkLineageVisitor extends SqlBaseParserBaseVisitor<Void> {
    private static final String GROUP_BY_ORDINAL_CONFIGURATION = "spark.sql.groupByOrdinal";
    private static final String GROUP_BY_ALIASES_CONFIGURATION = "spark.sql.groupByAliases";
    private static final String ORDER_BY_ORDINAL_CONFIGURATION = "spark.sql.orderByOrdinal";

    private static final Pattern STAR_EXPRESSION = Pattern.compile("(?is)(?:[^()]+\\.)?\\*\\s*(?:EXCEPT\\b.*)?");

    private static final int MAX_DIAGNOSTIC_OUTPUT_COLUMNS = 10;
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
    private final Map<Map<String, List<ColumnRef>>, Set<List<String>>> derivedStarExclusions =
            new IdentityHashMap<>();
    private final Map<String, Map<String, List<ColumnLineage>>> derivedStructArrays = new LinkedHashMap<>();
    private final Map<String, String> derivedAliases = new LinkedHashMap<>();
    private final Set<String> derivedReferences = new LinkedHashSet<>();
    private final Map<SqlBaseParser.QueryContext, LineageResult> correlatedQueries = new IdentityHashMap<>();
    private final Map<String, List<SourceColumn>> generatedColumns = new LinkedHashMap<>();
    private final Set<String> unknownLateralViewAliases = new LinkedHashSet<>();
    private final List<LateralViewOutput> lateralViewOutputs = new ArrayList<>();
    private final Map<String, List<ColumnLineage>> lateralStructFields = new LinkedHashMap<>();
    private final Map<String, List<ColumnRef>> pipeAssignedColumns = new LinkedHashMap<>();
    private final Map<String, List<ColumnRef>> qualifiedColumnHints = new LinkedHashMap<>();
    private final List<Projection> projections = new ArrayList<>();
    private final Map<Projection, Set<String>> projectionWindowReferences = new LinkedHashMap<>();
    private final List<String> insertTargetColumns = new ArrayList<>();
    private final List<VisibleRelation> visibleRelations = new ArrayList<>();
    private final List<PendingColumnUsage> pendingColumnUsages = new ArrayList<>();
    private final Map<SqlBaseParser.RelationContext, Map<String, List<ColumnRef>>> relationJoinKeys =
            new IdentityHashMap<>();
    private Map<String, List<ColumnRef>> usingJoinKeys = Collections.emptyMap();
    private List<String> directUsingStarKeys = Collections.emptyList();
    private TableRef firstVisibleInputTable;
    private int visibleRelationCount;
    private int selectExpressionCount;
    private int skippedProjectionCount;
    private int unresolvedProjectionCount;
    private final Set<String> unresolvedOutputColumns = new LinkedHashSet<>();
    private final Set<String> unresolvedInsertBranchColumns = new LinkedHashSet<>();
    private int queryDepth;
    private boolean preserveProjectionPositions;
    private boolean expandWildcardInSchemaOrder;
    private boolean correlatedScope;
    private SqlBaseParser.SelectClauseContext positionalInsertSelect;
    private boolean insertProjectionWidthMismatch;
    private int pipeOutputProjectionStart = -1;
    private int pipeAliasSequence;
    private boolean pipeRetainsInputColumns;
    private boolean suppressColumnLineage;
    private boolean suppressMissingColumnLineageDiagnostic;
    private boolean suppressStarColumnLineage;
    private Map<String, List<ColumnRef>> orderedPivotColumns;
    private boolean groupingAnalytics;
    private ParseContext context;

    SparkLineageVisitor(LineageResult result) {
        this.result = result;
    }

    void setContext(ParseContext context) {
        this.context = context;
    }

    void finalizeResult() {
        flushPendingColumnUsages();
        for (Projection projection : projections) {
            recordQualifiedColumnHints(projection.sourceColumns, true);
        }
        refreshColumnLineage();
        LineageModelUtils.recordProjectionReferences(result, referenceCandidates, outputColumnNames,
                source -> columnRefs(Collections.singletonList(source), new LinkedHashSet<String>()),
                source -> source.qualifier == null ? source.name : source.qualifier + "." + source.name);
    }

    private static boolean hasExternalScript(LineageResult child) {
        return child.getDiagnostics().stream().anyMatch(d -> "COLUMN_LINEAGE_EXTERNAL_SCRIPT".equals(d.getCode()));
    }

    private void mergeChildReferences(LineageResult child) {
        LineageModelUtils.mergeColumnUsages(result, child);
        if (hasExternalScript(child)) {
            suppressColumnLineage = true;
            suppressMissingColumnLineageDiagnostic = true;
            result.getColumnLineage().clear();
            if (!hasExternalScript(result)) {
                child.getDiagnostics().stream().filter(d -> "COLUMN_LINEAGE_EXTERNAL_SCRIPT".equals(d.getCode()))
                        .forEach(d -> result.getDiagnostics().add(d));
            }
        }
    }

    private void flushPendingColumnUsages() {
        for (PendingColumnUsage usage : pendingColumnUsages) {
            addColumnUsages(usage.type, usage.sourceColumns);
        }
        pendingColumnUsages.clear();
    }

    @Override
    public Void visitStatementDefault(SqlBaseParser.StatementDefaultContext ctx) {
        result.setStatementType(StatementType.SELECT);
        return visitChildren(ctx);
    }

    @Override
    public Void visitSingleInsertQuery(SqlBaseParser.SingleInsertQueryContext ctx) {
        result.setStatementType(StatementType.INSERT);
        SqlBaseParser.RegularQuerySpecificationContext query = topLevelQuerySpecification(ctx.query());
        positionalInsertSelect = positionalInsertSelect(query == null ? null : query.selectClause());
        try {
            return visitChildren(ctx);
        } finally {
            positionalInsertSelect = null;
        }
    }

    @Override
    public Void visitMultiInsertQuery(SqlBaseParser.MultiInsertQueryContext ctx) {
        result.setStatementType(StatementType.INSERT);
        suppressColumnLineage = true;
        visit(ctx.fromClause());

        Set<TableRef> branchInputs = new LinkedHashSet<>();
        List<ColumnLineage> branchLineage = new ArrayList<>();
        for (SqlBaseParser.MultiInsertQueryBodyContext body : ctx.multiInsertQueryBody()) {
            SparkLineageVisitor branch = insertBranchVisitor();
            branch.positionalInsertSelect = positionalInsertSelect(body.fromStatementBody().selectClause());
            branch.visit(body);
            branch.finalizeResult();
            branchInputs.addAll(branch.inputTables);
            outputTables.addAll(branch.outputTables);
            mergeChildReferences(branch.result);
            if (!branch.outputTables.isEmpty()) {
                branchLineage.addAll(branch.result.getColumnLineage());
                selectExpressionCount += branch.selectExpressionCount;
                skippedProjectionCount += Math.max(branch.skippedProjectionCount + branch.unresolvedProjectionCount,
                        branch.projections.size() - branch.result.getColumnLineage().size());
                for (String column : branch.unresolvedOutputColumns) {
                    addDiagnosticOutputColumn(unresolvedInsertBranchColumns, column);
                }
            }
        }

        inputTables.addAll(branchInputs);
        result.setInputTables(new ArrayList<>(inputTables));
        result.setOutputTables(new ArrayList<>(outputTables));
        result.setColumnLineage(branchLineage);
        return null;
    }

    private SparkLineageVisitor insertBranchVisitor() {
        SparkLineageVisitor branch = new SparkLineageVisitor(new LineageResult());
        branch.setContext(context);
        branch.result.setStatementType(StatementType.INSERT);
        branch.inputTables.addAll(inputTables);
        branch.tableAliases.putAll(tableAliases);
        branch.cteNames.addAll(cteNames);
        branch.derivedColumnLineage.putAll(derivedColumnLineage);
        branch.derivedStructArrays.putAll(derivedStructArrays);
        branch.derivedOutputPositions.putAll(derivedOutputPositions);
        branch.derivedStarExclusions.putAll(derivedStarExclusions);
        branch.derivedAliases.putAll(derivedAliases);
        branch.derivedReferences.addAll(derivedReferences);
        branch.generatedColumns.putAll(generatedColumns);
        branch.unknownLateralViewAliases.addAll(unknownLateralViewAliases);
        branch.lateralViewOutputs.addAll(lateralViewOutputs);
        branch.lateralStructFields.putAll(lateralStructFields);
        branch.pipeAssignedColumns.putAll(pipeAssignedColumns);
        branch.qualifiedColumnHints.putAll(qualifiedColumnHints);
        branch.visibleRelations.addAll(visibleRelations);
        branch.usingJoinKeys = usingJoinKeys;
        branch.directUsingStarKeys = directUsingStarKeys;
        branch.visibleRelationCount = visibleRelationCount;
        branch.firstVisibleInputTable = firstVisibleInputTable;
        return branch;
    }

    private static SqlBaseParser.SelectClauseContext positionalInsertSelect(SqlBaseParser.SelectClauseContext select) {
        if (select == null) {
            return null;
        }
        for (SqlBaseParser.NamedExpressionContext item : select.namedExpressionSeq().namedExpression()) {
            if (isInlineProjection(item)) {
                if (inlineProjectionFields(item).isEmpty()) {
                    return null;
                }
            } else if (item.identifierList() != null
                    || isTopLevelStarExpression(item.expression().getText().toUpperCase(Locale.ROOT))) {
                return null;
            }
        }
        return select;
    }

    @Override
    public Void visitInsertOverwriteTable(SqlBaseParser.InsertOverwriteTableContext ctx) {
        addOutput(ctx.identifierReference());
        if (ctx.identifierList() != null) {
            addInsertTargetColumns(ctx.identifierList());
        } else if (ctx.BY() == null && ctx.partitionSpec() == null && ctx.EVOLUTION() == null) {
            bindImplicitInsertTargetColumns();
        }
        return null;
    }

    @Override
    public Void visitInsertIntoTable(SqlBaseParser.InsertIntoTableContext ctx) {
        addOutput(ctx.identifierReference());
        if (ctx.identifierList() != null) {
            addInsertTargetColumns(ctx.identifierList());
        } else if (ctx.BY() == null && ctx.partitionSpec() == null && ctx.EVOLUTION() == null) {
            bindImplicitInsertTargetColumns();
        }
        return null;
    }

    @Override
    public Void visitInsertOverwriteHiveDir(SqlBaseParser.InsertOverwriteHiveDirContext ctx) {
        result.setStatementType(StatementType.INSERT);
        return visitChildren(ctx);
    }

    @Override
    public Void visitInsertOverwriteDir(SqlBaseParser.InsertOverwriteDirContext ctx) {
        result.setStatementType(StatementType.INSERT);
        return visitChildren(ctx);
    }

    @Override
    public Void visitInsertIntoReplaceBooleanCond(SqlBaseParser.InsertIntoReplaceBooleanCondContext ctx) {
        result.setStatementType(StatementType.INSERT);
        addOutput(ctx.identifierReference());
        addInsertTargetColumns(ctx.identifierList());
        return null;
    }

    @Override
    public Void visitInsertIntoReplaceUsing(SqlBaseParser.InsertIntoReplaceUsingContext ctx) {
        result.setStatementType(StatementType.INSERT);
        addOutput(ctx.identifierReference());
        return null;
    }

    @Override
    public Void visitCreateTable(SqlBaseParser.CreateTableContext ctx) {
        if (ctx.query() != null) {
            result.setStatementType(StatementType.CREATE_TABLE_AS_SELECT);
        } else {
            result.setStatementType(StatementType.CREATE_TABLE);
        }
        addOutput(ctx.createTableHeader().identifierReference());
        TableRef target = tableRef(ctx.createTableHeader().identifierReference().getText());
        addCreateTableDefinitionUsages(ctx.tableElementList(), target);
        addCreateTableModelUsages(
                ctx.createTableClauses(),
                target);
        return visitChildren(ctx);
    }

    @Override
    public Void visitCreateTableLike(SqlBaseParser.CreateTableLikeContext ctx) {
        result.setStatementType(StatementType.CREATE_TABLE_LIKE);
        addOutput(ctx.target);
        addInput(ctx.source);
        return null;
    }

    @Override
    public Void visitReplaceTable(SqlBaseParser.ReplaceTableContext ctx) {
        if (ctx.query() != null) {
            result.setStatementType(StatementType.CREATE_TABLE_AS_SELECT);
        } else {
            result.setStatementType(StatementType.CREATE_TABLE);
        }
        addOutput(ctx.replaceTableHeader().identifierReference());
        TableRef target = tableRef(ctx.replaceTableHeader().identifierReference().getText());
        addCreateTableDefinitionUsages(ctx.tableElementList(), target);
        addCreateTableModelUsages(
                ctx.createTableClauses(),
                target);
        return visitChildren(ctx);
    }

    private void addCreateTableDefinitionUsages(
            SqlBaseParser.TableElementListContext elements,
            TableRef target) {
        if (elements == null) {
            return;
        }
        Set<String> localColumns = new LinkedHashSet<>();
        List<ColumnRef> referencedColumns = new ArrayList<>();
        List<ColumnLineage> generatedLineages = new ArrayList<>();
        for (SqlBaseParser.TableElementContext element : elements.tableElement()) {
            if (element.colDefinition() != null) {
                SqlBaseParser.ColDefinitionContext column = element.colDefinition();
                String columnName = cleanIdentifier(column.colName.getText());
                for (SqlBaseParser.ColDefinitionOptionContext option : column.colDefinitionOption()) {
                    SqlBaseParser.GenerationExpressionContext generation = option.generationExpression();
                    if (generation instanceof SqlBaseParser.GeneratedColumnContext) {
                        SqlBaseParser.GeneratedColumnContext generated =
                                (SqlBaseParser.GeneratedColumnContext) generation;
                        localColumns.add(columnName);
                        List<ColumnRef> sources = new ArrayList<>();
                        for (SourceColumn source : sourceColumns(generated.expression())) {
                            String sourceName = unqualifiedColumnName(source.name);
                            localColumns.add(sourceName);
                            sources.add(new ColumnRef(target, sourceName));
                        }
                        generatedLineages.add(LineageModelUtils.columnLineage(
                                target,
                                columnName,
                                sources,
                                generated.expression().getText()));
                    } else if (generation instanceof SqlBaseParser.IdentityColumnContext) {
                        localColumns.add(columnName);
                    }
                    if (option.columnConstraintDefinition() != null) {
                        SqlBaseParser.ColumnConstraintContext constraint =
                                option.columnConstraintDefinition().columnConstraint();
                        localColumns.add(columnName);
                        if (constraint.checkConstraint() != null) {
                            addModelSourceNames(localColumns, constraint.checkConstraint().expr);
                        }
                        if (constraint.referenceSpec() != null) {
                            addReferencedModelColumns(
                                    constraint.referenceSpec(),
                                    referencedColumns);
                        }
                    }
                }
                continue;
            }
            SqlBaseParser.TableConstraintContext constraint =
                    element.tableConstraintDefinition().tableConstraint();
            if (constraint.uniqueConstraint() != null) {
                addIdentifierListNames(localColumns, constraint.uniqueConstraint().identifierList());
            } else if (constraint.checkConstraint() != null) {
                addModelSourceNames(localColumns, constraint.checkConstraint().expr);
            } else if (constraint.foreignKeyConstraint() != null) {
                addIdentifierListNames(
                        localColumns,
                        constraint.foreignKeyConstraint().identifierList());
                addReferencedModelColumns(
                        constraint.foreignKeyConstraint().referenceSpec(),
                        referencedColumns);
            }
        }
        List<ColumnRef> refs = new ArrayList<>();
        for (String column : localColumns) {
            refs.add(new ColumnRef(target, column));
        }
        refs.addAll(referencedColumns);
        LineageModelUtils.addColumnUsages(result, ColumnUsageType.TABLE_MODEL, refs);
        if (!generatedLineages.isEmpty()) {
            result.setColumnLineage(generatedLineages);
        }
        result.setInputTables(new ArrayList<>(inputTables));
    }

    private void addModelSourceNames(Set<String> names, ParseTree expression) {
        for (SourceColumn source : sourceColumns(expression)) {
            names.add(unqualifiedColumnName(source.name));
        }
    }

    private static void addIdentifierListNames(
            Set<String> names,
            SqlBaseParser.IdentifierListContext identifiers) {
        for (SqlBaseParser.ErrorCapturingIdentifierContext identifier
                : identifiers.identifierSeq().ident) {
            names.add(cleanIdentifier(identifier.getText()));
        }
    }

    private void addReferencedModelColumns(
            SqlBaseParser.ReferenceSpecContext reference,
            List<ColumnRef> refs) {
        TableRef referencedTable = tableRef(reference.multipartIdentifier().getText());
        inputTables.add(referencedTable);
        if (reference.parentColumns != null) {
            for (SqlBaseParser.ErrorCapturingIdentifierContext identifier
                    : reference.parentColumns.identifierSeq().ident) {
                refs.add(new ColumnRef(referencedTable, cleanIdentifier(identifier.getText())));
            }
        }
    }

    private void addCreateTableModelUsages(
            SqlBaseParser.CreateTableClausesContext clauses,
            TableRef target) {
        Set<String> columns = new LinkedHashSet<>();
        if (clauses.partitioning != null) {
            for (SqlBaseParser.PartitionFieldContext field : clauses.partitioning.fields) {
                if (field instanceof SqlBaseParser.PartitionColumnContext) {
                    columns.add(cleanIdentifier(
                            ((SqlBaseParser.PartitionColumnContext) field).colType().colName.getText()));
                } else if (field instanceof SqlBaseParser.PartitionTransformContext) {
                    SqlBaseParser.TransformContext transform =
                            ((SqlBaseParser.PartitionTransformContext) field).transform();
                    if (transform instanceof SqlBaseParser.IdentityTransformContext) {
                        columns.add(unqualifiedColumnName(transform.getText()));
                    } else if (transform instanceof SqlBaseParser.ApplyTransformContext) {
                        for (SqlBaseParser.TransformArgumentContext argument
                                : ((SqlBaseParser.ApplyTransformContext) transform).argument) {
                            if (argument.qualifiedName() != null) {
                                columns.add(unqualifiedColumnName(argument.qualifiedName().getText()));
                            }
                        }
                    }
                }
            }
        }
        for (SqlBaseParser.ClusterBySpecContext cluster : clauses.clusterBySpec()) {
            for (SqlBaseParser.MultipartIdentifierContext identifier
                    : cluster.multipartIdentifierList().multipartIdentifier()) {
                columns.add(unqualifiedColumnName(identifier.getText()));
            }
        }
        for (SqlBaseParser.BucketSpecContext bucket : clauses.bucketSpec()) {
            for (SqlBaseParser.ErrorCapturingIdentifierContext identifier
                    : bucket.identifierList().identifierSeq().ident) {
                columns.add(cleanIdentifier(identifier.getText()));
            }
            if (bucket.orderedIdentifierList() != null) {
                for (SqlBaseParser.OrderedIdentifierContext identifier
                        : bucket.orderedIdentifierList().orderedIdentifier()) {
                    columns.add(cleanIdentifier(identifier.ident.getText()));
                }
            }
        }
        for (SqlBaseParser.SkewSpecContext skew : clauses.skewSpec()) {
            for (SqlBaseParser.ErrorCapturingIdentifierContext identifier
                    : skew.identifierList().identifierSeq().ident) {
                columns.add(cleanIdentifier(identifier.getText()));
            }
        }
        List<ColumnRef> refs = new ArrayList<>();
        for (String column : columns) {
            refs.add(new ColumnRef(target, column));
        }
        LineageModelUtils.addColumnUsages(result, ColumnUsageType.TABLE_MODEL, refs);
    }

    @Override
    public Void visitCreatePipelineDataset(SqlBaseParser.CreatePipelineDatasetContext ctx) {
        if (ctx.query() != null) {
            result.setStatementType(StatementType.CREATE_TABLE_AS_SELECT);
        } else {
            result.setStatementType(StatementType.CREATE_TABLE);
        }
        addOutput(ctx.createPipelineDatasetHeader().identifierReference());
        return visitChildren(ctx);
    }

    @Override
    public Void visitCreatePipelineInsertIntoFlow(SqlBaseParser.CreatePipelineInsertIntoFlowContext ctx) {
        result.setStatementType(StatementType.INSERT);
        return visitChildren(ctx);
    }

    @Override
    public Void visitCreateFlowAutoCdc(SqlBaseParser.CreateFlowAutoCdcContext ctx) {
        result.setStatementType(StatementType.CREATE_TABLE_AS_SELECT);
        addOutput(ctx.autoCdcCommand().target);
        result.getDiagnostics().add(Diagnostic.warning(
                "CDC_LINEAGE_DEGRADED",
                "Spark AUTO CDC source and target tables were extracted; CDC column lineage is degraded."));
        return visitChildren(ctx);
    }

    @Override
    public Void visitCreateView(SqlBaseParser.CreateViewContext ctx) {
        result.setStatementType(StatementType.CREATE_VIEW);
        String identifier = ctx.identifierReference().getText();
        TableRef target = ctx.TEMPORARY() == null
                ? tableRef(identifier) : temporaryViewRef(identifier, ctx.GLOBAL() != null);
        addOutput(target, null);
        addViewTargetColumns(ctx.identifierCommentList());
        visitChildren(ctx);
        if (ctx.TEMPORARY() != null) {
            registerTemporaryRelation(target);
        }
        return null;
    }

    @Override
    public Void visitCreateMetricView(SqlBaseParser.CreateMetricViewContext ctx) {
        result.setStatementType(StatementType.CREATE_VIEW);
        addOutput(ctx.identifierReference());
        suppressMissingColumnLineageDiagnostic = true;
        result.getDiagnostics().add(Diagnostic.warning(
                "CODE_LITERAL_NOT_EXPANDED",
                "Spark code literal view SQL is not expanded; table and column lineage are degraded."));
        return null;
    }

    @Override
    public Void visitCreateTempViewUsing(SqlBaseParser.CreateTempViewUsingContext ctx) {
        result.setStatementType(StatementType.CREATE_VIEW);
        TableRef target = temporaryViewRef(ctx.tableIdentifier().getText(), ctx.GLOBAL() != null);
        addOutput(target, null);
        if (context != null) {
            LineageResult view = copyResult(result);
            view.setInputTables(Collections.singletonList(target));
            if (ctx.colTypeList() != null) {
                List<ColumnLineage> columns = new ArrayList<>();
                for (SqlBaseParser.ColTypeContext column : ctx.colTypeList().colType()) {
                    String name = cleanIdentifier(column.colName.getText());
                    columns.add(LineageModelUtils.columnLineage(target, name,
                            Collections.singletonList(new ColumnRef(target, name)), name));
                }
                view.setColumnLineage(columns);
            }
            Map<String, LineageResult> views = context.getTemporaryRelations();
            if (ctx.REPLACE() != null) {
                views.put(relationKey(target), view);
            } else {
                views.putIfAbsent(relationKey(target), view);
            }
        }
        return null;
    }

    @Override
    public Void visitAlterViewQuery(SqlBaseParser.AlterViewQueryContext ctx) {
        result.setStatementType(StatementType.ALTER_VIEW);
        TableRef rawTarget = rawTableRef(ctx.identifierReference().getText());
        boolean temporary = registeredTemporaryRelation(rawTarget) != null;
        TableRef target = temporary ? rawTarget : qualifyTable(rawTarget);
        addOutput(target, null);
        visitChildren(ctx);
        if (temporary) {
            registerTemporaryRelation(target);
        }
        return null;
    }

    @Override
    public Void visitDropView(SqlBaseParser.DropViewContext ctx) {
        result.setStatementType(StatementType.DROP_VIEW);
        SqlBaseParser.IdentifierReferenceContext view = ctx.identifierReference();
        if (registeredTemporaryRelation(rawTableRef(view.getText())) == null) {
            addOutput(view);
        }
        unregisterTemporaryRelation(view);
        return null;
    }

    @Override
    public Void visitDropTable(SqlBaseParser.DropTableContext ctx) {
        result.setStatementType(StatementType.DROP_TABLE);
        addOutput(ctx.identifierReference());
        unregisterTemporaryRelation(ctx.identifierReference());
        return null;
    }

    @Override
    public Void visitCacheTable(SqlBaseParser.CacheTableContext ctx) {
        result.setStatementType(StatementType.CACHE_TABLE);
        if (ctx.query() == null) {
            suppressMissingColumnLineageDiagnostic = true;
            addOutput(ctx.identifierReference());
        } else {
            addOutput(rawTableRef(ctx.identifierReference().getText()), null);
        }
        visitChildren(ctx);
        if (ctx.query() != null) {
            registerTemporaryRelation(rawTableRef(ctx.identifierReference().getText()));
        }
        return null;
    }

    @Override
    public Void visitUncacheTable(SqlBaseParser.UncacheTableContext ctx) {
        result.setStatementType(StatementType.UNCACHE_TABLE);
        addOutput(ctx.identifierReference());
        unregisterTemporaryRelation(ctx.identifierReference());
        return null;
    }

    @Override
    public Void visitRenameTable(SqlBaseParser.RenameTableContext ctx) {
        result.setStatementType(StatementType.RENAME_TABLE);
        TableRef rawSource = rawTableRef(ctx.from.getText());
        LineageResult temporary = ctx.VIEW() == null ? null : registeredTemporaryRelation(rawSource);
        TableRef source = temporary == null ? qualifyTable(rawSource) : rawSource;
        TableRef rawTarget = rawTableRef(ctx.to.getText());
        TableRef target = rawTarget.getCatalog() == null && rawTarget.getSchema() == null
                ? new TableRef(source.getCatalog(), source.getSchema(), rawTarget.getName())
                : qualifyTable(rawTarget);
        if (temporary == null) {
            addInput(ctx.from);
            unregisterTemporaryRelation(ctx.from);
        } else {
            addInputTable(source, false);
            renameTemporaryRelation(source, target, temporary);
        }
        addOutput(target, null);
        return null;
    }

    @Override
    public Void visitTruncateTable(SqlBaseParser.TruncateTableContext ctx) {
        result.setStatementType(StatementType.TRUNCATE_TABLE);
        addOutput(ctx.identifierReference());
        addPartitionModelUsages(ctx, tableRef(ctx.identifierReference().getText()));
        return null;
    }

    @Override
    public Void visitAddTableColumns(SqlBaseParser.AddTableColumnsContext ctx) {
        markAlterTable(ctx.identifierReference());
        TableRef target = tableRef(ctx.identifierReference().getText());
        Set<String> columns = new LinkedHashSet<>();
        for (SqlBaseParser.QualifiedColTypeWithPositionContext column
                : ctx.columns.qualifiedColTypeWithPosition()) {
            columns.add(unqualifiedColumnName(column.name.getText()));
            for (SqlBaseParser.ColDefinitionDescriptorWithPositionContext descriptor
                    : column.colDefinitionDescriptorWithPosition()) {
                if (descriptor.defaultExpression() != null) {
                    addModelSourceNames(columns, descriptor.defaultExpression().expression());
                }
                if (descriptor.colPosition() != null
                        && descriptor.colPosition().afterCol != null) {
                    columns.add(cleanIdentifier(descriptor.colPosition().afterCol.getText()));
                }
            }
        }
        addTableModelColumns(target, columns);
        return null;
    }

    @Override
    public Void visitRenameTableColumn(SqlBaseParser.RenameTableColumnContext ctx) {
        markAlterTable(ctx.table);
        TableRef target = tableRef(ctx.table.getText());
        Set<String> columns = new LinkedHashSet<>();
        columns.add(unqualifiedColumnName(ctx.from.getText()));
        columns.add(cleanIdentifier(ctx.to.getText()));
        addTableModelColumns(target, columns);
        return null;
    }

    @Override
    public Void visitDropTableColumns(SqlBaseParser.DropTableColumnsContext ctx) {
        markAlterTable(ctx.identifierReference());
        TableRef target = tableRef(ctx.identifierReference().getText());
        Set<String> columns = new LinkedHashSet<>();
        for (SqlBaseParser.MultipartIdentifierContext column
                : ctx.columns.multipartIdentifier()) {
            columns.add(unqualifiedColumnName(column.getText()));
        }
        addTableModelColumns(target, columns);
        return null;
    }

    @Override
    public Void visitSetTableProperties(SqlBaseParser.SetTablePropertiesContext ctx) {
        markAlterTable(ctx.identifierReference());
        return null;
    }

    @Override
    public Void visitUnsetTableProperties(SqlBaseParser.UnsetTablePropertiesContext ctx) {
        markAlterTable(ctx.identifierReference());
        return null;
    }

    @Override
    public Void visitAlterTableAlterColumn(SqlBaseParser.AlterTableAlterColumnContext ctx) {
        markAlterTable(ctx.table);
        TableRef target = tableRef(ctx.table.getText());
        Set<String> columns = new LinkedHashSet<>();
        for (SqlBaseParser.AlterColumnSpecContext column : ctx.columns.alterColumnSpec()) {
            columns.add(unqualifiedColumnName(column.column.getText()));
            SqlBaseParser.AlterColumnActionContext action = column.alterColumnAction();
            if (action == null) {
                continue;
            }
            if (action.defaultExpression() != null) {
                addModelSourceNames(columns, action.defaultExpression().expression());
            }
            if (action.colPosition() != null && action.colPosition().afterCol != null) {
                columns.add(cleanIdentifier(action.colPosition().afterCol.getText()));
            }
        }
        addTableModelColumns(target, columns);
        return null;
    }

    private void addTableModelColumns(TableRef target, Set<String> columns) {
        List<ColumnRef> refs = new ArrayList<>();
        for (String column : columns) {
            refs.add(new ColumnRef(target, column));
        }
        LineageModelUtils.addColumnUsages(result, ColumnUsageType.TABLE_MODEL, refs);
    }

    @Override
    public Void visitHiveChangeColumn(SqlBaseParser.HiveChangeColumnContext ctx) {
        markAlterTable(ctx.table);
        return null;
    }

    @Override
    public Void visitHiveReplaceColumns(SqlBaseParser.HiveReplaceColumnsContext ctx) {
        markAlterTable(ctx.table);
        return null;
    }

    @Override
    public Void visitSetTableSerDe(SqlBaseParser.SetTableSerDeContext ctx) {
        markAlterTable(ctx.identifierReference());
        return null;
    }

    @Override
    public Void visitAddTablePartition(SqlBaseParser.AddTablePartitionContext ctx) {
        markAlterTable(ctx.identifierReference());
        addPartitionModelUsages(ctx, tableRef(ctx.identifierReference().getText()));
        return null;
    }

    @Override
    public Void visitRenameTablePartition(SqlBaseParser.RenameTablePartitionContext ctx) {
        markAlterTable(ctx.identifierReference());
        addPartitionModelUsages(ctx, tableRef(ctx.identifierReference().getText()));
        return null;
    }

    @Override
    public Void visitDropTablePartitions(SqlBaseParser.DropTablePartitionsContext ctx) {
        markAlterTable(ctx.identifierReference());
        addPartitionModelUsages(ctx, tableRef(ctx.identifierReference().getText()));
        return null;
    }

    @Override
    public Void visitSetTableLocation(SqlBaseParser.SetTableLocationContext ctx) {
        markAlterTable(ctx.identifierReference());
        addPartitionModelUsages(ctx, tableRef(ctx.identifierReference().getText()));
        return null;
    }

    private void addPartitionModelUsages(ParseTree tree, TableRef target) {
        Set<String> columns = new LinkedHashSet<>();
        collectPartitionColumns(tree, columns);
        List<ColumnRef> refs = new ArrayList<>();
        for (String column : columns) {
            refs.add(new ColumnRef(target, column));
        }
        LineageModelUtils.addColumnUsages(result, ColumnUsageType.TABLE_MODEL, refs);
    }

    private static void collectPartitionColumns(ParseTree tree, Set<String> columns) {
        if (tree instanceof SqlBaseParser.PartitionSpecContext) {
            for (SqlBaseParser.PartitionValContext value
                    : ((SqlBaseParser.PartitionSpecContext) tree).partitionVal()) {
                if (value.identifier() != null) {
                    columns.add(cleanIdentifier(value.identifier().getText()));
                }
            }
            return;
        }
        for (int i = 0; i < tree.getChildCount(); i++) {
            collectPartitionColumns(tree.getChild(i), columns);
        }
    }

    @Override
    public Void visitRecoverPartitions(SqlBaseParser.RecoverPartitionsContext ctx) {
        markAlterTable(ctx.identifierReference());
        return null;
    }

    @Override
    public Void visitRepairTable(SqlBaseParser.RepairTableContext ctx) {
        markAlterTable(ctx.identifierReference());
        return null;
    }

    @Override
    public Void visitAlterClusterBy(SqlBaseParser.AlterClusterByContext ctx) {
        markAlterTable(ctx.identifierReference());
        if (ctx.clusterBySpec() != null) {
            TableRef target = tableRef(ctx.identifierReference().getText());
            List<ColumnRef> refs = new ArrayList<>();
            for (SqlBaseParser.MultipartIdentifierContext identifier
                    : ctx.clusterBySpec().multipartIdentifierList().multipartIdentifier()) {
                refs.add(new ColumnRef(target, unqualifiedColumnName(identifier.getText())));
            }
            LineageModelUtils.addColumnUsages(result, ColumnUsageType.TABLE_MODEL, refs);
        }
        return null;
    }

    @Override
    public Void visitAlterTableCollation(SqlBaseParser.AlterTableCollationContext ctx) {
        markAlterTable(ctx.identifierReference());
        return null;
    }

    @Override
    public Void visitAddTableConstraint(SqlBaseParser.AddTableConstraintContext ctx) {
        markAlterTable(ctx.identifierReference());
        TableRef target = tableRef(ctx.identifierReference().getText());
        SqlBaseParser.TableConstraintContext constraint =
                ctx.tableConstraintDefinition().tableConstraint();
        Set<String> localColumns = new LinkedHashSet<>();
        List<ColumnRef> refs = new ArrayList<>();
        if (constraint.uniqueConstraint() != null) {
            addIdentifierListNames(localColumns, constraint.uniqueConstraint().identifierList());
        } else if (constraint.checkConstraint() != null) {
            addModelSourceNames(localColumns, constraint.checkConstraint().expr);
        } else if (constraint.foreignKeyConstraint() != null) {
            addIdentifierListNames(
                    localColumns,
                    constraint.foreignKeyConstraint().identifierList());
            addReferencedModelColumns(
                    constraint.foreignKeyConstraint().referenceSpec(),
                    refs);
        }
        for (String column : localColumns) {
            refs.add(new ColumnRef(target, column));
        }
        LineageModelUtils.addColumnUsages(result, ColumnUsageType.TABLE_MODEL, refs);
        result.setInputTables(new ArrayList<>(inputTables));
        return null;
    }

    @Override
    public Void visitDropTableConstraint(SqlBaseParser.DropTableConstraintContext ctx) {
        markAlterTable(ctx.identifierReference());
        return null;
    }

    @Override
    public Void visitAnalyze(SqlBaseParser.AnalyzeContext ctx) {
        markReadMetadata(ctx.identifierReference());
        TableRef table = tableRef(ctx.identifierReference().getText());
        Set<String> columns = new LinkedHashSet<>();
        collectPartitionColumns(ctx, columns);
        if (ctx.identifierSeq() != null) {
            for (SqlBaseParser.ErrorCapturingIdentifierContext identifier : ctx.identifierSeq().ident) {
                columns.add(cleanIdentifier(identifier.getText()));
            }
        }
        addMetadataColumns(table, columns);
        return null;
    }

    @Override
    public Void visitDescribeRelation(SqlBaseParser.DescribeRelationContext ctx) {
        markReadMetadata(ctx.identifierReference());
        TableRef table = tableRef(ctx.identifierReference().getText());
        Set<String> columns = new LinkedHashSet<>();
        collectPartitionColumns(ctx, columns);
        if (ctx.describeColName() != null) {
            columns.add(unqualifiedColumnName(ctx.describeColName().getText()));
        }
        addMetadataColumns(table, columns);
        return null;
    }

    @Override
    public Void visitShowCreateTable(SqlBaseParser.ShowCreateTableContext ctx) {
        markReadMetadata(ctx.identifierReference());
        return null;
    }

    @Override
    public Void visitShowColumns(SqlBaseParser.ShowColumnsContext ctx) {
        if (ctx.ns != null && ctx.table.multipartIdentifier() != null
                && ctx.table.multipartIdentifier().parts.size() == 1) {
            markReadMetadataWithoutTable();
            addInputTable(tableRef(ctx.ns.getText() + "." + ctx.table.getText()), false);
        } else {
            markReadMetadata(ctx.table);
        }
        return null;
    }

    @Override
    public Void visitShowPartitions(SqlBaseParser.ShowPartitionsContext ctx) {
        markReadMetadata(ctx.identifierReference());
        TableRef table = tableRef(ctx.identifierReference().getText());
        Set<String> columns = new LinkedHashSet<>();
        collectPartitionColumns(ctx, columns);
        addMetadataColumns(table, columns);
        return null;
    }

    private void addMetadataColumns(TableRef table, Set<String> columns) {
        List<ColumnRef> refs = new ArrayList<>();
        for (String column : columns) {
            refs.add(new ColumnRef(table, column));
        }
        LineageModelUtils.addColumnUsages(result, ColumnUsageType.READ_METADATA, refs);
    }

    @Override
    public Void visitShowTblProperties(SqlBaseParser.ShowTblPropertiesContext ctx) {
        markReadMetadata(ctx.table);
        return null;
    }

    @Override
    public Void visitShowTables(SqlBaseParser.ShowTablesContext ctx) {
        markReadMetadataWithoutTable();
        return null;
    }

    @Override
    public Void visitShowTableExtended(SqlBaseParser.ShowTableExtendedContext ctx) {
        markReadMetadataWithoutTable();
        if (ctx.partitionSpec() == null || ctx.pattern.singleStringLit().size() != 1
                || (ctx.ns != null && ctx.ns.multipartIdentifier() == null)) {
            return null;
        }
        String literal = ctx.pattern.getText();
        char quote = literal.charAt(0);
        if ((quote != '\'' && quote != '"') || literal.length() < 3 || literal.charAt(literal.length() - 1) != quote) {
            return null;
        }
        String name = literal.substring(1, literal.length() - 1);
        if (!name.matches("[\\p{L}_][\\p{L}\\p{N}_]*")) {
            return null;
        }
        TableRef table = tableRef(ctx.ns == null ? name : ctx.ns.getText() + "." + name);
        addInputTable(table, false);
        Set<String> columns = new LinkedHashSet<>();
        collectPartitionColumns(ctx.partitionSpec(), columns);
        addMetadataColumns(table, columns);
        return null;
    }

    @Override
    public Void visitShowViews(SqlBaseParser.ShowViewsContext ctx) {
        markReadMetadataWithoutTable();
        return null;
    }

    @Override
    public Void visitShowCollations(SqlBaseParser.ShowCollationsContext ctx) {
        markReadMetadataWithoutTable();
        return null;
    }

    @Override
    public Void visitDescribeNamespace(SqlBaseParser.DescribeNamespaceContext ctx) {
        markReadMetadataWithoutTable();
        return null;
    }

    @Override
    public Void visitDescribeQuery(SqlBaseParser.DescribeQueryContext ctx) {
        result.setStatementType(StatementType.READ_METADATA);
        suppressMissingColumnLineageDiagnostic = true;
        return visitChildren(ctx);
    }

    @Override
    public Void visitRefreshExternalTable(SqlBaseParser.RefreshExternalTableContext ctx) {
        markReadMetadata(ctx.identifierReference());
        return null;
    }

    @Override
    public Void visitRefreshTable(SqlBaseParser.RefreshTableContext ctx) {
        markReadMetadata(ctx.identifierReference());
        return null;
    }

    @Override
    public Void visitRefreshResource(SqlBaseParser.RefreshResourceContext ctx) {
        markReadMetadataWithoutTable();
        return null;
    }

    @Override
    public Void visitClearCache(SqlBaseParser.ClearCacheContext ctx) {
        result.setStatementType(StatementType.UNCACHE_TABLE);
        suppressMissingColumnLineageDiagnostic = true;
        return null;
    }

    @Override
    public Void visitCreateIndex(SqlBaseParser.CreateIndexContext ctx) {
        markAlterTable(ctx.identifierReference());
        return null;
    }

    @Override
    public Void visitDropIndex(SqlBaseParser.DropIndexContext ctx) {
        markAlterTable(ctx.identifierReference());
        return null;
    }

    @Override
    public Void visitCommentTable(SqlBaseParser.CommentTableContext ctx) {
        markAlterTable(ctx.identifierReference());
        return null;
    }

    @Override
    public Void visitCommentNamespace(SqlBaseParser.CommentNamespaceContext ctx) {
        markNonLineageStatement();
        return null;
    }

    @Override
    public Void visitManageResource(SqlBaseParser.ManageResourceContext ctx) {
        markNonLineageStatement();
        return null;
    }

    @Override
    public Void visitCommentColumn(SqlBaseParser.CommentColumnContext ctx) {
        result.setStatementType(StatementType.ALTER_TABLE);
        if (ctx.identifierReference() != null) {
            addOutput(ctx.identifierReference());
        } else if (ctx.columnComment() != null) {
            addOutputTableForColumn(ctx.columnComment().column);
        }
        return null;
    }

    @Override
    public Void visitExplain(SqlBaseParser.ExplainContext ctx) {
        if (ctx.statement() == null) {
            result.setStatementType(StatementType.UNKNOWN);
            suppressMissingColumnLineageDiagnostic = true;
            return null;
        }

        ParseContext session = context;
        if (session != null) {
            context = new ParseContext();
            context.setDefaultCatalog(session.getDefaultCatalog());
            context.setDefaultSchema(session.getDefaultSchema());
            context.getTableColumns().putAll(session.getTableColumns());
            if (session.getTemporaryRelations() != null) {
                context.setTemporaryRelations(new LinkedHashMap<>(session.getTemporaryRelations()));
            }
        }
        try {
            visit(ctx.statement());
            StatementType type = result.getStatementType();
            if (type != StatementType.SELECT && type != StatementType.UNKNOWN) {
                result.setStatementType(StatementType.READ_METADATA);
            }
        } finally {
            context = session;
        }
        return null;
    }

    @Override
    public Void visitVisitExecuteImmediate(SqlBaseParser.VisitExecuteImmediateContext ctx) {
        result.setStatementType(StatementType.UNKNOWN);
        suppressMissingColumnLineageDiagnostic = true;
        result.getDiagnostics().add(Diagnostic.warning(
                "DYNAMIC_SQL_NOT_EXPANDED",
                "Spark EXECUTE IMMEDIATE could not resolve a single SQL string literal for lineage."));
        return null;
    }

    @Override
    public Void visitUse(SqlBaseParser.UseContext ctx) {
        return useNamespace(ctx.identifierReference());
    }

    @Override
    public Void visitUseNamespace(SqlBaseParser.UseNamespaceContext ctx) {
        return useNamespace(ctx.identifierReference());
    }

    private Void useNamespace(SqlBaseParser.IdentifierReferenceContext identifier) {
        result.setStatementType(StatementType.USE_SCHEMA);
        suppressMissingColumnLineageDiagnostic = true;
        if (context != null) {
            List<String> parts = identifier.multipartIdentifier() == null
                    ? Collections.emptyList() : splitIdentifier(identifier.getText());
            if (parts.size() == 1) {
                if (!parts.get(0).equals(context.getDefaultCatalog())) {
                    context.setDefaultSchema(parts.get(0));
                }
            } else if (parts.size() == 2 && parts.get(0).equals(context.getDefaultCatalog())) {
                context.setDefaultSchema(parts.get(1));
            } else {
                context.setDefaultCatalog(null);
                context.setDefaultSchema(null);
            }
        }
        return null;
    }

    @Override
    public Void visitSetCatalog(SqlBaseParser.SetCatalogContext ctx) {
        markNonLineageStatement();
        return null;
    }

    @Override
    public Void visitSetTimeZone(SqlBaseParser.SetTimeZoneContext ctx) {
        markNonLineageStatement();
        return null;
    }

    @Override
    public Void visitSetPath(SqlBaseParser.SetPathContext ctx) {
        markNonLineageStatement();
        return null;
    }

    @Override
    public Void visitSetVariable(SqlBaseParser.SetVariableContext ctx) {
        markNonLineageStatement();
        return null;
    }

    @Override
    public Void visitSetQuotedConfiguration(SqlBaseParser.SetQuotedConfigurationContext ctx) {
        updateGroupingAndOrderingConfiguration(ctx.getText().substring(3), false);
        markNonLineageStatement();
        return null;
    }

    @Override
    public Void visitSetConfiguration(SqlBaseParser.SetConfigurationContext ctx) {
        updateGroupingAndOrderingConfiguration(ctx.getText().substring(3), false);
        markNonLineageStatement();
        return null;
    }

    @Override
    public Void visitResetQuotedConfiguration(SqlBaseParser.ResetQuotedConfigurationContext ctx) {
        updateGroupingAndOrderingConfiguration(ctx.getText().substring(5), true);
        markNonLineageStatement();
        return null;
    }

    @Override
    public Void visitResetConfiguration(SqlBaseParser.ResetConfigurationContext ctx) {
        updateGroupingAndOrderingConfiguration(ctx.getText().substring(5), true);
        markNonLineageStatement();
        return null;
    }

    private void updateGroupingAndOrderingConfiguration(String option, boolean reset) {
        if (context == null) {
            return;
        }
        String[] assignment = option.split("=", 2);
        String key = String.join(".", splitIdentifier(assignment[0]));
        Map<String, String> settings = context.getSessionStringVariables(SqlDialect.SPARK);
        if (reset && key.isEmpty()) {
            settings.remove(GROUP_BY_ORDINAL_CONFIGURATION);
            settings.remove(GROUP_BY_ALIASES_CONFIGURATION);
            settings.remove(ORDER_BY_ORDINAL_CONFIGURATION);
        } else if (GROUP_BY_ORDINAL_CONFIGURATION.equals(key) || GROUP_BY_ALIASES_CONFIGURATION.equals(key)
                || ORDER_BY_ORDINAL_CONFIGURATION.equals(key)) {
            if (reset) {
                settings.remove(key);
            } else if (assignment.length == 2) {
                String value = cleanIdentifier(assignment[1]).toLowerCase(Locale.ROOT);
                if ("true".equals(value) || "false".equals(value)) {
                    // Configuration keys retain their Spark spelling, unlike SQL variable names.
                    settings.put(key, value);
                }
            }
        }
    }

    private boolean sqlConfigurationEnabled(String configuration) {
        return context == null || !"false".equals(context.getSessionStringVariables(SqlDialect.SPARK).get(configuration));
    }

    @Override
    public Void visitCreateNamespace(SqlBaseParser.CreateNamespaceContext ctx) {
        result.setStatementType(StatementType.CREATE_SCHEMA);
        suppressMissingColumnLineageDiagnostic = true;
        return null;
    }

    @Override
    public Void visitSetNamespaceProperties(SqlBaseParser.SetNamespacePropertiesContext ctx) {
        markNonLineageStatement();
        return null;
    }

    @Override
    public Void visitUnsetNamespaceProperties(SqlBaseParser.UnsetNamespacePropertiesContext ctx) {
        markNonLineageStatement();
        return null;
    }

    @Override
    public Void visitSetNamespaceCollation(SqlBaseParser.SetNamespaceCollationContext ctx) {
        markNonLineageStatement();
        return null;
    }

    @Override
    public Void visitSetNamespaceLocation(SqlBaseParser.SetNamespaceLocationContext ctx) {
        markNonLineageStatement();
        return null;
    }

    @Override
    public Void visitDropNamespace(SqlBaseParser.DropNamespaceContext ctx) {
        result.setStatementType(StatementType.DROP_SCHEMA);
        suppressMissingColumnLineageDiagnostic = true;
        return null;
    }

    @Override
    public Void visitShowNamespaces(SqlBaseParser.ShowNamespacesContext ctx) {
        markReadMetadataWithoutTable();
        return null;
    }

    @Override
    public Void visitAnalyzeTables(SqlBaseParser.AnalyzeTablesContext ctx) {
        markReadMetadataWithoutTable();
        return null;
    }

    @Override
    public Void visitShowCurrentNamespace(SqlBaseParser.ShowCurrentNamespaceContext ctx) {
        markReadMetadataWithoutTable();
        return null;
    }

    @Override
    public Void visitShowCatalogs(SqlBaseParser.ShowCatalogsContext ctx) {
        markReadMetadataWithoutTable();
        return null;
    }

    @Override
    public Void visitCreateFunction(SqlBaseParser.CreateFunctionContext ctx) {
        result.setStatementType(StatementType.CREATE_ROUTINE);
        suppressMissingColumnLineageDiagnostic = true;
        return null;
    }

    @Override
    public Void visitCreateUserDefinedFunction(SqlBaseParser.CreateUserDefinedFunctionContext ctx) {
        result.setStatementType(StatementType.CREATE_ROUTINE);
        suppressMissingColumnLineageDiagnostic = true;
        return null;
    }

    @Override
    public Void visitDropFunction(SqlBaseParser.DropFunctionContext ctx) {
        result.setStatementType(StatementType.DROP_ROUTINE);
        suppressMissingColumnLineageDiagnostic = true;
        return null;
    }

    @Override
    public Void visitCall(SqlBaseParser.CallContext ctx) {
        markNonLineageStatement();
        return null;
    }

    @Override
    public Void visitCreateVariable(SqlBaseParser.CreateVariableContext ctx) {
        markNonLineageStatement();
        return null;
    }

    @Override
    public Void visitDropVariable(SqlBaseParser.DropVariableContext ctx) {
        markNonLineageStatement();
        return null;
    }

    @Override
    public Void visitDeclareCursorStatement(SqlBaseParser.DeclareCursorStatementContext ctx) {
        markNonLineageStatement();
        return null;
    }

    @Override
    public Void visitOpenCursorStatement(SqlBaseParser.OpenCursorStatementContext ctx) {
        markNonLineageStatement();
        return null;
    }

    @Override
    public Void visitFetchCursorStatement(SqlBaseParser.FetchCursorStatementContext ctx) {
        markNonLineageStatement();
        return null;
    }

    @Override
    public Void visitCloseCursorStatement(SqlBaseParser.CloseCursorStatementContext ctx) {
        markNonLineageStatement();
        return null;
    }

    @Override
    public Void visitShowFunctions(SqlBaseParser.ShowFunctionsContext ctx) {
        markReadMetadataWithoutTable();
        return null;
    }

    @Override
    public Void visitShowProcedures(SqlBaseParser.ShowProceduresContext ctx) {
        markReadMetadataWithoutTable();
        return null;
    }

    @Override
    public Void visitDescribeFunction(SqlBaseParser.DescribeFunctionContext ctx) {
        markReadMetadataWithoutTable();
        return null;
    }

    @Override
    public Void visitDescribeProcedure(SqlBaseParser.DescribeProcedureContext ctx) {
        markReadMetadataWithoutTable();
        return null;
    }

    @Override
    public Void visitRefreshFunction(SqlBaseParser.RefreshFunctionContext ctx) {
        markReadMetadataWithoutTable();
        return null;
    }

    @Override
    public Void visitNamedQuery(SqlBaseParser.NamedQueryContext ctx) {
        String cteName = cleanIdentifier(ctx.name.getText()).toLowerCase(java.util.Locale.ROOT);
        List<String> aliases = identifierNames(ctx.columnAliases);
        SqlBaseParser.CtesContext ctes = (SqlBaseParser.CtesContext) ctx.getParent();
        boolean recursive = ctes.RECURSIVE() != null;
        if (recursive) {
            cteNames.add(cteName);
        }
        if (!recursive || !registerRecursiveRelation(cteName, ctx.query(), aliases)) {
            registerDerivedRelation(cteName, ctx.query(), aliases);
        }
        cteNames.add(cteName);
        return null;
    }

    @Override
    public Void visitQuery(SqlBaseParser.QueryContext ctx) {
        int previousDepth = queryDepth;
        // Parenthesizing a query term keeps the same output scope.
        if (previousDepth == 0 || !(ctx.getParent() instanceof SqlBaseParser.SubqueryContext)) {
            queryDepth++;
        }
        try {
            return visitChildren(ctx);
        } finally {
            queryDepth = previousDepth;
        }
    }

    @Override
    public Void visitSetOperation(SqlBaseParser.SetOperationContext ctx) {
        // ANTLR builds a left-deep tree for long UNION chains. Avoid one visitor
        // call stack per branch while retaining left-to-right projection order.
        Deque<SqlBaseParser.QueryTermContext> terms = new ArrayDeque<>();
        terms.push(ctx);
        LineageResult merged = null;
        while (!terms.isEmpty()) {
            SqlBaseParser.QueryTermContext term = terms.pop();
            if (term instanceof SqlBaseParser.SetOperationContext) {
                SqlBaseParser.SetOperationContext operation = (SqlBaseParser.SetOperationContext) term;
                terms.push(operation.right);
                terms.push(operation.left);
                continue;
            }
            LineageResult branch = lineageForQueryTerm(term, true);
            for (TableRef table : branch.getInputTables()) {
                addInputTable(table, false);
            }
            mergeChildReferences(branch);
            if (merged == null) {
                merged = branch;
            } else {
                merged.setColumnLineage(mergeSetColumnLineage(merged, branch));
            }
        }
        if (merged != null) {
            List<ColumnLineage> columns = merged.getColumnLineage();
            if (result.getStatementType() == StatementType.INSERT && outputTables.size() == 1
                    && !hasExternalScript(result)) {
                bindSetInsertColumns(outputTables.iterator().next(), columns);
            } else {
                result.setColumnLineage(columns);
            }
            if (hasExternalScript(result)) {
                for (ColumnRef output : merged.getOutputColumns()) outputColumnNames.add(output.getName());
            }
        }
        return null;
    }

    @Override
    public Void visitTable(SqlBaseParser.TableContext ctx) {
        addInput(ctx.identifierReference());
        return null;
    }

    @Override
    public Void visitAliasedQuery(SqlBaseParser.AliasedQueryContext ctx) {
        String alias = tableAlias(ctx.tableAlias());
        String name = alias == null ? "$subquery" + derivedColumnLineage.size() : alias.toLowerCase(Locale.ROOT);
        // An alias can qualify multiple input relations without identifying a unique relation.
        while (derivedColumnLineage.containsKey(name)) {
            name += "$";
        }
        List<String> aliases = tableAliasColumnNames(ctx.tableAlias());
        ParseTree parent = ctx.getParent();
        boolean lateral = (parent instanceof SqlBaseParser.RelationContext
                        && ((SqlBaseParser.RelationContext) parent).LATERAL() != null)
                || (parent instanceof SqlBaseParser.JoinRelationContext
                        && ((SqlBaseParser.JoinRelationContext) parent).LATERAL() != null);
        if (lateral) {
            registerDerivedResult(name, aliases, lineageForQuery(ctx.query(), true), Collections.emptySet(),
                    Collections.emptyList());
        } else {
            registerDerivedRelation(name, ctx.query(), aliases);
        }
        addDerivedReference(name, ctx.tableAlias());
        return null;
    }

    @Override
    public Void visitMergeIntoTable(SqlBaseParser.MergeIntoTableContext ctx) {
        result.setStatementType(StatementType.MERGE);
        addOutput(ctx.target, ctx.targetAlias);
        TableRef target = outputTables.isEmpty() ? null : outputTables.iterator().next();
        if (ctx.source != null) {
            addInput(ctx.source, ctx.sourceAlias);
        } else if (ctx.sourceQuery != null) {
            String alias = tableAlias(ctx.sourceAlias);
            String relationName = alias == null ? "$merge_source" + derivedColumnLineage.size() : alias;
            registerDerivedRelation(relationName.toLowerCase(java.util.Locale.ROOT), ctx.sourceQuery);
            addDerivedReference(relationName, ctx.sourceAlias);
        }
        addColumnUsages(ColumnUsageType.MERGE_ON, sourceColumns(ctx.mergeCondition));
        List<ColumnLineage> lineages = new ArrayList<>();
        for (SqlBaseParser.MatchedClauseContext clause : ctx.matchedClause()) {
            if (clause.matchedCond != null) {
                addColumnUsages(ColumnUsageType.MERGE_WHEN, sourceColumns(clause.matchedCond));
            }
            SqlBaseParser.AssignmentListContext assignments = clause.matchedAction().assignmentList();
            if (assignments != null) {
                lineages.addAll(readAssignments(assignments, target));
            }
        }
        for (SqlBaseParser.NotMatchedClauseContext clause : ctx.notMatchedClause()) {
            if (clause.notMatchedCond != null) {
                addColumnUsages(ColumnUsageType.MERGE_WHEN, sourceColumns(clause.notMatchedCond));
            }
            lineages.addAll(readInsertValues(clause.notMatchedAction(), target));
        }
        for (SqlBaseParser.NotMatchedBySourceClauseContext clause : ctx.notMatchedBySourceClause()) {
            if (clause.notMatchedBySourceCond != null) {
                addColumnUsages(ColumnUsageType.MERGE_WHEN, sourceColumns(clause.notMatchedBySourceCond));
            }
            SqlBaseParser.AssignmentListContext assignments = clause.notMatchedBySourceAction().assignmentList();
            if (assignments != null) {
                lineages.addAll(readAssignments(assignments, target));
            }
        }
        if (!lineages.isEmpty()) {
            result.setColumnLineage(lineages);
        }
        result.setInputTables(new ArrayList<>(inputTables));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitMatchedClause(SqlBaseParser.MatchedClauseContext ctx) {
        if (ctx.matchedCond != null) {
            addColumnUsages(ColumnUsageType.MERGE_WHEN, sourceColumns(ctx.matchedCond));
        }
        return visitChildren(ctx);
    }

    @Override
    public Void visitNotMatchedClause(SqlBaseParser.NotMatchedClauseContext ctx) {
        if (ctx.notMatchedCond != null) {
            addColumnUsages(ColumnUsageType.MERGE_WHEN, sourceColumns(ctx.notMatchedCond));
        }
        return visitChildren(ctx);
    }

    @Override
    public Void visitNotMatchedBySourceClause(SqlBaseParser.NotMatchedBySourceClauseContext ctx) {
        if (ctx.notMatchedBySourceCond != null) {
            addColumnUsages(ColumnUsageType.MERGE_WHEN, sourceColumns(ctx.notMatchedBySourceCond));
        }
        return visitChildren(ctx);
    }

    @Override
    public Void visitDeleteFromTable(SqlBaseParser.DeleteFromTableContext ctx) {
        result.setStatementType(StatementType.DELETE);
        addOutput(ctx.identifierReference(), ctx.tableAlias());
        TableRef target = outputTables.isEmpty() ? null : outputTables.iterator().next();
        collectWritePredicateUsages(ctx.whereClause(), target);
        return null;
    }

    @Override
    public Void visitUpdateTable(SqlBaseParser.UpdateTableContext ctx) {
        result.setStatementType(StatementType.UPDATE);
        addOutput(ctx.identifierReference(), ctx.tableAlias());
        TableRef target = outputTables.isEmpty() ? null : outputTables.iterator().next();
        collectSubqueryInputs(ctx.setClause());
        collectWritePredicateUsages(ctx.whereClause(), target);
        result.setColumnLineage(readAssignments(ctx.setClause().assignmentList(), target));
        result.setInputTables(new ArrayList<>(inputTables));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitLoadData(SqlBaseParser.LoadDataContext ctx) {
        result.setStatementType(StatementType.LOAD_DATA);
        addOutput(ctx.identifierReference());
        return null;
    }

    @Override
    public Void visitTableName(SqlBaseParser.TableNameContext ctx) {
        SqlBaseParser.IdentifierReferenceContext identifier =
                ctx.temporalTableIdentifierReference().identifierReference();
        TableRef table = rawTableRef(identifier.getText());
        if (isCteReference(table)) {
            addDerivedReference(table.getName(), ctx.tableAlias());
            return null;
        }
        String temporaryRelationName = temporaryRelationName(table);
        if (temporaryRelationName != null) {
            derivedAliases.put(table.getName().toLowerCase(java.util.Locale.ROOT), temporaryRelationName);
            addTemporaryRelationReference(temporaryRelationName, ctx.tableAlias());
            return null;
        }
        addInputTable(qualifyTable(table), ctx.tableAlias(), true);
        return null;
    }

    @Override
    public Void visitChangelogTableName(SqlBaseParser.ChangelogTableNameContext ctx) {
        addInput(ctx.identifierReference(), ctx.tableAlias());
        return null;
    }

    @Override
    public Void visitStreamTableName(SqlBaseParser.StreamTableNameContext ctx) {
        addInput(ctx.multipartIdentifier(), ctx.tableAlias());
        return null;
    }

    @Override
    public Void visitUnnestTable(SqlBaseParser.UnnestTableContext ctx) {
        List<SourceColumn> sources = new ArrayList<>();
        for (SqlBaseParser.ExpressionContext expression : ctx.unnest().expression()) {
            sources.addAll(sourceColumns(expression));
        }
        addGeneratedColumns(tableAlias(ctx.unnest().tableAlias()),
                tableAliasColumnNames(ctx.unnest().tableAlias()), sources);
        return null;
    }

    @Override
    public Void visitJsonTableRelation(SqlBaseParser.JsonTableRelationContext ctx) {
        List<SourceColumn> sources = sourceColumns(ctx.jsonTable().jsonExpr);
        List<String> columnNames = new ArrayList<>();
        for (SqlBaseParser.JsonTableColumnContext column : ctx.jsonTable().jsonTableColumn()) {
            columnNames.add(cleanIdentifier(column.getChild(0).getText()));
        }
        addGeneratedColumns(tableAlias(ctx.jsonTable().tableAlias()), columnNames, sources);
        return null;
    }

    @Override
    public Void visitFunctionTableSubqueryArgument(SqlBaseParser.FunctionTableSubqueryArgumentContext ctx) {
        if (ctx.identifierReference() != null) {
            addInput(ctx.identifierReference());
            return null;
        }
        if (ctx.query() != null) {
            LineageResult queryResult = lineageForQuery(ctx.query(), false);
            for (TableRef table : queryResult.getInputTables()) {
                addInputTable(table, false);
            }
            mergeChildReferences(queryResult);
        }
        return null;
    }

    @Override
    public Void visitInlineTableDefault1(SqlBaseParser.InlineTableDefault1Context ctx) {
        SqlBaseParser.InlineTableContext table = ctx.inlineTable();
        if (queryDepth > 1 || result.getStatementType() == StatementType.INSERT && insertTargetColumns.isEmpty()) {
            return visitChildren(ctx);
        }
        if (result.getStatementType() == StatementType.INSERT) {
            int targetWidth = insertTargetColumns.size();
            for (SqlBaseParser.ExpressionContext row : table.expression()) {
                int rowWidth = inlineTableFields(row).size();
                if (rowWidth != targetWidth) {
                    insertProjectionWidthMismatch = true;
                    addInsertTargetWidthMismatch(rowWidth, targetWidth);
                    break;
                }
            }
        }
        List<String> aliases = tableAliasColumnNames(table.tableAlias());
        List<List<SourceColumn>> columns = inlineTableSources(table);
        for (int i = 0; i < columns.size(); i++) {
            String name = i < aliases.size() ? aliases.get(i) : "col" + (i + 1);
            projections.add(new Projection(columns.get(i), name, null, i));
        }
        refreshColumnLineage();
        return null;
    }

    @Override
    public Void visitInlineTableDefault2(SqlBaseParser.InlineTableDefault2Context ctx) {
        SqlBaseParser.InlineTableContext table = ctx.inlineTable();
        List<String> aliases = tableAliasColumnNames(table.tableAlias());
        List<List<SourceColumn>> sources = inlineTableSources(table);
        Map<String, List<ColumnRef>> columns = new LinkedHashMap<>();
        for (int i = 0; i < sources.size(); i++) {
            String name = i < aliases.size() ? aliases.get(i) : "col" + (i + 1);
            columns.put(name, strictPartialColumnRefs(sources.get(i)));
        }
        String alias = tableAlias(table.tableAlias());
        String name = alias == null ? "$values" + derivedColumnLineage.size() : alias;
        derivedColumnLineage.put(name.toLowerCase(java.util.Locale.ROOT), columns);
        addDerivedReference(name, table.tableAlias());
        return null;
    }

    private List<List<SourceColumn>> inlineTableSources(SqlBaseParser.InlineTableContext table) {
        List<Set<SourceColumn>> columns = new ArrayList<>();
        for (SqlBaseParser.ExpressionContext row : table.expression()) {
            List<SqlBaseParser.ExpressionContext> fields = inlineTableFields(row);
            for (int i = 0; i < fields.size(); i++) {
                if (i == columns.size()) {
                    columns.add(new LinkedHashSet<>());
                }
                SqlBaseParser.ExpressionContext field = fields.get(i);
                columns.get(i).addAll(sourceColumnsExcludingSubqueries(field));
                columns.get(i).addAll(queryProjectionSourceColumns(field));
                collectSubqueryInputs(field);
            }
        }
        List<List<SourceColumn>> sources = new ArrayList<>();
        for (Set<SourceColumn> column : columns) {
            sources.add(new ArrayList<>(column));
        }
        return sources;
    }

    private static List<SqlBaseParser.ExpressionContext> inlineTableFields(SqlBaseParser.ExpressionContext row) {
        if (row.booleanExpression() instanceof SqlBaseParser.PredicatedContext) {
            SqlBaseParser.PredicatedContext predicate = (SqlBaseParser.PredicatedContext) row.booleanExpression();
            if (predicate.predicate() == null
                    && predicate.valueExpression() instanceof SqlBaseParser.ValueExpressionDefaultContext) {
                SqlBaseParser.PrimaryExpressionContext primary =
                        ((SqlBaseParser.ValueExpressionDefaultContext) predicate.valueExpression()).primaryExpression();
                if (primary instanceof SqlBaseParser.RowConstructorContext) {
                    List<SqlBaseParser.ExpressionContext> fields = new ArrayList<>();
                    for (SqlBaseParser.NamedExpressionContext field
                            : ((SqlBaseParser.RowConstructorContext) primary).namedExpression()) {
                        fields.add(field.expression());
                    }
                    return fields;
                }
            }
        }
        return java.util.Collections.singletonList(row);
    }

    @Override
    public Void visitTableValuedFunction(SqlBaseParser.TableValuedFunctionContext ctx) {
        SqlBaseParser.TableFunctionCallWithTrailingClausesContext callWithClauses =
                ctx.tableFunctionCallWithTrailingClauses();
        String functionName = callWithClauses.tableFunctionCall().funcName.getText().toLowerCase(Locale.ROOT);
        if ("range".equals(functionName)) {
            List<String> outputColumns = tableAliasColumnNames(callWithClauses.tableAlias());
            if (outputColumns.isEmpty()) {
                outputColumns.add("id");
            }
            String alias = tableAlias(callWithClauses.tableAlias());
            for (String outputColumn : outputColumns) {
                addGeneratedColumn(alias, outputColumn, new ArrayList<SourceColumn>());
            }
            refreshColumnLineage();
        } else if ("stack".equals(functionName) || "explode".equals(functionName) || "explode_outer".equals(functionName)
                || "posexplode".equals(functionName) || "posexplode_outer".equals(functionName)) {
            registerTableGenerator(callWithClauses, functionName);
        } else if (!tableAliasColumnNames(callWithClauses.tableAlias()).isEmpty()) {
            // Explicit output aliases describe a table function's schema even when
            // its arguments depend only on constants (e.g. TABLE(generate_series(...))).
            registerTableGenerator(callWithClauses, functionName);
        }
        return visitChildren(ctx);
    }

    private void registerTableGenerator(SqlBaseParser.TableFunctionCallWithTrailingClausesContext call,
                                        String functionName) {
        List<SqlBaseParser.ExpressionContext> arguments = new ArrayList<>();
        for (SqlBaseParser.FunctionTableArgumentContext argument : call.tableFunctionCall().functionTableArgument()) {
            SqlBaseParser.FunctionArgumentContext scalar = argument.functionArgument();
            if (scalar == null) {
                return;
            }
            arguments.add(scalar.expression() != null ? scalar.expression() : scalar.namedArgumentExpression().value);
        }
        boolean stack = "stack".equals(functionName);
        boolean explode = functionName.equals("explode") || functionName.equals("explode_outer")
                || functionName.equals("posexplode") || functionName.equals("posexplode_outer");
        if ((stack && arguments.size() < 2) || (explode && arguments.size() != 1)) {
            return;
        }
        List<SourceColumn> sources = new ArrayList<>();
        for (SqlBaseParser.ExpressionContext argument : arguments) {
            sources.addAll(sourceColumns(argument));
        }
        addColumnUsages(ColumnUsageType.JOIN_ON, sources);

        List<String> names = tableAliasColumnNames(call.tableAlias());
        if (names.isEmpty()) {
            names = tableGeneratorDefaultColumns(arguments, functionName);
        }
        if (names.isEmpty()) {
            return;
        }
        String alias = tableAlias(call.tableAlias());
        Map<String, List<ColumnRef>> columns = new LinkedHashMap<>();
        for (int i = 0; i < names.size(); i++) {
            List<SourceColumn> outputSources = stack ? stackOutputSources(arguments, i, names.size()) : sources;
            List<ColumnRef> refs = columnRefs(outputSources, new LinkedHashSet<>());
            if (refs != null) {
                columns.put(names.get(i), refs);
            }
        }
        if (columns.size() == names.size()) {
            String relation = alias == null ? "$generator" + derivedColumnLineage.size() : alias;
            derivedColumnLineage.put(relation.toLowerCase(Locale.ROOT), columns);
            addDerivedReference(relation, null);
        }
    }

    private static List<String> tableGeneratorDefaultColumns(List<SqlBaseParser.ExpressionContext> arguments,
                                                              String functionName) {
        List<String> names = new ArrayList<>();
        if ("stack".equals(functionName)) {
            if (arguments.size() < 2) {
                return names;
            }
            try {
                int rows = Integer.parseInt(arguments.get(0).getText());
                if (rows > 0) {
                    int width = 1 + (arguments.size() - 2) / rows;
                    for (int i = 0; i < width; i++) {
                        names.add("col" + i);
                    }
                }
            } catch (NumberFormatException ignored) {
                // A nonliteral row count has no statically known output width.
            }
            return names;
        }

        if (arguments.size() != 1 || !(functionName.equals("explode") || functionName.equals("explode_outer")
                || functionName.equals("posexplode") || functionName.equals("posexplode_outer"))) {
            return names;
        }
        SqlBaseParser.ExpressionContext collection = arguments.get(0);
        SqlBaseParser.FunctionCallContext constructor = directFunctionCall(collection);
        if (constructor == null || !collection.getText().equals(constructor.getText())) {
            return names;
        }
        String constructorName = constructor.functionName().getText().toLowerCase(Locale.ROOT);
        if ("array".equals(constructorName) || "map".equals(constructorName)) {
            if (functionName.startsWith("posexplode")) {
                names.add("pos");
            }
            if ("array".equals(constructorName)) {
                names.add("col");
            } else {
                names.add("key");
                names.add("value");
            }
        }
        return names;
    }

    @Override
    public Void visitRegularQuerySpecification(SqlBaseParser.RegularQuerySpecificationContext ctx) {
        if (queryDepth <= 1) {
            SqlBaseParser.AggregationClauseContext aggregation = ctx.aggregationClause();
            groupingAnalytics = aggregation != null && (aggregation.kind != null
                    || aggregation.groupingExpressionsWithGroupingAnalytics.stream()
                            .anyMatch(clause -> clause.groupingAnalytics() != null));
        }
        if (ctx.fromClause() == null || !containsSubquery(ctx.selectClause())) {
            return visitChildren(ctx);
        }
        // Make FROM aliases available to scalar subqueries while retaining the existing input order.
        Set<TableRef> knownInputs = new LinkedHashSet<>(inputTables);
        visit(ctx.fromClause());
        Set<TableRef> fromInputs = new LinkedHashSet<>(inputTables);
        inputTables.retainAll(knownInputs);
        for (ParseTree child : ctx.children) {
            if (child == ctx.fromClause()) {
                inputTables.addAll(fromInputs);
                result.setInputTables(new ArrayList<>(inputTables));
            } else {
                visit(child);
            }
        }
        return null;
    }

    @Override
    public Void visitTransformClause(SqlBaseParser.TransformClauseContext ctx) {
        // The SQL schema is known, but an external program can reorder, derive or
        // discard fields. Never infer positional input-to-output edges.
        suppressColumnLineage = true;
        result.getColumnLineage().clear();
        suppressMissingColumnLineageDiagnostic = true;
        for (SqlBaseParser.ExpressionContext expression : ctx.expressionSeq().expression()) {
            referenceCandidates.addAll(sourceColumnsExcludingSubqueries(expression));
            collectSubqueryInputs(expression);
        }
        if (ctx.identifierSeq() != null) {
            for (SqlBaseParser.ErrorCapturingIdentifierContext identifier : ctx.identifierSeq().ident) {
                outputColumnNames.add(cleanIdentifier(identifier.getText()));
            }
        } else if (ctx.colTypeList() != null) {
            for (SqlBaseParser.ColTypeContext column : ctx.colTypeList().colType()) {
                outputColumnNames.add(cleanIdentifier(column.colName.getText()));
            }
        } else {
            // Spark's default script output schema when AS is omitted.
            outputColumnNames.add("key");
            outputColumnNames.add("value");
        }
        result.getDiagnostics().add(Diagnostic.warning("COLUMN_LINEAGE_EXTERNAL_SCRIPT",
                "TRANSFORM/MAP/REDUCE input references and output schema were extracted; external script field mappings are unknown."));
        return null;
    }

    @Override
    public Void visitSelectClause(SqlBaseParser.SelectClauseContext ctx) {
        if (queryDepth > 1) {
            return visitChildren(ctx);
        }
        List<SqlBaseParser.NamedExpressionContext> expressions = ctx.namedExpressionSeq().namedExpression();
        Map<Integer, Map<String, List<SourceColumn>>> inlineFields = new LinkedHashMap<>();
        int width = expressions.size();
        for (int i = 0; i < expressions.size(); i++) {
            Map<String, List<SourceColumn>> fields = inlineProjectionFields(expressions.get(i));
            if (!fields.isEmpty()) {
                inlineFields.put(i, fields);
                width += fields.size() - 1;
            }
        }
        boolean orderedInlineWrite = ctx == positionalInsertSelect && inlineFields.size() == 1
                && !insertTargetColumns.isEmpty();
        if (orderedInlineWrite && width != insertTargetColumns.size()) {
            insertProjectionWidthMismatch = true;
            addInsertTargetWidthMismatch(width, insertTargetColumns.size());
        }
        int inlinePositionOffset = 0;
        for (int i = 0; i < expressions.size(); i++) {
            SqlBaseParser.NamedExpressionContext namedExpression = expressions.get(i);
            int position = i + inlinePositionOffset;
            Map<String, List<SourceColumn>> fields = inlineFields.get(i);
            if (fields != null && (insertTargetColumns.isEmpty() || orderedInlineWrite)) {
                addInlineProjections(namedExpression, fields, position);
                inlinePositionOffset += fields.size() - 1;
                continue;
            }
            selectExpressionCount++;
            boolean positional = preserveProjectionPositions || orderedInlineWrite
                    || (ctx == positionalInsertSelect && position < insertTargetColumns.size());
            if (!containsSubquery(namedExpression.expression())) {
                referenceCandidates.addAll(sourceColumns(namedExpression.expression()));
            }
            Projection projection = projection(namedExpression, position,
                    positional || result.getStatementType() == StatementType.SELECT);
            if (namedExpression.identifierList() != null) {
                outputColumnNames.addAll(identifierNames(namedExpression.identifierList()));
            } else {
                outputColumnNames.add(projection == null ? namedExpression.expression().getText() : projection.targetColumn);
            }
            if (projection != null) {
                projection = withScalarSubquerySources(projection, namedExpression);
                projections.add(projection);
                Set<String> windowReferences = new LinkedHashSet<>();
                collectWindowReferences(namedExpression.expression(), windowReferences);
                if (!windowReferences.isEmpty()) {
                    projectionWindowReferences.put(projection, windowReferences);
                }
            } else if (namedExpression.identifierList() != null) {
                List<Projection> multiAliasProjections = multiAliasProjections(namedExpression, position);
                if (!multiAliasProjections.isEmpty()) {
                    projections.addAll(multiAliasProjections);
                } else {
                    skippedProjectionCount++;
                }
            } else {
                skippedProjectionCount++;
            }
            collectSubqueryInputs(namedExpression.expression());
            collectInlineWindowUsages(namedExpression.expression());
        }
        return null;
    }

    private static boolean isInlineProjection(SqlBaseParser.NamedExpressionContext item) {
        String first = item.expression().getStart().getText();
        if (!"inline".equalsIgnoreCase(first) && !"inline_outer".equalsIgnoreCase(first)) {
            return false;
        }
        return item.expression().getText().regionMatches(true, 0, first + "(", 0, first.length() + 1);
    }

    private static Map<String, List<SourceColumn>> inlineProjectionFields(SqlBaseParser.NamedExpressionContext item) {
        if (!isInlineProjection(item)) {
            return Collections.emptyMap();
        }
        SqlBaseParser.ExpressionContext expression = item.expression();
        SqlBaseParser.FunctionCallContext inline = directFunctionCall(expression);
        if (inline == null || !expression.getText().equals(inline.getText()) || inline.argument.size() != 1
                || containsSubquery(expression)
                || !("inline".equalsIgnoreCase(inline.functionName().getText())
                     || "inline_outer".equalsIgnoreCase(inline.functionName().getText()))
                || inline.argument.get(0).expression() == null) {
            return Collections.emptyMap();
        }
        Map<String, List<SourceColumn>> fields = inlineFieldSources(
                Collections.singletonList(inline.argument.get(0).expression()));
        List<String> aliases = item.name == null ? identifierNames(item.identifierList())
                : Collections.singletonList(cleanIdentifier(item.name.getText()));
        if (aliases.isEmpty()) {
            return fields;
        }
        if (aliases.size() != fields.size()) {
            return Collections.emptyMap();
        }
        Map<String, List<SourceColumn>> named = new LinkedHashMap<>();
        int fieldIndex = 0;
        for (List<SourceColumn> sources : fields.values()) {
            named.put(aliases.get(fieldIndex++), sources);
        }
        return named.size() == aliases.size() ? named : Collections.emptyMap();
    }

    private void addInlineProjections(SqlBaseParser.NamedExpressionContext item,
                                      Map<String, List<SourceColumn>> fields, int position) {
        SqlBaseParser.ExpressionContext expression = item.expression();
        referenceCandidates.addAll(sourceColumns(expression));
        selectExpressionCount += fields.size();
        int fieldIndex = 0;
        for (Map.Entry<String, List<SourceColumn>> field : fields.entrySet()) {
            outputColumnNames.add(field.getKey());
            projections.add(new Projection(field.getValue(), field.getKey(), expression.getText(), position + fieldIndex));
            fieldIndex++;
        }
    }

    private Projection withScalarSubquerySources(Projection projection, SqlBaseParser.NamedExpressionContext ctx) {
        if (!containsSubquery(ctx.expression())) {
            return projection;
        }
        Set<SourceColumn> sources = new LinkedHashSet<>();
        sources.addAll(sourceColumnsExcludingSubqueries(ctx.expression()));
        sources.addAll(queryProjectionSourceColumns(ctx.expression()));
        Projection resolved = new Projection(new ArrayList<>(sources), projection.targetColumn,
                projection.expression, projection.ordinal);
        resolved.incompleteExpression = incompleteSubqueryProjection(ctx.expression(), sources.isEmpty());
        return resolved;
    }

    private boolean incompleteSubqueryProjection(ParseTree tree, boolean projectionHasNoSources) {
        if (tree instanceof SqlBaseParser.SubqueryExpressionContext) {
            LineageResult result = correlatedQueryLineage(((SqlBaseParser.SubqueryExpressionContext) tree).query());
            if (result.getColumnLineage().size() != 1 || !result.getUnresolvedColumns().isEmpty()) {
                return true;
            }
            ColumnLineage column = result.getColumnLineage().get(0);
            ColumnSourceStatus status = column.getSourceStatus();
            if (status == ColumnSourceStatus.SOURCE_FREE) {
                return !column.getSources().isEmpty();
            }
            return status != ColumnSourceStatus.RESOLVED || column.getSources().isEmpty()
                    || column.getSources().stream().anyMatch(source -> source.getTable() == null || "*".equals(source.getName()));
        }
        if (tree instanceof SqlBaseParser.QueryContext) {
            return projectionHasNoSources;
        }
        for (int i = 0; i < tree.getChildCount(); i++) {
            if (incompleteSubqueryProjection(tree.getChild(i), projectionHasNoSources)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public Void visitWhereClause(SqlBaseParser.WhereClauseContext ctx) {
        addColumnUsages(ColumnUsageType.WHERE, sourceColumnsExcludingSubqueries(ctx.booleanExpression()));
        addColumnUsages(ColumnUsageType.WHERE, queryProjectionSourceColumns(ctx.booleanExpression()));
        collectSubqueryInputs(ctx.booleanExpression());
        return null;
    }

    @Override
    public Void visitJoinCriteria(SqlBaseParser.JoinCriteriaContext ctx) {
        collectJoinColumnUsages(ctx, 0);
        return visitChildren(ctx);
    }

    @Override
    public Void visitFromClause(SqlBaseParser.FromClauseContext ctx) {
        visitChildren(ctx);
        usingJoinKeys = ctx.relation().size() == 1 && ctx.pivotClause() == null && ctx.unpivotClause() == null
                ? relationJoinKeys.getOrDefault(ctx.relation(0), Collections.emptyMap())
                : Collections.emptyMap();
        directUsingStarKeys = usingJoinKeys.isEmpty() ? Collections.emptyList() : directUsingStarKeys(ctx.relation(0));
        return null;
    }

    private List<String> directUsingStarKeys(SqlBaseParser.RelationContext relation) {
        if (relation.relationExtension().size() != 1) {
            return Collections.emptyList();
        }
        SqlBaseParser.JoinRelationContext join = relation.relationExtension(0).joinRelation();
        if (join == null) {
            return Collections.emptyList();
        }
        if (join.NATURAL() != null && visibleRelations.size() == 2
                && visibleRelations.stream().allMatch(input -> input.derivedName != null)) {
            List<String> names = naturalInputColumns(visibleRelations.get(0));
            names.removeIf(name -> !usingJoinKeys.containsKey(name.toLowerCase(Locale.ROOT)));
            return names;
        }
        // A flat two-input USING join establishes the merged key order without guessing nested wildcard widths.
        if (visibleRelations.size() != 2 || join.joinType() == null || join.joinPostfix() == null) {
            return Collections.emptyList();
        }
        SqlBaseParser.JoinTypeContext type = join.joinType();
        SqlBaseParser.JoinCriteriaContext criteria = join.joinPostfix().joinCriteria();
        if (type.SEMI() != null || type.ANTI() != null || type.CROSS() != null || criteria == null) {
            return Collections.emptyList();
        }
        List<String> names = identifierNames(criteria.identifierList());
        for (VisibleRelation input : visibleRelations) {
            Map<String, List<ColumnRef>> columns = derivedColumnLineage.get(input.derivedName);
            List<ColumnLineage> positions = derivedOutputPositions.get(columns);
            if (positions == null || positions.stream().anyMatch(column -> "*".equals(column.getTarget().getName()))) {
                return Collections.emptyList();
            }
            for (String name : names) {
                if (positions.stream().filter(column -> name.equalsIgnoreCase(column.getTarget().getName())).count() != 1) {
                    return Collections.emptyList();
                }
            }
        }
        return names;
    }

    @Override
    public Void visitRelation(SqlBaseParser.RelationContext ctx) {
        int relationStart = visibleRelations.size();
        visit(ctx.relationPrimary());
        Map<String, List<ColumnRef>> keys = new LinkedHashMap<>(nestedJoinKeys(ctx.relationPrimary()));
        for (SqlBaseParser.RelationExtensionContext extension : ctx.relationExtension()) {
            if (extension.joinRelation() == null) {
                visit(extension);
                if (extension.pivotClause() != null || extension.unpivotClause() != null) {
                    keys.clear();
                }
                continue;
            }
            SqlBaseParser.JoinRelationContext join = extension.joinRelation();
            SqlBaseParser.JoinTypeContext joinType = join.joinType();
            SqlBaseParser.NaturalJoinTypeContext naturalType = join.naturalJoinType();
            boolean leftOnly = joinType != null && (joinType.SEMI() != null || joinType.ANTI() != null);
            JoinOutputScope leftOutputScope = leftOnly ? new JoinOutputScope() : null;
            int rightStart = visibleRelations.size();
            visit(join.right);
            Map<String, List<ColumnRef>> rightKeys = nestedJoinKeys(join.right);
            SqlBaseParser.JoinCriteriaContext criteria =
                    join.joinPostfix() == null ? null : join.joinPostfix().joinCriteria();
            SqlBaseParser.AsofJoinCriteriaContext asof = join.asofJoinCriteria();
            SqlBaseParser.IdentifierListContext using = criteria != null ? criteria.identifierList()
                    : asof != null ? asof.identifierList() : null;
            List<String> joinNames = identifierNames(using);
            if (join.NATURAL() != null && join.LATERAL() == null && ctx.relationExtension().size() == 1
                    && rightStart - relationStart == 1 && visibleRelations.size() - rightStart == 1) {
                List<String> leftNames = naturalInputColumns(visibleRelations.get(relationStart));
                Set<String> rightNames = new LinkedHashSet<>(naturalInputColumns(visibleRelations.get(rightStart)));
                // Spark intersects the output names before applying its name resolver to each matching key.
                leftNames.removeIf(name -> !rightNames.contains(name));
                joinNames = leftNames;
            }
            if (!joinNames.isEmpty()) {
                if (asof != null) {
                    collectAsofMatchColumnUsages(asof, keys);
                }
                boolean rightJoin = joinType != null && joinType.RIGHT() != null
                        || naturalType != null && naturalType.RIGHT() != null;
                boolean fullJoin = joinType != null && joinType.FULL() != null
                        || naturalType != null && naturalType.FULL() != null;
                Map<String, List<ColumnRef>> merged = mergedUsingKeys(joinNames, keys, rightKeys,
                        relationStart, rightStart, rightJoin, fullJoin);
                if (!leftOnly) {
                    keys.putAll(rightKeys);
                }
                keys.putAll(merged);
            } else {
                Map<String, List<ColumnRef>> predicateKeys = leftOnly ? new LinkedHashMap<>(keys) : keys;
                predicateKeys.putAll(rightKeys);
                Map<String, List<ColumnRef>> enclosingKeys = usingJoinKeys;
                usingJoinKeys = predicateKeys;
                try {
                    if (criteria != null) {
                        collectJoinColumnUsages(criteria, relationStart);
                    } else if (asof != null) {
                        addColumnUsages(ColumnUsageType.JOIN_ON, sourceColumns(asof.matchExpr));
                        if (asof.onExpr != null) {
                            addColumnUsages(ColumnUsageType.JOIN_ON, sourceColumns(asof.onExpr));
                        }
                    }
                } finally {
                    usingJoinKeys = enclosingKeys;
                }
            }
            if (leftOutputScope != null) {
                leftOutputScope.restore();
            }
        }
        if (!keys.isEmpty()) {
            relationJoinKeys.put(ctx, keys);
        }
        return null;
    }

    private List<String> naturalInputColumns(VisibleRelation input) {
        List<String> names = new ArrayList<>();
        if (input.table != null && hasTableSchema(input.table)) {
            names.addAll(context.getTableColumns().get(relationKey(input.table)));
        } else if (input.derivedName != null) {
            Map<String, List<ColumnRef>> columns = derivedColumnLineage.get(input.derivedName);
            List<ColumnLineage> positions = derivedOutputPositions.get(columns);
            if (positions != null) {
                for (ColumnLineage column : positions) {
                    if (column.getExpression() == null && ColumnSources.isIncomplete(column.getSources())) {
                        return new ArrayList<>();
                    }
                    names.add(column.getTarget().getName());
                }
            }
        }
        Set<String> distinct = new LinkedHashSet<>();
        for (String name : names) {
            if (name == null || name.isEmpty() || "*".equals(name) || !distinct.add(name.toLowerCase(Locale.ROOT))) {
                return new ArrayList<>();
            }
        }
        return names;
    }

    private Map<String, List<ColumnRef>> nestedJoinKeys(SqlBaseParser.RelationPrimaryContext primary) {
        if (primary instanceof SqlBaseParser.AliasedRelationContext) {
            return relationJoinKeys.getOrDefault(
                    ((SqlBaseParser.AliasedRelationContext) primary).relation(), Collections.emptyMap());
        }
        return Collections.emptyMap();
    }

    private Map<String, List<ColumnRef>> mergedUsingKeys(List<String> joinNames,
                                                         Map<String, List<ColumnRef>> leftKeys,
                                                         Map<String, List<ColumnRef>> rightKeys,
                                                         int leftStart, int rightStart,
                                                         boolean rightJoin, boolean fullJoin) {
        Map<String, List<ColumnRef>> keys = new LinkedHashMap<>();
        for (String name : joinNames) {
            String key = name.toLowerCase(Locale.ROOT);
            List<ColumnRef> left = usingKeySources(leftKeys, leftStart, rightStart, name, key);
            List<ColumnRef> right = usingKeySources(rightKeys, rightStart, visibleRelations.size(), name, key);
            List<ColumnRef> both = LineageModelUtils.mergeColumnRefs(left, right);
            LineageModelUtils.addColumnUsages(result, ColumnUsageType.JOIN_ON, both);
            List<ColumnRef> sources = left;
            if (rightJoin) {
                sources = right;
            } else if (fullJoin) {
                sources = both;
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
        if (end - start == 1) {
            return usingColumnRefs(visibleRelations.get(start), column);
        }
        refs = new ArrayList<>();
        for (int i = start; i < end; i++) {
            refs.addAll(usingColumnRefs(visibleRelations.get(i), column));
        }
        return refs;
    }

    @Override
    public Void visitAggregationClause(SqlBaseParser.AggregationClauseContext ctx) {
        collectGroupingUsages(ctx, ctx);
        return visitChildren(ctx);
    }

    private void collectGroupingUsages(ParseTree node, SqlBaseParser.AggregationClauseContext grouping) {
        if (node instanceof SqlBaseParser.ExpressionContext) {
            addColumnUsages(ColumnUsageType.GROUP_BY, groupingSources((SqlBaseParser.ExpressionContext) node, grouping));
            return;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            collectGroupingUsages(node.getChild(i), grouping);
        }
    }

    private List<SourceColumn> groupingSources(SqlBaseParser.ExpressionContext expression,
                                               SqlBaseParser.AggregationClauseContext grouping) {
        String ordinal = ordinalText(expression);
        if (ordinal == null) {
            return groupingAliasSources(expression, grouping);
        }
        if (!hasKnownOutputNames() || !(grouping.getParent() instanceof SqlBaseParser.RegularQuerySpecificationContext)
                || !sqlConfigurationEnabled(GROUP_BY_ORDINAL_CONFIGURATION)) {
            return Collections.emptyList();
        }
        int position = ordinalPosition(ordinal);
        SqlBaseParser.RegularQuerySpecificationContext query =
                (SqlBaseParser.RegularQuerySpecificationContext) grouping.getParent();
        List<SqlBaseParser.NamedExpressionContext> outputs = query.selectClause().namedExpressionSeq().namedExpression();
        if (position < 0 || position >= outputs.size() || outputs.size() != projections.size()) {
            return Collections.emptyList();
        }
        Projection projection = projections.get(position);
        if (projection.ordinal != position || !canGroupByProjection(projection, outputs.get(position))) {
            return Collections.emptyList();
        }
        List<SourceColumn> resolved = new ArrayList<>();
        for (ColumnRef ref : clauseProjectionRefs(projection)) {
            resolved.add(SourceColumn.resolved(ref));
        }
        return resolved;
    }

    private List<SourceColumn> groupingAliasSources(SqlBaseParser.ExpressionContext expression,
                                                    SqlBaseParser.AggregationClauseContext grouping) {
        List<SourceColumn> sources = sourceColumns(expression);
        if (!hasKnownOutputNames() || !(grouping.getParent() instanceof SqlBaseParser.RegularQuerySpecificationContext)
                || correlatedScope || visibleRelationCount != visibleRelations.size() || orderedPivotColumns != null
                || !generatedColumns.isEmpty() || !unknownLateralViewAliases.isEmpty() || !pipeAssignedColumns.isEmpty()) {
            return sources;
        }
        SqlBaseParser.RegularQuerySpecificationContext query =
                (SqlBaseParser.RegularQuerySpecificationContext) grouping.getParent();
        List<SqlBaseParser.NamedExpressionContext> outputs = query.selectClause().namedExpressionSeq().namedExpression();
        if (outputs.size() != projections.size()) {
            return sources;
        }
        List<SourceColumn> resolved = new ArrayList<>();
        for (SourceColumn source : sources) {
            Projection alias = source.qualifier == null && source.path.size() == 1 && source.resolvedRef == null
                    ? uniqueOutputProjection(source.name) : null;
            if (alias == null || alias.ordinal < 0 || alias.ordinal >= outputs.size()
                    || outputs.get(alias.ordinal).name == null || groupingInputMayContain(source.name)) {
                resolved.add(source);
            } else if (sqlConfigurationEnabled(GROUP_BY_ALIASES_CONFIGURATION)
                    && canGroupByProjection(alias, outputs.get(alias.ordinal))) {
                addResolvedClauseSources(resolved, source, clauseProjectionRefs(alias));
            }
        }
        return resolved;
    }

    private boolean groupingInputMayContain(String name) {
        if (usingJoinKeys.containsKey(name.toLowerCase(Locale.ROOT))) {
            return true;
        }
        for (VisibleRelation relation : visibleRelations) {
            if (relation.table != null) {
                Set<String> columns = context == null ? null : context.getTableColumns().get(relationKey(relation.table));
                if (columns == null || columns.isEmpty() || columns.stream().anyMatch(name::equalsIgnoreCase)) {
                    return true;
                }
            } else {
                Map<String, List<ColumnRef>> columns = derivedColumnLineage.get(relation.derivedName);
                if (columns == null || columns.containsKey("*") || caseInsensitiveColumnRefs(columns, name) != null) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean canGroupByProjection(Projection projection, SqlBaseParser.NamedExpressionContext output) {
        if (isAggregateLikeExpression(projection.expression)) {
            return false;
        }
        List<SqlBaseParser.FunctionCallContext> functions = new ArrayList<>();
        collectFunctionCalls(output.expression(), functions);
        return functions.stream().noneMatch(function -> function.windowSpec() != null);
    }

    @Override
    public Void visitHavingClause(SqlBaseParser.HavingClauseContext ctx) {
        addColumnUsages(ColumnUsageType.HAVING, havingSources(ctx));
        addColumnUsages(ColumnUsageType.HAVING, queryProjectionSourceColumns(ctx.booleanExpression()));
        collectSubqueryInputs(ctx.booleanExpression());
        return null;
    }

    private List<SourceColumn> havingSources(SqlBaseParser.HavingClauseContext ctx) {
        List<SourceColumn> sources = sourceColumnsExcludingSubqueries(ctx.booleanExpression());
        if (!hasKnownOutputNames() || !(ctx.getParent() instanceof SqlBaseParser.RegularQuerySpecificationContext)) {
            return sources;
        }
        List<SqlBaseParser.FunctionCallContext> functions = new ArrayList<>();
        collectFunctionCalls(ctx.booleanExpression(), functions);
        if (!functions.isEmpty()) {
            return sources;
        }
        SqlBaseParser.RegularQuerySpecificationContext query =
                (SqlBaseParser.RegularQuerySpecificationContext) ctx.getParent();
        Set<String> groupedNames = groupingInputNames(query.aggregationClause());
        if (groupedNames == null) {
            return sources;
        }
        List<SourceColumn> resolved = new ArrayList<>();
        for (SourceColumn source : sources) {
            // Spark gives grouped inputs priority before falling back to an output alias in HAVING.
            List<ColumnRef> refs = groupedNames.contains(source.name.toLowerCase(Locale.ROOT))
                    ? null : outputAliasColumnRefs(source);
            addResolvedClauseSources(resolved, source, refs);
        }
        return resolved;
    }

    private Set<String> groupingInputNames(SqlBaseParser.AggregationClauseContext grouping) {
        if (grouping == null) {
            return Collections.emptySet();
        }
        if (grouping.kind != null || grouping.groupingExpressions.stream()
                .anyMatch(item -> isGroupingOrdinal(item.expression()))
                || grouping.groupingExpressionsWithGroupingAnalytics.stream()
                .anyMatch(item -> item.groupingAnalytics() != null || isGroupingOrdinal(item.expression()))) {
            return null;
        }
        Set<String> names = new LinkedHashSet<>();
        for (SourceColumn source : sourceColumns(grouping)) {
            names.add(unqualifiedColumnName(source.name).toLowerCase(Locale.ROOT));
            Projection alias = source.qualifier == null && source.path.size() == 1
                    ? uniqueOutputProjection(source.name) : null;
            if (alias != null) {
                for (SourceColumn ref : alias.sourceColumns) {
                    names.add(unqualifiedColumnName(ref.name).toLowerCase(Locale.ROOT));
                }
            }
        }
        return names;
    }

    private static boolean isGroupingOrdinal(SqlBaseParser.ExpressionContext expression) {
        return ordinalText(expression) != null;
    }

    private static String ordinalText(SqlBaseParser.ExpressionContext expression) {
        if (expression == null) {
            return null;
        }
        String text = expression.getText();
        int start = 0;
        int end = text.length();
        while (end - start > 2 && text.charAt(start) == '(' && text.charAt(end - 1) == ')') {
            start++;
            end--;
        }
        String ordinal = text.substring(start, end);
        return ordinal.matches("[0-9]+") ? ordinal : null;
    }

    private static int ordinalPosition(String ordinal) {
        try {
            return Integer.parseInt(ordinal) - 1;
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    @Override
    public Void visitQualifyClause(SqlBaseParser.QualifyClauseContext ctx) {
        Set<SourceColumn> sources = new LinkedHashSet<>(sourceColumnsExcludingSubqueries(ctx.booleanExpression()));
        if (ctx.getParent() instanceof SqlBaseParser.RegularQuerySpecificationContext) {
            SqlBaseParser.RegularQuerySpecificationContext query =
                    (SqlBaseParser.RegularQuerySpecificationContext) ctx.getParent();
            if (query.windowClause() != null) {
                Map<String, SqlBaseParser.WindowSpecContext> definitions = namedWindowDefinitions(query.windowClause());
                Set<String> references = new LinkedHashSet<>();
                collectWindowReferences(ctx.booleanExpression(), references);
                for (String reference : references) {
                    sources.addAll(namedWindowSourceColumns(reference, definitions, new LinkedHashSet<>()));
                }
            }
        }
        for (SourceColumn source : sources) {
            List<ColumnRef> projectionRefs = columnRefsFromProjection(source);
            if (projectionRefs != null) {
                LineageModelUtils.addColumnUsages(result, ColumnUsageType.WHERE, projectionRefs);
            } else {
                addColumnUsages(ColumnUsageType.WHERE, java.util.Collections.singletonList(source));
            }
        }
        addColumnUsages(ColumnUsageType.WHERE, queryProjectionSourceColumns(ctx.booleanExpression()));
        collectInlineWindowUsages(ctx.booleanExpression());
        collectSubqueryInputs(ctx.booleanExpression());
        return null;
    }

    @Override
    public Void visitQueryOrganization(SqlBaseParser.QueryOrganizationContext ctx) {
        SqlBaseParser.QueryContext query = ctx.getParent() instanceof SqlBaseParser.QueryContext
                ? (SqlBaseParser.QueryContext) ctx.getParent() : null;
        boolean setQuery = query != null && outputQueryTerm(query) instanceof SqlBaseParser.SetOperationContext;
        for (SqlBaseParser.SortItemContext sortItem : ctx.order) {
            recordQueryOrdering(sortItem.expression(), query, setQuery);
        }
        if (ctx.order.isEmpty() && ctx.clusterBy.isEmpty()) {
            for (SqlBaseParser.SortItemContext sortItem : ctx.sort) {
                recordQueryOrdering(sortItem.expression(), query, setQuery);
            }
        } else if (ctx.order.isEmpty() && ctx.sort.isEmpty() && ctx.distributeBy.isEmpty()) {
            // CLUSTER BY sorts each partition as well as repartitioning it.
            for (SqlBaseParser.ExpressionContext expression : ctx.clusterBy) {
                recordQueryOrdering(expression, query, setQuery);
            }
        }
        return visitChildren(ctx);
    }

    private void recordQueryOrdering(SqlBaseParser.ExpressionContext expression, SqlBaseParser.QueryContext query,
                                     boolean setQuery) {
        String ordinal = ordinalText(expression);
        if (ordinal != null) {
            if (sqlConfigurationEnabled(ORDER_BY_ORDINAL_CONFIGURATION)) {
                recordOrdinalOrderBy(query, setQuery, ordinalPosition(ordinal));
            }
        } else if (setQuery) {
            LineageModelUtils.addSetOrderByUsage(result, cleanIdentifier(expression.getText()));
        } else {
            addColumnUsages(ColumnUsageType.ORDER_BY, orderBySources(expression));
        }
    }

    private void recordOrdinalOrderBy(SqlBaseParser.QueryContext query, boolean setQuery, int position) {
        if (position < 0 || queryDepth > 1) {
            return;
        }
        if (setQuery) {
            List<ColumnLineage> columns = result.getColumnLineage();
            if (position < knownSetPrefix(columns) && !hasSetGeneratorOutputs(outputQueryTerm(query))) {
                LineageModelUtils.addColumnUsages(result, ColumnUsageType.ORDER_BY, columns.get(position).getSources());
            }
        } else if (query != null && skippedProjectionCount == 0) {
            SqlBaseParser.RegularQuerySpecificationContext specification = topLevelQuerySpecification(query);
            if (specification != null && hasFixedOrderByPositions(specification)) {
                LineageModelUtils.addColumnUsages(result, ColumnUsageType.ORDER_BY, orderingPositionRefs(position));
            }
        }
    }

    private List<ColumnRef> orderingPositionRefs(int position) {
        for (int index = 0; index < projections.size(); index++) {
            Projection projection = projections.get(index);
            if (projection.ordinal != index) {
                break;
            }
            if (!projection.star) {
                if (position-- == 0) {
                    return clauseProjectionRefs(projection);
                }
                continue;
            }
            if (suppressStarColumnLineage || !lateralViewOutputs.isEmpty() || !unknownLateralViewAliases.isEmpty()
                    || visibleRelations.isEmpty()) {
                break;
            }
            List<StarSource> sources = starSources(projection.starQualifier);
            if (sources.size() != 1) {
                break;
            }
            StarSource source = sources.get(0);
            if (source.columns != null) {
                List<ColumnLineage> columns = orderedDerivedStarColumns(source, projection);
                if (columns == null) {
                    break;
                }
                if (position < columns.size()) {
                    return columns.get(position).getSources();
                }
                position -= columns.size();
                continue;
            }
            TableRef table = source.table;
            TableRef visibleTable = visibleRelations.size() == 1 ? visibleRelations.get(0).table
                    : uniqueVisibleTableForStar(projection.starQualifier);
            if (!table.equals(visibleTable)) {
                break;
            }
            List<String> columns = orderedSchemaStarColumns(table, projection);
            if (columns == null) {
                // An unknown width makes any projected position after this star unknown.
                break;
            }
            if (position < columns.size()) {
                return singletonColumnRef(table, columns.get(position));
            }
            position -= columns.size();
        }
        return Collections.emptyList();
    }

    private List<ColumnLineage> orderedDerivedStarColumns(StarSource source, Projection projection) {
        if (projection.hasNestedStarExclusion || visibleRelationCount != visibleRelations.size()) {
            return null;
        }
        String qualifier = projection.starQualifier;
        VisibleRelation owner = null;
        for (VisibleRelation relation : visibleRelations) {
            if (qualifier == null || qualifier.equalsIgnoreCase(relation.qualifier)) {
                if (owner != null || relation.derivedName == null) {
                    return null;
                }
                owner = relation;
            }
        }
        if (owner == null || derivedColumnLineage.get(owner.derivedName) != source.columns) {
            return null;
        }
        List<ColumnLineage> positions = derivedOutputPositions.get(source.columns);
        if (positions == null) {
            return null;
        }
        List<ColumnLineage> included = new ArrayList<>(positions.size());
        for (ColumnLineage column : positions) {
            String name = column.getTarget().getName();
            if ("*".equals(name) || column.getExpression() == null && ColumnSources.isIncomplete(column.getSources())) {
                return null;
            }
            if (!projection.excludedStarColumns.contains(name.toLowerCase(Locale.ROOT))) {
                included.add(column);
            }
        }
        return included;
    }

    private TableRef uniqueVisibleTableForStar(String qualifier) {
        if (qualifier == null || visibleRelationCount != visibleRelations.size()) {
            return null;
        }
        TableRef table = null;
        for (VisibleRelation relation : visibleRelations) {
            if (!qualifier.equalsIgnoreCase(relation.qualifier)) {
                continue;
            }
            if (table != null || relation.table == null) {
                return null;
            }
            table = relation.table;
        }
        return table;
    }

    private boolean hasFixedOrderByPositions(SqlBaseParser.RegularQuerySpecificationContext query) {
        List<SqlBaseParser.NamedExpressionContext> outputs = query.selectClause().namedExpressionSeq().namedExpression();
        if (outputs.size() != projections.size()) {
            return false;
        }
        return outputs.stream().noneMatch(SparkLineageVisitor::hasGeneratorOutput);
    }

    private static boolean hasSetGeneratorOutputs(SqlBaseParser.QueryTermContext root) {
        Deque<SqlBaseParser.QueryTermContext> terms = new ArrayDeque<>();
        terms.push(root);
        while (!terms.isEmpty()) {
            SqlBaseParser.QueryTermContext term = terms.pop();
            if (term instanceof SqlBaseParser.SetOperationContext) {
                SqlBaseParser.SetOperationContext set = (SqlBaseParser.SetOperationContext) term;
                terms.push(set.left);
                terms.push(set.right);
            } else if (term instanceof SqlBaseParser.QueryTermDefaultContext) {
                SqlBaseParser.QueryPrimaryContext primary = ((SqlBaseParser.QueryTermDefaultContext) term).queryPrimary();
                if (primary instanceof SqlBaseParser.SubqueryContext) {
                    terms.push(outputQueryTerm(((SqlBaseParser.SubqueryContext) primary).query()));
                } else if (primary instanceof SqlBaseParser.QueryPrimaryDefaultContext) {
                    SqlBaseParser.QuerySpecificationContext spec =
                            ((SqlBaseParser.QueryPrimaryDefaultContext) primary).querySpecification();
                    if (spec instanceof SqlBaseParser.RegularQuerySpecificationContext
                            && ((SqlBaseParser.RegularQuerySpecificationContext) spec).selectClause().namedExpressionSeq()
                                    .namedExpression().stream().anyMatch(SparkLineageVisitor::hasGeneratorOutput)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean hasGeneratorOutput(SqlBaseParser.NamedExpressionContext output) {
        SqlBaseParser.FunctionCallContext function = directFunctionCall(output.expression());
        return function != null && unqualifiedColumnName(function.functionName().getText()).toLowerCase(Locale.ROOT)
                .matches("explode(_outer)?|posexplode(_outer)?|inline(_outer)?|stack|json_tuple");
    }

    @Override
    public Void visitWindowClause(SqlBaseParser.WindowClauseContext ctx) {
        Map<String, SqlBaseParser.WindowSpecContext> definitions = namedWindowDefinitions(ctx);
        ParseTree queryScope = ctx;
        while (queryScope.getParent() != null && !(queryScope instanceof SqlBaseParser.QueryContext)) {
            queryScope = queryScope.getParent();
        }
        Set<String> references = new LinkedHashSet<>();
        collectWindowReferences(queryScope, references);
        Set<String> resolved = new LinkedHashSet<>();
        for (String reference : references) {
            resolveNamedWindow(reference, definitions, resolved, new LinkedHashSet<String>());
        }
        for (Map.Entry<Projection, Set<String>> entry : projectionWindowReferences.entrySet()) {
            Set<SourceColumn> sources = new LinkedHashSet<>(entry.getKey().sourceColumns);
            for (String reference : entry.getValue()) {
                sources.addAll(namedWindowSourceColumns(
                        reference,
                        definitions,
                        new LinkedHashSet<String>()));
            }
            entry.getKey().sourceColumns.clear();
            entry.getKey().sourceColumns.addAll(sources);
        }
        refreshColumnLineage();
        return null;
    }

    private static Map<String, SqlBaseParser.WindowSpecContext> namedWindowDefinitions(
            SqlBaseParser.WindowClauseContext ctx) {
        Map<String, SqlBaseParser.WindowSpecContext> definitions = new LinkedHashMap<>();
        for (SqlBaseParser.NamedWindowContext namedWindow : ctx.namedWindow()) {
            definitions.put(
                    cleanIdentifier(namedWindow.name.getText()).toLowerCase(java.util.Locale.ROOT),
                    namedWindow.windowSpec());
        }
        return definitions;
    }

    @Override
    public Void visitWindowDef(SqlBaseParser.WindowDefContext ctx) {
        addWindowDefinitionUsages(ctx);
        return null;
    }

    private void collectWindowReferences(ParseTree tree, Set<String> references) {
        if (tree instanceof SqlBaseParser.WindowClauseContext) {
            return;
        }
        if (tree instanceof SqlBaseParser.WindowRefContext) {
            SqlBaseParser.WindowRefContext reference = (SqlBaseParser.WindowRefContext) tree;
            references.add(cleanIdentifier(reference.name.getText()).toLowerCase(java.util.Locale.ROOT));
            return;
        }
        for (int i = 0; i < tree.getChildCount(); i++) {
            collectWindowReferences(tree.getChild(i), references);
        }
    }

    private void collectInlineWindowUsages(ParseTree tree) {
        if (tree instanceof SqlBaseParser.QueryContext) {
            return;
        }
        if (tree instanceof SqlBaseParser.WindowDefContext) {
            addWindowDefinitionUsages((SqlBaseParser.WindowDefContext) tree);
            return;
        }
        for (int i = 0; i < tree.getChildCount(); i++) {
            collectInlineWindowUsages(tree.getChild(i));
        }
    }

    private void resolveNamedWindow(
            String name,
            Map<String, SqlBaseParser.WindowSpecContext> definitions,
            Set<String> resolved,
            Set<String> resolving) {
        if (resolved.contains(name) || !resolving.add(name)) {
            return;
        }
        SqlBaseParser.WindowSpecContext specification = definitions.get(name);
        if (specification instanceof SqlBaseParser.WindowRefContext) {
            SqlBaseParser.WindowRefContext reference = (SqlBaseParser.WindowRefContext) specification;
            resolveNamedWindow(
                    cleanIdentifier(reference.name.getText()).toLowerCase(java.util.Locale.ROOT),
                    definitions,
                    resolved,
                    resolving);
        } else if (specification instanceof SqlBaseParser.WindowDefContext) {
            addWindowDefinitionUsages((SqlBaseParser.WindowDefContext) specification);
        }
        resolving.remove(name);
        resolved.add(name);
    }

    private List<SourceColumn> namedWindowSourceColumns(
            String name,
            Map<String, SqlBaseParser.WindowSpecContext> definitions,
            Set<String> resolving) {
        if (!resolving.add(name)) {
            return new ArrayList<>();
        }
        SqlBaseParser.WindowSpecContext specification = definitions.get(name);
        if (specification instanceof SqlBaseParser.WindowRefContext) {
            SqlBaseParser.WindowRefContext reference = (SqlBaseParser.WindowRefContext) specification;
            return namedWindowSourceColumns(
                    cleanIdentifier(reference.name.getText()).toLowerCase(java.util.Locale.ROOT),
                    definitions,
                    resolving);
        }
        if (specification instanceof SqlBaseParser.WindowDefContext) {
            return sourceColumns(specification);
        }
        return new ArrayList<>();
    }

    private void addWindowDefinitionUsages(SqlBaseParser.WindowDefContext ctx) {
        for (SqlBaseParser.ExpressionContext expression : ctx.partition) {
            pendingColumnUsages.add(new PendingColumnUsage(
                    ColumnUsageType.WINDOW_PARTITION_BY,
                    sourceColumns(expression)));
        }
        for (SqlBaseParser.SortItemContext sortItem : ctx.sortItem()) {
            pendingColumnUsages.add(new PendingColumnUsage(
                    ColumnUsageType.WINDOW_ORDER_BY,
                    sourceColumns(sortItem.expression())));
        }
    }

    @Override
    public Void visitBinByClause(SqlBaseParser.BinByClauseContext ctx) {
        boolean pipe = ctx.getParent() instanceof SqlBaseParser.OperatorPipeRightSideContext;
        List<ColumnRef> start = binInputColumnRefs(ctx.rangeStart, pipe);
        List<ColumnRef> end = binInputColumnRefs(ctx.rangeEnd, pipe);
        List<ColumnRef> bounds = start == null || end == null
                ? null : LineageModelUtils.mergeColumnRefs(start, end);
        Map<String, List<ColumnRef>> outputs = new LinkedHashMap<>();
        outputs.put(binOutputName(ctx.binStartAlias, "bin_start"), bounds);
        outputs.put(binOutputName(ctx.binEndAlias, "bin_end"), bounds);
        outputs.put(binOutputName(ctx.binRatioAlias, "bin_distribute_ratio"), bounds);
        for (SqlBaseParser.MultipartIdentifierContext distributed : ctx.distributeCol) {
            List<SqlBaseParser.ErrorCapturingIdentifierContext> parts = distributed.parts;
            String name = cleanIdentifier(parts.get(parts.size() - 1).getText()).toLowerCase(Locale.ROOT);
            List<ColumnRef> value = binInputColumnRefs(distributed, pipe);
            outputs.put(name, value == null || bounds == null
                    ? null : LineageModelUtils.mergeColumnRefs(value, bounds));
        }
        pipeAssignedColumns.putAll(outputs);
        if (ctx.tblAlias != null && visibleRelations.size() == 1 && !outputs.containsValue(null)) {
            Map<String, List<ColumnRef>> aliases = new LinkedHashMap<>();
            if (pipe && !projections.isEmpty() && !pipeRetainsInputColumns) {
                for (Projection projection : projections) {
                    if (!projection.star) {
                        List<ColumnRef> refs = columnRefs(projection);
                        if (refs != null) {
                            aliases.put(projection.targetColumn.toLowerCase(Locale.ROOT), refs);
                        }
                    }
                }
            } else {
                for (ColumnLineage column : starColumnLineage(null, Projection.star(null, "*"))) {
                    aliases.put(column.getTarget().getName().toLowerCase(Locale.ROOT), column.getSources());
                }
            }
            aliases.putAll(outputs);
            String relation = "\0spark-bin-alias-" + pipeAliasSequence++;
            derivedColumnLineage.put(relation, aliases);
            derivedAliases.put(cleanIdentifier(ctx.tblAlias.getText()).toLowerCase(Locale.ROOT), relation);
        }
        return null;
    }

    private List<ColumnRef> binInputColumnRefs(SqlBaseParser.MultipartIdentifierContext identifier, boolean pipe) {
        SourceColumn column = new SourceColumn(null, cleanMultipartIdentifier(identifier));
        if (pipe) {
            List<ColumnRef> refs = columnRefsFromProjection(column);
            if (refs != null) {
                return refs;
            }
        }
        return columnRefs(Collections.singletonList(column), new LinkedHashSet<String>());
    }

    private static String binOutputName(SqlBaseParser.ErrorCapturingIdentifierContext alias, String defaultName) {
        return alias == null ? defaultName : cleanIdentifier(alias.getText()).toLowerCase(Locale.ROOT);
    }

    @Override
    public Void visitOperatorPipeRightSide(SqlBaseParser.OperatorPipeRightSideContext ctx) {
        if (ctx.AS() != null && ctx.errorCapturingIdentifier() != null) {
            applyPipeAlias(cleanIdentifier(ctx.errorCapturingIdentifier().getText()));
            return null;
        }
        if (ctx.operatorPipeSetAssignmentSeq() != null) {
            applyPipeAssignments(ctx.operatorPipeSetAssignmentSeq());
            return null;
        }
        if (ctx.extendList != null) {
            List<Projection> extended = new ArrayList<>();
            for (SqlBaseParser.NamedExpressionContext namedExpression : ctx.extendList.namedExpression()) {
                Projection projection = projection(namedExpression);
                if (projection != null) {
                    List<SourceColumn> sources = new ArrayList<>();
                    for (SourceColumn source : projection.sourceColumns) {
                        List<ColumnRef> refs = columnRefsFromProjection(source);
                        if (refs == null) {
                            refs = columnRefs(Collections.singletonList(source), new LinkedHashSet<String>());
                        }
                        if (refs == null) {
                            sources.add(source);
                        } else {
                            sources.addAll(resolvedSources(refs));
                        }
                    }
                    extended.add(new Projection(sources, projection.targetColumn, projection.expression));
                }
            }
            if (projections.isEmpty()) {
                projections.add(Projection.star(null, "*"));
            }
            for (Projection projection : extended) {
                addGeneratedColumn(null, projection.targetColumn, projection.sourceColumns);
                projections.add(projection);
            }
            pipeOutputProjectionStart = 0;
            refreshColumnLineage();
            return null;
        }
        if (ctx.AGGREGATE() != null && ctx.namedExpressionSeq() != null) {
            clearPipeOutputProjections();
            pipeRetainsInputColumns = false;
            pipeOutputProjectionStart = projections.size();
            if (ctx.aggregationClause() != null) {
                for (SqlBaseParser.NamedExpressionContext groupingExpression
                        : ctx.aggregationClause().groupingExpressions) {
                    Projection projection = projection(groupingExpression);
                    if (projection != null) {
                        projections.add(projection);
                    }
                }
                for (SqlBaseParser.GroupByClauseContext groupByClause
                        : ctx.aggregationClause().groupingExpressionsWithGroupingAnalytics) {
                    if (groupByClause.expression() != null) {
                        Projection projection = projection(groupByClause.expression());
                        if (projection != null) {
                            projections.add(projection);
                        }
                    }
                }
            }
            for (SqlBaseParser.NamedExpressionContext namedExpression : ctx.namedExpressionSeq().namedExpression()) {
                Projection projection = projection(namedExpression);
                if (projection != null) {
                    addGeneratedColumn(null, projection.targetColumn, projection.sourceColumns);
                    projections.add(projection);
                }
            }
            refreshColumnLineage();
            return null;
        }
        if (ctx.selectClause() != null) {
            clearPipeOutputProjections();
            pipeRetainsInputColumns = false;
            if (!pipeAssignedColumns.isEmpty()) {
                return visitPipeSelectionAfterAssignment(ctx);
            }
        }
        if (ctx.operator != null && ctx.right != null) {
            refreshColumnLineage();
            LineageResult left = new LineageResult();
            left.setColumnLineage(new ArrayList<>(result.getColumnLineage()));
            LineageResult right = lineageForQueryPrimary(ctx.right);
            for (TableRef table : right.getInputTables()) {
                addInputTable(table, false);
            }
            mergeChildReferences(right);
            result.setColumnLineage(mergeSetColumnLineage(left, right));
            projections.clear();
            return null;
        }
        return visitChildren(ctx);
    }

    private void applyPipeAlias(String alias) {
        flushPendingColumnUsages();
        String name = alias.toLowerCase(Locale.ROOT);
        if (projections.isEmpty() && visibleRelations.size() == 1
                && generatedColumns.isEmpty() && pipeAssignedColumns.isEmpty()) {
            VisibleRelation input = visibleRelations.get(0);
            tableAliases.clear();
            derivedAliases.clear();
            qualifiedColumnHints.clear();
            if (input.table != null) {
                tableAliases.put(name, input.table);
            } else {
                derivedAliases.put(name, input.derivedName);
            }
            return;
        }

        Map<String, List<ColumnRef>> columns = new LinkedHashMap<>();
        Set<String> ambiguous = new LinkedHashSet<>();
        if (projections.isEmpty() || pipeRetainsInputColumns) {
            for (ColumnLineage column : starColumnLineage(null, Projection.star(null, "*"))) {
                addPipeAliasColumn(columns, ambiguous, column.getTarget().getName(), column.getSources());
            }
            for (Map.Entry<String, List<SourceColumn>> column : generatedColumns.entrySet()) {
                if (!column.getKey().contains(".")) {
                    List<ColumnRef> refs = columnRefs(column.getValue(), new LinkedHashSet<String>());
                    if (refs != null) {
                        columns.put(column.getKey().toLowerCase(Locale.ROOT), refs);
                    }
                }
            }
            columns.putAll(usingJoinKeys);
        }
        if (!projections.isEmpty()) {
            for (int i = 0; i < projections.size(); i++) {
                Projection projection = projections.get(i);
                if (projection.star) {
                    for (ColumnLineage column : starColumnLineage(null, projection)) {
                        addPipeAliasColumn(columns, ambiguous, column.getTarget().getName(), column.getSources());
                    }
                    continue;
                }
                List<ColumnRef> refs = columnRefs(projection);
                if (refs != null) {
                    if (pipeRetainsInputColumns) {
                        columns.remove(projection.targetColumn.toLowerCase(Locale.ROOT));
                    }
                    addPipeAliasColumn(columns, ambiguous, projection.targetColumn, refs);
                    projections.set(i, new Projection(resolvedSources(refs),
                            projection.targetColumn, projection.expression, projection.ordinal));
                }
            }
        }
        // An unqualified star across multiple inputs does not establish an owner for an unknown column.
        if (visibleRelationCount > 1 || ambiguous.contains("*")) {
            columns.remove("*");
        }
        String relation = "\0spark-pipe-alias-" + pipeAliasSequence++;
        tableAliases.clear();
        derivedAliases.clear();
        derivedReferences.clear();
        qualifiedColumnHints.clear();
        generatedColumns.clear();
        unknownLateralViewAliases.clear();
        lateralViewOutputs.clear();
        lateralStructFields.clear();
        pipeAssignedColumns.clear();
        if (orderedPivotColumns != null) {
            orderedPivotColumns = null;
            suppressStarColumnLineage = false;
        }
        usingJoinKeys = Collections.emptyMap();
        directUsingStarKeys = Collections.emptyList();
        visibleRelations.clear();
        visibleRelations.add(VisibleRelation.derived(relation));
        visibleRelationCount = 1;
        firstVisibleInputTable = null;
        derivedColumnLineage.put(relation, columns);
        derivedAliases.put(name, relation);
        derivedReferences.add(relation);
        pipeOutputProjectionStart = 0;
    }

    private static void addPipeAliasColumn(Map<String, List<ColumnRef>> columns, Set<String> ambiguous,
                                           String name, List<ColumnRef> refs) {
        String key = name.toLowerCase(Locale.ROOT);
        if (ambiguous.contains(key)) {
            return;
        }
        if (columns.containsKey(key)) {
            columns.remove(key);
            ambiguous.add(key);
        } else {
            columns.put(key, refs);
        }
    }

    private void applyPipeAssignments(SqlBaseParser.OperatorPipeSetAssignmentSeqContext ctx) {
        flushPendingColumnUsages();
        pipeRetainsInputColumns |= projections.isEmpty();
        Map<String, List<ColumnRef>> inputs = new LinkedHashMap<>();
        for (Projection projection : projections) {
            if (!projection.star) {
                inputs.put(projection.targetColumn.toLowerCase(Locale.ROOT), columnRefs(projection));
            }
        }
        pipeAssignedColumns.putAll(inputs);

        Map<String, List<ColumnRef>> assignments = new LinkedHashMap<>();
        Map<String, String> expressions = new LinkedHashMap<>();
        for (int i = 0; i < ctx.ident.size(); i++) {
            String name = cleanIdentifier(ctx.ident.get(i).getText());
            SqlBaseParser.ExpressionContext expression = ctx.expression(i);
            List<SourceColumn> sources = new ArrayList<>(sourceColumnsExcludingSubqueries(expression));
            sources.addAll(queryProjectionSourceColumns(expression));
            collectSubqueryInputs(expression);
            List<ColumnRef> refs = columnRefs(sources, new LinkedHashSet<String>());
            String key = name.toLowerCase(Locale.ROOT);
            assignments.put(key, refs);
            expressions.put(key, expression.getText());
            // Later assignments read the latest unqualified column values.
            pipeAssignedColumns.put(key, refs);
        }
        for (int i = 0; i < projections.size(); i++) {
            Projection old = projections.get(i);
            if (old.star) {
                continue;
            }
            String key = old.targetColumn.toLowerCase(Locale.ROOT);
            boolean reassigned = assignments.containsKey(key);
            List<ColumnRef> refs = reassigned ? assignments.get(key) : inputs.get(key);
            List<SourceColumn> sources = refs == null ? Collections.singletonList(new SourceColumn(null, key))
                    : resolvedSources(refs);
            projections.set(i, new Projection(sources, old.targetColumn,
                    reassigned ? expressions.get(key) : old.expression, old.ordinal));
        }
        Set<String> outputKeys = new LinkedHashSet<>(inputs.keySet());
        for (int i = 0; i < ctx.ident.size(); i++) {
            String name = cleanIdentifier(ctx.ident.get(i).getText());
            String key = name.toLowerCase(Locale.ROOT);
            List<ColumnRef> refs = assignments.get(key);
            if (refs != null && outputKeys.add(key)) {
                projections.add(new Projection(resolvedSources(refs), name, expressions.get(key)));
            }
        }
        pipeOutputProjectionStart = 0;
        refreshColumnLineage();
    }

    private Void visitPipeSelectionAfterAssignment(SqlBaseParser.OperatorPipeRightSideContext ctx) {
        visitChildren(ctx);
        flushPendingColumnUsages();
        pipeOutputProjectionStart = 0;
        if (projections.stream().anyMatch(projection -> projection.star)) {
            return null;
        }
        Map<String, List<ColumnRef>> selected = new LinkedHashMap<>();
        for (int i = 0; i < projections.size(); i++) {
            Projection projection = projections.get(i);
            List<ColumnRef> refs = columnRefs(projection);
            selected.put(projection.targetColumn.toLowerCase(Locale.ROOT), refs);
            if (refs != null) {
                projections.set(i, new Projection(resolvedSources(refs),
                        projection.targetColumn, projection.expression, projection.ordinal));
            }
        }
        pipeAssignedColumns.clear();
        pipeAssignedColumns.putAll(selected);
        return null;
    }

    private static List<SourceColumn> resolvedSources(List<ColumnRef> refs) {
        List<SourceColumn> sources = new ArrayList<>();
        for (ColumnRef ref : refs) {
            sources.add(SourceColumn.resolved(ref));
        }
        return sources;
    }

    private String pipeAssignedColumnKey(SourceColumn source) {
        if (source.resolvedRef != null || pipeAssignedColumns.isEmpty()) {
            return null;
        }
        SourceColumn scoped = scopedSourceColumn(source);
        // An existing table alias keeps referring to its original input after SET.
        return scoped.qualifier == null ? scoped.name.toLowerCase(Locale.ROOT) : null;
    }

    @Override
    public Void visitLateralView(SqlBaseParser.LateralViewContext ctx) {
        List<SourceColumn> sources = new ArrayList<>();
        for (SqlBaseParser.ExpressionContext expression : ctx.expression()) {
            sources.addAll(sourceColumns(expression));
        }
        String relationAlias = cleanIdentifier(ctx.tblName.getText());
        String functionName = cleanIdentifier(ctx.qualifiedName().getText()).toLowerCase(Locale.ROOT);
        List<String> names = new ArrayList<>();
        for (SqlBaseParser.IdentifierContext name : ctx.colName) {
            names.add(cleanIdentifier(name.getText()));
        }
        Map<String, List<SourceColumn>> inlineFields = "inline".equals(functionName) || "inline_outer".equals(functionName)
                ? inlineFieldSources(ctx.expression()) : Collections.emptyMap();
        if (names.isEmpty()) {
            names = inlineFields.isEmpty() ? tableGeneratorDefaultColumns(ctx.expression(), functionName)
                    : new ArrayList<>(inlineFields.keySet());
        }
        if (names.isEmpty()) {
            unknownLateralViewAliases.add(relationAlias.toLowerCase(Locale.ROOT));
        }
        List<List<SourceColumn>> inlineSources = inlineFields.isEmpty()
                ? Collections.emptyList() : new ArrayList<>(inlineFields.values());
        for (int i = 0; i < names.size(); i++) {
            List<SourceColumn> outputSources = sources;
            if ("stack".equals(functionName)) {
                outputSources = stackOutputSources(ctx.expression(), i, names.size());
            } else if (inlineSources.size() == names.size()) {
                outputSources = inlineSources.get(i);
            }
            String outputName = names.get(i);
            addGeneratedColumn(relationAlias, outputName, outputSources);
            lateralViewOutputs.add(new LateralViewOutput(outputName, outputSources));
        }
        if (!derivedStructArrays.isEmpty() && names.size() == 1
                && ("explode".equals(functionName) || "explode_outer".equals(functionName))) {
            String output = names.get(0).toLowerCase(Locale.ROOT);
            if (ctx.expression().size() == 1 && visibleRelations.stream().noneMatch(relation -> mayExpose(relation, output))) {
                List<ColumnLineage> fields = structArrayForColumn(ctx.expression(0));
                if (!fields.isEmpty()) {
                    lateralStructFields.put(output, fields);
                }
            }
        }
        refreshColumnLineage();
        return visitChildren(ctx);
    }

    private List<ColumnLineage> structArrayForColumn(SqlBaseParser.ExpressionContext expression) {
        if (derivedStructArrays.isEmpty()) {
            return Collections.emptyList();
        }
        List<SourceColumn> sources = sourceColumns(expression);
        if (sources.size() != 1 || !isParenthesizedColumn(expression, sources.get(0))) {
            return Collections.emptyList();
        }
        List<String> path = sources.get(0).path;
        if (path.isEmpty() || path.size() > 2
                || generatedColumns.keySet().stream().anyMatch(sources.get(0).name::equalsIgnoreCase)) {
            return Collections.emptyList();
        }
        String column = path.get(path.size() - 1).toLowerCase(Locale.ROOT);
        VisibleRelation owner = null;
        for (VisibleRelation relation : visibleRelations) {
            boolean matches = path.size() == 2
                    ? path.get(0).equalsIgnoreCase(relation.qualifier) : mayExpose(relation, column);
            if (matches) {
                if (owner != null) {
                    return Collections.emptyList();
                }
                owner = relation;
            }
        }
        Map<String, List<ColumnLineage>> arrays = owner == null ? null : derivedStructArrays.get(owner.derivedName);
        return arrays == null ? Collections.emptyList() : arrays.getOrDefault(column, Collections.emptyList());
    }

    private boolean mayExpose(VisibleRelation relation, String column) {
        if (relation.table != null) {
            return !hasTableSchema(relation.table) || tableHasColumn(relation.table, column);
        }
        Map<String, List<ColumnRef>> columns = derivedColumnLineage.get(relation.derivedName);
        return columns == null || columns.containsKey("*") || columns.keySet().stream().anyMatch(column::equalsIgnoreCase);
    }

    private static Map<String, List<SourceColumn>> inlineFieldSources(List<SqlBaseParser.ExpressionContext> expressions) {
        if (expressions.size() != 1) {
            return Collections.emptyMap();
        }
        SqlBaseParser.ExpressionContext collection = expressions.get(0);
        SqlBaseParser.FunctionCallContext function = directFunctionCall(collection);
        if (function == null || !collection.getText().equals(function.getText())) {
            return Collections.emptyMap();
        }
        if ("transform".equalsIgnoreCase(function.functionName().getText())) {
            return transformedStructFieldSources(function);
        }
        if (!"array".equalsIgnoreCase(function.functionName().getText())) {
            return Collections.emptyMap();
        }
        Map<String, List<SourceColumn>> fields = new LinkedHashMap<>();
        for (SqlBaseParser.FunctionArgumentContext row : function.argument) {
            Map<String, List<SourceColumn>> rowFields = namedStructFieldSources(row.expression());
            if (rowFields.isEmpty()) {
                return Collections.emptyMap();
            }
            if (fields.isEmpty()) {
                fields.putAll(rowFields);
            } else if (new ArrayList<>(fields.keySet()).equals(new ArrayList<>(rowFields.keySet()))) {
                rowFields.forEach((name, sources) -> fields.get(name).addAll(sources));
            } else {
                return Collections.emptyMap();
            }
        }
        return fields;
    }

    private static Map<String, List<SourceColumn>> transformedStructFieldSources(
            SqlBaseParser.FunctionCallContext transform) {
        if (transform.argument.size() != 2) {
            return Collections.emptyMap();
        }
        SqlBaseParser.ExpressionContext input = transform.argument.get(0).expression();
        ParseTree body = transform.argument.get(1).expression();
        while (body != null && body.getChildCount() == 1 && !(body instanceof SqlBaseParser.LambdaContext)) {
            body = body.getChild(0);
        }
        if (input == null || !(body instanceof SqlBaseParser.LambdaContext)
                || containsSubquery(input) || containsSubquery(body)) {
            return Collections.emptyMap();
        }
        SqlBaseParser.LambdaContext lambda = (SqlBaseParser.LambdaContext) body;
        Set<String> parameters = new LinkedHashSet<>();
        for (SqlBaseParser.IdentifierContext identifier : lambda.identifier()) {
            parameters.add(cleanIdentifier(identifier.getText()).toLowerCase(Locale.ROOT));
        }
        if (parameters.isEmpty() || parameters.size() > 2 || parameters.size() != lambda.identifier().size()) {
            return Collections.emptyMap();
        }
        Map<String, List<SourceColumn>> fields = namedStructFieldSources(lambda.expression());
        if (fields.isEmpty()) {
            return fields;
        }
        String element = cleanIdentifier(lambda.identifier(0).getText()).toLowerCase(Locale.ROOT);
        List<SourceColumn> arraySources = sourceColumns(input);
        Map<String, List<SourceColumn>> elementFields = new LinkedHashMap<>();
        inlineFieldSources(Collections.singletonList(input)).forEach((name, sources) ->
                elementFields.put(name.toLowerCase(Locale.ROOT), sources));
        Map<String, List<SourceColumn>> mapped = new LinkedHashMap<>();
        for (Map.Entry<String, List<SourceColumn>> field : fields.entrySet()) {
            Set<SourceColumn> sources = new LinkedHashSet<>();
            for (SourceColumn source : field.getValue()) {
                String root = source.path.isEmpty() ? "" : source.path.get(0).toLowerCase(Locale.ROOT);
                if (source.path.size() > 1 && element.equals(root) && !elementFields.isEmpty()) {
                    List<SourceColumn> nested = elementFields.get(source.path.get(1).toLowerCase(Locale.ROOT));
                    if (nested == null) {
                        return Collections.emptyMap();
                    }
                    sources.addAll(nested);
                } else if (parameters.contains(root)) {
                    sources.addAll(arraySources);
                } else {
                    sources.add(source);
                }
            }
            mapped.put(field.getKey(), new ArrayList<>(sources));
        }
        return mapped;
    }

    private static Map<String, List<SourceColumn>> namedStructFieldSources(SqlBaseParser.ExpressionContext row) {
        if (row == null) {
            return Collections.emptyMap();
        }
        SqlBaseParser.FunctionCallContext struct = directFunctionCall(row);
        if (struct == null || !row.getText().equals(struct.getText())
                || !"named_struct".equalsIgnoreCase(struct.functionName().getText())
                || struct.argument.size() % 2 != 0) {
            return Collections.emptyMap();
        }
        Map<String, List<SourceColumn>> fields = new LinkedHashMap<>();
        Set<String> names = new LinkedHashSet<>();
        for (int i = 0; i < struct.argument.size(); i += 2) {
            SqlBaseParser.ExpressionContext label = struct.argument.get(i).expression();
            SqlBaseParser.ExpressionContext expression = struct.argument.get(i + 1).expression();
            String name = label == null ? null : SparkDialectParser.stringLiteral(label);
            if (name == null || expression == null || !names.add(name.toLowerCase(Locale.ROOT))) {
                return Collections.emptyMap();
            }
            fields.put(name, sourceColumns(expression));
        }
        return fields;
    }

    private List<SourceColumn> stackOutputSources(
            List<SqlBaseParser.ExpressionContext> expressions,
            int outputIndex,
            int outputCount) {
        List<SourceColumn> sources = new ArrayList<>();
        for (int i = 1 + outputIndex; i < expressions.size(); i += outputCount) {
            sources.addAll(sourceColumns(expressions.get(i)));
        }
        return sources;
    }

    @Override
    public Void visitPivotClause(SqlBaseParser.PivotClauseContext ctx) {
        suppressStarColumnLineage = true;
        List<SqlBaseParser.NamedExpressionContext> aggregates = ctx.aggregates.namedExpression();
        List<String> values = new ArrayList<>();
        for (SqlBaseParser.PivotValueContext pivotValue : ctx.pivotValues) {
            values.add(pivotValueName(pivotValue));
        }
        orderedPivotColumns = collectOrderedPivotColumns(ctx, aggregates, values);
        if (orderedPivotColumns == null) {
            for (SqlBaseParser.NamedExpressionContext aggregate : aggregates) {
                Projection projection = projection(aggregate, -1, true);
                if (projection == null || (aggregates.size() > 1 && aggregate.name == null)) {
                    continue;
                }
                for (String value : values) {
                    if (value != null) {
                        addGeneratedColumn(null, pivotOutputName(value, projection, aggregates.size()),
                                projection.sourceColumns);
                    }
                }
            }
        }
        refreshColumnLineage();
        return visitChildren(ctx);
    }

    private Map<String, List<ColumnRef>> collectOrderedPivotColumns(SqlBaseParser.PivotClauseContext ctx,
            List<SqlBaseParser.NamedExpressionContext> aggregates, List<String> values) {
        if (!isStandalonePivot(ctx) || values.contains(null) || visibleRelations.size() != 1) {
            return null;
        }
        VisibleRelation input = visibleRelations.get(0);
        Map<String, List<ColumnRef>> columns = orderedPivotInput(input);
        if (columns == null) {
            return null;
        }
        Set<String> consumed = new LinkedHashSet<>();
        List<SourceColumn> keys = new ArrayList<>();
        for (SqlBaseParser.ErrorCapturingIdentifierContext key : ctx.pivotColumn().identifiers) {
            String name = cleanIdentifier(key.getText());
            if (caseInsensitiveColumnRefs(columns, name) == null) {
                return null;
            }
            consumed.add(name.toLowerCase(Locale.ROOT));
            keys.add(new SourceColumn(null, name));
        }
        List<Projection> measures = new ArrayList<>();
        List<List<ColumnRef>> sources = new ArrayList<>();
        for (SqlBaseParser.NamedExpressionContext aggregate : aggregates) {
            Projection measure = projection(aggregate, -1, true);
            if (measure == null || (aggregates.size() > 1 && aggregate.name == null)
                    || containsSubquery(aggregate.expression())) {
                return null;
            }
            for (SourceColumn raw : measure.sourceColumns) {
                SourceColumn source = scopedSourceColumn(raw);
                if (source.path.size() != 1 || (source.qualifier != null
                        && !source.qualifier.equalsIgnoreCase(input.qualifier))
                        || caseInsensitiveColumnRefs(columns, source.name) == null) {
                    return null;
                }
                consumed.add(source.name.toLowerCase(Locale.ROOT));
            }
            List<ColumnRef> refs = columnRefs(measure);
            if (refs == null) {
                return null;
            }
            measures.add(measure);
            sources.add(ColumnSources.complete(refs));
        }
        columns.keySet().removeIf(name -> consumed.contains(name.toLowerCase(Locale.ROOT)));
        for (String value : values) {
            for (int i = 0; i < measures.size(); i++) {
                String name = pivotOutputName(value, measures.get(i), measures.size());
                if (caseInsensitiveColumnRefs(columns, name) != null) {
                    return null;
                }
                columns.put(name, sources.get(i));
            }
        }
        addColumnUsages(ColumnUsageType.GROUP_BY, keys);
        return columns;
    }

    private static String pivotOutputName(String value, Projection measure, int count) {
        return count == 1 ? value : value + "_" + measure.targetColumn;
    }

    private Map<String, List<ColumnRef>> orderedPivotInput(VisibleRelation input) {
        Map<String, List<ColumnRef>> columns = new LinkedHashMap<>();
        if (input.table != null) {
            Set<String> schema = context == null ? null : context.getTableColumns().get(relationKey(input.table));
            if (!(schema instanceof LinkedHashSet) || schema.isEmpty()) {
                return null;
            }
            for (String column : schema) {
                if (caseInsensitiveColumnRefs(columns, column) != null) {
                    return null;
                }
                columns.put(column, ColumnSources.complete(singletonColumnRef(input.table, column)));
            }
        } else {
            List<ColumnLineage> inputs = derivedOutputPositions.get(derivedColumnLineage.get(input.derivedName));
            if (inputs == null) {
                return null;
            }
            for (ColumnLineage column : inputs) {
                String name = column.getTarget().getName();
                if ("*".equals(name) || caseInsensitiveColumnRefs(columns, name) != null) {
                    return null;
                }
                columns.put(name, column.getSources());
            }
        }
        return columns;
    }

    private static boolean isStandalonePivot(SqlBaseParser.PivotClauseContext pivot) {
        ParseTree parent = pivot.getParent();
        if (parent instanceof SqlBaseParser.RelationExtensionContext
                && parent.getParent() instanceof SqlBaseParser.RelationContext) {
            SqlBaseParser.RelationContext relation = (SqlBaseParser.RelationContext) parent.getParent();
            if (relation.relationExtension().size() != 1) {
                return false;
            }
            parent = relation.getParent();
        }
        if (!(parent instanceof SqlBaseParser.FromClauseContext)
                || !(parent.getParent() instanceof SqlBaseParser.RegularQuerySpecificationContext)
                || pivot.errorCapturingIdentifier() != null) {
            return false;
        }
        SqlBaseParser.FromClauseContext from = (SqlBaseParser.FromClauseContext) parent;
        SqlBaseParser.RegularQuerySpecificationContext query = (SqlBaseParser.RegularQuerySpecificationContext) from.getParent();
        return from.relation().size() == 1 && from.lateralView().isEmpty() && query.lateralView().isEmpty()
                && from.unpivotClause() == null;
    }

    @Override
    public Void visitUnpivotSingleValueColumnClause(SqlBaseParser.UnpivotSingleValueColumnClauseContext ctx) {
        suppressStarColumnLineage = true;
        List<SourceColumn> sources = new ArrayList<>();
        for (SqlBaseParser.UnpivotColumnAndAliasContext column : ctx.unpivotColumns) {
            sources.add(new SourceColumn(null, cleanMultipartIdentifier(column.unpivotColumn().multipartIdentifier())));
        }
        addGeneratedColumn(null, cleanIdentifier(ctx.unpivotValueColumn().getText()), sources);
        addGeneratedColumn(null, cleanIdentifier(ctx.unpivotNameColumn().getText()), new ArrayList<SourceColumn>());
        refreshColumnLineage();
        return visitChildren(ctx);
    }

    @Override
    public Void visitUnpivotMultiValueColumnClause(SqlBaseParser.UnpivotMultiValueColumnClauseContext ctx) {
        suppressStarColumnLineage = true;
        for (int valueIndex = 0; valueIndex < ctx.unpivotValueColumns.size(); valueIndex++) {
            List<SourceColumn> sources = new ArrayList<>();
            for (SqlBaseParser.UnpivotColumnSetContext columnSet : ctx.unpivotColumnSets) {
                if (valueIndex < columnSet.unpivotColumns.size()) {
                    sources.add(new SourceColumn(
                            null,
                            cleanMultipartIdentifier(columnSet.unpivotColumns.get(valueIndex).multipartIdentifier())));
                }
            }
            addGeneratedColumn(null, cleanIdentifier(ctx.unpivotValueColumns.get(valueIndex).getText()), sources);
        }
        addGeneratedColumn(null, cleanIdentifier(ctx.unpivotNameColumn().getText()), new ArrayList<SourceColumn>());
        refreshColumnLineage();
        return visitChildren(ctx);
    }

    private void addGeneratedColumns(String relationAlias, List<String> columnNames, List<SourceColumn> sources) {
        if (columnNames.isEmpty() || sources.isEmpty()) {
            return;
        }
        for (String columnName : columnNames) {
            addGeneratedColumn(relationAlias, columnName, sources);
        }
        refreshColumnLineage();
    }

    private void addGeneratedColumn(String relationAlias, String columnName, List<SourceColumn> sources) {
        generatedColumns.put(columnName, sources);
        if (relationAlias != null) {
            generatedColumns.put(relationAlias + "." + columnName, sources);
        }
    }

    void addColumnLineageDiagnostics() {
        refreshColumnLineage();
        for (ColumnLineage column : result.getColumnLineage()) {
            if (ColumnSources.isIncomplete(column.getSources())) {
                recordUnresolvedProjection(column.getTarget().getName());
            }
        }
        if ((!result.getColumnLineage().isEmpty() || !result.getUnresolvedColumns().isEmpty())
                && (unresolvedProjectionCount > 0 || (selectExpressionCount > 0
                        && (skippedProjectionCount > 0 || projections.size() > result.getColumnLineage().size())))) {
            Set<String> columns = new LinkedHashSet<>(unresolvedOutputColumns);
            for (String column : unresolvedInsertBranchColumns) {
                addDiagnosticOutputColumn(columns, column);
            }
            String message = "Spark column lineage was partially extracted.";
            if (!columns.isEmpty()) {
                message += " Output columns with unresolved sources include: " + String.join(", ", columns) + ".";
            }
            result.getDiagnostics().add(Diagnostic.warning("COLUMN_LINEAGE_PARTIAL", message));
        }
    }

    boolean shouldWarnMissingColumnLineage() {
        if (suppressMissingColumnLineageDiagnostic) {
            return false;
        }
        StatementType type = result.getStatementType();
        return type == StatementType.SELECT
                || type == StatementType.INSERT
                || type == StatementType.CREATE_VIEW
                || type == StatementType.ALTER_VIEW
                || type == StatementType.CREATE_TABLE_AS_SELECT
                || type == StatementType.UPDATE
                || type == StatementType.MERGE
                || type == StatementType.CACHE_TABLE;
    }

    private void markNonLineageStatement() {
        result.setStatementType(StatementType.CONTROL);
        suppressMissingColumnLineageDiagnostic = true;
    }

    private void markReadMetadataWithoutTable() {
        result.setStatementType(StatementType.READ_METADATA);
        suppressMissingColumnLineageDiagnostic = true;
    }

    private void addInput(SqlBaseParser.IdentifierReferenceContext ctx) {
        addInput(ctx, null);
    }

    private void addInput(SqlBaseParser.IdentifierReferenceContext ctx, SqlBaseParser.TableAliasContext aliasContext) {
        TableRef table = rawTableRef(ctx.getText());
        if (table.getCatalog() == null
                && table.getSchema() == null
                && cteNames.contains(table.getName().toLowerCase(java.util.Locale.ROOT))) {
            return;
        }
        addInputTable(qualifyTable(table), aliasContext, true);
    }

    private void addInput(SqlBaseParser.MultipartIdentifierContext ctx, SqlBaseParser.TableAliasContext aliasContext) {
        addInputTable(tableRef(ctx.getText()), aliasContext, true);
    }

    private void addInputTable(TableRef table, boolean visibleRelation) {
        addInputTable(table, null, visibleRelation);
    }

    private void addInputTable(TableRef table, SqlBaseParser.TableAliasContext aliasContext, boolean visibleRelation) {
        if (visibleRelation) {
            visibleRelationCount++;
            visibleRelations.add(VisibleRelation.table(table, tableAlias(aliasContext)));
            if (firstVisibleInputTable == null) {
                firstVisibleInputTable = table;
            }
        }
        inputTables.add(table);
        tableAliases.put(table.getName().toLowerCase(java.util.Locale.ROOT), table);
        tableAliases.put(relationKey(table), table);
        String alias = tableAlias(aliasContext);
        if (alias != null) {
            tableAliases.put(alias.toLowerCase(Locale.ROOT), table);
        }
        if (visibleRelation && correlatedScope) {
            derivedAliases.remove(table.getName().toLowerCase(Locale.ROOT));
            derivedAliases.remove(relationKey(table));
            if (alias != null) {
                derivedAliases.remove(alias.toLowerCase(Locale.ROOT));
            }
        }
        result.setInputTables(new ArrayList<>(inputTables));
        refreshColumnLineage();
    }

    private void addDerivedReference(String rawName, SqlBaseParser.TableAliasContext aliasContext) {
        visibleRelationCount++;
        String derivedName = rawName.toLowerCase(java.util.Locale.ROOT);
        String alias = tableAlias(aliasContext);
        visibleRelations.add(VisibleRelation.derived(derivedName, alias));
        derivedReferences.add(derivedName);
        derivedAliases.put(derivedName, derivedName);
        if (alias != null) {
            derivedAliases.put(alias.toLowerCase(java.util.Locale.ROOT), derivedName);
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
        // Many derived columns share the same physical source table. Register each
        // source once, rather than rebuilding every projection's lineage per column.
        Set<TableRef> sourceTables = new LinkedHashSet<>();
        for (List<ColumnRef> refs : columns.values()) {
            for (ColumnRef ref : refs) {
                if (ref.getTable() != null) {
                    sourceTables.add(ref.getTable());
                }
            }
        }
        for (TableRef table : sourceTables) {
            addInputTable(table, false);
        }
    }

    private boolean registerRecursiveRelation(String name, SqlBaseParser.QueryContext query, List<String> aliases) {
        if (query.ctes() != null || !(query.queryTerm() instanceof SqlBaseParser.SetOperationContext)) {
            return false;
        }
        SqlBaseParser.SetOperationContext union = (SqlBaseParser.SetOperationContext) query.queryTerm();
        if (union.operator.getType() != SqlBaseParser.UNION
                || union.setQuantifier() == null || union.setQuantifier().ALL() == null) {
            return false;
        }

        List<ColumnLineage> anchor = lineageForQueryTerm(union.left, true).getColumnLineage();
        if ((!aliases.isEmpty() && aliases.size() != anchor.size())
                || !LineageModelUtils.registerRecursiveColumnSources(derivedColumnLineage, name, anchor, aliases,
                () -> lineageForQueryTerm(union.right, true).getColumnLineage())) {
            return false;
        }
        registerDerivedRelation(name, query, aliases);
        return true;
    }

    private void registerDerivedRelation(String relationName, SqlBaseParser.QueryContext query) {
        registerDerivedRelation(relationName, query, new ArrayList<String>());
    }

    private void registerDerivedRelation(String relationName,
                                         SqlBaseParser.QueryContext query,
                                         List<String> columnAliases) {
        LineageResult relationResult = new LineageResult();
        SparkLineageVisitor relationVisitor = new SparkLineageVisitor(relationResult);
        // Even unnamed or unresolved expressions occupy a derived output position.
        relationVisitor.preserveProjectionPositions = true;
        relationVisitor.expandWildcardInSchemaOrder = !columnAliases.isEmpty();
        relationVisitor.cteNames.addAll(cteNames);
        relationVisitor.derivedColumnLineage.putAll(derivedColumnLineage);
        relationVisitor.derivedStructArrays.putAll(derivedStructArrays);
        relationVisitor.derivedOutputPositions.putAll(derivedOutputPositions);
        relationVisitor.derivedStarExclusions.putAll(derivedStarExclusions);
        relationVisitor.derivedAliases.putAll(derivedAliases);
        relationVisitor.setContext(context);
        relationVisitor.visit(query);
        relationVisitor.finalizeResult();
        List<String> directBindings = columnAliases.isEmpty() ? relationVisitor.directProjectionBindings(query)
                : Collections.emptyList();
        registerDerivedResult(relationName, columnAliases, relationResult, relationVisitor.commonStarExclusions(),
                directBindings);
        Map<String, List<ColumnLineage>> arrays = relationVisitor.inferStructArrays(query, columnAliases);
        if (!arrays.isEmpty()) {
            derivedStructArrays.put(relationName, arrays);
        }
    }

    private List<String> directProjectionBindings(SqlBaseParser.QueryContext query) {
        SqlBaseParser.RegularQuerySpecificationContext specification = topLevelQuerySpecification(query);
        if (specification == null) {
            SqlBaseParser.QueryTermContext term = outputQueryTerm(query);
            return term instanceof SqlBaseParser.SetOperationContext
                    ? repeatedUnionProjectionBindings((SqlBaseParser.SetOperationContext) term)
                    : Collections.emptyList();
        }
        List<SqlBaseParser.NamedExpressionContext> outputs = specification.selectClause().namedExpressionSeq().namedExpression();
        if (outputs.size() != projections.size() || outputs.size() != result.getColumnLineage().size()
                || projections.stream().anyMatch(projection -> projection.star)) {
            return Collections.emptyList();
        }
        List<String> bindings = new ArrayList<>();
        for (int i = 0; i < outputs.size(); i++) {
            SqlBaseParser.NamedExpressionContext output = outputs.get(i);
            Projection projection = projections.get(i);
            if (output.name != null || output.identifierList() != null || projection.ordinal != i
                    || projection.sourceColumns.size() != 1) {
                bindings.add(null);
                continue;
            }
            SourceColumn source = projection.sourceColumns.get(0);
            bindings.add(isDirectAttribute(output.expression(), source) ? output.expression().getText() : null);
        }
        return bindings;
    }

    private List<String> repeatedUnionProjectionBindings(SqlBaseParser.SetOperationContext root) {
        List<ColumnLineage> columns = result.getColumnLineage();
        Set<String> names = new LinkedHashSet<>();
        if (columns.stream().noneMatch(column -> !names.add(column.getTarget().getName().toLowerCase(Locale.ROOT)))) {
            return Collections.emptyList();
        }

        Deque<SqlBaseParser.QueryTermContext> terms = new ArrayDeque<>();
        terms.push(root);
        List<String> bindings = null;
        Map<Integer, Integer> repeatedPositions = new LinkedHashMap<>();
        while (!terms.isEmpty()) {
            SqlBaseParser.QueryTermContext term = terms.pop();
            if (term instanceof SqlBaseParser.SetOperationContext) {
                SqlBaseParser.SetOperationContext set = (SqlBaseParser.SetOperationContext) term;
                if (set.operator.getType() != SqlBaseParser.UNION) {
                    return Collections.emptyList();
                }
                terms.push(set.right);
                terms.push(set.left);
                continue;
            }

            List<String> branch = unionBranchBindings(term, columns.size());
            if (branch.isEmpty()) {
                return Collections.emptyList();
            }
            if (bindings == null) {
                bindings = new ArrayList<>(branch);
                Map<String, Integer> firstPositions = new LinkedHashMap<>();
                for (int i = 0; i < branch.size(); i++) {
                    String binding = branch.get(i);
                    if (binding == null) {
                        continue;
                    }
                    Integer first = firstPositions.putIfAbsent(binding, i);
                    if (first != null) {
                        repeatedPositions.put(i, first);
                    }
                }
            } else {
                // A repeated label is safe only when each branch repeats one attribute in the same positions.
                for (Map.Entry<Integer, Integer> pair : repeatedPositions.entrySet()) {
                    int duplicate = pair.getKey();
                    String binding = branch.get(duplicate);
                    if (binding == null || !binding.equals(branch.get(pair.getValue()))) {
                        bindings.set(duplicate, null);
                    }
                }
            }
            if (repeatedPositions.isEmpty()) {
                return Collections.emptyList();
            }
        }
        return bindings == null ? Collections.emptyList() : bindings;
    }

    private static List<String> unionBranchBindings(SqlBaseParser.QueryTermContext term, int width) {
        SqlBaseParser.RegularQuerySpecificationContext query = queryTermSpecification(term);
        if (query == null) {
            return Collections.emptyList();
        }
        List<SqlBaseParser.NamedExpressionContext> outputs = query.selectClause().namedExpressionSeq().namedExpression();
        if (outputs.size() != width) {
            return Collections.emptyList();
        }
        List<String> bindings = new ArrayList<>(width);
        for (SqlBaseParser.NamedExpressionContext output : outputs) {
            if (output.identifierList() != null || hasGeneratorOutput(output)
                    || STAR_EXPRESSION.matcher(output.expression().getText()).matches()) {
                return Collections.emptyList();
            }
            ParseTree expression = output.expression();
            while (!(expression instanceof SqlBaseParser.ColumnReferenceContext) && expression.getChildCount() == 1) {
                expression = expression.getChild(0);
            }
            bindings.add(output.name == null && expression instanceof SqlBaseParser.ColumnReferenceContext
                    ? expression.getText() : null);
        }
        return bindings;
    }

    private boolean isDirectAttribute(SqlBaseParser.ExpressionContext expression, SourceColumn source) {
        if (!isParenthesizedColumn(expression, source)) {
            return false;
        }
        if (source.path.size() == 1) {
            return true;
        }
        if (source.path.size() != 2) {
            return false;
        }
        String qualifier = source.path.get(0).toLowerCase(Locale.ROOT);
        return tableAliases.containsKey(qualifier) || derivedAliases.containsKey(qualifier);
    }

    private Map<String, List<ColumnLineage>> inferStructArrays(SqlBaseParser.QueryContext query, List<String> aliases) {
        if (derivedStructArrays.isEmpty() && projections.stream().noneMatch(p -> isStructCollection(p.expression))) {
            return Collections.emptyMap();
        }
        SqlBaseParser.RegularQuerySpecificationContext specification = topLevelQuerySpecification(query);
        if (specification == null) {
            return Collections.emptyMap();
        }
        List<SqlBaseParser.NamedExpressionContext> outputs = specification.selectClause().namedExpressionSeq().namedExpression();
        List<ColumnLineage> lineages = result.getColumnLineage();
        if (lineages.size() != outputs.size() || projections.size() != outputs.size()
                || projections.stream().anyMatch(projection -> projection.star)
                || (!aliases.isEmpty() && aliases.size() != outputs.size())) {
            return Collections.emptyMap();
        }
        Map<String, List<ColumnLineage>> arrays = new LinkedHashMap<>();
        Set<String> duplicates = new LinkedHashSet<>();
        Set<String> names = new LinkedHashSet<>();
        for (int i = 0; i < outputs.size(); i++) {
            String name = (aliases.isEmpty() ? lineages.get(i).getTarget().getName() : aliases.get(i)).toLowerCase(Locale.ROOT);
            if (!names.add(name)) {
                duplicates.add(name);
                continue;
            }
            SqlBaseParser.ExpressionContext expression = outputs.get(i).expression();
            List<ColumnLineage> fields = isStructCollection(projections.get(i).expression)
                    ? collectedStructFields(expression) : structArrayForColumn(expression);
            if (!fields.isEmpty()) {
                arrays.put(name, fields);
            }
        }
        duplicates.forEach(arrays::remove);
        return arrays;
    }

    private static boolean isStructCollection(String expression) {
        return expression != null && (expression.regionMatches(true, 0, "collect_list", 0, "collect_list".length())
                || expression.regionMatches(true, 0, "collect_set", 0, "collect_set".length()));
    }

    private List<ColumnLineage> collectedStructFields(SqlBaseParser.ExpressionContext expression) {
        SqlBaseParser.FunctionCallContext aggregate = directFunctionCall(expression);
        if (aggregate == null || !expression.getText().equals(aggregate.getText()) || aggregate.argument.size() != 1
                || !(aggregate.functionName().getText().equalsIgnoreCase("collect_list")
                     || aggregate.functionName().getText().equalsIgnoreCase("collect_set"))) {
            return Collections.emptyList();
        }
        ParseTree value = aggregate.argument.get(0).expression();
        while (value != null && value.getChildCount() == 1 && !(value instanceof SqlBaseParser.StructContext)) {
            value = value.getChild(0);
        }
        if (!(value instanceof SqlBaseParser.StructContext)) {
            return Collections.emptyList();
        }
        List<ColumnLineage> fields = new ArrayList<>();
        Set<String> names = new LinkedHashSet<>();
        for (SqlBaseParser.NamedExpressionContext field : ((SqlBaseParser.StructContext) value).argument) {
            if (field.identifierList() != null || containsSubquery(field.expression())) {
                return Collections.emptyList();
            }
            List<SourceColumn> sources = sourceColumns(field.expression());
            String name;
            if (field.errorCapturingIdentifier() != null) {
                name = cleanIdentifier(field.errorCapturingIdentifier().getText());
            } else if (sources.size() == 1 && isParenthesizedColumn(field.expression(), sources.get(0))) {
                name = unqualifiedColumnName(sources.get(0).name);
            } else {
                return Collections.emptyList();
            }
            if (!names.add(name.toLowerCase(Locale.ROOT))) {
                return Collections.emptyList();
            }
            List<ColumnRef> refs = columnRefs(sources, new LinkedHashSet<>());
            if (refs == null) {
                refs = ColumnSources.incomplete(strictPartialColumnRefs(sources));
            } else {
                refs = ColumnSources.complete(refs);
            }
            fields.add(columnLineage(null, name, refs, null));
        }
        return fields;
    }

    private void registerDerivedResult(String relationName, List<String> columnAliases,
                                       LineageResult relationResult, Set<List<String>> starExclusions,
                                       List<String> directBindings) {
        Map<String, List<ColumnRef>> columns = new LinkedHashMap<>();
        Map<String, Integer> firstPositions = new LinkedHashMap<>();
        List<ColumnLineage> positions = new ArrayList<>();
        List<ColumnLineage> lineages = relationResult.getColumnLineage();
        for (int i = 0; i < lineages.size(); i++) {
            ColumnLineage lineage = lineages.get(i);
            String projectedName = lineage.getTarget().getName();
            if (!columnAliases.isEmpty() && "*".equals(projectedName)) {
                // An unknown-width wildcard also makes the following positions unknown.
                for (int alias = i; alias < columnAliases.size(); alias++) {
                    String name = columnAliases.get(alias);
                    List<ColumnRef> sources = ColumnSources.incomplete(Collections.emptyList());
                    columns.put(name, sources);
                    positions.add(columnLineage(null, name, sources, null));
                }
                break;
            }
            String columnName = i < columnAliases.size() ? columnAliases.get(i) : projectedName;
            List<ColumnRef> sources = distinctProjectionSources(lineage.getSources());
            String expression = lineage.getExpression();
            boolean explicit = expression != null && !STAR_EXPRESSION.matcher(expression).matches();
            Integer previous = explicit ? firstPositions.putIfAbsent(columnName.toLowerCase(Locale.ROOT), i) : null;
            if (previous == null) {
                columns.put(columnName, sources);
            } else {
                String previousName = positions.get(previous).getTarget().getName();
                List<ColumnRef> previousSources = columns.get(previousName);
                String binding = directBindings.isEmpty() ? null : directBindings.get(i);
                // Spark can resolve repeated references to one attribute. A new alias or expression creates a distinct output.
                if (binding == null || !binding.equals(directBindings.get(previous))
                        || ColumnSources.isIncomplete(previousSources) || ColumnSources.isIncomplete(sources)
                        || previousSources.size() != sources.size()
                        || LineageModelUtils.mergeColumnRefs(previousSources, sources).size() != sources.size()) {
                    columns.put(previousName, ColumnSources.incomplete(Collections.emptyList()));
                }
            }
            positions.add(columnLineage(null, columnName, sources, lineage.getExpression()));
        }
        if (!positions.isEmpty()) {
            derivedOutputPositions.put(columns, positions);
        }
        if (columns.isEmpty() && !hasExternalScript(relationResult) && relationResult.getInputTables().size() == 1) {
            columns.put("*", singletonColumnRef(relationResult.getInputTables().get(0), "*"));
        }
        derivedColumnLineage.put(relationName, columns);
        derivedStructArrays.remove(relationName);
        if (columnAliases.isEmpty() && columns.containsKey("*") && !starExclusions.isEmpty()) {
            derivedStarExclusions.put(columns, starExclusions);
        }
        for (TableRef table : relationResult.getInputTables()) {
            addInputTable(table, false);
        }
        mergeChildReferences(relationResult);
    }

    private LineageResult lineageForQueryTerm(SqlBaseParser.QueryTermContext queryTerm, boolean preservePositions) {
        LineageResult queryResult = new LineageResult();
        SparkLineageVisitor queryVisitor = new SparkLineageVisitor(queryResult);
        queryVisitor.preserveProjectionPositions = preservePositions;
        queryVisitor.expandWildcardInSchemaOrder = preservePositions;
        queryVisitor.correlatedScope = correlatedScope;
        if (correlatedScope) {
            queryVisitor.tableAliases.putAll(tableAliases);
        }
        queryVisitor.cteNames.addAll(cteNames);
        queryVisitor.derivedColumnLineage.putAll(derivedColumnLineage);
        queryVisitor.derivedStructArrays.putAll(derivedStructArrays);
        queryVisitor.derivedOutputPositions.putAll(derivedOutputPositions);
        queryVisitor.derivedStarExclusions.putAll(derivedStarExclusions);
        queryVisitor.derivedAliases.putAll(derivedAliases);
        queryVisitor.derivedReferences.addAll(derivedReferences);
        queryVisitor.setContext(context);
        queryVisitor.visit(queryTerm);
        queryVisitor.finalizeResult();
        return queryResult;
    }

    private LineageResult lineageForQueryPrimary(SqlBaseParser.QueryPrimaryContext queryPrimary) {
        LineageResult queryResult = new LineageResult();
        SparkLineageVisitor queryVisitor = new SparkLineageVisitor(queryResult);
        queryVisitor.preserveProjectionPositions = preserveProjectionPositions;
        queryVisitor.correlatedScope = correlatedScope;
        if (correlatedScope) {
            queryVisitor.tableAliases.putAll(tableAliases);
        }
        queryVisitor.cteNames.addAll(cteNames);
        queryVisitor.derivedColumnLineage.putAll(derivedColumnLineage);
        queryVisitor.derivedStructArrays.putAll(derivedStructArrays);
        queryVisitor.derivedOutputPositions.putAll(derivedOutputPositions);
        queryVisitor.derivedStarExclusions.putAll(derivedStarExclusions);
        queryVisitor.derivedAliases.putAll(derivedAliases);
        queryVisitor.derivedReferences.addAll(derivedReferences);
        queryVisitor.setContext(context);
        queryVisitor.visit(queryPrimary);
        queryVisitor.finalizeResult();
        return queryResult;
    }

    private LineageResult lineageForQuery(SqlBaseParser.QueryContext query, boolean correlated) {
        LineageResult queryResult = new LineageResult();
        SparkLineageVisitor queryVisitor = new SparkLineageVisitor(queryResult);
        queryVisitor.correlatedScope = correlated;
        queryVisitor.preserveProjectionPositions = correlated;
        if (correlated) {
            queryVisitor.tableAliases.putAll(tableAliases);
            SqlBaseParser.RegularQuerySpecificationContext specification = topLevelQuerySpecification(query);
            if (specification != null && specification.fromClause() == null && visibleRelations.size() == 1) {
                VisibleRelation outer = visibleRelations.get(0);
                queryVisitor.visibleRelations.add(outer);
                queryVisitor.visibleRelationCount = 1;
                queryVisitor.firstVisibleInputTable = outer.table;
                if (outer.derivedName != null) {
                    queryVisitor.derivedReferences.add(outer.derivedName);
                }
            }
        } else {
            queryVisitor.derivedReferences.addAll(derivedReferences);
        }
        queryVisitor.cteNames.addAll(cteNames);
        queryVisitor.derivedColumnLineage.putAll(derivedColumnLineage);
        queryVisitor.derivedStructArrays.putAll(derivedStructArrays);
        queryVisitor.derivedOutputPositions.putAll(derivedOutputPositions);
        queryVisitor.derivedStarExclusions.putAll(derivedStarExclusions);
        queryVisitor.derivedAliases.putAll(derivedAliases);
        queryVisitor.setContext(context);
        queryVisitor.visit(query);
        queryVisitor.finalizeResult();
        return queryResult;
    }

    private List<SourceColumn> queryProjectionSourceColumns(ParseTree tree) {
        List<SourceColumn> columns = new ArrayList<>();
        collectQueryProjectionSourceColumns(tree, columns);
        return columns;
    }

    private void collectQueryProjectionSourceColumns(ParseTree tree, List<SourceColumn> columns) {
        if (tree instanceof SqlBaseParser.QueryContext) {
            for (ColumnRef ref : queryProjectionRefs((SqlBaseParser.QueryContext) tree)) {
                if (ref.getTable() != null) {
                    columns.add(SourceColumn.resolved(ref));
                }
            }
            return;
        }
        for (int i = 0; i < tree.getChildCount(); i++) {
            collectQueryProjectionSourceColumns(tree.getChild(i), columns);
        }
    }

    private List<ColumnRef> queryProjectionRefs(SqlBaseParser.QueryContext query) {
        List<ColumnRef> refs = new ArrayList<>();
        for (ColumnLineage column : correlatedQueryLineage(query).getColumnLineage()) {
            refs.addAll(column.getSources());
        }
        return refs;
    }

    private LineageResult correlatedQueryLineage(SqlBaseParser.QueryContext query) {
        return correlatedQueries.computeIfAbsent(query, nested -> lineageForQuery(nested, true));
    }

    private static SqlBaseParser.QueryTermContext outputQueryTerm(SqlBaseParser.QueryContext query) {
        while (query.queryTerm() instanceof SqlBaseParser.QueryTermDefaultContext) {
            SqlBaseParser.QueryPrimaryContext primary =
                    ((SqlBaseParser.QueryTermDefaultContext) query.queryTerm()).queryPrimary();
            if (!(primary instanceof SqlBaseParser.SubqueryContext)) {
                break;
            }
            query = ((SqlBaseParser.SubqueryContext) primary).query();
        }
        return query.queryTerm();
    }

    private static SqlBaseParser.RegularQuerySpecificationContext topLevelQuerySpecification(SqlBaseParser.QueryContext query) {
        return queryTermSpecification(outputQueryTerm(query));
    }

    private static SqlBaseParser.RegularQuerySpecificationContext queryTermSpecification(SqlBaseParser.QueryTermContext term) {
        if (!(term instanceof SqlBaseParser.QueryTermDefaultContext)) {
            return null;
        }
        SqlBaseParser.QueryPrimaryContext primary = ((SqlBaseParser.QueryTermDefaultContext) term).queryPrimary();
        if (!(primary instanceof SqlBaseParser.QueryPrimaryDefaultContext)) {
            return null;
        }
        SqlBaseParser.QuerySpecificationContext specification =
                ((SqlBaseParser.QueryPrimaryDefaultContext) primary).querySpecification();
        return specification instanceof SqlBaseParser.RegularQuerySpecificationContext
                ? (SqlBaseParser.RegularQuerySpecificationContext) specification : null;
    }

    private static List<ColumnLineage> mergeSetColumnLineage(LineageResult left, LineageResult right) {
        List<ColumnLineage> leftColumns = left.getColumnLineage();
        List<ColumnLineage> rightColumns = right.getColumnLineage();
        int knownLeftPrefix = knownSetPrefix(leftColumns);
        int knownRightPrefix = knownSetPrefix(rightColumns);
        boolean unknownLeftWidth = knownLeftPrefix < leftColumns.size();
        boolean unknownRightWidth = knownRightPrefix < rightColumns.size();
        // In matching wildcard positions, retain both branches' wildcard sources.
        // Otherwise, a wildcard can shift every position after the known prefix.
        boolean matchingWildcards = unknownLeftWidth && unknownRightWidth && knownLeftPrefix == knownRightPrefix;
        int alignedPrefix = matchingWildcards ? rightColumns.size() : Math.min(knownLeftPrefix, knownRightPrefix);
        int size = unknownLeftWidth || unknownRightWidth
                ? leftColumns.size() : Math.min(leftColumns.size(), rightColumns.size());
        List<ColumnLineage> merged = new ArrayList<>(size);
        for (int i = 0; i < size; i++) {
            ColumnLineage leftColumn = leftColumns.get(i);
            List<ColumnRef> sources = i < alignedPrefix
                    ? LineageModelUtils.mergeColumnRefs(leftColumn.getSources(), rightColumns.get(i).getSources())
                    : ColumnSources.incomplete(leftColumn.getSources());
            merged.add(LineageModelUtils.columnLineage(leftColumn.getTarget(), sources, leftColumn.getExpression()));
        }
        return merged;
    }

    private static int knownSetPrefix(List<ColumnLineage> columns) {
        for (int i = 0; i < columns.size(); i++) {
            if ("*".equals(columns.get(i).getTarget().getName())) {
                return i;
            }
        }
        return columns.size();
    }

    private static String columnKey(ColumnRef columnRef) {
        TableRef table = columnRef.getTable();
        String tableKey = table == null ? "" : relationKey(table);
        return tableKey + "." + columnRef.getName();
    }


    private LineageResult registeredTemporaryRelation(TableRef table) {
        return context == null ? null : context.getTemporaryRelations().get(relationKey(table));
    }

    private void renameTemporaryRelation(TableRef source, TableRef target, LineageResult previous) {
        if (!Objects.equals(source.getCatalog(), target.getCatalog())
                || !Objects.equals(source.getSchema(), target.getSchema())
                || registeredTemporaryRelation(target) != null) {
            return;
        }
        LineageResult renamed = copyResult(previous);
        renamed.setOutputTables(Collections.singletonList(target));
        renamed.setColumnLineage(LineageModelUtils.retargetColumnLineage(
                renamed.getColumnLineage(), target, Collections.emptyList()));
        context.getTemporaryRelations().put(relationKey(target), renamed);
        context.getTemporaryRelations().remove(relationKey(source));
    }

    private void registerTemporaryRelation(TableRef table) {
        if (context == null) {
            return;
        }
        finalizeResult();
        finalizeResult();
        Set<List<String>> excluded = insertTargetColumns.isEmpty() ? commonStarExclusions() : Collections.emptySet();
        context.getTemporaryRelations().put(relationKey(table), copyResult(result, excluded));
    }

    private void unregisterTemporaryRelation(SqlBaseParser.IdentifierReferenceContext identifier) {
        if (context == null) {
            return;
        }
        context.getTemporaryRelations().remove(relationKey(rawTableRef(identifier.getText())));
    }

    private void addTemporaryRelationReference(String relationName, SqlBaseParser.TableAliasContext aliasContext) {
        LineageResult relation = context.getTemporaryRelations().get(relationName);
        if (relation == null) {
            return;
        }
        visibleRelationCount++;
        String alias = tableAlias(aliasContext);
        visibleRelations.add(VisibleRelation.derived(relationName, alias));
        derivedReferences.add(relationName);
        derivedAliases.put(relationName, relationName);
        if (alias != null) {
            derivedAliases.put(alias.toLowerCase(java.util.Locale.ROOT), relationName);
        }
        Map<String, List<ColumnRef>> columns = new LinkedHashMap<>();
        for (ColumnLineage lineage : relation.getColumnLineage()) {
            columns.put(lineage.getTarget().getName(), lineage.getSources());
        }
        if (columns.isEmpty() && !hasExternalScript(relation) && relation.getInputTables().size() == 1) {
            columns.put("*", singletonColumnRef(relation.getInputTables().get(0), "*"));
        }
        derivedColumnLineage.put(relationName, columns);
        Set<List<String>> excluded = temporaryViewExclusions(relation);
        if (columns.containsKey("*") && !excluded.isEmpty()) {
            derivedStarExclusions.put(columns, excluded);
        }
        for (TableRef table : relation.getInputTables()) {
            addInputTable(table, false);
        }
        mergeChildReferences(relation);
        refreshColumnLineage();
    }

    private String temporaryRelationName(TableRef table) {
        if (context == null) {
            return null;
        }
        String key = relationKey(table);
        if (context.getTemporaryRelations().containsKey(key)) {
            return key;
        }
        return null;
    }

    private static Set<List<String>> temporaryViewExclusions(LineageResult source) {
        return source instanceof TemporaryViewLineage
                ? ((TemporaryViewLineage) source).starExclusions : Collections.emptySet();
    }

    private static LineageResult copyResult(LineageResult source) {
        return copyResult(source, temporaryViewExclusions(source));
    }

    private static LineageResult copyResult(LineageResult source, Set<List<String>> starExclusions) {
        LineageResult copy = starExclusions.isEmpty() ? new LineageResult() : new TemporaryViewLineage(starExclusions);
        copy.setDialect(source.getDialect());
        copy.setDialectConfidence(source.getDialectConfidence());
        copy.setStatementType(source.getStatementType());
        copy.setInputTables(new ArrayList<>(source.getInputTables()));
        copy.setOutputTables(new ArrayList<>(source.getOutputTables()));
        copy.setColumnLineage(new ArrayList<>(source.getColumnLineage()));
        copy.setColumnUsages(new ArrayList<>(source.getColumnUsages()));
        copy.setReferencedColumns(new ArrayList<>(source.getReferencedColumns()));
        copy.setOutputColumns(new ArrayList<>(source.getOutputColumns()));
        copy.setDiagnostics(new ArrayList<>(source.getDiagnostics()));
        return copy;
    }

    private void addOutput(SqlBaseParser.IdentifierReferenceContext ctx) {
        addOutput(ctx, null);
    }

    private void addOutput(SqlBaseParser.IdentifierReferenceContext ctx, SqlBaseParser.TableAliasContext aliasContext) {
        addOutput(tableRef(ctx.getText()), aliasContext);
    }

    private void addOutput(TableRef table, SqlBaseParser.TableAliasContext aliasContext) {
        outputTables.add(table);
        tableAliases.put(table.getName().toLowerCase(java.util.Locale.ROOT), table);
        String alias = tableAlias(aliasContext);
        if (alias != null) {
            tableAliases.put(alias.toLowerCase(java.util.Locale.ROOT), table);
        }
        result.setOutputTables(new ArrayList<>(outputTables));
        refreshColumnLineage();
    }

    private void addOutput(SqlBaseParser.TableIdentifierContext ctx) {
        outputTables.add(tableRef(ctx.getText()));
        result.setOutputTables(new ArrayList<>(outputTables));
        refreshColumnLineage();
    }

    private void addOutput(SqlBaseParser.MultipartIdentifierContext ctx) {
        outputTables.add(tableRef(ctx.getText()));
        result.setOutputTables(new ArrayList<>(outputTables));
        refreshColumnLineage();
    }

    private void addOutputTableForColumn(SqlBaseParser.MultipartIdentifierContext ctx) {
        List<String> parts = splitIdentifier(ctx.getText());
        if (parts.size() <= 1) {
            return;
        }
        outputTables.add(tableRef(String.join(".", parts.subList(0, parts.size() - 1))));
        result.setOutputTables(new ArrayList<>(outputTables));
        refreshColumnLineage();
    }

    private void markAlterTable(SqlBaseParser.IdentifierReferenceContext ctx) {
        result.setStatementType(StatementType.ALTER_TABLE);
        addOutput(ctx);
    }

    private void markReadMetadata(SqlBaseParser.IdentifierReferenceContext ctx) {
        result.setStatementType(StatementType.READ_METADATA);
        addInput(ctx);
    }

    private static void addDiagnosticOutputColumn(Set<String> columns, String target) {
        // Expression-derived targets can contain values from the SQL statement.
        if (columns.size() < MAX_DIAGNOSTIC_OUTPUT_COLUMNS && target.length() <= 80
                && target.matches("[\\p{L}_][\\p{L}\\p{N}_$]*")) {
            columns.add(target);
        }
    }

    private void refreshColumnLineage() {
        unresolvedProjectionCount = 0;
        unresolvedOutputColumns.clear();
        if (suppressColumnLineage || projections.isEmpty()) {
            if (hasExternalScript(result)) result.getColumnLineage().clear();
            return;
        }
        TableRef targetTable = outputTables.size() == 1 ? outputTables.iterator().next() : null;
        List<ColumnLineage> columnLineage = new ArrayList<>();
        List<ColumnLineage> unresolved = new ArrayList<>();
        List<Integer> unresolvedPositions = new ArrayList<>();
        boolean positionalStar = targetTable != null && !insertTargetColumns.isEmpty()
                && projections.stream().anyMatch(projection -> projection.star);
        int ordinal = 0;
        int firstStar = Integer.MAX_VALUE;
        int unprovenPosition = Integer.MAX_VALUE;
        for (Projection projection : projections) {
            if (positionalStar && projection.ordinal != ordinal++) {
                unprovenPosition = Math.min(unprovenPosition, columnLineage.size());
            }
            if (projection.star) {
                int before = columnLineage.size();
                firstStar = Math.min(firstStar, before);
                if (!suppressStarColumnLineage || (orderedPivotColumns != null && projection.starQualifier == null)) {
                    addStarColumnLineage(columnLineage, targetTable, projection);
                }
                if (positionalStar && columnLineage.size() == before) {
                    unprovenPosition = Math.min(unprovenPosition, before);
                }
                continue;
            }
            String targetColumn = targetColumn(projection, projection.ordinal);
            List<ColumnRef> sources = columnRefs(projection);
            boolean failedToResolve = sources == null;
            if (failedToResolve) {
                sources = ColumnSources.incomplete(strictPartialColumnRefs(projection.sourceColumns));
            } else if (projection.incompleteExpression) {
                sources = ColumnSources.incomplete(sources);
            } else {
                sources = ColumnSources.complete(sources);
            }
            if (ColumnSources.isIncomplete(sources)) {
                recordUnresolvedProjection(targetColumn);
            }
            ColumnLineage lineage = new ColumnLineage();
            lineage.setTarget(new ColumnRef(targetTable, targetColumn));
            lineage.setSources(sources);
            lineage.setExpression(projection.expression);
            if (failedToResolve && sources.isEmpty() && !preserveProjectionPositions) {
                unresolved.add(lineage);
                if (positionalStar) {
                    unresolvedPositions.add(columnLineage.size());
                    columnLineage.add(lineage);
                }
            } else {
                columnLineage.add(lineage);
            }
        }
        if (insertProjectionWidthMismatch && targetTable != null) {
            bindKnownInsertPrefix(targetTable, columnLineage, unresolvedPositions, 0);
            return;
        }
        if (positionalStar) {
            for (int i = 0; i < columnLineage.size(); i++) {
                if ("*".equals(columnLineage.get(i).getTarget().getName())) {
                    unprovenPosition = Math.min(unprovenPosition, i);
                    break;
                }
            }
            if (unprovenPosition == Integer.MAX_VALUE && columnLineage.size() == insertTargetColumns.size()) {
                columnLineage = LineageModelUtils.retargetColumnLineage(columnLineage, targetTable, insertTargetColumns);
            } else {
                int prefix = unprovenPosition == Integer.MAX_VALUE ? firstStar : unprovenPosition;
                bindKnownInsertPrefix(targetTable, columnLineage, unresolvedPositions, prefix);
                return;
            }
        }
        for (int i = unresolvedPositions.size() - 1; i >= 0; i--) {
            int position = unresolvedPositions.get(i);
            unresolved.set(i, columnLineage.remove(position));
        }
        result.setColumnLineage(columnLineage);
        result.setUnresolvedColumns(unresolved);
    }

    private void bindSetInsertColumns(TableRef target, List<ColumnLineage> columns) {
        if (!insertTargetColumns.isEmpty()) {
            for (int i = 0; i < columns.size(); i++) {
                if ("*".equals(columns.get(i).getTarget().getName())) {
                    bindKnownInsertPrefix(target, columns, Collections.emptyList(), i);
                    return;
                }
            }
            if (columns.size() != insertTargetColumns.size()) {
                bindKnownInsertPrefix(target, columns, Collections.emptyList(), 0);
                return;
            }
        }
        result.setColumnLineage(LineageModelUtils.retargetColumnLineage(columns, target, insertTargetColumns));
    }

    private void bindKnownInsertPrefix(TableRef target, List<ColumnLineage> columns,
                                       List<Integer> unresolvedPositions, int provenWidth) {
        int width = Math.min(provenWidth, insertTargetColumns.size());
        List<ColumnLineage> resolved = LineageModelUtils.retargetColumnLineage(
                columns.subList(0, width), target, insertTargetColumns);
        List<ColumnLineage> unresolved = new ArrayList<>();
        for (int i = unresolvedPositions.size() - 1; i >= 0; i--) {
            int position = unresolvedPositions.get(i);
            if (position < width) {
                unresolved.add(resolved.remove(position));
            }
        }
        Collections.reverse(unresolved);
        for (int i = width; i < insertTargetColumns.size(); i++) {
            String name = insertTargetColumns.get(i);
            unresolved.add(columnLineage(target, name, ColumnSources.incomplete(Collections.emptyList()), null));
            recordUnresolvedProjection(name);
        }
        List<ColumnRef> unbound = new ArrayList<>();
        for (int i = width; i < columns.size(); i++) {
            unbound.addAll(columns.get(i).getSources());
        }
        resolved.add(columnLineage(target, "*", ColumnSources.incomplete(LineageModelUtils.mergeColumnRefs(
                Collections.emptyList(), unbound)), null));
        result.setColumnLineage(resolved);
        result.setUnresolvedColumns(unresolved);
    }

    private void addStarColumnLineage(List<ColumnLineage> columnLineage,
                                      TableRef targetTable,
                                      Projection projection) {
        List<ColumnLineage> expanded = starColumnLineage(targetTable, projection);
        if (projection.starQualifier != null) {
            columnLineage.addAll(expanded);
            if (expanded.isEmpty()) {
                String qualifier = projection.starQualifier.toLowerCase(Locale.ROOT);
                List<ColumnLineage> fields = lateralStructFields.get(qualifier);
                if (fields != null && !tableAliases.containsKey(qualifier) && !derivedAliases.containsKey(qualifier)
                        && !unknownLateralViewAliases.contains(qualifier)
                        && generatedColumns.keySet().stream().noneMatch(key -> key.toLowerCase(Locale.ROOT).startsWith(qualifier + "."))
                        && lateralViewOutputs.stream().filter(output -> qualifier.equalsIgnoreCase(output.name)).count() == 1) {
                    for (ColumnLineage field : fields) {
                        addDerivedStarColumn(columnLineage, targetTable, projection, field.getTarget().getName(), field.getSources());
                    }
                }
            }
            return;
        }
        if (!directUsingStarKeys.isEmpty()) {
            Set<String> merged = new LinkedHashSet<>();
            for (String name : directUsingStarKeys) {
                String key = name.toLowerCase(Locale.ROOT);
                List<ColumnRef> refs = usingJoinKeys.get(key);
                merged.add(key);
                if (refs.isEmpty() && ColumnSources.status(refs) == ColumnSourceStatus.UNKNOWN) {
                    refs = ColumnSources.incomplete(refs);
                }
                if (ColumnSources.isIncomplete(refs) && !projection.excludedStarColumns.contains(key)) {
                    recordUnresolvedProjection(name);
                }
                addDerivedStarColumn(columnLineage, targetTable, projection, name, ColumnSources.complete(refs));
            }
            expanded.removeIf(column -> merged.contains(column.getTarget().getName().toLowerCase(Locale.ROOT)));
        }
        columnLineage.addAll(expanded);
        // LATERAL VIEW appends its outputs after the input columns, including across derived queries.
        for (LateralViewOutput output : lateralViewOutputs) {
            if (projection.excludedStarColumns.contains(output.name.toLowerCase(Locale.ROOT))) {
                continue;
            }
            List<ColumnRef> refs = columnRefs(output.sources, new LinkedHashSet<>());
            if (refs == null) {
                refs = ColumnSources.incomplete(Collections.emptyList());
            } else {
                refs = ColumnSources.complete(refs);
            }
            if (ColumnSources.isIncomplete(refs)) {
                recordUnresolvedProjection(output.name);
            }
            addDerivedStarColumn(columnLineage, targetTable, projection, output.name, refs);
        }
    }

    private void recordUnresolvedProjection(String targetColumn) {
        unresolvedProjectionCount++;
        addDiagnosticOutputColumn(unresolvedOutputColumns, targetColumn);
    }

    private List<ColumnLineage> starColumnLineage(TableRef targetTable, Projection projection) {
        List<ColumnLineage> lineages = new ArrayList<>();
        if (orderedPivotColumns != null && projection.starQualifier == null) {
            for (Map.Entry<String, List<ColumnRef>> column : orderedPivotColumns.entrySet()) {
                addDerivedStarColumn(lineages, targetTable, projection, column.getKey(), column.getValue());
            }
            return lineages;
        }
        List<StarSource> sources = starSources(projection.starQualifier);
        if (sources.size() == 1) {
            StarSource source = sources.get(0);
            TableRef table = expandWildcardInSchemaOrder ? source.table : null;
            if (table == null && projection.starQualifier != null && source.columns != null) {
                table = tableBehindDerivedWildcard(source.columns);
            }
            List<String> columns = orderedSchemaStarColumns(table, projection);
            if (columns != null) {
                for (String column : columns) {
                    lineages.add(columnLineage(targetTable, column,
                            ColumnSources.complete(singletonColumnRef(table, column)), projection.expression));
                }
                return lineages;
            }
        }
        for (StarSource source : sources) {
            if (source.table != null) {
                lineages.add(columnLineage(targetTable, "*", singletonColumnRef(source.table, "*"),
                        projection.expression));
            } else {
                List<ColumnLineage> positions = derivedOutputPositions.get(source.columns);
                if (positions != null) {
                    for (ColumnLineage column : positions) {
                        addDerivedStarColumn(lineages, targetTable, projection, column.getTarget().getName(),
                                column.getSources());
                    }
                } else {
                    for (Map.Entry<String, List<ColumnRef>> entry : source.columns.entrySet()) {
                        addDerivedStarColumn(lineages, targetTable, projection, entry.getKey(), entry.getValue());
                    }
                }
            }
        }
        return lineages;
    }

    private List<String> orderedSchemaStarColumns(TableRef table, Projection projection) {
        Set<String> schema = table == null || context == null ? null
                : context.getTableColumns().get(relationKey(table));
        // Membership alone does not establish the engine's column order.
        if (!(schema instanceof LinkedHashSet) || schema.isEmpty() || projection.hasNestedStarExclusion
                || schema.stream().anyMatch(column -> column == null || column.isEmpty() || "*".equals(column))) {
            return null;
        }
        List<String> columns = new ArrayList<>();
        for (String column : schema) {
            if (!projection.excludedStarColumns.contains(column.toLowerCase(Locale.ROOT))) {
                columns.add(column);
            }
        }
        return columns;
    }

    private TableRef tableBehindDerivedWildcard(Map<String, List<ColumnRef>> columns) {
        List<ColumnLineage> positions = derivedOutputPositions.get(columns);
        if (positions == null || positions.size() != 1 || derivedStarExclusions.containsKey(columns)) {
            return null;
        }
        ColumnLineage position = positions.get(0);
        List<ColumnRef> sources = position.getSources();
        String expression = position.getExpression();
        if (!"*".equals(position.getTarget().getName()) || expression == null || !expression.endsWith("*")
                || sources.size() != 1 || ColumnSources.isIncomplete(sources) || !"*".equals(sources.get(0).getName())) {
            return null;
        }
        return sources.get(0).getTable();
    }

    private void addDerivedStarColumn(List<ColumnLineage> lineages, TableRef target, Projection projection,
                                      String name, List<ColumnRef> sources) {
        if (projection.excludedStarColumns.contains(name.toLowerCase(Locale.ROOT))) {
            return;
        }
        if (projection.hasNestedStarExclusion || ("*".equals(name) && !projection.excludedStarColumns.isEmpty())) {
            lineages.add(columnLineage(target, "*", ColumnSources.incomplete(sources), projection.expression));
        } else {
            lineages.add(columnLineage(target, name, sources, projection.expression));
        }
    }

    private Set<List<String>> commonStarExclusions() {
        Set<List<String>> common = null;
        for (Projection projection : projections) {
            if (!projection.star) {
                continue;
            }
            Set<List<String>> excluded = new LinkedHashSet<>();
            for (String name : projection.excludedStarColumns) {
                excluded.add(Collections.singletonList(name));
            }
            for (List<String> path : projection.excludedNestedStarPaths) {
                String root = path.get(0);
                if (!tableAliases.containsKey(root) && !derivedAliases.containsKey(root)) {
                    excluded.add(path);
                }
            }
            List<StarSource> sources = starSources(projection.starQualifier);
            if (sources.size() == 1) {
                excluded.addAll(derivedStarExclusions.getOrDefault(sources.get(0).columns, Collections.emptySet()));
            }
            if (common == null) {
                common = excluded;
            } else {
                common.retainAll(excluded);
            }
        }
        return common == null ? Collections.emptySet() : common;
    }

    private boolean derivedStarExcludes(Map<String, List<ColumnRef>> columns, String name) {
        return derivedStarExcludes(columns, Collections.singletonList(name));
    }

    private boolean derivedStarExcludes(Map<String, List<ColumnRef>> columns, List<String> path) {
        Set<List<String>> excluded = derivedStarExclusions.get(columns);
        if (excluded == null) {
            return false;
        }
        List<String> canonical = path.stream().map(part -> part.toLowerCase(Locale.ROOT))
                .collect(java.util.stream.Collectors.toList());
        for (int depth = 1; depth <= canonical.size(); depth++) {
            if (excluded.contains(canonical.subList(0, depth))) {
                return true;
            }
        }
        return false;
    }

    private List<StarSource> starSources(String qualifier) {
        List<StarSource> sources = new ArrayList<>();
        if (qualifier != null) {
            List<VisibleRelation> shared = repeatedDerivedQualifier(qualifier);
            if (!shared.isEmpty()) {
                for (VisibleRelation relation : shared) {
                    Map<String, List<ColumnRef>> columns = derivedColumnLineage.get(relation.derivedName);
                    if (columns != null) {
                        sources.add(StarSource.derived(columns));
                    }
                }
                return sources;
            }
            TableRef table = tableAliases.get(qualifier.toLowerCase(java.util.Locale.ROOT));
            if (table != null) {
                sources.add(StarSource.table(table));
                return sources;
            }
            String derivedName = derivedAliases.get(qualifier.toLowerCase(java.util.Locale.ROOT));
            if (derivedName != null) {
                Map<String, List<ColumnRef>> columns = derivedColumnLineage.get(derivedName);
                if (columns != null) {
                    sources.add(StarSource.derived(columns));
                }
            }
            return sources;
        }
        for (VisibleRelation relation : visibleRelations) {
            if (relation.table != null) {
                sources.add(StarSource.table(relation.table));
                continue;
            }
            Map<String, List<ColumnRef>> columns = derivedColumnLineage.get(relation.derivedName);
            if (columns != null) {
                sources.add(StarSource.derived(columns));
            }
        }
        return sources;
    }

    private static ColumnLineage columnLineage(TableRef targetTable,
                                               String targetColumn,
                                               List<ColumnRef> sources,
                                               String expression) {
        ColumnLineage lineage = new ColumnLineage();
        lineage.setTarget(new ColumnRef(targetTable, targetColumn));
        lineage.setSources(sources);
        lineage.setExpression(expression);
        return lineage;
    }

    private static List<ColumnRef> distinctProjectionSources(List<ColumnRef> sources) {
        if (sources.size() < 2) {
            return sources;
        }
        // Derived queries reuse these results. Keep one edge per physical source before propagating them.
        Map<List<Object>, ColumnRef> distinct = new LinkedHashMap<>();
        for (ColumnRef source : sources) {
            distinct.putIfAbsent(Arrays.asList(source.getTable(), source.getName()), source);
        }
        return ColumnSources.combined(sources, sources, new ArrayList<>(distinct.values()));
    }

    private void clearPipeOutputProjections() {
        if (pipeOutputProjectionStart < 0) {
            return;
        }
        while (projections.size() > pipeOutputProjectionStart) {
            projections.remove(projections.size() - 1);
        }
        pipeOutputProjectionStart = -1;
        refreshColumnLineage();
    }

    private String targetColumn(Projection projection, int index) {
        if (index >= 0 && index < insertTargetColumns.size()) {
            return insertTargetColumns.get(index);
        }
        return projection.targetColumn;
    }

    private List<ColumnLineage> readAssignments(SqlBaseParser.AssignmentListContext ctx, TableRef defaultTarget) {
        List<ColumnLineage> lineages = new ArrayList<>();
        if (ctx == null) {
            return lineages;
        }
        for (SqlBaseParser.AssignmentContext assignment : ctx.assignment()) {
            if (containsSubquery(assignment.value)) {
                continue;
            }
            List<String> parts = splitIdentifier(assignment.key.getText());
            String columnName = parts.get(parts.size() - 1);
            TableRef table = defaultTarget;
            if (parts.size() >= 2) {
                String qualifier = parts.get(parts.size() - 2).toLowerCase(java.util.Locale.ROOT);
                TableRef resolved = tableAliases.get(qualifier);
                if (resolved != null) {
                    table = resolved;
                }
            }
            List<ColumnRef> sources = assignmentColumnRefs(sourceColumns(assignment.value), defaultTarget);
            if (sources == null) {
                sources = new ArrayList<>();
            }
            ColumnLineage lineage = new ColumnLineage();
            lineage.setTarget(new ColumnRef(table, columnName));
            lineage.setSources(sources);
            lineage.setExpression(assignment.value.getText());
            lineages.add(lineage);
        }
        return lineages;
    }

    private List<ColumnLineage> readInsertValues(SqlBaseParser.NotMatchedActionContext ctx, TableRef target) {
        List<ColumnLineage> lineages = new ArrayList<>();
        if (ctx == null || ctx.columns == null) {
            return lineages;
        }
        List<String> targetColumns = multipartIdentifierNames(ctx.columns);
        List<SqlBaseParser.ExpressionContext> expressions = ctx.expression();
        int count = Math.min(targetColumns.size(), expressions.size());
        for (int i = 0; i < count; i++) {
            SqlBaseParser.ExpressionContext expression = expressions.get(i);
            if (containsSubquery(expression)) {
                continue;
            }
            List<ColumnRef> sources = assignmentColumnRefs(sourceColumns(expression), target);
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

    private static List<String> multipartIdentifierNames(SqlBaseParser.MultipartIdentifierListContext ctx) {
        List<String> names = new ArrayList<>();
        if (ctx == null) {
            return names;
        }
        for (SqlBaseParser.MultipartIdentifierContext identifier : ctx.multipartIdentifier()) {
            List<String> parts = splitIdentifier(identifier.getText());
            names.add(parts.get(parts.size() - 1));
        }
        return names;
    }

    private List<ColumnRef> assignmentColumnRefs(List<SourceColumn> sourceColumns, TableRef defaultTarget) {
        List<ColumnRef> refs = columnRefs(sourceColumns, new LinkedHashSet<String>());
        if (refs != null) {
            return refs;
        }
        refs = new ArrayList<>();
        for (SourceColumn rawSourceColumn : sourceColumns) {
            if (rawSourceColumn.resolvedRef != null) {
                refs.add(rawSourceColumn.resolvedRef);
                continue;
            }
            SourceColumn sourceColumn = scopedSourceColumn(rawSourceColumn);
            List<ColumnRef> derivedRefs = derivedColumnRefs(sourceColumn);
            if (derivedRefs != null) {
                refs.addAll(derivedRefs);
                continue;
            }
            TableRef table = defaultTarget;
            if (sourceColumn.qualifier != null) {
                table = tableAliases.get(sourceColumn.qualifier.toLowerCase(java.util.Locale.ROOT));
            }
            if (table == null) {
                return null;
            }
            refs.add(new ColumnRef(table, sourceColumn.name));
        }
        return refs;
    }

    private void collectWritePredicateUsages(SqlBaseParser.WhereClauseContext predicate, TableRef target) {
        if (predicate == null) {
            return;
        }
        collectSubqueryInputs(predicate);
        List<ColumnRef> targetRefs = assignmentColumnRefs(sourceColumnsExcludingSubqueries(predicate), target);
        LineageModelUtils.addColumnUsages(result, ColumnUsageType.WHERE, targetRefs);
        addColumnUsages(ColumnUsageType.WHERE, queryProjectionSourceColumns(predicate));
    }

    private void collectSubqueryInputs(ParseTree tree) {
        if (tree instanceof SqlBaseParser.QueryContext) {
            LineageResult queryResult = correlatedQueryLineage((SqlBaseParser.QueryContext) tree);
            inputTables.addAll(queryResult.getInputTables());
            result.setInputTables(new ArrayList<>(inputTables));
            mergeChildReferences(queryResult);
            return;
        }
        for (int i = 0; i < tree.getChildCount(); i++) {
            collectSubqueryInputs(tree.getChild(i));
        }
    }

    private static boolean containsSubquery(ParseTree tree) {
        if (tree instanceof SqlBaseParser.QueryContext
                || tree instanceof SqlBaseParser.SubqueryContext
                || tree instanceof SqlBaseParser.SubqueryExpressionContext) {
            return true;
        }
        for (int i = 0; i < tree.getChildCount(); i++) {
            if (containsSubquery(tree.getChild(i))) {
                return true;
            }
        }
        return false;
    }

    private void bindImplicitInsertTargetColumns() {
        if (context == null || positionalInsertSelect == null || outputTables.size() != 1) {
            return;
        }
        TableRef target = outputTables.iterator().next();
        Set<String> columns = context.getTableColumns().get(relationKey(target));
        // An unordered set can establish membership, but cannot establish target positions.
        if (!(columns instanceof LinkedHashSet) || columns.isEmpty()) {
            return;
        }
        Set<String> names = new LinkedHashSet<>();
        for (String name : columns) {
            if (name == null || name.isEmpty() || "*".equals(name) || !names.add(name.toLowerCase(Locale.ROOT))) {
                return;
            }
        }
        int projectedCount = 0;
        for (SqlBaseParser.NamedExpressionContext item : positionalInsertSelect.namedExpressionSeq().namedExpression()) {
            projectedCount += isInlineProjection(item) ? inlineProjectionFields(item).size() : 1;
        }
        if (projectedCount != columns.size()) {
            addInsertTargetWidthMismatch(projectedCount, columns.size());
            return;
        }
        insertTargetColumns.addAll(columns);
    }

    private void addInsertTargetColumns(SqlBaseParser.IdentifierListContext ctx) {
        if (ctx == null) {
            return;
        }
        insertTargetColumns.addAll(identifierNames(ctx));
        refreshColumnLineage();
    }

    private void addViewTargetColumns(SqlBaseParser.IdentifierCommentListContext ctx) {
        if (ctx == null) {
            return;
        }
        for (SqlBaseParser.IdentifierCommentContext identifierComment : ctx.identifierComment()) {
            insertTargetColumns.add(cleanIdentifier(identifierComment.identifier().getText()));
        }
        refreshColumnLineage();
    }

    private void addInsertTargetWidthMismatch(int projectedCount, int targetCount) {
        result.getDiagnostics().add(Diagnostic.warning("COLUMN_LINEAGE_INSERT_TARGET_WIDTH_MISMATCH",
                "Spark INSERT projects " + projectedCount + " columns for " + targetCount + " target columns."));
    }

    private static List<String> identifierNames(SqlBaseParser.IdentifierListContext ctx) {
        List<String> names = new ArrayList<>();
        if (ctx == null) {
            return names;
        }
        ctx.identifierSeq().ident.forEach(identifier -> names.add(cleanIdentifier(identifier.getText())));
        return names;
    }

    private static List<String> tableAliasColumnNames(SqlBaseParser.TableAliasContext ctx) {
        if (ctx == null) {
            return new ArrayList<>();
        }
        return identifierNames(ctx.identifierList());
    }

    private static String pivotValueName(SqlBaseParser.PivotValueContext ctx) {
        if (ctx.errorCapturingIdentifier() != null) {
            return cleanIdentifier(ctx.errorCapturingIdentifier().getText());
        }
        String text = ctx.expression().getText();
        if (text.matches("[+-]?[0-9]+")) {
            return new java.math.BigInteger(text).toString();
        }
        if (ctx.expression().getStart() == ctx.expression().getStop() && text.length() >= 2
                && ((text.startsWith("'") && text.endsWith("'")) || (text.startsWith("\"") && text.endsWith("\"")))
                && !text.contains("\\")) {
            return text.substring(1, text.length() - 1);
        }
        return null;
    }

    private static String cleanMultipartIdentifier(SqlBaseParser.MultipartIdentifierContext ctx) {
        List<String> parts = new ArrayList<>();
        for (SqlBaseParser.ErrorCapturingIdentifierContext identifier : ctx.parts) {
            parts.add(cleanIdentifier(identifier.getText()));
        }
        return String.join(".", parts);
    }

    private List<ColumnRef> columnRefs(Projection projection) {
        return columnRefs(projection.sourceColumns, new LinkedHashSet<String>());
    }

    private void addColumnUsages(ColumnUsageType type, List<SourceColumn> sourceColumns) {
        recordQualifiedColumnHints(sourceColumns, false);
        List<ColumnRef> refs = partialColumnRefs(sourceColumns);
        LineageModelUtils.addColumnUsages(result, type, refs);
    }

    private void recordQualifiedColumnHints(List<SourceColumn> sourceColumns, boolean topLevelOnly) {
        for (SourceColumn rawSourceColumn : sourceColumns) {
            SourceColumn sourceColumn = scopedSourceColumn(rawSourceColumn);
            if (sourceColumn.qualifier == null || (topLevelOnly && sourceColumn.name.contains("."))) {
                continue;
            }
            List<SourceColumn> singleton = new ArrayList<>();
            singleton.add(sourceColumn);
            List<ColumnRef> refs = columnRefs(singleton, new LinkedHashSet<String>());
            if (refs == null || refs.isEmpty()) {
                continue;
            }
            for (ColumnRef ref : refs) {
                if (ref.getTable() != null) {
                    addQualifiedColumnHint(sourceColumn.name, ref);
                }
            }
        }
    }

    private void addQualifiedColumnHint(String columnName, ColumnRef ref) {
        String key = unqualifiedColumnName(columnName).toLowerCase(java.util.Locale.ROOT);
        List<ColumnRef> refs = qualifiedColumnHints.computeIfAbsent(key, ignored -> new ArrayList<ColumnRef>());
        if (!containsColumnRef(refs, ref)) {
            refs.add(ref);
        }
    }

    private List<ColumnRef> uniqueQualifiedColumnHint(String columnName) {
        if (columnName.contains(".")) {
            return null;
        }
        List<ColumnRef> refs = qualifiedColumnHints.get(columnName.toLowerCase(java.util.Locale.ROOT));
        if (refs == null || refs.size() != 1) {
            return null;
        }
        return refs;
    }

    private void collectJoinColumnUsages(SqlBaseParser.JoinCriteriaContext ctx, int relationStart) {
        if (ctx.booleanExpression() != null) {
            addColumnUsages(ColumnUsageType.JOIN_ON, sourceColumns(ctx.booleanExpression()));
        } else {
            addUsingColumnUsages(ctx.identifierList(), relationStart);
        }
    }

    private void collectAsofMatchColumnUsages(SqlBaseParser.AsofJoinCriteriaContext ctx,
                                              Map<String, List<ColumnRef>> availableKeys) {
        Map<String, List<ColumnRef>> enclosingKeys = usingJoinKeys;
        usingJoinKeys = availableKeys;
        try {
            addColumnUsages(ColumnUsageType.JOIN_ON, sourceColumns(ctx.matchExpr));
        } finally {
            usingJoinKeys = enclosingKeys;
        }
    }

    private void addUsingColumnUsages(SqlBaseParser.IdentifierListContext ctx, int relationStart) {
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
            return singletonColumnRef(relation.table, columnName);
        }
        Map<String, List<ColumnRef>> columns = derivedColumnLineage.get(relation.derivedName);
        if (columns == null) {
            return new ArrayList<>();
        }
        List<ColumnRef> refs = columns.get(columnName.toLowerCase(Locale.ROOT));
        if (refs != null) {
            return refs;
        }
        if (derivedStarExcludes(columns, columnName)) {
            return ColumnSources.incomplete(Collections.emptyList());
        }
        List<ColumnRef> wildcard = columns.get("*");
        if (wildcard != null && wildcard.size() == 1 && wildcard.get(0).getTable() != null) {
            return singletonColumnRef(wildcard.get(0).getTable(), columnName);
        }
        return new ArrayList<>();
    }

    private boolean hasKnownOutputNames() {
        return queryDepth <= 1 && skippedProjectionCount == 0
                && projections.stream().noneMatch(projection -> projection.star);
    }

    private List<SourceColumn> orderBySources(ParseTree expression) {
        List<SourceColumn> sources = sourceColumns(expression);
        boolean knownOutputNames = hasKnownOutputNames();
        if (!knownOutputNames && usingJoinKeys.isEmpty()) {
            return sources;
        }
        List<SourceColumn> resolved = new ArrayList<>();
        for (SourceColumn source : sources) {
            List<ColumnRef> refs = knownOutputNames ? outputAliasColumnRefs(source) : null;
            if (refs == null && source.qualifier == null
                    && usingJoinKeys.containsKey(source.name.toLowerCase(Locale.ROOT))) {
                refs = columnRefsFromProjection(source);
            }
            addResolvedClauseSources(resolved, source, refs);
        }
        return resolved;
    }

    private List<ColumnRef> outputAliasColumnRefs(SourceColumn source) {
        if (source.qualifier != null || source.path.size() != 1 || source.resolvedRef != null) {
            return null;
        }
        Projection projection = uniqueOutputProjection(source.name);
        if (projection == null) {
            return null;
        }
        return clauseProjectionRefs(projection);
    }

    private List<ColumnRef> clauseProjectionRefs(Projection projection) {
        List<ColumnRef> refs = columnRefs(projection);
        return refs == null ? strictPartialColumnRefs(projection.sourceColumns) : refs;
    }

    private static void addResolvedClauseSources(List<SourceColumn> resolved, SourceColumn source,
                                                 List<ColumnRef> refs) {
        if (refs == null) {
            resolved.add(source);
        } else {
            for (ColumnRef ref : refs) {
                resolved.add(SourceColumn.resolved(ref));
            }
        }
    }

    private Projection uniqueOutputProjection(String name) {
        Projection match = null;
        for (Projection projection : projections) {
            if (projection.targetColumn.equalsIgnoreCase(name)) {
                if (match != null) {
                    return null;
                }
                match = projection;
            }
        }
        return match;
    }

    private List<ColumnRef> partialColumnRefs(List<SourceColumn> sourceColumns) {
        List<ColumnRef> refs = new ArrayList<>();
        for (SourceColumn sourceColumn : sourceColumns) {
            if (sourceColumn.resolvedRef != null) {
                refs.add(sourceColumn.resolvedRef);
                continue;
            }
            List<SourceColumn> singleton = new ArrayList<>();
            singleton.add(sourceColumn);
            List<ColumnRef> resolved = columnRefs(singleton, new LinkedHashSet<String>());
            if (resolved != null) {
                refs.addAll(resolved);
                addVisibleSingleTableClauseRef(refs, sourceColumn);
                continue;
            }
            List<ColumnRef> projectionResolved = columnRefsFromProjection(sourceColumn);
            if (projectionResolved != null) {
                refs.addAll(projectionResolved);
                continue;
            }
            addVisibleSingleTableClauseRef(refs, sourceColumn);
        }
        return refs;
    }

    private List<ColumnRef> strictPartialColumnRefs(List<SourceColumn> sourceColumns) {
        List<ColumnRef> refs = new ArrayList<>();
        for (SourceColumn sourceColumn : sourceColumns) {
            if (sourceColumn.resolvedRef != null) {
                refs.add(sourceColumn.resolvedRef);
                continue;
            }
            List<SourceColumn> singleton = new ArrayList<>();
            singleton.add(sourceColumn);
            List<ColumnRef> resolved = columnRefs(singleton, new LinkedHashSet<String>());
            if (resolved != null) {
                refs.addAll(resolved);
                continue;
            }
            List<ColumnRef> projectionResolved = columnRefsFromProjection(sourceColumn);
            if (projectionResolved != null) {
                refs.addAll(projectionResolved);
            }
        }
        return refs;
    }

    private void addVisibleSingleTableClauseRef(List<ColumnRef> refs, SourceColumn sourceColumn) {
        if (pipeAssignedColumns.containsKey(pipeAssignedColumnKey(sourceColumn))) {
            return;
        }
        if (sourceColumn.qualifier != null || firstVisibleInputTable == null || sourceColumn.name.contains(".")
                || visibleRelationCount > 1
                || usingJoinKeys.containsKey(sourceColumn.name.toLowerCase(Locale.ROOT))) {
            return;
        }
        ColumnRef fallback = new ColumnRef(firstVisibleInputTable, sourceColumn.name);
        if (!containsColumnRef(refs, fallback)) {
            refs.add(fallback);
        }
    }

    private static boolean containsColumnRef(List<ColumnRef> refs, ColumnRef candidate) {
        for (ColumnRef ref : refs) {
            if (columnKey(ref).equals(columnKey(candidate))) {
                return true;
            }
        }
        return false;
    }

    private static List<ColumnRef> singletonColumnRef(TableRef table, String columnName) {
        List<ColumnRef> refs = new ArrayList<>();
        refs.add(new ColumnRef(table, columnName));
        return refs;
    }

    private List<ColumnRef> columnRefsFromProjection(SourceColumn sourceColumn) {
        if (sourceColumn.qualifier != null) {
            return null;
        }
        for (Projection projection : projections) {
            if (!projection.targetColumn.equalsIgnoreCase(sourceColumn.name)) {
                continue;
            }
            return columnRefs(projection.sourceColumns, new LinkedHashSet<String>());
        }
        return null;
    }

    private List<ColumnRef> columnRefs(List<SourceColumn> sourceColumns, Set<String> resolvingGeneratedColumns) {
        TableRef defaultTable = visibleRelationCount <= 1
                ? firstVisibleInputTable
                : null;
        List<ColumnRef> refs = new ArrayList<>();
        boolean incomplete = false;
        for (SourceColumn rawSourceColumn : sourceColumns) {
            if (rawSourceColumn.resolvedRef != null) {
                refs.add(rawSourceColumn.resolvedRef);
                continue;
            }
            String pipeKey = pipeAssignedColumnKey(rawSourceColumn);
            if (pipeAssignedColumns.containsKey(pipeKey)) {
                List<ColumnRef> assigned = pipeAssignedColumns.get(pipeKey);
                if (assigned == null) {
                    return null;
                }
                incomplete |= ColumnSources.isIncomplete(assigned);
                refs.addAll(assigned);
                continue;
            }
            SourceColumn sourceColumn = scopedSourceColumn(rawSourceColumn);
            if (orderedPivotColumns != null && sourceColumn.qualifier == null) {
                List<ColumnRef> pivotRefs = caseInsensitiveColumnRefs(orderedPivotColumns, sourceColumn.name);
                if (pivotRefs == null) {
                    pivotRefs = nestedRootColumnRefs(orderedPivotColumns, sourceColumn.name);
                }
                if (pivotRefs == null) {
                    return null;
                }
                incomplete |= ColumnSources.isIncomplete(pivotRefs);
                refs.addAll(pivotRefs);
                continue;
            }
            List<ColumnRef> usingRefs = sourceColumn.qualifier == null
                    ? usingJoinKeys.get(sourceColumn.name.toLowerCase(Locale.ROOT)) : null;
            if (usingRefs != null) {
                incomplete |= ColumnSources.isIncomplete(usingRefs);
                refs.addAll(usingRefs);
                continue;
            }
            String qualifiedGeneratedKey = qualifiedGeneratedColumnKey(sourceColumn);
            List<ColumnRef> derivedRefs = derivedColumnRefs(sourceColumn);
            if (qualifiedGeneratedKey != null && !resolvingGeneratedColumns.contains(qualifiedGeneratedKey)
                    && (derivedRefs != null || mayMatchQualifiedInput(sourceColumn))) {
                return null;
            }
            if (derivedRefs != null) {
                incomplete |= ColumnSources.isIncomplete(derivedRefs);
                refs.addAll(derivedRefs);
                continue;
            }
            String generatedKey = sourceColumn.qualifier == null ? generatedColumnKey(sourceColumn.name) : qualifiedGeneratedKey;
            if (generatedKey == null && isHiveGroupingId(sourceColumn)) {
                continue;
            }
            if (generatedKey != null && resolvingGeneratedColumns.add(generatedKey)) {
                if (isAmbiguousGeneratedRoot(generatedKey, sourceColumn.name)) {
                    return null;
                }
                List<ColumnRef> generatedRefs = columnRefs(generatedColumns.get(generatedKey), resolvingGeneratedColumns);
                resolvingGeneratedColumns.remove(generatedKey);
                if (generatedRefs == null) {
                    return null;
                }
                incomplete |= ColumnSources.isIncomplete(generatedRefs);
                refs.addAll(generatedRefs);
                continue;
            }
            TableRef table = defaultTable;
            if (sourceColumn.qualifier != null) {
                table = tableAliases.get(sourceColumn.qualifier.toLowerCase(java.util.Locale.ROOT));
            } else if (table == null && knownVisibleRelationSchemas()) {
                List<ColumnRef> schemaRefs = uniqueSchemaColumnRefs(sourceColumn.name);
                if (schemaRefs == null) {
                    return null;
                }
                incomplete |= ColumnSources.isIncomplete(schemaRefs);
                refs.addAll(schemaRefs);
                continue;
            } else if (table == null) {
                List<ColumnRef> hintedRefs = uniqueQualifiedColumnHint(sourceColumn.name);
                if (hintedRefs != null) {
                    refs.addAll(hintedRefs);
                    continue;
                }
                table = uniqueVisibleBaseTableForUnqualifiedColumn(sourceColumn);
            }
            if (table == null) {
                return null;
            }
            refs.add(new ColumnRef(table, sourceColumn.name));
        }
        return incomplete ? ColumnSources.incomplete(refs) : refs;
    }

    private SourceColumn scopedSourceColumn(SourceColumn sourceColumn) {
        if (sourceColumn.resolvedRef != null || sourceColumn.qualifier != null) {
            return sourceColumn;
        }
        List<String> parts = sourceColumn.path;
        for (int qualifierLength = parts.size() - 1; qualifierLength >= 1; qualifierLength--) {
            String qualifier = String.join(".", parts.subList(0, qualifierLength));
            String possibleQualifier = qualifier.toLowerCase(Locale.ROOT);
            if (tableAliases.containsKey(possibleQualifier) || derivedAliases.containsKey(possibleQualifier)
                    || unknownLateralViewAliases.contains(possibleQualifier)) {
                List<String> path = parts.subList(qualifierLength, parts.size());
                return new SourceColumn(null, qualifier, String.join(".", path), path);
            }
        }
        return sourceColumn;
    }

    private List<ColumnRef> derivedColumnRefs(SourceColumn sourceColumn) {
        String derivedName = null;
        if (sourceColumn.qualifier != null) {
            List<VisibleRelation> shared = repeatedDerivedQualifier(sourceColumn.qualifier);
            if (!shared.isEmpty()) {
                return resolveRepeatedDerivedColumn(shared, sourceColumn.name);
            }
            derivedName = derivedAliases.get(sourceColumn.qualifier.toLowerCase(java.util.Locale.ROOT));
        } else if (visibleRelationCount == 1 && derivedReferences.size() == 1) {
            derivedName = derivedReferences.iterator().next();
        }
        if (derivedName == null) {
            return uniqueVisibleDerivedColumnRefs(sourceColumn);
        }
        Map<String, List<ColumnRef>> columns = derivedColumnLineage.get(derivedName);
        if (columns == null) {
            return null;
        }
        List<ColumnRef> refs = caseInsensitiveColumnRefs(columns, sourceColumn.name);
        if (refs != null) {
            return wildcardExposesColumn(columns, sourceColumn.name)
                    ? ColumnSources.incomplete(Collections.emptyList()) : refs;
        }
        refs = nestedRootColumnRefs(columns, sourceColumn.name);
        if (refs != null) {
            return refs;
        }
        if (derivedStarExcludes(columns, sourceColumn.path)) {
            return ColumnSources.incomplete(Collections.emptyList());
        }
        List<ColumnRef> wildcard = columns.get("*");
        List<ColumnRef> wildcardRefs = retargetWildcardRefs(wildcard, sourceColumn.name);
        if (!wildcardRefs.isEmpty()) {
            return wildcardRefs;
        }
        return null;
    }

    private static List<ColumnRef> retargetWildcardRefs(List<ColumnRef> wildcard, String columnName) {
        List<ColumnRef> refs = new ArrayList<>();
        if (wildcard == null) {
            return refs;
        }
        for (ColumnRef ref : wildcard) {
            if (ref.getTable() != null) {
                refs.add(new ColumnRef(ref.getTable(), columnName));
            }
        }
        return ColumnSources.isIncomplete(wildcard) ? ColumnSources.incomplete(refs) : refs;
    }

    private List<VisibleRelation> repeatedDerivedQualifier(String qualifier) {
        if (visibleRelations.size() < 2) {
            return Collections.emptyList();
        }
        List<VisibleRelation> matches = new ArrayList<>(2);
        for (VisibleRelation relation : visibleRelations) {
            if (!qualifier.equalsIgnoreCase(relation.qualifier)) {
                continue;
            }
            if (relation.derivedName == null) {
                return Collections.emptyList();
            }
            matches.add(relation);
        }
        return matches.size() > 1 ? matches : Collections.emptyList();
    }

    private List<ColumnRef> resolveRepeatedDerivedColumn(List<VisibleRelation> relations, String name) {
        List<ColumnRef> match = null;
        List<ColumnRef> nestedMatch = null;
        boolean nestedAmbiguous = false;
        for (VisibleRelation relation : relations) {
            Map<String, List<ColumnRef>> columns = derivedColumnLineage.get(relation.derivedName);
            if (columns == null || columns.containsKey("*")) {
                return ColumnSources.incomplete(Collections.emptyList());
            }
            List<ColumnRef> refs = caseInsensitiveColumnRefs(columns, name);
            if (refs != null) {
                if (match != null) {
                    return ColumnSources.incomplete(Collections.emptyList());
                }
                match = refs;
                continue;
            }
            refs = nestedRootColumnRefs(columns, name);
            if (refs != null) {
                nestedAmbiguous |= nestedMatch != null;
                nestedMatch = refs;
            }
        }
        if (match != null) {
            return match;
        }
        return nestedMatch == null || nestedAmbiguous ? ColumnSources.incomplete(Collections.emptyList()) : nestedMatch;
    }

    private List<ColumnRef> uniqueVisibleDerivedColumnRefs(SourceColumn sourceColumn) {
        if (sourceColumn.qualifier != null || sourceColumn.name.contains(".")) {
            return null;
        }
        if (hasVisibleBaseTable()) {
            return null;
        }
        List<ColumnRef> matched = null;
        for (VisibleRelation relation : visibleRelations) {
            if (relation.derivedName == null) {
                continue;
            }
            Map<String, List<ColumnRef>> columns = derivedColumnLineage.get(relation.derivedName);
            if (columns == null) {
                return null;
            }
            List<ColumnRef> refs = caseInsensitiveColumnRefs(columns, sourceColumn.name);
            if (refs == null) {
                refs = nestedRootColumnRefs(columns, sourceColumn.name);
            }
            if (refs == null) {
                continue;
            }
            if (matched != null) {
                return null;
            }
            matched = refs;
        }
        if (matched != null) {
            for (VisibleRelation relation : visibleRelations) {
                Map<String, List<ColumnRef>> columns = derivedColumnLineage.get(relation.derivedName);
                if (wildcardExposesColumn(columns, sourceColumn.name)) {
                    return ColumnSources.incomplete(Collections.emptyList());
                }
            }
            return matched;
        }
        for (VisibleRelation relation : visibleRelations) {
            if (relation.derivedName == null) {
                continue;
            }
            Map<String, List<ColumnRef>> columns = derivedColumnLineage.get(relation.derivedName);
            if (columns == null) {
                return null;
            }
            if (derivedStarExcludes(columns, sourceColumn.path)) {
                continue;
            }
            List<ColumnRef> refs = retargetWildcardRefs(columns.get("*"), sourceColumn.name);
            if (refs.isEmpty()) {
                continue;
            }
            if (matched != null) {
                return null;
            }
            matched = refs;
        }
        return matched;
    }

    private boolean wildcardExposesColumn(Map<String, List<ColumnRef>> columns, String name) {
        if (columns == null || !columns.containsKey("*") || derivedStarExcludes(columns, name)
                || context == null || context.getTableColumns().isEmpty()) {
            return false;
        }
        List<ColumnLineage> positions = derivedOutputPositions.get(columns);
        if (positions == null) {
            return false;
        }
        for (ColumnLineage position : positions) {
            List<ColumnRef> sources = position.getSources();
            String expression = position.getExpression();
            if (!"*".equals(position.getTarget().getName()) || expression == null || !expression.trim().endsWith("*")
                    || sources.size() != 1 || ColumnSources.isIncomplete(sources)) {
                continue;
            }
            TableRef table = sources.get(0).getTable();
            if (hasTableSchema(table) && tableHasColumn(table, name)) {
                return true;
            }
        }
        return false;
    }

    private boolean hasVisibleBaseTable() {
        for (VisibleRelation relation : visibleRelations) {
            if (relation.table != null) {
                return true;
            }
        }
        return false;
    }

    private boolean knownVisibleRelationSchemas() {
        if (context == null || context.getTableColumns().isEmpty()) {
            return false;
        }
        for (VisibleRelation relation : visibleRelations) {
            if (relation.table != null) {
                if (!hasTableSchema(relation.table)) {
                    return false;
                }
                continue;
            }
            Map<String, List<ColumnRef>> columns = derivedColumnLineage.get(relation.derivedName);
            if (columns == null || columns.getOrDefault("*", Collections.emptyList()).stream()
                    .anyMatch(ref -> !hasTableSchema(ref.getTable()))) {
                return false;
            }
        }
        return true;
    }

    private boolean hasTableSchema(TableRef table) {
        return table != null && context != null && context.getTableColumns().containsKey(relationKey(table));
    }

    private boolean tableHasColumn(TableRef table, String name) {
        return context.getTableColumns().get(relationKey(table)).stream().anyMatch(name::equalsIgnoreCase);
    }

    private List<ColumnRef> uniqueSchemaColumnRefs(String name) {
        String root = sourceColumnRoot(name);
        List<ColumnRef> found = null;
        for (VisibleRelation relation : visibleRelations) {
            if (relation.table != null) {
                if (tableHasColumn(relation.table, name) || tableHasColumn(relation.table, root)) {
                    if (found != null) {
                        return null;
                    }
                    found = singletonColumnRef(relation.table, name);
                }
                continue;
            }
            Map<String, List<ColumnRef>> columns = derivedColumnLineage.get(relation.derivedName);
            List<ColumnRef> named = caseInsensitiveColumnRefs(columns, name);
            if (named == null) {
                named = nestedRootColumnRefs(columns, name);
            }
            if (named != null) {
                if (found != null) {
                    return null;
                }
                found = named;
            }
            if (derivedStarExcludes(columns, name)) {
                continue;
            }
            for (ColumnRef wildcard : columns.getOrDefault("*", Collections.emptyList())) {
                if (tableHasColumn(wildcard.getTable(), name) || tableHasColumn(wildcard.getTable(), root)) {
                    if (found != null) {
                        return null;
                    }
                    found = singletonColumnRef(wildcard.getTable(), name);
                }
            }
        }
        return found;
    }

    private TableRef uniqueVisibleBaseTableForUnqualifiedColumn(SourceColumn sourceColumn) {
        if (sourceColumn.qualifier != null) {
            return null;
        }
        String root = sourceColumnRoot(sourceColumn.name);
        TableRef matched = null;
        for (VisibleRelation relation : visibleRelations) {
            if (relation.table == null) {
                if (visibleDerivedRelationMayExposeColumn(relation.derivedName, sourceColumn.name)
                        || visibleDerivedRelationMayExposeColumn(relation.derivedName, root)) {
                    return null;
                }
                continue;
            }
            if (matched != null || (!root.equals(sourceColumn.name) && hasTableSchema(relation.table)
                    && !tableHasColumn(relation.table, root) && !tableHasColumn(relation.table, sourceColumn.name))) {
                return null;
            }
            matched = relation.table;
        }
        return matched;
    }

    private static String sourceColumnRoot(String name) {
        int separator = name.indexOf('.');
        return separator < 0 ? name : name.substring(0, separator);
    }

    private boolean isHiveGroupingId(SourceColumn source) {
        if (!groupingAnalytics || queryDepth > 1 || source.qualifier != null
                || !source.name.equalsIgnoreCase("grouping__id") || visibleRelationCount != visibleRelations.size()) {
            return false;
        }
        // Spark resolves an input column before falling back to the Hive-compatible literal function.
        for (VisibleRelation relation : visibleRelations) {
            if (relation.table == null) {
                if (visibleDerivedRelationMayExposeColumn(relation.derivedName, source.name)) {
                    return false;
                }
            } else if (!hasTableSchema(relation.table) || tableHasColumn(relation.table, source.name)) {
                return false;
            }
        }
        return true;
    }

    private boolean visibleDerivedRelationMayExposeColumn(String derivedName, String columnName) {
        Map<String, List<ColumnRef>> columns = derivedColumnLineage.get(derivedName);
        return columns == null || caseInsensitiveColumnRefs(columns, columnName) != null
                || (columns.containsKey("*") && !derivedStarExcludes(columns, columnName));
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

    private static List<ColumnRef> nestedRootColumnRefs(Map<String, List<ColumnRef>> columns, String columnName) {
        List<String> parts = splitIdentifier(columnName);
        if (parts.size() < 2) {
            return null;
        }
        for (int rootLength = parts.size() - 1; rootLength >= 1; rootLength--) {
            String root = String.join(".", parts.subList(0, rootLength));
            List<ColumnRef> refs = caseInsensitiveColumnRefs(columns, root);
            if (refs != null) {
                return refs;
            }
        }
        return null;
    }

    private String qualifiedGeneratedColumnKey(SourceColumn column) {
        if (column.qualifier == null) {
            return null;
        }
        String key = generatedColumnKey(column.qualifier + "." + column.name);
        return key != null && key.length() > column.qualifier.length() ? key : null;
    }

    private boolean mayMatchQualifiedInput(SourceColumn column) {
        String qualifier = column.qualifier.toLowerCase(Locale.ROOT);
        TableRef table = tableAliases.get(qualifier);
        if (table != null && (!hasTableSchema(table) || tableHasColumn(table, sourceColumnRoot(column.name)))) {
            return true;
        }
        String derived = derivedAliases.get(qualifier);
        if (derived == null) {
            return false;
        }
        Map<String, List<ColumnRef>> columns = derivedColumnLineage.get(derived);
        return columns == null || columns.containsKey("*");
    }

    private String generatedColumnKey(String name) {
        if (generatedColumns.isEmpty()) {
            return null;
        }
        String prefix = name;
        while (true) {
            if (generatedColumns.containsKey(prefix)) {
                return prefix;
            }
            for (String key : generatedColumns.keySet()) {
                if (key.equalsIgnoreCase(prefix)) {
                    return key;
                }
            }
            int separator = prefix.lastIndexOf('.');
            if (separator < 0) {
                return null;
            }
            prefix = prefix.substring(0, separator);
        }
    }

    private boolean isAmbiguousGeneratedRoot(String key, String path) {
        if (key.indexOf('.') >= 0 || key.equalsIgnoreCase(path)) {
            return false;
        }
        String suffix = "." + key.toLowerCase(Locale.ROOT);
        return generatedColumns.keySet().stream().filter(alias -> alias.toLowerCase(Locale.ROOT).endsWith(suffix))
                .limit(2).count() > 1;
    }

    private boolean isCteReference(TableRef table) {
        return table.getCatalog() == null
                && table.getSchema() == null
                && cteNames.contains(table.getName().toLowerCase(java.util.Locale.ROOT));
    }

    private static Projection projection(SqlBaseParser.NamedExpressionContext ctx) {
        return projection(ctx, -1);
    }

    private static Projection projection(SqlBaseParser.NamedExpressionContext ctx, int ordinal) {
        return projection(ctx, ordinal, false);
    }

    private static Projection projection(SqlBaseParser.NamedExpressionContext ctx, int ordinal, boolean allowExpressionTarget) {
        String expression = ctx.expression().getText();
        Projection star = starProjection(ctx.expression(), expression, ordinal);
        if (star != null) {
            return star;
        }
        List<SourceColumn> sourceColumns = containsSubquery(ctx.expression())
                ? sourceColumnsExcludingSubqueries(ctx.expression())
                : sourceColumns(ctx.expression());
        String inferredColumn = sourceColumns.size() == 1
                ? inferredSingleSourceTargetColumn(ctx.expression(), sourceColumns.get(0))
                : null;
        if (ctx.identifierList() != null) {
            return null;
        }
        if (sourceColumns.isEmpty() && ctx.name == null) {
            return new Projection(sourceColumns, expression, expression, ordinal);
        }
        if (!allowExpressionTarget && sourceColumns.size() > 1 && ctx.name == null) {
            return null;
        }
        String targetColumn = ctx.name == null ? inferredColumn : cleanIdentifier(ctx.name.getText());
        if (targetColumn == null) {
            if (!allowExpressionTarget) {
                return null;
            }
            targetColumn = expression;
        }
        return new Projection(sourceColumns, targetColumn, expression, ordinal);
    }

    private static List<Projection> multiAliasProjections(SqlBaseParser.NamedExpressionContext ctx) {
        return multiAliasProjections(ctx, -1);
    }

    private static List<Projection> multiAliasProjections(SqlBaseParser.NamedExpressionContext ctx, int ordinal) {
        List<Projection> projections = new ArrayList<>();
        List<String> aliases = identifierNames(ctx.identifierList());
        SqlBaseParser.FunctionCallContext function = directFunctionCall(ctx.expression());
        String expression = ctx.expression().getText();
        String functionName = function == null ? "" : function.functionName().getText().toLowerCase(Locale.ROOT);
        if ("stack".equals(cleanIdentifier(functionName))) {
            for (int i = 0; i < aliases.size(); i++) {
                List<SourceColumn> sources = new ArrayList<>();
                for (int argumentIndex = 1 + i;
                        argumentIndex < function.argument.size();
                        argumentIndex += aliases.size()) {
                    sources.addAll(sourceColumns(function.argument.get(argumentIndex)));
                }
                projections.add(new Projection(sources, aliases.get(i), expression, ordinal));
            }
            return projections;
        }
        List<SourceColumn> sourceColumns = sourceColumns(ctx.expression());
        boolean constantPosexplode = ("posexplode".equals(functionName) || "posexplode_outer".equals(functionName))
                && expression.equals(function.getText()) && function.argument.size() == 1
                && !containsSubquery(ctx.expression()) && (aliases.size() == 2 || aliases.size() == 3);
        if (aliases.isEmpty() || (sourceColumns.isEmpty() && !constantPosexplode)) {
            return projections;
        }
        for (String alias : aliases) {
            projections.add(new Projection(sourceColumns, alias, expression, ordinal));
        }
        return projections;
    }

    private static SqlBaseParser.FunctionCallContext directFunctionCall(ParseTree tree) {
        List<SqlBaseParser.FunctionCallContext> functions = new ArrayList<>();
        collectFunctionCalls(tree, functions);
        return functions.size() == 1 ? functions.get(0) : null;
    }

    private static void collectFunctionCalls(
            ParseTree tree,
            List<SqlBaseParser.FunctionCallContext> functions) {
        if (tree instanceof SqlBaseParser.FunctionCallContext) {
            functions.add((SqlBaseParser.FunctionCallContext) tree);
            return;
        }
        for (int i = 0; i < tree.getChildCount(); i++) {
            collectFunctionCalls(tree.getChild(i), functions);
        }
    }

    private static Projection starProjection(SqlBaseParser.ExpressionContext ctx, String expression) {
        return starProjection(ctx, expression, -1);
    }

    private static Projection starProjection(SqlBaseParser.ExpressionContext ctx, String expression, int ordinal) {
        if (!isTopLevelStarExpression(expression)) {
            return null;
        }
        SqlBaseParser.StarContext star = starContext(ctx);
        if (star == null) {
            return null;
        }
        String qualifier = star.qualifiedName() == null ? null : cleanIdentifier(star.qualifiedName().getText());
        Set<String> excluded = new LinkedHashSet<>();
        Set<List<String>> nested = new LinkedHashSet<>();
        if (star.exceptClause() != null) {
            for (SqlBaseParser.MultipartIdentifierContext name : star.exceptClause().exceptCols.multipartIdentifier()) {
                List<String> path = name.parts.stream()
                        .map(part -> cleanIdentifier(part.getText()).toLowerCase(Locale.ROOT))
                        .collect(java.util.stream.Collectors.toList());
                if (path.size() == 1) {
                    excluded.add(path.get(0));
                } else {
                    nested.add(path);
                }
            }
        }
        return Projection.star(qualifier, expression, ordinal, excluded, nested);
    }

    private static boolean isTopLevelStarExpression(String expression) {
        expression = expression.toUpperCase(Locale.ROOT);
        return "*".equals(expression)
                || expression.matches("(?s).+\\.\\*")
                || expression.startsWith("*EXCEPT(")
                || expression.matches("(?s).+\\.\\*EXCEPT\\(.+\\)");
    }

    private static SqlBaseParser.StarContext starContext(ParseTree tree) {
        if (tree instanceof SqlBaseParser.StarContext) {
            return (SqlBaseParser.StarContext) tree;
        }
        for (int i = 0; i < tree.getChildCount(); i++) {
            SqlBaseParser.StarContext star = starContext(tree.getChild(i));
            if (star != null) {
                return star;
            }
        }
        return null;
    }

    private static Projection projection(SqlBaseParser.ExpressionContext ctx) {
        String expression = ctx.getText();
        List<SourceColumn> sourceColumns = sourceColumns(ctx);
        String targetColumn = sourceColumns.size() == 1
                ? inferredSingleSourceTargetColumn(ctx, sourceColumns.get(0))
                : null;
        if (targetColumn == null) {
            return null;
        }
        return new Projection(sourceColumns, targetColumn, expression, -1);
    }

    private static String inferredSingleSourceTargetColumn(SqlBaseParser.ExpressionContext tree, SourceColumn column) {
        String expression = tree.getText();
        if (isDirectColumnExpression(expression, column)
                || (expression.startsWith("(") && isParenthesizedColumn(tree, column))) {
            return unqualifiedColumnName(column.name);
        }
        if (isAggregateLikeExpression(expression)) {
            return expression;
        }
        if (!isCastLikeExpression(expression)) {
            return null;
        }
        String sourceName = unqualifiedColumnName(column.name);
        if (sourceName == null || sourceName.isEmpty()) {
            return null;
        }
        return sourceName;
    }

    private static boolean isParenthesizedColumn(ParseTree tree, SourceColumn column) {
        while (!(tree instanceof SqlBaseParser.ColumnReferenceContext
                || tree instanceof SqlBaseParser.DereferenceContext)) {
            if (tree instanceof SqlBaseParser.ParenthesizedExpressionContext) {
                tree = ((SqlBaseParser.ParenthesizedExpressionContext) tree).expression();
            } else if (tree.getChildCount() == 1) {
                tree = tree.getChild(0);
            } else {
                return false;
            }
        }
        return isDirectColumnExpression(tree.getText(), column);
    }

    private static boolean isDirectColumnExpression(String expression, SourceColumn column) {
        String cleanExpression = normalizedIdentifierExpression(expression);
        String sourceName = normalizedIdentifierExpression(column.name);
        return cleanExpression.equals(sourceName) || cleanExpression.endsWith("." + sourceName);
    }

    private static String normalizedIdentifierExpression(String expression) {
        return String.join(".", splitIdentifier(expression));
    }

    private static boolean isAggregateLikeExpression(String expression) {
        String lower = expression.toLowerCase(java.util.Locale.ROOT);
        return lower.matches("(?s).*\\b(avg|collect_list|collect_set|corr|count|first|first_value|last|last_value|max|mean|min|"
                + "percentile|percentile_approx|std|stddev|stddev_pop|stddev_samp|sum|var_pop|var_samp|variance)\\s*\\(.*");
    }

    private static boolean isCastLikeExpression(String expression) {
        String lower = expression.toLowerCase(java.util.Locale.ROOT);
        return lower.startsWith("cast(") || lower.startsWith("try_cast(");
    }

    private static String unqualifiedColumnName(String raw) {
        List<String> parts = splitIdentifier(raw);
        return parts.isEmpty() ? raw : parts.get(parts.size() - 1);
    }

    private static List<SourceColumn> sourceColumns(ParseTree tree) {
        Set<SourceColumn> columns = new LinkedHashSet<>();
        collectSourceColumns(tree, columns, true, new LinkedHashSet<String>());
        return new ArrayList<>(columns);
    }

    private static List<SourceColumn> sourceColumnsExcludingSubqueries(ParseTree tree) {
        Set<SourceColumn> columns = new LinkedHashSet<>();
        collectSourceColumns(tree, columns, false, new LinkedHashSet<String>());
        return new ArrayList<>(columns);
    }

    private static void collectSourceColumns(ParseTree tree,
                                             Set<SourceColumn> columns,
                                             boolean includeSubqueries,
                                             Set<String> lambdaParameters) {
        if (!includeSubqueries && tree instanceof SqlBaseParser.QueryContext) {
            return;
        }
        if (tree instanceof SqlBaseParser.LambdaContext) {
            SqlBaseParser.LambdaContext lambda = (SqlBaseParser.LambdaContext) tree;
            Set<String> scopedParameters = new LinkedHashSet<>(lambdaParameters);
            for (SqlBaseParser.IdentifierContext identifier : lambda.identifier()) {
                scopedParameters.add(cleanIdentifier(identifier.getText()).toLowerCase(java.util.Locale.ROOT));
            }
            collectSourceColumns(lambda.expression(), columns, includeSubqueries, scopedParameters);
            return;
        }
        if (tree instanceof SqlBaseParser.ColumnReferenceContext) {
            String column = cleanIdentifier(tree.getText());
            if (!lambdaParameters.contains(column.toLowerCase(java.util.Locale.ROOT))) {
                columns.add(new SourceColumn(null, null, column, Collections.singletonList(column)));
            }
            return;
        }
        if (tree instanceof SqlBaseParser.DereferenceContext) {
            SqlBaseParser.DereferenceContext dereference = (SqlBaseParser.DereferenceContext) tree;
            ParseTree base = dereference.base;
            while (base instanceof SqlBaseParser.DereferenceContext) {
                base = ((SqlBaseParser.DereferenceContext) base).base;
            }
            if (!(base instanceof SqlBaseParser.ColumnReferenceContext)) {
                collectSourceColumns(base, columns, includeSubqueries, lambdaParameters);
                return;
            }
            List<String> parts = splitIdentifier(dereference.getText());
            if (!parts.isEmpty() && !lambdaParameters.contains(parts.get(0).toLowerCase(java.util.Locale.ROOT))) {
                columns.add(new SourceColumn(null, null, String.join(".", parts), parts));
            }
            return;
        }
        for (int i = 0; i < tree.getChildCount(); i++) {
            collectSourceColumns(tree.getChild(i), columns, includeSubqueries, lambdaParameters);
        }
    }

    private TableRef tableRef(String raw) {
        return qualifyTable(rawTableRef(raw));
    }

    private TableRef qualifyTable(TableRef table) {
        if (context == null || table.getCatalog() != null || "global_temp".equalsIgnoreCase(table.getSchema())) {
            return table;
        }
        String catalog = context.getDefaultCatalog();
        String schema = table.getSchema() == null ? context.getDefaultSchema() : table.getSchema();
        if (catalog != null && catalog.equals(table.getSchema())) {
            schema = null;
        }
        return new TableRef(catalog, schema, table.getName());
    }

    private static TableRef temporaryViewRef(String raw, boolean global) {
        TableRef table = rawTableRef(raw);
        if (global && table.getCatalog() == null && table.getSchema() == null) {
            return new TableRef(null, "global_temp", table.getName());
        }
        return table;
    }

    private static TableRef rawTableRef(String raw) {
        List<String> partsList = splitIdentifier(raw);
        String[] parts = partsList.toArray(new String[0]);
        if (parts.length >= 3) {
            return new TableRef(parts[parts.length - 3], parts[parts.length - 2], parts[parts.length - 1]);
        }
        if (parts.length == 2) {
            return new TableRef(null, parts[0], parts[1]);
        }
        return new TableRef(null, null, parts[0]);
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
        return String.join(".", parts).toLowerCase(java.util.Locale.ROOT);
    }

    static List<String> splitIdentifier(String raw) {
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

    private static String tableAlias(SqlBaseParser.TableAliasContext ctx) {
        if (ctx == null || ctx.strictIdentifier() == null) {
            return null;
        }
        return cleanIdentifier(ctx.strictIdentifier().getText());
    }

    private static String cleanIdentifier(String text) {
        String value = text.trim();
        if (value.length() >= 2 && value.startsWith("`") && value.endsWith("`")) {
            return value.substring(1, value.length() - 1).replace("``", "`");
        }
        return value;
    }

    static class Projection {
        final List<SourceColumn> sourceColumns;
        final String targetColumn;
        final String expression;
        final boolean star;
        final String starQualifier;
        final int ordinal;
        final Set<String> excludedStarColumns;
        final boolean hasNestedStarExclusion;
        final Set<List<String>> excludedNestedStarPaths;
        boolean incompleteExpression;

        Projection(List<SourceColumn> sourceColumns, String targetColumn, String expression) {
            this(sourceColumns, targetColumn, expression, -1);
        }

        Projection(List<SourceColumn> sourceColumns, String targetColumn, String expression, int ordinal) {
            this(sourceColumns, targetColumn, expression, false, null, ordinal, Collections.emptySet(), Collections.emptySet());
        }

        private Projection(List<SourceColumn> sourceColumns,
                           String targetColumn,
                           String expression,
                           boolean star,
                           String starQualifier,
                           int ordinal,
                           Set<String> excludedStarColumns,
                           Set<List<String>> excludedNestedStarPaths) {
            this.sourceColumns = sourceColumns;
            this.targetColumn = targetColumn;
            this.expression = expression;
            this.star = star;
            this.starQualifier = starQualifier;
            this.ordinal = ordinal;
            this.excludedStarColumns = excludedStarColumns;
            this.excludedNestedStarPaths = excludedNestedStarPaths;
            this.hasNestedStarExclusion = !excludedNestedStarPaths.isEmpty();
        }

        static Projection star(String qualifier, String expression) {
            return star(qualifier, expression, -1);
        }

        static Projection star(String qualifier, String expression, int ordinal) {
            return star(qualifier, expression, ordinal, Collections.emptySet(), Collections.emptySet());
        }

        static Projection star(String qualifier, String expression, int ordinal, Set<String> excludedColumns,
                               Set<List<String>> excludedNestedStarPaths) {
            return new Projection(Collections.emptyList(), "*", expression, true, qualifier, ordinal,
                    excludedColumns, excludedNestedStarPaths);
        }
    }

    static class SourceColumn {
        final ColumnRef resolvedRef;
        final String qualifier;
        final String name;
        final List<String> path;

        SourceColumn(String qualifier, String name) {
            this(null, qualifier, name, splitIdentifier(name));
        }

        private SourceColumn(ColumnRef resolvedRef, String qualifier, String name, List<String> path) {
            this.resolvedRef = resolvedRef;
            this.qualifier = qualifier;
            this.name = name;
            this.path = path;
        }

        static SourceColumn resolved(ColumnRef ref) {
            return new SourceColumn(ref, null, ref.getName(), Collections.singletonList(ref.getName()));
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
                    && java.util.Objects.equals(name, that.name)
                    && path.equals(that.path);
        }

        @Override
        public int hashCode() {
            return java.util.Objects.hash(resolvedRef, qualifier, name, path);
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

    private final class JoinOutputScope {
        private final Map<String, TableRef> tables = new LinkedHashMap<>(tableAliases);
        private final Map<String, String> aliases = new LinkedHashMap<>(derivedAliases);
        private final Set<String> references = new LinkedHashSet<>(derivedReferences);
        private final Map<String, List<SourceColumn>> generated = new LinkedHashMap<>(generatedColumns);
        private final Set<String> unknownLateralAliases = new LinkedHashSet<>(unknownLateralViewAliases);
        private final List<LateralViewOutput> lateralOutputs = new ArrayList<>(lateralViewOutputs);
        private final Map<String, List<ColumnLineage>> structs = new LinkedHashMap<>(lateralStructFields);
        private final Map<String, List<ColumnRef>> hints = new LinkedHashMap<>();
        private final List<VisibleRelation> relations = new ArrayList<>(visibleRelations);
        private final TableRef firstTable = firstVisibleInputTable;
        private final int relationCount = visibleRelationCount;

        private JoinOutputScope() {
            qualifiedColumnHints.forEach((name, sources) -> hints.put(name, new ArrayList<>(sources)));
        }

        private void restore() {
            tableAliases.clear();
            tableAliases.putAll(tables);
            derivedAliases.clear();
            derivedAliases.putAll(aliases);
            derivedReferences.clear();
            derivedReferences.addAll(references);
            generatedColumns.clear();
            generatedColumns.putAll(generated);
            unknownLateralViewAliases.clear();
            unknownLateralViewAliases.addAll(unknownLateralAliases);
            lateralViewOutputs.clear();
            lateralViewOutputs.addAll(lateralOutputs);
            lateralStructFields.clear();
            lateralStructFields.putAll(structs);
            qualifiedColumnHints.clear();
            qualifiedColumnHints.putAll(hints);
            visibleRelations.clear();
            visibleRelations.addAll(relations);
            firstVisibleInputTable = firstTable;
            visibleRelationCount = relationCount;
        }
    }

    private static class VisibleRelation {
        final TableRef table;
        final String derivedName;
        final String qualifier;

        private VisibleRelation(TableRef table, String derivedName, String qualifier) {
            this.table = table;
            this.derivedName = derivedName;
            this.qualifier = qualifier;
        }

        static VisibleRelation table(TableRef table, String alias) {
            return new VisibleRelation(table, null, alias == null ? table.getName() : alias);
        }

        static VisibleRelation derived(String derivedName) {
            return derived(derivedName, null);
        }

        static VisibleRelation derived(String derivedName, String alias) {
            return new VisibleRelation(null, derivedName, alias == null ? derivedName : alias);
        }
    }

    private static class LateralViewOutput {
        private final String name;
        private final List<SourceColumn> sources;

        private LateralViewOutput(String name, List<SourceColumn> sources) {
            this.name = name;
            this.sources = sources;
        }
    }

    private static final class TemporaryViewLineage extends LineageResult {
        private final Set<List<String>> starExclusions;

        private TemporaryViewLineage(Set<List<String>> starExclusions) {
            this.starExclusions = Collections.unmodifiableSet(new LinkedHashSet<>(starExclusions));
        }
    }

    private static class StarSource {
        final TableRef table;
        final Map<String, List<ColumnRef>> columns;

        private StarSource(TableRef table, Map<String, List<ColumnRef>> columns) {
            this.table = table;
            this.columns = columns;
        }

        static StarSource table(TableRef table) {
            return new StarSource(table, null);
        }

        static StarSource derived(Map<String, List<ColumnRef>> columns) {
            return new StarSource(null, columns);
        }

    }

}
