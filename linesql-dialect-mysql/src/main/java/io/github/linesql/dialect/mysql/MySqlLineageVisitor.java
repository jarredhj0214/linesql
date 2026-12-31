package io.github.linesql.dialect.mysql;

import io.github.linesql.core.model.ColumnLineage;
import io.github.linesql.core.model.ColumnRef;
import io.github.linesql.core.model.ColumnSourceStatus;
import io.github.linesql.core.model.ColumnSources;
import io.github.linesql.core.model.ColumnUsageType;
import io.github.linesql.core.model.Diagnostic;
import io.github.linesql.core.model.LineageResult;
import io.github.linesql.core.model.ParseContext;
import io.github.linesql.core.model.StatementType;
import io.github.linesql.core.model.TableRef;
import io.github.linesql.core.util.LineageModelUtils;
import io.github.linesql.dialect.mysql.antlr.MySqlParser;
import io.github.linesql.dialect.mysql.antlr.MySqlParserBaseVisitor;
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

class MySqlLineageVisitor extends MySqlParserBaseVisitor<Void> {
    private boolean preserveDerivedPositions;
    private boolean insideSetBranch;
    private final LineageResult result;
    private final Set<ParseTree> incompleteScalarExpressions = new LinkedHashSet<>();
    private final List<SourceColumn> referenceCandidates = new ArrayList<>();
    private final List<String> outputColumnNames = new ArrayList<>();
    private final Set<TableRef> inputTables = new LinkedHashSet<>();
    private final Set<TableRef> outputTables = new LinkedHashSet<>();
    private final Map<String, TableRef> tableAliases = new LinkedHashMap<>();
    private final Set<String> cteNames = new LinkedHashSet<>();
    private final Map<String, Map<String, List<ColumnRef>>> derivedColumnLineage = new LinkedHashMap<>();
    private final Set<String> knownDerivedSchemas = new LinkedHashSet<>();
    private final Map<String, String> derivedAliases = new LinkedHashMap<>();
    private final Set<String> derivedReferences = new LinkedHashSet<>();
    private final Set<String> insertRowAliases = new LinkedHashSet<>();
    private final Map<String, Map<String, String>> insertRowAliasColumns = new LinkedHashMap<>();
    private final Map<String, MySqlParser.WindowSpecContext> namedWindows = new LinkedHashMap<>();
    private final List<Projection> projections = new ArrayList<>();
    private final List<String> insertTargetColumns = new ArrayList<>();
    private final List<VisibleRelation> visibleRelations = new ArrayList<>();
    private final List<PendingColumnUsage> pendingColumnUsages = new ArrayList<>();
    private final Map<MySqlParser.RelationContext, Map<String, List<ColumnRef>>> relationJoinKeys =
            new IdentityHashMap<>();
    private Map<String, List<ColumnRef>> usingJoinKeys = Collections.emptyMap();
    private TableRef currentDmlTarget;
    private int visibleRelationCount;
    private boolean suppressColumnLineage;
    private MySqlParser.SelectClauseContext positionalOutputSelect;
    private MySqlParser.SelectClauseContext positionalWriteSelect;
    private Map<MySqlParser.QueryContext, LineageResult> projectionSubqueries;
    private final Set<String> routineParameters;
    private ParseContext context;

    MySqlLineageVisitor(LineageResult result) {
        this(result, Collections.emptySet());
    }

    private MySqlLineageVisitor(LineageResult result, Set<String> routineParameters) {
        this.result = result;
        this.routineParameters = routineParameters;
    }

    void setContext(ParseContext context) {
        this.context = context;
    }

    @Override
    public Void visitStatementDefault(MySqlParser.StatementDefaultContext ctx) {
        result.setStatementType(StatementType.SELECT);
        return visitChildren(ctx);
    }

    @Override
    public Void visitTableStmt(MySqlParser.TableStmtContext ctx) {
        result.setStatementType(StatementType.SELECT);
        return visitChildren(ctx);
    }

    @Override
    public Void visitTableStatement(MySqlParser.TableStatementContext ctx) {
        inputTables.add(tableRef(ctx.multipartIdentifier()));
        result.setInputTables(new ArrayList<>(inputTables));
        return visit(ctx.queryOrganization());
    }

    @Override
    public Void visitTableQueryPrimary(MySqlParser.TableQueryPrimaryContext ctx) {
        addReadRelation(rawTableRef(ctx.multipartIdentifier()), null);
        Map<String, List<ColumnRef>> columns = knownWildcardColumns(new SourceColumn(null, "*"));
        if (columns == null) {
            projections.add(starProjection(null, "*", 0));
        } else {
            int ordinal = 0;
            for (String name : columns.keySet()) {
                projections.add(new Projection(Collections.singletonList(new SourceColumn(null, name)),
                        name, name, null, ordinal++));
            }
        }
        refreshColumnLineage();
        return null;
    }

    @Override
    public Void visitValuesPrimary(MySqlParser.ValuesPrimaryContext ctx) {
        List<Set<SourceColumn>> sourcesByPosition = new ArrayList<>();
        for (MySqlParser.ValuesClauseContext row : ctx.valueTable().valuesClause()) {
            if (row.expressionList() == null) {
                continue;
            }
            List<MySqlParser.ExpressionContext> expressions = row.expressionList().expression();
            for (int i = 0; i < expressions.size(); i++) {
                if (i == sourcesByPosition.size()) {
                    sourcesByPosition.add(new LinkedHashSet<>());
                }
                collectSubqueryInputs(expressions.get(i));
                sourcesByPosition.get(i).addAll(sourceColumns(expressions.get(i)));
            }
        }
        for (int i = 0; i < sourcesByPosition.size(); i++) {
            projections.add(new Projection(new ArrayList<>(sourcesByPosition.get(i)),
                    "column_" + i, null, null, i));
        }
        refreshColumnLineage();
        return null;
    }

    @Override
    public Void visitHandlerStmt(MySqlParser.HandlerStmtContext ctx) {
        return visitChildren(ctx);
    }

    @Override
    public Void visitHandlerOpenStatement(MySqlParser.HandlerOpenStatementContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        if (context != null) {
            TableRef table = tableRef(ctx.multipartIdentifier());
            String name = ctx.strictIdentifier() == null ? table.getName() : cleanIdentifier(ctx.strictIdentifier().getText());
            Map<String, TableRef> handlers = context.getMySqlOpenHandlers();
            if (handlers.get(name) != null) {
                result.getDiagnostics().add(Diagnostic.error("MYSQL_HANDLER_ALREADY_OPEN",
                        "The HANDLER name is already bound to an open table in this SQL session."));
            } else {
                handlers.put(name, table);
            }
        }
        return null;
    }

    @Override
    public Void visitHandlerCloseStatement(MySqlParser.HandlerCloseStatementContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        if (context != null) {
            Map<String, TableRef> handlers = context.getMySqlOpenHandlers();
            String name = handlerName(ctx.multipartIdentifier());
            if (handlers.containsKey(name)) {
                handlers.put(name, null);
            }
        }
        return null;
    }

    @Override
    public Void visitHandlerReadStatement(MySqlParser.HandlerReadStatementContext ctx) {
        result.setStatementType(StatementType.SELECT);
        TableRef table = tableRef(ctx.multipartIdentifier());
        if (context != null) {
            Map<String, TableRef> handlers = context.getMySqlOpenHandlers();
            String name = handlerName(ctx.multipartIdentifier());
            if (handlers.containsKey(name)) {
                TableRef opened = handlers.get(name);
                if (opened == null) {
                    result.getDiagnostics().add(Diagnostic.error("MYSQL_HANDLER_CLOSED",
                            "The HANDLER was closed earlier in this SQL session."));
                    return null;
                }
                table = new TableRef(opened.getCatalog(), opened.getSchema(), opened.getName());
            }
        }
        inputTables.add(table);
        result.setInputTables(new ArrayList<>(inputTables));
        if (ctx.handlerReadTail().whereClause() != null) {
            addColumnUsages(ColumnUsageType.WHERE, sourceColumns(ctx.handlerReadTail().whereClause().expression()));
        }
        return null;
    }

    private static String handlerName(MySqlParser.MultipartIdentifierContext name) {
        // Separate identifier components from dots inside a quoted table or alias name.
        return String.join("\0", identifierParts(name));
    }

    @Override
    public Void visitInsertStmt(MySqlParser.InsertStmtContext ctx) {
        result.setStatementType(StatementType.INSERT);
        return visitChildren(ctx);
    }

    @Override
    public Void visitInsertStatement(MySqlParser.InsertStatementContext ctx) {
        if (ctx.ctes() != null) {
            visit(ctx.ctes());
        }
        TableRef target = tableRef(ctx.multipartIdentifier());
        outputTables.add(target);
        if (ctx.columnList != null) {
            for (MySqlParser.IdentifierContext id : ctx.columnList.identifier()) {
                insertTargetColumns.add(cleanIdentifier(id));
            }
        } else if (ctx.assignmentList() != null) {
            for (MySqlParser.AssignmentContext assignment : ctx.assignmentList().assignment()) {
                List<String> parts = identifierParts(assignment.multipartIdentifier());
                if (!parts.isEmpty()) {
                    insertTargetColumns.add(parts.get(parts.size() - 1));
                }
            }
        }
        registerInsertRowAlias(ctx.insertRowAlias());
        if (ctx.query() != null) {
            visitWriteQuery(ctx.query(), target);
        } else if (ctx.tableStatement() != null) {
            visit(ctx.tableStatement());
            result.setStatementType(StatementType.INSERT);
        } else if (ctx.assignmentList() != null) {
            collectSubqueryInputs(ctx.assignmentList());
            result.setColumnLineage(readAssignments(ctx.assignmentList(), target));
        } else if (ctx.VALUES() != null || ctx.VALUE() != null) {
            result.setColumnLineage(readInsertedValueColumns(ctx.valuesClause(), target));
        } else {
            suppressColumnLineage = true;
        }
        if (ctx.onDuplicateKeyUpdate() != null) {
            appendDuplicateKeyLineage(ctx.onDuplicateKeyUpdate().assignmentList(), target);
        }
        result.setInputTables(new ArrayList<>(inputTables));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    private void appendDuplicateKeyLineage(MySqlParser.AssignmentListContext assignments, TableRef target) {
        TableRef previousDmlTarget = currentDmlTarget;
        currentDmlTarget = target;
        String targetQualifier = target.getName().toLowerCase(Locale.ROOT);
        TableRef existingAlias = tableAliases.putIfAbsent(targetQualifier, target);
        String qualifiedTarget = schemaTableKey(target);
        TableRef existingQualified = qualifiedTarget == null ? null : tableAliases.putIfAbsent(qualifiedTarget, target);
        try {
            List<ColumnLineage> lineages = new ArrayList<>(result.getColumnLineage());
            lineages.addAll(readDuplicateKeyAssignments(assignments, target, insertedSourcesByColumn(lineages)));
            result.setColumnLineage(lineages);
            projections.clear();
        } finally {
            currentDmlTarget = previousDmlTarget;
            if (existingAlias == null) {
                tableAliases.remove(targetQualifier, target);
            }
            if (qualifiedTarget != null && existingQualified == null) {
                tableAliases.remove(qualifiedTarget, target);
            }
        }
    }

    private void registerInsertRowAlias(MySqlParser.InsertRowAliasContext ctx) {
        if (ctx == null) {
            return;
        }
        String alias = cleanIdentifier(ctx.identifier()).toLowerCase(Locale.ROOT);
        insertRowAliases.add(alias);
        Map<String, String> aliasColumns = new LinkedHashMap<>();
        if (ctx.identifierList() != null) {
            List<MySqlParser.IdentifierContext> identifiers = ctx.identifierList().identifier();
            for (int i = 0; i < identifiers.size() && i < insertTargetColumns.size(); i++) {
                aliasColumns.put(cleanIdentifier(identifiers.get(i)).toLowerCase(Locale.ROOT), insertTargetColumns.get(i));
            }
        } else {
            for (String targetColumn : insertTargetColumns) {
                aliasColumns.put(targetColumn.toLowerCase(Locale.ROOT), targetColumn);
            }
        }
        insertRowAliasColumns.put(alias, aliasColumns);
    }

    @Override
    public Void visitReplaceStmt(MySqlParser.ReplaceStmtContext ctx) {
        result.setStatementType(StatementType.INSERT);
        return visitChildren(ctx);
    }

    @Override
    public Void visitReplaceStatement(MySqlParser.ReplaceStatementContext ctx) {
        if (ctx.ctes() != null) {
            visit(ctx.ctes());
        }
        TableRef target = tableRef(ctx.multipartIdentifier());
        outputTables.add(target);
        if (ctx.columnList != null) {
            for (MySqlParser.IdentifierContext id : ctx.columnList.identifier()) {
                insertTargetColumns.add(cleanIdentifier(id));
            }
        }
        if (ctx.query() != null) {
            visitWriteQuery(ctx.query(), target);
        } else if (ctx.assignmentList() != null) {
            collectSubqueryInputs(ctx.assignmentList());
            result.setColumnLineage(readAssignments(ctx.assignmentList(), target));
        } else if (ctx.VALUES() != null || ctx.VALUE() != null) {
            result.setColumnLineage(readInsertedValueColumns(ctx.valuesClause(), target));
        } else {
            suppressColumnLineage = true;
        }
        result.setInputTables(new ArrayList<>(inputTables));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitLoadDataStmt(MySqlParser.LoadDataStmtContext ctx) {
        result.setStatementType(StatementType.LOAD_DATA);
        return visitChildren(ctx);
    }

    @Override
    public Void visitLoadXmlStmt(MySqlParser.LoadXmlStmtContext ctx) {
        result.setStatementType(StatementType.LOAD_DATA);
        return visitChildren(ctx);
    }

    @Override
    public Void visitLoadDataStatement(MySqlParser.LoadDataStatementContext ctx) {
        TableRef target = tableRef(ctx.multipartIdentifier());
        outputTables.add(target);
        List<ColumnLineage> lineages = new ArrayList<>();
        for (MySqlParser.LoadDataOptionContext option : ctx.loadDataOption()) {
            if (option.loadColumnList() != null) {
                lineages.addAll(readLoadDataColumns(option.loadColumnList(), target));
            }
            if (option.assignmentList() != null) {
                collectSubqueryInputs(option.assignmentList());
                lineages.addAll(readAssignments(option.assignmentList(), target));
            }
        }
        result.setColumnLineage(lineages);
        result.setInputTables(new ArrayList<>(inputTables));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitLoadXmlStatement(MySqlParser.LoadXmlStatementContext ctx) {
        TableRef target = tableRef(ctx.multipartIdentifier());
        outputTables.add(target);
        List<ColumnLineage> lineages = new ArrayList<>();
        for (MySqlParser.LoadXmlOptionContext option : ctx.loadXmlOption()) {
            if (option.loadColumnList() != null) {
                lineages.addAll(readLoadDataColumns(option.loadColumnList(), target));
            }
            if (option.assignmentList() != null) {
                collectSubqueryInputs(option.assignmentList());
                lineages.addAll(readAssignments(option.assignmentList(), target));
            }
        }
        result.setColumnLineage(lineages);
        result.setInputTables(new ArrayList<>(inputTables));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    private List<ColumnLineage> readLoadDataColumns(MySqlParser.LoadColumnListContext ctx, TableRef target) {
        List<ColumnLineage> lineages = new ArrayList<>();
        for (MySqlParser.LoadColumnRefContext columnRef : ctx.loadColumnRef()) {
            if (columnRef.identifier() == null) {
                continue;
            }
            String columnName = cleanIdentifier(columnRef.identifier());
            lineages.add(LineageModelUtils.columnLineage(
                    target,
                    columnName,
                    new ArrayList<ColumnRef>(),
                    null));
        }
        return lineages;
    }

    private List<ColumnLineage> readInsertedValueColumns(List<MySqlParser.ValuesClauseContext> rows, TableRef target) {
        List<ColumnLineage> lineages = new ArrayList<>();
        List<List<ColumnRef>> sourcesByPosition = new ArrayList<>();
        for (int i = 0; i < insertTargetColumns.size(); i++) {
            sourcesByPosition.add(new ArrayList<ColumnRef>());
        }
        for (MySqlParser.ValuesClauseContext row : rows) {
            collectSubqueryInputs(row);
            if (row.expressionList() == null) {
                continue;
            }
            List<MySqlParser.ExpressionContext> expressions = row.expressionList().expression();
            for (int i = 0; i < expressions.size() && i < sourcesByPosition.size(); i++) {
                List<ColumnRef> sources = resolveSources(sourceColumns(expressions.get(i)));
                if (sources != null) {
                    sourcesByPosition.get(i).addAll(sources);
                }
            }
        }
        for (int i = 0; i < insertTargetColumns.size(); i++) {
            lineages.add(LineageModelUtils.columnLineage(
                    target,
                    insertTargetColumns.get(i),
                    deduplicateColumns(sourcesByPosition.get(i)),
                    null));
        }
        return lineages;
    }

    @Override
    public Void visitUpdateStmt(MySqlParser.UpdateStmtContext ctx) {
        result.setStatementType(StatementType.UPDATE);
        return visitChildren(ctx);
    }

    @Override
    public Void visitUpdateStatement(MySqlParser.UpdateStatementContext ctx) {
        if (ctx.ctes() != null) {
            visit(ctx.ctes());
        }
        visit(ctx.relationList());
        TableRef defaultTarget = firstTableInRelationList(ctx.relationList());
        if (defaultTarget != null) {
            outputTables.add(defaultTarget);
        }
        addAssignmentTargetTables(ctx.assignmentList());
        currentDmlTarget = firstOutputTable();
        if (ctx.whereClause() != null) {
            addColumnUsages(ColumnUsageType.WHERE, sourceColumns(ctx.whereClause().expression()));
            collectSubqueryInputs(ctx.whereClause());
        }
        collectDmlOrganization(ctx.dmlOrganization());
        collectSubqueryInputs(ctx.assignmentList());
        List<ColumnLineage> assignments = readAssignments(ctx.assignmentList(), firstOutputTable());
        result.setColumnLineage(assignments);
        result.setInputTables(new ArrayList<>(inputTables));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    private TableRef firstTableInRelationList(MySqlParser.RelationListContext ctx) {
        if (ctx == null || ctx.relation().isEmpty()) {
            return null;
        }
        MySqlParser.RelationPrimaryContext primary = ctx.relation(0).relationPrimary();
        if (!(primary instanceof MySqlParser.TableNameContext)) {
            return null;
        }
        TableRef table = tableRef(((MySqlParser.TableNameContext) primary).multipartIdentifier());
        return isCteReference(table) ? null : table;
    }

    private void addAssignmentTargetTables(MySqlParser.AssignmentListContext ctx) {
        for (MySqlParser.AssignmentContext assignment : ctx.assignment()) {
            List<String> parts = identifierParts(assignment.multipartIdentifier());
            if (parts.size() < 2) {
                continue;
            }
            String qualifier = qualifierKey(parts.subList(0, parts.size() - 1));
            TableRef resolved = tableAliases.get(qualifier);
            if (resolved != null) {
                outputTables.add(resolved);
            }
        }
    }

    @Override
    public Void visitDeleteStmt(MySqlParser.DeleteStmtContext ctx) {
        result.setStatementType(StatementType.DELETE);
        return visitChildren(ctx);
    }

    @Override
    public Void visitDeleteFrom(MySqlParser.DeleteFromContext ctx) {
        if (ctx.ctes() != null) {
            visit(ctx.ctes());
        }
        TableRef target = tableRef(ctx.multipartIdentifier());
        currentDmlTarget = target;
        inputTables.add(target);
        outputTables.add(target);
        tableAliases.put(target.getName().toLowerCase(Locale.ROOT), target);
        String alias = tableAlias(ctx.tableAlias());
        if (alias != null) {
            tableAliases.put(alias.toLowerCase(Locale.ROOT), target);
        } else {
            bindQualifiedTable(target);
        }
        if (ctx.relationList() != null) {
            visit(ctx.relationList());
        }
        if (ctx.whereClause() != null) {
            addColumnUsages(ColumnUsageType.WHERE, sourceColumns(ctx.whereClause().expression()));
            collectSubqueryInputs(ctx.whereClause());
        }
        collectDmlOrganization(ctx.dmlOrganization());
        result.setInputTables(new ArrayList<>(inputTables));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitDeleteAlias(MySqlParser.DeleteAliasContext ctx) {
        if (ctx.ctes() != null) {
            visit(ctx.ctes());
        }
        visit(ctx.relationList());
        addDeleteTargets(ctx.deleteTargetList());
        if (ctx.whereClause() != null) {
            addColumnUsages(ColumnUsageType.WHERE, sourceColumns(ctx.whereClause().expression()));
            collectSubqueryInputs(ctx.whereClause());
        }
        collectDmlOrganization(ctx.dmlOrganization());
        result.setInputTables(new ArrayList<>(inputTables));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitDeleteAliasUsing(MySqlParser.DeleteAliasUsingContext ctx) {
        if (ctx.ctes() != null) {
            visit(ctx.ctes());
        }
        visit(ctx.relationList());
        addDeleteTargets(ctx.deleteTargetList());
        if (ctx.whereClause() != null) {
            addColumnUsages(ColumnUsageType.WHERE, sourceColumns(ctx.whereClause().expression()));
            collectSubqueryInputs(ctx.whereClause());
        }
        collectDmlOrganization(ctx.dmlOrganization());
        result.setInputTables(new ArrayList<>(inputTables));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    private void addDeleteTargets(MySqlParser.DeleteTargetListContext ctx) {
        for (MySqlParser.DeleteTargetContext deleteTargetContext : ctx.deleteTarget()) {
            List<String> parts = identifierParts(deleteTargetContext.multipartIdentifier());
            TableRef target = tableAliases.get(qualifierKey(parts));
            if (target != null) {
                outputTables.add(target);
                if (currentDmlTarget == null) {
                    currentDmlTarget = target;
                }
            } else if (parts.size() > 1) {
                outputTables.add(tableRef(deleteTargetContext.multipartIdentifier()));
            }
        }
    }

    @Override
    public Void visitCreateTableStmt(MySqlParser.CreateTableStmtContext ctx) {
        return visitChildren(ctx);
    }

    @Override
    public Void visitCreateIndexStmt(MySqlParser.CreateIndexStmtContext ctx) {
        result.setStatementType(StatementType.ALTER_TABLE);
        return visitChildren(ctx);
    }

    @Override
    public Void visitCreateIndexStatement(MySqlParser.CreateIndexStatementContext ctx) {
        outputTables.add(tableRef(ctx.multipartIdentifier()));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitCreateDatabaseStmt(MySqlParser.CreateDatabaseStmtContext ctx) {
        result.setStatementType(StatementType.CREATE_SCHEMA);
        return null;
    }

    @Override
    public Void visitDropDatabaseStmt(MySqlParser.DropDatabaseStmtContext ctx) {
        result.setStatementType(StatementType.DROP_SCHEMA);
        return null;
    }

    @Override
    public Void visitOceanBaseControlStmt(MySqlParser.OceanBaseControlStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return null;
    }

    @Override
    public Void visitFlashbackStmt(MySqlParser.FlashbackStmtContext ctx) {
        result.setStatementType(StatementType.ALTER_TABLE);
        return visitChildren(ctx);
    }

    @Override
    public Void visitFlashbackStatement(MySqlParser.FlashbackStatementContext ctx) {
        outputTables.add(tableRef(ctx.multipartIdentifier(0)));
        if (ctx.multipartIdentifier().size() > 1) {
            outputTables.add(tableRef(ctx.multipartIdentifier(1)));
        }
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitFlashbackTenantStmt(MySqlParser.FlashbackTenantStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return null;
    }

    @Override
    public Void visitPurgeStmt(MySqlParser.PurgeStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return visitChildren(ctx);
    }

    @Override
    public Void visitPurgeStatement(MySqlParser.PurgeStatementContext ctx) {
        if (ctx.multipartIdentifier() != null) {
            outputTables.add(tableRef(ctx.multipartIdentifier()));
            result.setOutputTables(new ArrayList<>(outputTables));
        }
        return null;
    }

    @Override
    public Void visitOutlineStmt(MySqlParser.OutlineStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return null;
    }

    @Override
    public Void visitAlterDatabaseStmt(MySqlParser.AlterDatabaseStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return null;
    }

    @Override
    public Void visitCreateTablespaceStmt(MySqlParser.CreateTablespaceStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return null;
    }

    @Override
    public Void visitAlterTablespaceStmt(MySqlParser.AlterTablespaceStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return null;
    }

    @Override
    public Void visitDropTablespaceStmt(MySqlParser.DropTablespaceStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return null;
    }

    @Override
    public Void visitCreateTableStatement(MySqlParser.CreateTableStatementContext ctx) {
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
            addCreateTableTargetColumns(ctx.tableElementList());
            visit(ctx.query());
            refreshColumnLineage();
            retargetColumnLineage(target);
            if (ctx.TEMPORARY() != null) {
                registerTemporaryRelation(target);
            }
        } else {
            result.setStatementType(StatementType.CREATE_TABLE);
        }
        addCreateTableReferencedTables(ctx.tableElementList());
        result.setInputTables(new ArrayList<>(inputTables));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    private void addCreateTableReferencedTables(MySqlParser.TableElementListContext tableElementList) {
        if (tableElementList == null) {
            return;
        }
        for (MySqlParser.TableElementContext element : tableElementList.tableElement()) {
            if (element.tableConstraint() != null && element.tableConstraint().referenceDefinition() != null) {
                inputTables.add(tableRef(element.tableConstraint().referenceDefinition().multipartIdentifier()));
            }
            for (MySqlParser.ColumnConstraintContext columnConstraint : element.columnConstraint()) {
                if (columnConstraint.referenceDefinition() != null) {
                    inputTables.add(tableRef(columnConstraint.referenceDefinition().multipartIdentifier()));
                }
            }
        }
    }

    private void addCreateTableTargetColumns(MySqlParser.TableElementListContext tableElementList) {
        if (tableElementList == null) {
            return;
        }
        for (MySqlParser.TableElementContext element : tableElementList.tableElement()) {
            if (element.getChildCount() >= 2
                    && element.getChild(0) instanceof MySqlParser.IdentifierContext
                    && element.getChild(1) instanceof MySqlParser.DataTypeContext) {
                insertTargetColumns.add(cleanIdentifier((MySqlParser.IdentifierContext) element.getChild(0)));
            }
        }
    }

    @Override
    public Void visitCreateViewStmt(MySqlParser.CreateViewStmtContext ctx) {
        result.setStatementType(StatementType.CREATE_VIEW);
        return visitChildren(ctx);
    }

    @Override
    public Void visitCreateViewStatement(MySqlParser.CreateViewStatementContext ctx) {
        TableRef target = tableRef(ctx.multipartIdentifier());
        outputTables.add(target);
        if (ctx.viewColumnList != null) {
            for (MySqlParser.IdentifierContext id : ctx.viewColumnList.identifier()) {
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
    public Void visitDropTableStmt(MySqlParser.DropTableStmtContext ctx) {
        result.setStatementType(StatementType.DROP_TABLE);
        return visitChildren(ctx);
    }

    @Override
    public Void visitDropIndexStmt(MySqlParser.DropIndexStmtContext ctx) {
        result.setStatementType(StatementType.ALTER_TABLE);
        return visitChildren(ctx);
    }

    @Override
    public Void visitDropIndexStatement(MySqlParser.DropIndexStatementContext ctx) {
        outputTables.add(tableRef(ctx.multipartIdentifier()));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitDropTableStatement(MySqlParser.DropTableStatementContext ctx) {
        for (MySqlParser.MultipartIdentifierContext identifier : ctx.multipartIdentifierList().multipartIdentifier()) {
            TableRef table = tableRef(identifier);
            outputTables.add(table);
            unregisterTemporaryRelation(table);
        }
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitDropViewStmt(MySqlParser.DropViewStmtContext ctx) {
        result.setStatementType(StatementType.DROP_VIEW);
        return visitChildren(ctx);
    }

    @Override
    public Void visitDropViewStatement(MySqlParser.DropViewStatementContext ctx) {
        for (MySqlParser.MultipartIdentifierContext identifier : ctx.multipartIdentifierList().multipartIdentifier()) {
            outputTables.add(tableRef(identifier));
        }
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitDropRoutineStmt(MySqlParser.DropRoutineStmtContext ctx) {
        result.setStatementType(StatementType.DROP_ROUTINE);
        return null;
    }

    @Override
    public Void visitDropTriggerStmt(MySqlParser.DropTriggerStmtContext ctx) {
        result.setStatementType(StatementType.DROP_TRIGGER);
        return null;
    }

    @Override
    public Void visitDropEventStmt(MySqlParser.DropEventStmtContext ctx) {
        result.setStatementType(StatementType.DROP_EVENT);
        return null;
    }

    @Override
    public Void visitLogfileGroupStmt(MySqlParser.LogfileGroupStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return null;
    }

    @Override
    public Void visitResourceGroupStmt(MySqlParser.ResourceGroupStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return null;
    }

    @Override
    public Void visitServerStmt(MySqlParser.ServerStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return null;
    }

    @Override
    public Void visitPluginStmt(MySqlParser.PluginStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return null;
    }

    @Override
    public Void visitTruncateTableStmt(MySqlParser.TruncateTableStmtContext ctx) {
        result.setStatementType(StatementType.TRUNCATE_TABLE);
        return visitChildren(ctx);
    }

    @Override
    public Void visitTruncateTableStatement(MySqlParser.TruncateTableStatementContext ctx) {
        outputTables.add(tableRef(ctx.multipartIdentifier()));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitRenameTableStmt(MySqlParser.RenameTableStmtContext ctx) {
        result.setStatementType(StatementType.RENAME_TABLE);
        return visitChildren(ctx);
    }

    @Override
    public Void visitRenameTableStatement(MySqlParser.RenameTableStatementContext ctx) {
        for (MySqlParser.RenameTablePairContext pair : ctx.renameTablePair()) {
            inputTables.add(tableRef(pair.source));
            outputTables.add(tableRef(pair.target));
        }
        result.setInputTables(new ArrayList<>(inputTables));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitRenameTenantStmt(MySqlParser.RenameTenantStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return null;
    }

    @Override
    public Void visitAlterTableStmt(MySqlParser.AlterTableStmtContext ctx) {
        result.setStatementType(StatementType.ALTER_TABLE);
        return visitChildren(ctx);
    }

    @Override
    public Void visitAlterTableRename(MySqlParser.AlterTableRenameContext ctx) {
        List<MySqlParser.MultipartIdentifierContext> ids = ctx.multipartIdentifier();
        result.setStatementType(StatementType.RENAME_TABLE);
        inputTables.add(tableRef(ids.get(0)));
        outputTables.add(tableRef(ids.get(1)));
        result.setInputTables(new ArrayList<>(inputTables));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitAlterTableAddColumn(MySqlParser.AlterTableAddColumnContext ctx) {
        addReferencedTables(ctx);
        outputTables.add(tableRef(ctx.multipartIdentifier()));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    @Override
    public Void visitAlterTableOther(MySqlParser.AlterTableOtherContext ctx) {
        if (ctx.alterTableActionList() != null) {
            for (MySqlParser.AlterTableActionContext action : ctx.alterTableActionList().alterTableAction()) {
                addAlterTableReferencedTable(action);
                if (action.EXCHANGE() != null && action.multipartIdentifier() != null) {
                    TableRef exchangeTable = tableRef(action.multipartIdentifier());
                    inputTables.add(exchangeTable);
                    outputTables.add(exchangeTable);
                    result.setInputTables(new ArrayList<>(inputTables));
                }
            }
        }
        outputTables.add(tableRef(ctx.multipartIdentifier()));
        result.setOutputTables(new ArrayList<>(outputTables));
        return null;
    }

    private void addAlterTableReferencedTable(MySqlParser.AlterTableActionContext action) {
        if (action.referenceDefinition() != null) {
            inputTables.add(tableRef(action.referenceDefinition().multipartIdentifier()));
            result.setInputTables(new ArrayList<>(inputTables));
            return;
        }
        addReferencedTables(action);
    }

    private void addReferencedTables(ParseTree tree) {
        if (tree instanceof MySqlParser.ReferenceDefinitionContext) {
            MySqlParser.ReferenceDefinitionContext reference = (MySqlParser.ReferenceDefinitionContext) tree;
            inputTables.add(tableRef(reference.multipartIdentifier()));
            result.setInputTables(new ArrayList<>(inputTables));
            return;
        }
        if (tree instanceof MySqlParser.TableConstraintContext) {
            MySqlParser.TableConstraintContext constraint = (MySqlParser.TableConstraintContext) tree;
            if (constraint.referenceDefinition() != null) {
                inputTables.add(tableRef(constraint.referenceDefinition().multipartIdentifier()));
                result.setInputTables(new ArrayList<>(inputTables));
            }
            return;
        }
        for (int i = 0; i < tree.getChildCount(); i++) {
            addReferencedTables(tree.getChild(i));
        }
    }

    @Override
    public Void visitAlterViewStmt(MySqlParser.AlterViewStmtContext ctx) {
        result.setStatementType(StatementType.ALTER_VIEW);
        return visitChildren(ctx);
    }

    @Override
    public Void visitAlterViewStatement(MySqlParser.AlterViewStatementContext ctx) {
        TableRef target = tableRef(ctx.multipartIdentifier());
        outputTables.add(target);
        if (ctx.viewColumnList != null) {
            for (MySqlParser.IdentifierContext id : ctx.viewColumnList.identifier()) {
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
    public Void visitAlterRoutineStmt(MySqlParser.AlterRoutineStmtContext ctx) {
        result.setStatementType(StatementType.ALTER_ROUTINE);
        return null;
    }

    @Override
    public Void visitAlterEventStmt(MySqlParser.AlterEventStmtContext ctx) {
        result.setStatementType(StatementType.ALTER_EVENT);
        return null;
    }

    @Override
    public Void visitAnalyzeTableStmt(MySqlParser.AnalyzeTableStmtContext ctx) {
        result.setStatementType(StatementType.READ_METADATA);
        return visitChildren(ctx);
    }

    @Override
    public Void visitAnalyzeTableStatement(MySqlParser.AnalyzeTableStatementContext ctx) {
        for (MySqlParser.MultipartIdentifierContext identifier : ctx.multipartIdentifierList().multipartIdentifier()) {
            inputTables.add(tableRef(identifier));
        }
        result.setInputTables(new ArrayList<>(inputTables));
        return null;
    }

    @Override
    public Void visitTableMaintenanceStmt(MySqlParser.TableMaintenanceStmtContext ctx) {
        result.setStatementType(StatementType.READ_METADATA);
        return visitChildren(ctx);
    }

    @Override
    public Void visitTableMaintenanceStatement(MySqlParser.TableMaintenanceStatementContext ctx) {
        for (MySqlParser.MultipartIdentifierContext identifier : ctx.multipartIdentifierList().multipartIdentifier()) {
            inputTables.add(tableRef(identifier));
        }
        result.setInputTables(new ArrayList<>(inputTables));
        return null;
    }

    @Override
    public Void visitIndexCacheStmt(MySqlParser.IndexCacheStmtContext ctx) {
        result.setStatementType(StatementType.READ_METADATA);
        return visitChildren(ctx);
    }

    @Override
    public Void visitIndexCacheTableSpec(MySqlParser.IndexCacheTableSpecContext ctx) {
        inputTables.add(tableRef(ctx.multipartIdentifier()));
        result.setInputTables(new ArrayList<>(inputTables));
        return null;
    }

    @Override
    public Void visitExplainStmt(MySqlParser.ExplainStmtContext ctx) {
        return visit(ctx.explainStatement());
    }

    @Override
    public Void visitExplainStatement(MySqlParser.ExplainStatementContext ctx) {
        if (ctx.statement() != null) {
            return visit(ctx.statement());
        }
        if (ctx.query() != null) {
            result.setStatementType(StatementType.SELECT);
            return visit(ctx.query());
        }
        if (ctx.insertStatement() != null) {
            return visit(ctx.insertStatement());
        }
        if (ctx.replaceStatement() != null) {
            return visit(ctx.replaceStatement());
        }
        if (ctx.updateStatement() != null) {
            return visit(ctx.updateStatement());
        }
        if (ctx.deleteStatement() != null) {
            return visit(ctx.deleteStatement());
        }
        if (ctx.multipartIdentifier() != null) {
            result.setStatementType(StatementType.READ_METADATA);
            inputTables.add(tableRef(ctx.multipartIdentifier()));
            result.setInputTables(new ArrayList<>(inputTables));
            return null;
        }
        result.setStatementType(StatementType.READ_METADATA);
        return null;
    }

    @Override
    public Void visitUseStmt(MySqlParser.UseStmtContext ctx) {
        result.setStatementType(StatementType.USE_SCHEMA);
        return visitChildren(ctx);
    }

    @Override
    public Void visitUseStatement(MySqlParser.UseStatementContext ctx) {
        if (context != null) {
            context.setDefaultSchema(cleanIdentifier(ctx.identifier()));
        }
        return null;
    }

    @Override
    public Void visitLockTablesStmt(MySqlParser.LockTablesStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return visitChildren(ctx);
    }

    @Override
    public Void visitLockTablesStatement(MySqlParser.LockTablesStatementContext ctx) {
        for (MySqlParser.LockTableContext lockTable : ctx.lockTable()) {
            inputTables.add(tableRef(lockTable.multipartIdentifier()));
        }
        result.setInputTables(new ArrayList<>(inputTables));
        return null;
    }

    @Override
    public Void visitUnlockTablesStmt(MySqlParser.UnlockTablesStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return null;
    }

    @Override
    public Void visitSetStmt(MySqlParser.SetStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return visit(ctx.setStatement());
    }

    @Override
    public Void visitSetStatement(MySqlParser.SetStatementContext ctx) {
        for (MySqlParser.SetElementContext element : ctx.setElement()) {
            collectSubqueryInputs(element);
        }
        result.setInputTables(new ArrayList<>(inputTables));
        return null;
    }

    @Override
    public Void visitTransactionStmt(MySqlParser.TransactionStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return null;
    }

    @Override
    public Void visitHelpStmt(MySqlParser.HelpStmtContext ctx) {
        result.setStatementType(StatementType.READ_METADATA);
        return null;
    }

    @Override
    public Void visitDoStmt(MySqlParser.DoStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        collectSubqueryInputs(ctx.doStatement());
        result.setInputTables(new ArrayList<>(inputTables));
        return null;
    }

    @Override
    public Void visitCallStmt(MySqlParser.CallStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        collectSubqueryInputs(ctx.callStatement());
        result.setInputTables(new ArrayList<>(inputTables));
        return null;
    }

    @Override
    public Void visitCursorStmt(MySqlParser.CursorStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        MySqlParser.CursorStatementContext statement = ctx.cursorStatement();
        if (statement instanceof MySqlParser.DeclareCursorStatementContext) {
            MySqlParser.QueryContext query = ((MySqlParser.DeclareCursorStatementContext) statement).cursorQuery;
            LineageResult queryResult = lineageForQuery(query);
            inputTables.addAll(queryResult.getInputTables());
            result.setInputTables(new ArrayList<>(inputTables));
            result.setColumnLineage(queryResult.getColumnLineage());
            result.setColumnUsages(queryResult.getColumnUsages());
        }
        return null;
    }

    @Override
    public Void visitPrepareStmt(MySqlParser.PrepareStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return null;
    }

    @Override
    public Void visitExecuteStmt(MySqlParser.ExecuteStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return null;
    }

    @Override
    public Void visitDeallocatePrepareStmt(MySqlParser.DeallocatePrepareStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return null;
    }

    @Override
    public Void visitCreateRoutineStmt(MySqlParser.CreateRoutineStmtContext ctx) {
        result.setStatementType(StatementType.CREATE_ROUTINE);
        MySqlParser.StaticProcedureDefinitionContext procedure = ctx.createRoutineStatement().staticProcedureDefinition();
        if (procedure == null) {
            return null;
        }
        Set<String> parameters = new LinkedHashSet<>();
        for (MySqlParser.ProcedureParameterContext parameter : procedure.procedureParameter()) {
            parameters.add(cleanIdentifier(parameter.identifier()).toLowerCase(Locale.ROOT));
        }
        for (MySqlParser.StaticProcedureStatementContext statement : procedure.staticProcedureStatement()) {
            LineageResult step = new LineageResult();
            MySqlLineageVisitor visitor = new MySqlLineageVisitor(step, parameters);
            visitor.visit(statement);
            visitor.finalizeResult();
            inputTables.addAll(step.getInputTables());
            outputTables.addAll(step.getOutputTables());
            for (ColumnLineage lineage : step.getColumnLineage()) {
                if (lineage.getTarget() != null && lineage.getTarget().getTable() != null) {
                    result.getColumnLineage().add(lineage);
                }
            }
            LineageModelUtils.mergeColumnUsages(result, step);
        }
        return null;
    }

    @Override
    public Void visitCreateTriggerStmt(MySqlParser.CreateTriggerStmtContext ctx) {
        result.setStatementType(StatementType.CREATE_TRIGGER);
        return visit(ctx.createTriggerStatement());
    }

    @Override
    public Void visitCreateTriggerStatement(MySqlParser.CreateTriggerStatementContext ctx) {
        List<MySqlParser.MultipartIdentifierContext> identifiers = ctx.multipartIdentifier();
        if (identifiers.size() > 1) {
            outputTables.add(tableRef(identifiers.get(1)));
            result.setOutputTables(new ArrayList<>(outputTables));
        }
        return null;
    }

    @Override
    public Void visitCreateEventStmt(MySqlParser.CreateEventStmtContext ctx) {
        result.setStatementType(StatementType.CREATE_EVENT);
        return visit(ctx.createEventStatement());
    }

    @Override
    public Void visitCreateEventStatement(MySqlParser.CreateEventStatementContext ctx) {
        if (ctx.eventBodyStatement() != null) {
            visit(ctx.eventBodyStatement());
            result.setStatementType(StatementType.CREATE_EVENT);
            result.setInputTables(new ArrayList<>(inputTables));
            result.setOutputTables(new ArrayList<>(outputTables));
        }
        return null;
    }

    @Override
    public Void visitAccountStmt(MySqlParser.AccountStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return null;
    }

    @Override
    public Void visitDiagnosticStmt(MySqlParser.DiagnosticStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return null;
    }

    @Override
    public Void visitAdminStmt(MySqlParser.AdminStmtContext ctx) {
        result.setStatementType(StatementType.CONTROL);
        return null;
    }

    @Override
    public Void visitShowStmt(MySqlParser.ShowStmtContext ctx) {
        result.setStatementType(StatementType.READ_METADATA);
        return visitChildren(ctx);
    }

    @Override
    public Void visitShowStatement(MySqlParser.ShowStatementContext ctx) {
        for (int i = 0; i < ctx.getChildCount(); i++) {
            ParseTree child = ctx.getChild(i);
            if (child instanceof MySqlParser.ShowCreateStatementContext
                    || child instanceof MySqlParser.ShowColumnsStatementContext
                    || child instanceof MySqlParser.ShowIndexStatementContext
                    || child instanceof MySqlParser.ShowTableStatusStatementContext) {
                return visit(child);
            }
            if (child instanceof MySqlParser.MultipartIdentifierContext) {
                inputTables.add(tableRef((MySqlParser.MultipartIdentifierContext) child));
                break;
            }
        }
        result.setInputTables(new ArrayList<>(inputTables));
        return null;
    }

    @Override
    public Void visitShowCreateStatement(MySqlParser.ShowCreateStatementContext ctx) {
        if (ctx.multipartIdentifier() != null && isShowCreateTableLike(ctx)) {
            inputTables.add(tableRef(ctx.multipartIdentifier()));
        }
        result.setInputTables(new ArrayList<>(inputTables));
        return null;
    }

    private boolean isShowCreateTableLike(MySqlParser.ShowCreateStatementContext ctx) {
        if (ctx.getChildCount() < 3) {
            return false;
        }
        String objectType = ctx.getChild(2).getText();
        return "table".equalsIgnoreCase(objectType) || "view".equalsIgnoreCase(objectType);
    }

    @Override
    public Void visitShowColumnsStatement(MySqlParser.ShowColumnsStatementContext ctx) {
        inputTables.add(showTableRef(ctx.multipartIdentifier(), ctx.showFromSchema()));
        result.setInputTables(new ArrayList<>(inputTables));
        return null;
    }

    @Override
    public Void visitShowIndexStatement(MySqlParser.ShowIndexStatementContext ctx) {
        inputTables.add(showTableRef(ctx.multipartIdentifier(), ctx.showFromSchema()));
        result.setInputTables(new ArrayList<>(inputTables));
        return null;
    }

    @Override
    public Void visitShowTableStatusStatement(MySqlParser.ShowTableStatusStatementContext ctx) {
        result.setInputTables(new ArrayList<>(inputTables));
        return null;
    }

    @Override
    public Void visitDescribeStmt(MySqlParser.DescribeStmtContext ctx) {
        result.setStatementType(StatementType.READ_METADATA);
        return visitChildren(ctx);
    }

    @Override
    public Void visitDescribeStatement(MySqlParser.DescribeStatementContext ctx) {
        inputTables.add(tableRef(ctx.multipartIdentifier()));
        result.setInputTables(new ArrayList<>(inputTables));
        return null;
    }

    @Override
    public Void visitCommentStmt(MySqlParser.CommentStmtContext ctx) {
        result.setStatementType(StatementType.ALTER_TABLE);
        return visitChildren(ctx);
    }

    @Override
    public Void visitCommentStatement(MySqlParser.CommentStatementContext ctx) {
        MySqlParser.MultipartIdentifierContext id = ctx.multipartIdentifier();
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
    public Void visitCtes(MySqlParser.CtesContext ctx) {
        for (MySqlParser.NamedQueryContext namedQuery : ctx.namedQuery()) {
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

    private void seedRecursiveRelation(String name, MySqlParser.QueryContext query, List<String> aliases) {
        if (query.ctes() != null || !(query.queryTerm() instanceof MySqlParser.SetOperationContext)) {
            return;
        }
        List<MySqlParser.QueryTermContext> members = new ArrayList<>();
        collectUnionMembers(query.queryTerm(), members);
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
        List<MySqlParser.QueryTermContext> recursive = members.subList(firstRecursive, members.size());
        LineageModelUtils.registerRecursiveColumnSources(derivedColumnLineage, name, anchor, aliases,
                () -> combinedCteMembers(recursive));
    }

    private static void collectUnionMembers(MySqlParser.QueryTermContext term,
                                            List<MySqlParser.QueryTermContext> members) {
        if (term instanceof MySqlParser.SetOperationContext) {
            MySqlParser.SetOperationContext set = (MySqlParser.SetOperationContext) term;
            if (set.UNION() != null) {
                collectUnionMembers(set.left, members);
                collectUnionMembers(set.right, members);
                return;
            }
        }
        members.add(term);
    }

    private List<ColumnLineage> combinedCteMembers(List<MySqlParser.QueryTermContext> members) {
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
        if (tree instanceof MySqlParser.TableNameContext) {
            TableRef table = rawTableRef(((MySqlParser.TableNameContext) tree).multipartIdentifier());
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
    public Void visitSetOperation(MySqlParser.SetOperationContext ctx) {
        MySqlLineageVisitor leftVisitor = analyzeQueryTerm(ctx.left);
        MySqlLineageVisitor rightVisitor = analyzeQueryTerm(ctx.right);
        LineageResult leftResult = leftVisitor.result;
        LineageResult rightResult = rightVisitor.result;
        for (TableRef table : leftResult.getInputTables()) {
            addInputTable(table, false);
        }
        for (TableRef table : rightResult.getInputTables()) {
            addInputTable(table, false);
        }
        LineageModelUtils.mergeColumnUsages(result, leftResult);
        LineageModelUtils.mergeColumnUsages(result, rightResult);
        if (!insideSetBranch && ctx.UNION() != null && (hasWildcardOutput(leftResult) || hasWildcardOutput(rightResult))) {
            List<ColumnLineage> left = leftVisitor.expandedSetBranch(ctx.left);
            List<ColumnLineage> right = rightVisitor.expandedSetBranch(ctx.right);
            if (left != null && right != null && left.size() == right.size() && hasUniqueOutputNames(left)) {
                leftResult.setColumnLineage(left);
                rightResult.setColumnLineage(right);
            }
        }
        result.setColumnLineage(LineageModelUtils.mergeSetColumnLineage(leftResult, rightResult));
        return null;
    }

    private static boolean hasWildcardOutput(LineageResult branch) {
        return branch.getColumnLineage().stream().anyMatch(column -> "*".equals(column.getTarget().getName()));
    }

    private static boolean hasUniqueOutputNames(List<ColumnLineage> columns) {
        Set<String> names = new LinkedHashSet<>();
        for (ColumnLineage column : columns) {
            if (!names.add(column.getTarget().getName().toLowerCase(Locale.ROOT))) {
                return false;
            }
        }
        return true;
    }

    private List<ColumnLineage> expandedSetBranch(MySqlParser.QueryTermContext term) {
        MySqlParser.QueryTermContext unwrapped = unwrapSetBranch(term);
        if (!(unwrapped instanceof MySqlParser.QueryTermDefaultContext)) {
            return null;
        }
        MySqlParser.QueryPrimaryContext primary = ((MySqlParser.QueryTermDefaultContext) unwrapped).queryPrimary();
        if (!(primary instanceof MySqlParser.QueryPrimaryDefaultContext)) {
            return null;
        }
        List<MySqlParser.SelectItemContext> items = ((MySqlParser.QueryPrimaryDefaultContext) primary)
                .querySpecification().selectClause().selectItemList().selectItem();
        List<ColumnLineage> projections = result.getColumnLineage();
        if (items.size() != projections.size()) {
            return null;
        }
        List<ColumnLineage> expanded = new ArrayList<>();
        for (int i = 0; i < items.size(); i++) {
            ColumnLineage projection = projections.get(i);
            if (items.get(i) instanceof MySqlParser.SelectExpressionContext) {
                expanded.add(projection);
                continue;
            }
            Map<String, List<ColumnRef>> derived = knownWildcardColumns(items.get(i));
            if (derived != null) {
                for (Map.Entry<String, List<ColumnRef>> column : derived.entrySet()) {
                    expanded.add(LineageModelUtils.columnLineage(null, column.getKey(), column.getValue(), projection.getExpression()));
                }
                continue;
            }
            List<ColumnRef> sources = projection.getSources();
            if (!"*".equals(projection.getTarget().getName()) || sources.size() != 1
                    || ColumnSources.isIncomplete(sources) || context == null) {
                return null;
            }
            ColumnRef source = sources.get(0);
            if (source.getTable() == null || !"*".equals(source.getName())) {
                return null;
            }
            Set<String> schema = context.getTableColumns().get(relationKey(source.getTable()));
            if (!(schema instanceof LinkedHashSet) || schema.isEmpty()) {
                return null;
            }
            Set<String> names = new LinkedHashSet<>();
            for (String column : schema) {
                if (column == null || column.isEmpty() || "*".equals(column) || !names.add(column.toLowerCase(Locale.ROOT))) {
                    return null;
                }
                List<ColumnRef> ref = ColumnSources.complete(Collections.singletonList(new ColumnRef(source.getTable(), column)));
                expanded.add(LineageModelUtils.columnLineage(null, column, ref, projection.getExpression()));
            }
        }
        return expanded;
    }

    @Override
    public Void visitQuerySpecification(MySqlParser.QuerySpecificationContext ctx) {
        if (ctx.fromClause() != null) {
            visit(ctx.fromClause());
        }
        visit(ctx.selectClause());
        if (ctx.whereClause() != null) {
            visit(ctx.whereClause());
        }
        if (ctx.groupByClause() != null) {
            visit(ctx.groupByClause());
        }
        if (ctx.havingClause() != null) {
            visit(ctx.havingClause());
        }
        if (ctx.windowClause() != null) {
            visit(ctx.windowClause());
        }
        return null;
    }

    @Override
    public Void visitTableName(MySqlParser.TableNameContext ctx) {
        TableRef table = rawTableRef(ctx.multipartIdentifier());
        if (!isDualPseudoTable(table)) {
            addReadRelation(table, ctx.tableAlias());
        }
        return null;
    }

    private void addReadRelation(TableRef table, MySqlParser.TableAliasContext alias) {
        if (isCteReference(table)) {
            addDerivedReference(table.getName(), alias);
            return;
        }
        TableRef qualified = qualifyTable(table);
        String temporaryRelationName = temporaryRelationName(qualified);
        if (temporaryRelationName != null) {
            addTemporaryRelationReference(temporaryRelationName, alias);
            return;
        }
        addInputTable(qualified, alias, true);
    }

    @Override
    public Void visitAliasedQuery(MySqlParser.AliasedQueryContext ctx) {
        String alias = tableAlias(ctx.tableAlias());
        String relationName = alias == null ? "$subquery" + derivedColumnLineage.size() : alias;
        registerDerivedRelation(relationName.toLowerCase(Locale.ROOT), ctx.query(), tableAliasColumnAliases(ctx.tableAlias()));
        addDerivedReference(relationName, ctx.tableAlias());
        return null;
    }

    @Override
    public Void visitLateralQuery(MySqlParser.LateralQueryContext ctx) {
        String alias = tableAlias(ctx.tableAlias());
        String relationName = alias == null ? "$lateral" + derivedColumnLineage.size() : alias;
        registerDerivedRelation(
                relationName.toLowerCase(Locale.ROOT),
                ctx.query(),
                tableAliasColumnAliases(ctx.tableAlias()),
                true);
        addDerivedReference(relationName, ctx.tableAlias());
        return null;
    }

    @Override
    public Void visitJsonTableRelation(MySqlParser.JsonTableRelationContext ctx) {
        String alias = tableAlias(ctx.tableAlias());
        String relationName = alias == null ? "$json_table" + derivedColumnLineage.size() : alias;
        registerJsonTableRelation(relationName.toLowerCase(Locale.ROOT), ctx.jsonTable());
        addDerivedReference(relationName, ctx.tableAlias());
        return null;
    }

    private void addJoinPredicateUsages(ParseTree predicate, Map<String, List<ColumnRef>> joinKeys) {
        List<SourceColumn> sources = sourceColumns(predicate);
        if (joinKeys.isEmpty()) {
            addColumnUsages(ColumnUsageType.JOIN_ON, sources);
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
        addColumnUsages(ColumnUsageType.JOIN_ON, resolved);
    }

    @Override
    public Void visitRelation(MySqlParser.RelationContext ctx) {
        int relationStart = visibleRelations.size();
        visit(ctx.relationPrimary());
        Map<String, List<ColumnRef>> keys = new LinkedHashMap<>(nestedJoinKeys(ctx.relationPrimary()));
        for (MySqlParser.JoinRelationContext join : ctx.joinRelation()) {
            int rightStart = visibleRelations.size();
            visit(join.relationPrimary());
            Map<String, List<ColumnRef>> rightKeys = nestedJoinKeys(join.relationPrimary());
            MySqlParser.JoinCriteriaContext criteria = join.joinCriteria();
            if (criteria == null || criteria.identifierList() == null) {
                keys.putAll(rightKeys);
                if (criteria != null) {
                    addJoinPredicateUsages(criteria.expression(), keys);
                }
                continue;
            }
            List<VisibleRelation> left = visibleRelations.subList(relationStart, rightStart);
            List<VisibleRelation> right = visibleRelations.subList(rightStart, visibleRelations.size());
            Map<String, List<ColumnRef>> merged = joinOutputKeys(join, left, right, keys, rightKeys);
            keys.putAll(rightKeys);
            keys.putAll(merged);
        }
        if (!keys.isEmpty()) {
            relationJoinKeys.put(ctx, keys);
        }
        return null;
    }

    @Override
    public Void visitRelationList(MySqlParser.RelationListContext ctx) {
        visitChildren(ctx);
        usingJoinKeys = ctx.relation().size() == 1
                ? relationJoinKeys.getOrDefault(ctx.relation(0), Collections.emptyMap())
                : Collections.emptyMap();
        return null;
    }

    private Map<String, List<ColumnRef>> nestedJoinKeys(MySqlParser.RelationPrimaryContext primary) {
        if (primary instanceof MySqlParser.AliasedRelationContext) {
            return relationJoinKeys.getOrDefault(
                    ((MySqlParser.AliasedRelationContext) primary).relation(), Collections.emptyMap());
        }
        return Collections.emptyMap();
    }

    private Map<String, List<ColumnRef>> joinOutputKeys(MySqlParser.JoinRelationContext join,
                                                       List<VisibleRelation> left,
                                                       List<VisibleRelation> right,
                                                       Map<String, List<ColumnRef>> leftKeys,
                                                       Map<String, List<ColumnRef>> rightKeys) {
        Map<String, List<ColumnRef>> resultKeys = new LinkedHashMap<>();
        for (String name : identifierNames(join.joinCriteria().identifierList())) {
            String key = name.toLowerCase(Locale.ROOT);
            List<ColumnRef> leftRefs = joinKeySources(left, leftKeys, name, key);
            List<ColumnRef> rightRefs = joinKeySources(right, rightKeys, name, key);
            List<ColumnRef> predicateRefs = LineageModelUtils.mergeColumnRefs(leftRefs, rightRefs);
            LineageModelUtils.addColumnUsages(result, ColumnUsageType.JOIN_ON, predicateRefs);
            MySqlParser.JoinTypeContext type = join.joinType();
            if (type != null && type.RIGHT() != null) {
                resultKeys.put(key, rightRefs);
            } else if (type != null && type.FULL() != null) {
                resultKeys.put(key, predicateRefs);
            } else {
                resultKeys.put(key, leftRefs);
            }
        }
        return resultKeys;
    }

    private List<ColumnRef> joinKeySources(List<VisibleRelation> relations,
                                         Map<String, List<ColumnRef>> joinedKeys,
                                         String name, String key) {
        List<ColumnRef> refs = joinedKeys.get(key);
        if (refs != null) {
            return refs;
        }
        refs = new ArrayList<>();
        for (VisibleRelation relation : relations) {
            refs.addAll(usingColumnRefs(relation, name));
        }
        return refs;
    }

    @Override
    public Void visitScalarSubquery(MySqlParser.ScalarSubqueryContext ctx) {
        mergeProjectedSubquery(ctx.query());
        return null;
    }

    @Override
    public Void visitExistsExpr(MySqlParser.ExistsExprContext ctx) {
        mergeProjectedSubquery(ctx.query());
        return null;
    }

    @Override
    public Void visitPredicate(MySqlParser.PredicateContext ctx) {
        if (ctx.query() == null) {
            return visitChildren(ctx);
        }
        mergeProjectedSubquery(ctx.query());
        return null;
    }

    private void mergeProjectedSubquery(MySqlParser.QueryContext query) {
        LineageResult inner = lineageForQuery(query);
        mergeInputTables(inner);
        LineageModelUtils.mergeColumnUsages(result, inner);
    }

    @Override
    public Void visitSelectClause(MySqlParser.SelectClauseContext ctx) {
        if (!containsSubquery(ctx)) {
            collectSelectClauseProjections(ctx);
            return visitChildren(ctx);
        }
        Map<MySqlParser.QueryContext, LineageResult> enclosingSubqueries = projectionSubqueries;
        projectionSubqueries = new IdentityHashMap<>();
        try {
            collectSelectClauseProjections(ctx);
            return visitChildren(ctx);
        } finally {
            projectionSubqueries = enclosingSubqueries;
        }
    }

    private void collectSelectClauseProjections(MySqlParser.SelectClauseContext ctx) {
        List<MySqlParser.SelectItemContext> items = ctx.selectItemList().selectItem();
        for (int i = 0; i < items.size(); i++) {
            MySqlParser.SelectItemContext item = items.get(i);
            if (item instanceof MySqlParser.SelectExpressionContext) {
                MySqlParser.SelectExpressionContext selected = (MySqlParser.SelectExpressionContext) item;
                if (!containsSubquery(selected.expression())) {
                    referenceCandidates.addAll(sourceColumns(selected.expression()));
                }
                boolean preserveExpressionName = result.getStatementType() == StatementType.SELECT
                        || (ctx == positionalWriteSelect && i < insertTargetColumns.size());
                Projection projection = projection(selected, i, preserveExpressionName);
                outputColumnNames.add(projection == null ? selected.expression().getText() : projection.targetColumn);
                if (projection == null && ctx == positionalOutputSelect) {
                    MySqlParser.ExpressionContext expression = selected.expression();
                    projection = new Projection(sourceColumns(expression), expression.getText(),
                            expression.getText(), expression, i);
                }
                if (projection != null) {
                    projections.add(projection);
                }
            } else if (item instanceof MySqlParser.SelectStarContext) {
                projections.add(starProjection(null, item.getText(), i));
            } else if (item instanceof MySqlParser.SelectQualifiedStarContext) {
                MySqlParser.SelectQualifiedStarContext star = (MySqlParser.SelectQualifiedStarContext) item;
                projections.add(starProjection(qualifiedNameText(star.qualifiedName()), item.getText(), i));
            }
        }
    }

    @Override
    public Void visitWhereClause(MySqlParser.WhereClauseContext ctx) {
        addColumnUsages(ColumnUsageType.WHERE, sourceColumns(ctx.expression()));
        return null;
    }

    @Override
    public Void visitJoinCriteria(MySqlParser.JoinCriteriaContext ctx) {
        collectJoinColumnUsages(ctx);
        return null;
    }

    @Override
    public Void visitGroupByClause(MySqlParser.GroupByClauseContext ctx) {
        MySqlParser.SelectClauseContext select = ((MySqlParser.QuerySpecificationContext) ctx.getParent()).selectClause();
        for (MySqlParser.GroupByItemContext groupByItem : ctx.groupByItem()) {
            MySqlParser.ExpressionContext expression = groupByItem.expression();
            int position = projectionPosition(expression);
            if (position > 0) {
                addSelectOrdinalUsage(ColumnUsageType.GROUP_BY, select, position);
            } else {
                addColumnUsages(ColumnUsageType.GROUP_BY, sourceColumns(expression));
            }
        }
        return null;
    }

    @Override
    public Void visitHavingClause(MySqlParser.HavingClauseContext ctx) {
        addColumnUsages(ColumnUsageType.HAVING, sourceColumns(ctx.expression()));
        return null;
    }

    @Override
    public Void visitFunctionOrderBy(MySqlParser.FunctionOrderByContext ctx) {
        for (MySqlParser.SortItemContext item : ctx.sortItem()) {
            pendingColumnUsages.add(new PendingColumnUsage(ColumnUsageType.ORDER_BY, sourceColumns(item.expression())));
        }
        return visitChildren(ctx);
    }

    @Override
    public Void visitWindowSpec(MySqlParser.WindowSpecContext ctx) {
        addWindowSpecUsages(ctx, new LinkedHashSet<String>());
        return visitChildren(ctx);
    }

    private void addWindowSpecUsages(MySqlParser.WindowSpecContext ctx, Set<String> seenWindows) {
        String inheritedWindow = inheritedWindowName(ctx);
        if (inheritedWindow != null && seenWindows.add(inheritedWindow)) {
            MySqlParser.WindowSpecContext inheritedSpec = namedWindows.get(inheritedWindow);
            if (inheritedSpec != null) {
                addWindowSpecUsages(inheritedSpec, seenWindows);
            }
        }
        if (ctx.expressionList() != null) {
            for (MySqlParser.ExpressionContext expression : ctx.expressionList().expression()) {
                pendingColumnUsages.add(new PendingColumnUsage(
                        ColumnUsageType.WINDOW_PARTITION_BY,
                        sourceColumns(expression)));
            }
        }
        for (MySqlParser.SortItemContext sortItem : ctx.sortItem()) {
            pendingColumnUsages.add(new PendingColumnUsage(
                    ColumnUsageType.WINDOW_ORDER_BY,
                    sourceColumns(sortItem.expression())));
        }
    }

    @Override
    public Void visitNamedWindow(MySqlParser.NamedWindowContext ctx) {
        namedWindows.put(cleanIdentifier(ctx.identifier()).toLowerCase(Locale.ROOT), ctx.windowSpec());
        for (Projection projection : projections) {
            addNamedWindowSourceColumns(projection.expressionTree, projection.sourceColumns);
        }
        return visitChildren(ctx);
    }

    @Override
    public Void visitQueryOrganization(MySqlParser.QueryOrganizationContext ctx) {
        MySqlParser.QueryTermContext term = ctx.getParent() instanceof MySqlParser.QueryContext
                ? unwrapSetBranch(((MySqlParser.QueryContext) ctx.getParent()).queryTerm()) : null;
        boolean setQuery = term instanceof MySqlParser.SetOperationContext;
        MySqlParser.QueryPrimaryContext primary = term instanceof MySqlParser.QueryTermDefaultContext
                ? ((MySqlParser.QueryTermDefaultContext) term).queryPrimary() : null;
        boolean valuesQuery = primary instanceof MySqlParser.ValuesPrimaryContext;
        for (MySqlParser.SortItemContext sortItem : ctx.sortItem()) {
            MySqlParser.ExpressionContext expression = sortItem.expression();
            int position = projectionPosition(expression);
            if (position >= 0) {
                if (position > 0 && valuesQuery) {
                    LineageModelUtils.addSetOrderByUsage(result, "column_" + (position - 1));
                } else if (position > 0 && setQuery) {
                    addSetOrdinalUsage(term, position);
                } else if (position > 0 && primary instanceof MySqlParser.TableQueryPrimaryContext) {
                    addTableQueryOrdinalUsage(position);
                } else if (position > 0 && primary instanceof MySqlParser.QueryPrimaryDefaultContext) {
                    MySqlParser.SelectClauseContext select =
                            ((MySqlParser.QueryPrimaryDefaultContext) primary).querySpecification().selectClause();
                    addSelectOrdinalUsage(ColumnUsageType.ORDER_BY, select, position);
                }
            } else if (setQuery || valuesQuery) {
                LineageModelUtils.addSetOrderByUsage(result, cleanIdentifier(expression.getText()));
            } else {
                addColumnUsages(ColumnUsageType.ORDER_BY, sourceColumns(expression));
            }
        }
        return null;
    }

    private static int projectionPosition(ParseTree expression) {
        ParseTree node = expression;
        while (node != null) {
            if (node instanceof MySqlParser.NumberLiteralContext) {
                String number = node.getText();
                if (!number.matches("[0-9]+")) {
                    return -1;
                }
                try {
                    return Integer.parseInt(number);
                } catch (NumberFormatException ignored) {
                    return 0;
                }
            }
            if (node instanceof MySqlParser.ParenthesizedExpressionContext) {
                node = ((MySqlParser.ParenthesizedExpressionContext) node).expression();
            } else if (node instanceof MySqlParser.UnaryExpressionContext) {
                MySqlParser.UnaryExpressionContext unary = (MySqlParser.UnaryExpressionContext) node;
                if (unary.operator.getType() != MySqlParser.PLUS) {
                    return -1;
                }
                node = unary.valueExpression();
            } else if (node.getChildCount() == 1) {
                node = node.getChild(0);
            } else {
                return -1;
            }
        }
        return -1;
    }

    private void addTableQueryOrdinalUsage(int position) {
        if (position <= projections.size() && projections.stream().noneMatch(Projection::wildcard)) {
            LineageModelUtils.addColumnUsages(result, ColumnUsageType.ORDER_BY,
                    projectionSources(projections.get(position - 1)));
        }
    }

    private void addSelectOrdinalUsage(ColumnUsageType type, MySqlParser.SelectClauseContext select, int position) {
        for (MySqlParser.SelectItemContext item : select.selectItemList().selectItem()) {
            if (item instanceof MySqlParser.SelectExpressionContext) {
                if (position-- == 1) {
                    MySqlParser.ExpressionContext expression = ((MySqlParser.SelectExpressionContext) item).expression();
                    List<SourceColumn> sourceColumns = sourceColumns(expression);
                    addNamedWindowSourceColumns(expression, sourceColumns);
                    List<ColumnRef> refs = columnRefs(sourceColumns);
                    if (refs != null) {
                        LineageModelUtils.addColumnUsages(result, type, refs);
                    }
                    return;
                }
            } else {
                Map<String, List<ColumnRef>> columns = knownWildcardColumns(item);
                if (columns == null) {
                    return;
                }
                if (position <= columns.size()) {
                    LineageModelUtils.addColumnUsages(result, type, new ArrayList<>(columns.values()).get(position - 1));
                    return;
                }
                position -= columns.size();
            }
        }
    }

    private void addSetOrdinalUsage(MySqlParser.QueryTermContext term, int position) {
        List<ColumnLineage> columns = result.getColumnLineage();
        if (position <= columns.size() && columns.size() == explicitOutputWidth(term)) {
            LineageModelUtils.addColumnUsages(result, ColumnUsageType.ORDER_BY,
                    columns.get(position - 1).getSources());
        }
    }

    private static int explicitOutputWidth(MySqlParser.QueryTermContext term) {
        term = unwrapSetBranch(term);
        if (term instanceof MySqlParser.SetOperationContext) {
            MySqlParser.SetOperationContext set = (MySqlParser.SetOperationContext) term;
            int left = explicitOutputWidth(set.left);
            return left == explicitOutputWidth(set.right) ? left : 0;
        }
        MySqlParser.QueryPrimaryContext primary = ((MySqlParser.QueryTermDefaultContext) term).queryPrimary();
        if (primary instanceof MySqlParser.ValuesPrimaryContext) {
            List<MySqlParser.ValuesClauseContext> rows = ((MySqlParser.ValuesPrimaryContext) primary)
                    .valueTable().valuesClause();
            MySqlParser.ExpressionListContext first = rows.get(0).expressionList();
            if (first != null && rows.stream().allMatch(row -> row.expressionList() != null
                    && row.expressionList().expression().size() == first.expression().size())) {
                return first.expression().size();
            }
            return 0;
        }
        MySqlParser.SelectClauseContext select = explicitBranchSelect(primary);
        return select == null ? 0 : select.selectItemList().selectItem().size();
    }

    private static MySqlParser.SelectClauseContext explicitBranchSelect(MySqlParser.QueryPrimaryContext primary) {
        if (primary instanceof MySqlParser.QueryPrimaryDefaultContext) {
            MySqlParser.SelectClauseContext select =
                    ((MySqlParser.QueryPrimaryDefaultContext) primary).querySpecification().selectClause();
            if (select.selectItemList().selectItem().stream()
                    .allMatch(item -> item instanceof MySqlParser.SelectExpressionContext)) {
                return select;
            }
        }
        return null;
    }

    private static MySqlParser.QueryTermContext unwrapSetBranch(MySqlParser.QueryTermContext term) {
        while (term instanceof MySqlParser.QueryTermDefaultContext) {
            MySqlParser.QueryPrimaryContext primary = ((MySqlParser.QueryTermDefaultContext) term).queryPrimary();
            if (!(primary instanceof MySqlParser.SubqueryPrimaryContext)) {
                break;
            }
            term = ((MySqlParser.SubqueryPrimaryContext) primary).query().queryTerm();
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

    private void addInputTable(TableRef table, MySqlParser.TableAliasContext aliasCtx, boolean visibleRelation) {
        if (visibleRelation) {
            visibleRelationCount++;
            visibleRelations.add(VisibleRelation.table(table));
        }
        inputTables.add(table);
        String baseName = table.getName().toLowerCase(Locale.ROOT);
        String alias = tableAlias(aliasCtx);
        if (alias != null || !visibleRelation) {
            tableAliases.putIfAbsent(baseName, table);
        }
        if (visibleRelation) {
            String binding = alias == null ? baseName : alias.toLowerCase(Locale.ROOT);
            tableAliases.put(binding, table);
            derivedAliases.remove(binding);
            if (alias == null) {
                bindQualifiedTable(table);
            }
        }
        result.setInputTables(new ArrayList<>(inputTables));
        refreshColumnLineage();
    }

    private void bindQualifiedTable(TableRef table) {
        String key = schemaTableKey(table);
        if (key != null) {
            tableAliases.put(key, table);
        }
    }

    private static String schemaTableKey(TableRef table) {
        return table.getSchema() == null ? null : qualifierKey(Arrays.asList(table.getSchema(), table.getName()));
    }

    private static String qualifierKey(List<String> parts) {
        String name = parts.size() == 1 ? parts.get(0) : "\0" + String.join("\0", parts);
        return name.toLowerCase(Locale.ROOT);
    }

    private void addDerivedReference(String rawName, MySqlParser.TableAliasContext aliasCtx) {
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

    private void registerDerivedRelation(String name, MySqlParser.QueryContext query, List<String> columnAliases) {
        registerDerivedRelation(name, query, columnAliases, false);
    }

    private void registerDerivedRelation(
            String name,
            MySqlParser.QueryContext query,
            List<String> columnAliases,
            boolean includeOuterScope) {
        LineageResult relationResult = new LineageResult();
        MySqlLineageVisitor relationVisitor = new MySqlLineageVisitor(relationResult, routineParameters);
        relationVisitor.preserveDerivedPositions = true;
        relationVisitor.setContext(context);
        relationVisitor.cteNames.addAll(cteNames);
        if (includeOuterScope) {
            relationVisitor.tableAliases.putAll(tableAliases);
            relationVisitor.derivedReferences.addAll(derivedReferences);
        }
        relationVisitor.derivedColumnLineage.putAll(derivedColumnLineage);
        relationVisitor.knownDerivedSchemas.addAll(knownDerivedSchemas);
        relationVisitor.derivedAliases.putAll(derivedAliases);
        MySqlParser.QueryTermContext term = unwrapSetBranch(query.queryTerm());
        if (term instanceof MySqlParser.QueryTermDefaultContext) {
            MySqlParser.QueryPrimaryContext primary = ((MySqlParser.QueryTermDefaultContext) term).queryPrimary();
            if (!columnAliases.isEmpty() && primary instanceof MySqlParser.QueryPrimaryDefaultContext) {
                relationVisitor.positionalOutputSelect =
                        ((MySqlParser.QueryPrimaryDefaultContext) primary).querySpecification().selectClause();
            } else {
                relationVisitor.positionalOutputSelect = explicitBranchSelect(primary);
            }
        }
        relationVisitor.visit(query);
        relationVisitor.refreshColumnLineage();

        Map<String, List<ColumnRef>> columns = new LinkedHashMap<>();
        Map<String, List<ColumnRef>> forwarded = relationVisitor.knownForwardedColumns(query.queryTerm());
        int width = forwarded == null ? explicitOutputWidth(query.queryTerm()) : forwarded.size();
        int outputs = 0;
        if (forwarded != null) {
            for (Map.Entry<String, List<ColumnRef>> column : forwarded.entrySet()) {
                String columnName = outputs < columnAliases.size() ? columnAliases.get(outputs) : column.getKey();
                columns.put(columnName, column.getValue());
                outputs++;
            }
        } else if (!columnAliases.isEmpty()) {
            boolean canExpandWildcard = term instanceof MySqlParser.QueryTermDefaultContext && context != null
                    && !relationVisitor.visibleRelations.isEmpty()
                    && relationVisitor.visibleRelations.stream().allMatch(relation -> relation.table != null);
            columns.putAll(LineageModelUtils.bindDerivedColumnAliases(relationResult.getColumnLineage(), columnAliases,
                    table -> canExpandWildcard ? context.getTableColumns().get(relationKey(table)) : null));
            outputs = columns.size();
            if (width == 0 && columns.values().stream().noneMatch(ColumnSources::isIncomplete)) {
                width = outputs;
            }
        } else {
            for (ColumnLineage lineage : relationResult.getColumnLineage()) {
                columns.put(lineage.getTarget().getName(), lineage.getSources());
                outputs++;
            }
        }
        derivedColumnLineage.put(name, columns);
        if (width > 0 && outputs == width && columns.size() == width) {
            knownDerivedSchemas.add(name);
        } else {
            knownDerivedSchemas.remove(name);
        }
        for (TableRef table : relationResult.getInputTables()) {
            addInputTable(table, false);
        }
        LineageModelUtils.mergeColumnUsages(result, relationResult);
    }

    private void registerJsonTableRelation(String name, MySqlParser.JsonTableContext jsonTable) {
        List<ColumnRef> jsonSourceRefs = columnRefs(sourceColumns(jsonTable.expression()));
        if (jsonSourceRefs == null) {
            jsonSourceRefs = new ArrayList<>();
        }
        Map<String, List<ColumnRef>> columns = new LinkedHashMap<>();
        for (MySqlParser.JsonTableColumnContext column : jsonTable.jsonTableColumn()) {
            collectJsonTableColumns(column, jsonSourceRefs, columns);
        }
        derivedColumnLineage.put(name, columns);
        if (columns.isEmpty()) {
            knownDerivedSchemas.remove(name);
        } else {
            knownDerivedSchemas.add(name);
        }
    }

    private void collectJsonTableColumns(
            MySqlParser.JsonTableColumnContext column,
            List<ColumnRef> jsonSourceRefs,
            Map<String, List<ColumnRef>> columns) {
        if (column.identifier() != null) {
            List<ColumnRef> sources = column.ORDINALITY() == null
                    ? new ArrayList<>(jsonSourceRefs)
                    : new ArrayList<>();
            columns.put(cleanIdentifier(column.identifier()), sources);
            return;
        }
        for (MySqlParser.JsonTableColumnContext nestedColumn : column.jsonTableColumn()) {
            collectJsonTableColumns(nestedColumn, jsonSourceRefs, columns);
        }
    }

    private void registerTemporaryRelation(TableRef table) {
        if (context == null) {
            return;
        }
        context.getTemporaryRelations().put(relationKey(table), copyResult(result));
    }

    private void unregisterTemporaryRelation(TableRef table) {
        if (context == null) {
            return;
        }
        context.getTemporaryRelations().remove(relationKey(table));
    }

    private String temporaryRelationName(TableRef table) {
        if (context == null) {
            return null;
        }
        String key = relationKey(table);
        return context.getTemporaryRelations().containsKey(key) ? key : null;
    }

    private void addTemporaryRelationReference(String relationName, MySqlParser.TableAliasContext aliasCtx) {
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
        for (ColumnLineage lineage : relation.getColumnLineage()) {
            columns.put(lineage.getTarget().getName(), lineage.getSources());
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

    private LineageResult lineageForQueryTerm(MySqlParser.QueryTermContext queryTerm) {
        return analyzeQueryTerm(queryTerm).result;
    }

    private MySqlLineageVisitor analyzeQueryTerm(MySqlParser.QueryTermContext queryTerm) {
        LineageResult queryResult = new LineageResult();
        MySqlLineageVisitor queryVisitor = new MySqlLineageVisitor(queryResult, routineParameters);
        queryVisitor.insideSetBranch = true;
        queryVisitor.setContext(context);
        queryVisitor.cteNames.addAll(cteNames);
        queryVisitor.tableAliases.putAll(tableAliases);
        queryVisitor.derivedColumnLineage.putAll(derivedColumnLineage);
        queryVisitor.knownDerivedSchemas.addAll(knownDerivedSchemas);
        queryVisitor.derivedAliases.putAll(derivedAliases);
        queryVisitor.derivedReferences.addAll(derivedReferences);
        MySqlParser.QueryTermContext branch = unwrapSetBranch(queryTerm);
        if (branch instanceof MySqlParser.QueryTermDefaultContext) {
            MySqlParser.QueryPrimaryContext primary = ((MySqlParser.QueryTermDefaultContext) branch).queryPrimary();
            queryVisitor.positionalOutputSelect = explicitBranchSelect(primary);
        }
        queryVisitor.visit(queryTerm);
        queryVisitor.finalizeResult();
        return queryVisitor;
    }

    private void addColumnUsages(ColumnUsageType type, List<SourceColumn> sourceColumns) {
        LineageModelUtils.addColumnUsages(result, type, columnUsageRefs(type, sourceColumns));
    }

    private List<ColumnRef> columnUsageRefs(ColumnUsageType type, List<SourceColumn> sourceColumns) {
        List<ColumnRef> refs = new ArrayList<>();
        for (SourceColumn sourceColumn : sourceColumns) {
            if (type != ColumnUsageType.ORDER_BY) {
                List<ColumnRef> joinRefs = usingJoinRefs(sourceColumn);
                if (joinRefs != null) {
                    refs.addAll(joinRefs);
                    continue;
                }
            }
            if (type == ColumnUsageType.GROUP_BY || type == ColumnUsageType.HAVING) {
                List<ColumnRef> inputRefs = knownInputColumnRefs(sourceColumn);
                if (inputRefs != null) {
                    refs.addAll(inputRefs);
                    continue;
                }
            }
            if (type != ColumnUsageType.WHERE && type != ColumnUsageType.JOIN_ON) {
                List<ColumnRef> projectionRefs = projectionAliasColumnRefs(sourceColumn);
                if (projectionRefs != null) {
                    refs.addAll(projectionRefs);
                    continue;
                }
            }
            List<SourceColumn> singleton = new ArrayList<>();
            singleton.add(sourceColumn);
            List<ColumnRef> resolved = columnRefs(singleton);
            if (resolved != null) {
                refs.addAll(resolved);
            }
        }
        return refs;
    }

    private List<ColumnRef> knownInputColumnRefs(SourceColumn column) {
        if (column.resolvedRef != null || column.qualifier != null) {
            return null;
        }
        List<ColumnRef> match = null;
        for (VisibleRelation relation : visibleRelations) {
            if (!knownDerivedSchemas.contains(relation.derivedName)) {
                return null;
            }
            List<ColumnRef> refs = caseInsensitiveColumnRefs(derivedColumnLineage.get(relation.derivedName), column.name);
            if (refs != null) {
                if (match != null) {
                    return null;
                }
                match = refs;
            }
        }
        return match;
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

    private void collectJoinColumnUsages(MySqlParser.JoinCriteriaContext ctx) {
        collectJoinColumnUsages(ctx, 0);
    }

    private void collectJoinColumnUsages(MySqlParser.JoinCriteriaContext ctx, int relationStart) {
        if (ctx.expression() != null) {
            addColumnUsages(ColumnUsageType.JOIN_ON, sourceColumns(ctx.expression()));
        } else {
            addUsingColumnUsages(ctx.identifierList(), relationStart);
        }
    }

    private void visitWriteQuery(MySqlParser.QueryContext query, TableRef target) {
        MySqlParser.QueryTermContext term = unwrapSetBranch(query.queryTerm());
        if (!insertTargetColumns.isEmpty() && term instanceof MySqlParser.QueryTermDefaultContext) {
            MySqlParser.QueryPrimaryContext primary = ((MySqlParser.QueryTermDefaultContext) term).queryPrimary();
            if (primary instanceof MySqlParser.QueryPrimaryDefaultContext) {
                positionalWriteSelect = ((MySqlParser.QueryPrimaryDefaultContext) primary).querySpecification().selectClause();
            }
        }
        try {
            visit(query);
            refreshColumnLineage();
            retargetColumnLineage(target);
        } finally {
            positionalWriteSelect = null;
        }
    }

    private void collectDmlOrganization(MySqlParser.DmlOrganizationContext ctx) {
        if (ctx == null) {
            return;
        }
        for (MySqlParser.SortItemContext sortItem : ctx.sortItem()) {
            addColumnUsages(ColumnUsageType.ORDER_BY, sourceColumns(sortItem.expression()));
        }
    }

    private void addUsingColumnUsages(MySqlParser.IdentifierListContext ctx, int relationStart) {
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
        List<ColumnLineage> unresolvedColumns = new ArrayList<>();
        boolean mapWritePositions = targetTable != null && !insertTargetColumns.isEmpty();
        boolean knownPosition = true;
        int expandedColumns = 0;
        for (Projection projection : projections) {
            int ordinal = projection.ordinal + expandedColumns;
            if (mapWritePositions && projection.wildcard()) {
                Map<String, List<ColumnRef>> columns = knownWildcardColumns(projection.sourceColumns.get(0));
                if (knownPosition && columns != null) {
                    int position = ordinal;
                    for (Map.Entry<String, List<ColumnRef>> column : columns.entrySet()) {
                        String name = position < insertTargetColumns.size()
                                ? insertTargetColumns.get(position) : column.getKey();
                        columnLineage.add(LineageModelUtils.columnLineage(
                                targetTable, name, column.getValue(), projection.expression));
                        position++;
                    }
                    expandedColumns += columns.size() - 1;
                } else {
                    knownPosition = false;
                    List<ColumnRef> sources = projectionSources(projection);
                    if (!sources.isEmpty()) {
                        columnLineage.add(LineageModelUtils.columnLineage(targetTable, "*", sources,
                                projection.expression));
                    } else if (ColumnSources.isIncomplete(sources)) {
                        unresolvedColumns.add(LineageModelUtils.columnLineage(
                                targetTable, "*", sources, projection.expression));
                    }
                }
                continue;
            }
            if (!knownPosition) {
                continue;
            }
            List<ColumnRef> sources = projectionSources(projection);
            String targetColumn = targetColumn(projection, ordinal);
            ColumnLineage lineage = LineageModelUtils.columnLineage(
                    targetTable, targetColumn, sources, projection.expression);
            if (ColumnSources.isIncomplete(sources) && sources.isEmpty()
                    && positionalOutputSelect == null && !preserveDerivedPositions) {
                unresolvedColumns.add(lineage);
            } else {
                columnLineage.add(lineage);
            }
        }
        result.setColumnLineage(columnLineage);
        result.setUnresolvedColumns(unresolvedColumns);
    }

    private Map<String, List<ColumnRef>> knownForwardedColumns(MySqlParser.QueryTermContext term) {
        MySqlParser.QueryTermContext unwrapped = unwrapSetBranch(term);
        if (!(unwrapped instanceof MySqlParser.QueryTermDefaultContext)) {
            return null;
        }
        MySqlParser.QueryPrimaryContext primary = ((MySqlParser.QueryTermDefaultContext) unwrapped).queryPrimary();
        if (!(primary instanceof MySqlParser.QueryPrimaryDefaultContext)) {
            return null;
        }
        List<MySqlParser.SelectItemContext> items = ((MySqlParser.QueryPrimaryDefaultContext) primary)
                .querySpecification().selectClause().selectItemList().selectItem();
        if (items.size() == 1 && !(items.get(0) instanceof MySqlParser.SelectExpressionContext)) {
            return knownWildcardColumns(items.get(0));
        }
        List<ColumnLineage> projected = result.getColumnLineage();
        if (items.size() != projected.size() || items.stream().allMatch(MySqlParser.SelectExpressionContext.class::isInstance)) {
            return null;
        }
        Map<String, List<ColumnRef>> forwarded = new LinkedHashMap<>();
        Set<String> names = new LinkedHashSet<>();
        for (int i = 0; i < items.size(); i++) {
            MySqlParser.SelectItemContext item = items.get(i);
            ColumnLineage column = projected.get(i);
            Map<String, List<ColumnRef>> fields = item instanceof MySqlParser.SelectExpressionContext
                    ? Collections.singletonMap(column.getTarget().getName(), column.getSources())
                    : knownWildcardColumns(item);
            if (fields == null) {
                return null;
            }
            for (Map.Entry<String, List<ColumnRef>> field : fields.entrySet()) {
                String name = field.getKey();
                if ("*".equals(name) || !names.add(name.toLowerCase(Locale.ROOT))) {
                    return null;
                }
                forwarded.put(name, field.getValue());
            }
        }
        return forwarded;
    }

    private Map<String, List<ColumnRef>> knownWildcardColumns(MySqlParser.SelectItemContext item) {
        String qualifier = item instanceof MySqlParser.SelectQualifiedStarContext
                ? qualifiedNameText(((MySqlParser.SelectQualifiedStarContext) item).qualifiedName()) : null;
        return knownWildcardColumns(new SourceColumn(qualifier, "*"));
    }

    private Map<String, List<ColumnRef>> knownWildcardColumns(SourceColumn wildcard) {
        String relation = wildcard.qualifier == null
                ? visibleRelations.size() == 1 ? visibleRelations.get(0).derivedName : null
                : derivedAliases.get(wildcard.qualifier.toLowerCase(Locale.ROOT));
        return knownDerivedSchemas.contains(relation) ? derivedColumnLineage.get(relation) : null;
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

    private String targetColumn(Projection projection, int index) {
        if (index >= 0 && index < insertTargetColumns.size()) {
            return insertTargetColumns.get(index);
        }
        return projection.targetColumn;
    }

    private List<ColumnRef> usingJoinRefs(SourceColumn column) {
        return column.resolvedRef == null && column.qualifier == null
                ? usingJoinKeys.get(column.name.toLowerCase(Locale.ROOT)) : null;
    }

    private List<ColumnRef> projectionSources(Projection projection) {
        List<ColumnRef> sources = columnRefs(projection);
        if (sources != null) {
            return incompleteScalarExpressions.contains(projection.expressionTree)
                    ? ColumnSources.incomplete(sources) : ColumnSources.complete(sources);
        }
        List<ColumnRef> known = new ArrayList<>();
        for (SourceColumn source : projection.sourceColumns) {
            List<ColumnRef> refs = columnRefs(Collections.singletonList(source));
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
        TableRef defaultTable = defaultVisibleTable();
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
            List<ColumnRef> joinRefs = usingJoinRefs(sourceColumn);
            if (joinRefs != null) {
                incomplete |= ColumnSources.isIncomplete(joinRefs);
                refs.addAll(joinRefs);
                continue;
            }
            if ("*".equals(sourceColumn.name)) {
                List<ColumnRef> wildcardRefs = wildcardColumnRefs(sourceColumn);
                if (wildcardRefs.isEmpty() && ColumnSources.status(wildcardRefs) == ColumnSourceStatus.UNKNOWN) {
                    return null;
                }
                incomplete |= ColumnSources.isIncomplete(wildcardRefs);
                refs.addAll(wildcardRefs);
                continue;
            }
            List<ColumnRef> derivedRefs = derivedColumnRefs(sourceColumn);
            if (derivedRefs == null && sourceColumn.qualifier == null && currentDmlTarget == null && !physicalJoin
                    && visibleRelations.size() > 1 && visibleRelationCount == visibleRelations.size()) {
                derivedRefs = knownInputColumnRefs(sourceColumn);
                if (derivedRefs == null) {
                    derivedRefs = knownMixedInputColumnRefs(sourceColumn.name);
                }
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
                ColumnRef match = resolvePhysicalJoinColumn(sourceColumn.name);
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

    private List<ColumnRef> knownMixedInputColumnRefs(String name) {
        if (context == null || visibleRelations.stream().noneMatch(relation -> relation.table != null)) {
            return null;
        }
        List<ColumnRef> found = null;
        for (VisibleRelation relation : visibleRelations) {
            if (relation.table != null) {
                Set<String> schema = context.getTableColumns().get(relationKey(relation.table));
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
            if (!knownDerivedSchemas.contains(relation.derivedName)) {
                return null;
            }
            List<ColumnRef> refs = caseInsensitiveColumnRefs(derivedColumnLineage.get(relation.derivedName), name);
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
        if (context == null) {
            return null;
        }
        ColumnRef match = null;
        for (VisibleRelation relation : visibleRelations) {
            Set<String> schema = context.getTableColumns().get(relationKey(relation.table));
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

    private TableRef defaultVisibleTable() {
        TableRef table = null;
        for (VisibleRelation relation : visibleRelations) {
            if (relation.table == null) {
                continue;
            }
            if (table != null) {
                return null;
            }
            table = relation.table;
        }
        if (table != null) {
            return table;
        }
        return visibleRelationCount <= 1 && inputTables.size() == 1
                ? inputTables.iterator().next()
                : null;
    }

    private List<ColumnRef> wildcardColumnRefs(SourceColumn sourceColumn) {
        Map<String, List<ColumnRef>> known = knownWildcardColumns(sourceColumn);
        if (known != null) {
            return aggregateWildcardSources(known);
        }
        List<ColumnRef> refs = new ArrayList<>();
        if (sourceColumn.qualifier != null) {
            String qualifier = sourceColumn.qualifier.toLowerCase(Locale.ROOT);
            TableRef table = tableAliases.get(qualifier);
            if (table != null) {
                refs.add(new ColumnRef(table, "*"));
                return refs;
            }
            String derivedName = derivedAliases.get(qualifier);
            if (derivedName != null) {
                return derivedWildcardColumnRefs(derivedName);
            }
            return deduplicateColumns(refs);
        }
        for (VisibleRelation relation : visibleRelations) {
            if (relation.table != null) {
                refs.add(new ColumnRef(relation.table, "*"));
            } else if (relation.derivedName != null) {
                List<ColumnRef> derived = derivedWildcardColumnRefs(relation.derivedName);
                refs = LineageModelUtils.mergeColumnRefs(refs, derived);
            }
        }
        if (refs.isEmpty() && inputTables.size() == 1) {
            refs.add(new ColumnRef(inputTables.iterator().next(), "*"));
        }
        return ColumnSources.combined(refs, refs, deduplicateColumns(refs));
    }

    private List<ColumnRef> derivedWildcardColumnRefs(String derivedName) {
        Map<String, List<ColumnRef>> columns = derivedColumnLineage.get(derivedName);
        if (columns == null) {
            return new ArrayList<>();
        }
        return aggregateWildcardSources(columns);
    }

    private static List<ColumnRef> aggregateWildcardSources(Map<String, List<ColumnRef>> columns) {
        List<ColumnRef> refs = ColumnSources.complete(Collections.emptyList());
        for (List<ColumnRef> columnRefs : columns.values()) {
            refs = LineageModelUtils.mergeColumnRefs(refs, columnRefs);
        }
        return refs;
    }

    private SourceColumn scopedSourceColumn(SourceColumn sourceColumn) {
        if (sourceColumn.resolvedRef != null) {
            return sourceColumn;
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
            return null;
        }
        Map<String, List<ColumnRef>> columns = derivedColumnLineage.get(derivedName);
        if (columns == null) {
            return null;
        }
        List<ColumnRef> refs = caseInsensitiveColumnRefs(columns, sourceColumn.name);
        if (refs != null) {
            return refs;
        }
        return derivedWildcardFallback(columns, sourceColumn.name);
    }

    private static List<ColumnRef> derivedWildcardFallback(Map<String, List<ColumnRef>> columns, String columnName) {
        List<ColumnRef> wildcard = caseInsensitiveColumnRefs(columns, "*");
        if (wildcard == null || wildcard.size() != 1) {
            return null;
        }
        ColumnRef ref = wildcard.get(0);
        if (ref.getTable() == null || !"*".equals(ref.getName())) {
            return null;
        }
        List<ColumnRef> refs = new ArrayList<>();
        refs.add(new ColumnRef(ref.getTable(), columnName));
        return refs;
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

    private boolean isCteReference(TableRef table) {
        return table.getCatalog() == null
                && table.getSchema() == null
                && cteNames.contains(table.getName().toLowerCase(Locale.ROOT));
    }

    private static boolean isDualPseudoTable(TableRef table) {
        return table.getCatalog() == null
                && table.getSchema() == null
                && "dual".equalsIgnoreCase(table.getName());
    }

    private List<ColumnLineage> readAssignments(MySqlParser.AssignmentListContext ctx, TableRef defaultTarget) {
        List<ColumnLineage> lineages = new ArrayList<>();
        for (MySqlParser.AssignmentContext assignment : ctx.assignment()) {
            List<String> parts = identifierParts(assignment.multipartIdentifier());
            String columnName = parts.get(parts.size() - 1);
            TableRef table = defaultTarget;
            if (parts.size() >= 2) {
                String qualifier = qualifierKey(parts.subList(0, parts.size() - 1));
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

    private Map<String, List<ColumnRef>> insertedSourcesByColumn(List<ColumnLineage> lineages) {
        Map<String, List<ColumnRef>> sourcesByColumn = new LinkedHashMap<>();
        for (ColumnLineage lineage : lineages) {
            if (lineage.getTarget() != null) {
                sourcesByColumn.put(lineage.getTarget().getName().toLowerCase(Locale.ROOT), lineage.getSources());
            }
        }
        return sourcesByColumn;
    }

    private List<ColumnLineage> readDuplicateKeyAssignments(MySqlParser.AssignmentListContext ctx,
                                                            TableRef defaultTarget,
                                                            Map<String, List<ColumnRef>> insertedSourcesByColumn) {
        List<ColumnLineage> lineages = new ArrayList<>();
        for (MySqlParser.AssignmentContext assignment : ctx.assignment()) {
            List<String> parts = identifierParts(assignment.multipartIdentifier());
            String columnName = parts.get(parts.size() - 1);
            TableRef table = defaultTarget;
            if (parts.size() >= 2) {
                String qualifier = qualifierKey(parts.subList(0, parts.size() - 1));
                TableRef resolved = tableAliases.get(qualifier);
                if (resolved != null) {
                    table = resolved;
                }
            }
            List<ColumnRef> sources = duplicateKeySources(assignment.expression(), insertedSourcesByColumn);
            if (sources == null) {
                sources = new ArrayList<>();
            }
            ColumnLineage lineage = new ColumnLineage();
            lineage.setTarget(new ColumnRef(table, columnName));
            lineage.setSources(sources);
            lineage.setExpression(assignment.expression().getText());
            lineages.add(lineage);
        }
        return lineages;
    }

    private List<ColumnRef> duplicateKeySources(MySqlParser.ExpressionContext expression,
                                                Map<String, List<ColumnRef>> insertedSourcesByColumn) {
        List<ColumnRef> sources = new ArrayList<>();
        List<ColumnRef> existingRowSources = resolveSources(sourceColumnsSkippingInsertedRowReferences(expression));
        if (existingRowSources != null) {
            sources.addAll(existingRowSources);
        }
        for (String valuesColumn : valuesFunctionColumns(expression)) {
            List<ColumnRef> insertedSources = insertedSourcesByColumn.get(valuesColumn.toLowerCase(Locale.ROOT));
            if (insertedSources != null) {
                sources.addAll(insertedSources);
            }
        }
        for (String valuesColumn : insertRowAliasColumns(expression)) {
            List<ColumnRef> insertedSources = insertedSourcesByColumn.get(valuesColumn.toLowerCase(Locale.ROOT));
            if (insertedSources != null) {
                sources.addAll(insertedSources);
            }
        }
        return deduplicateColumns(sources);
    }

    private List<String> insertRowAliasColumns(ParseTree tree) {
        List<String> columns = new ArrayList<>();
        collectInsertRowAliasColumns(tree, columns);
        return columns;
    }

    private void collectInsertRowAliasColumns(ParseTree tree, List<String> columns) {
        if (tree instanceof MySqlParser.DereferenceContext) {
            List<String> parts = collectDereferenceParts((MySqlParser.DereferenceContext) tree);
            if (parts.size() >= 2) {
                String alias = parts.get(parts.size() - 2).toLowerCase(Locale.ROOT);
                Map<String, String> aliasColumns = insertRowAliasColumns.get(alias);
                if (aliasColumns != null) {
                    String aliasColumn = parts.get(parts.size() - 1).toLowerCase(Locale.ROOT);
                    String targetColumn = aliasColumns.get(aliasColumn);
                    if (targetColumn != null) {
                        columns.add(targetColumn);
                    }
                    return;
                }
            }
        }
        for (int i = 0; i < tree.getChildCount(); i++) {
            collectInsertRowAliasColumns(tree.getChild(i), columns);
        }
    }

    private List<SourceColumn> sourceColumnsSkippingInsertedRowReferences(ParseTree tree) {
        Set<SourceColumn> columns = new LinkedHashSet<>();
        collectSourceColumnsSkippingInsertedRowReferences(tree, columns);
        return new ArrayList<>(columns);
    }

    private void collectSourceColumnsSkippingInsertedRowReferences(ParseTree tree, Set<SourceColumn> columns) {
        if (isValuesFunctionCall(tree) || isDefaultFunctionCall(tree) || isInsertRowAliasReference(tree)) {
            return;
        }
        if (tree instanceof MySqlParser.ColumnReferenceContext
                || tree instanceof MySqlParser.DereferenceContext
                || tree instanceof MySqlParser.ScalarSubqueryContext
                || tree instanceof MySqlParser.ExistsExprContext
                || tree instanceof MySqlParser.PredicateContext) {
            collectSourceColumns(tree, columns);
            return;
        }
        for (int i = 0; i < tree.getChildCount(); i++) {
            collectSourceColumnsSkippingInsertedRowReferences(tree.getChild(i), columns);
        }
    }

    private boolean isInsertRowAliasReference(ParseTree tree) {
        if (!(tree instanceof MySqlParser.DereferenceContext)) {
            return false;
        }
        List<String> parts = collectDereferenceParts((MySqlParser.DereferenceContext) tree);
        return parts.size() >= 2
                && insertRowAliases.contains(parts.get(parts.size() - 2).toLowerCase(Locale.ROOT));
    }

    private List<String> valuesFunctionColumns(ParseTree tree) {
        List<String> columns = new ArrayList<>();
        collectValuesFunctionColumns(tree, columns);
        return columns;
    }

    private void collectValuesFunctionColumns(ParseTree tree, List<String> columns) {
        if (isValuesFunctionCall(tree)) {
            MySqlParser.FunctionCallContext functionCall = (MySqlParser.FunctionCallContext) tree;
            String column = directColumnName(functionCall.expressionList().expression(0));
            if (column != null) {
                columns.add(column);
            }
            return;
        }
        for (int i = 0; i < tree.getChildCount(); i++) {
            collectValuesFunctionColumns(tree.getChild(i), columns);
        }
    }

    private boolean isValuesFunctionCall(ParseTree tree) {
        if (!(tree instanceof MySqlParser.FunctionCallContext)) {
            return false;
        }
        MySqlParser.FunctionCallContext functionCall = (MySqlParser.FunctionCallContext) tree;
        return functionCall.functionName() != null
                && "values".equalsIgnoreCase(functionCall.functionName().getText())
                && functionCall.expressionList() != null
                && functionCall.expressionList().expression().size() == 1;
    }

    private boolean isDefaultFunctionCall(ParseTree tree) {
        return tree instanceof MySqlParser.FunctionCallContext
                && ((MySqlParser.FunctionCallContext) tree).functionName() != null
                && "default".equalsIgnoreCase(((MySqlParser.FunctionCallContext) tree).functionName().getText());
    }

    private String directColumnName(MySqlParser.ExpressionContext expression) {
        List<SourceColumn> columns = sourceColumns(expression);
        if (columns.size() != 1) {
            return null;
        }
        SourceColumn sourceColumn = columns.get(0);
        if (sourceColumn.resolvedRef != null) {
            return sourceColumn.resolvedRef.getName();
        }
        return unqualifiedName(sourceColumn.name);
    }

    private List<ColumnRef> deduplicateColumns(List<ColumnRef> columns) {
        List<ColumnRef> deduplicated = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (ColumnRef column : columns) {
            String key = columnKey(column);
            if (seen.add(key)) {
                deduplicated.add(column);
            }
        }
        return deduplicated;
    }

    private List<ColumnRef> resolveSources(List<SourceColumn> sourceColumns) {
        List<ColumnRef> refs = new ArrayList<>();
        for (SourceColumn sc : sourceColumns) {
            if (sc.resolvedRef != null) {
                refs.add(sc.resolvedRef);
                continue;
            }
            SourceColumn col = scopedSourceColumn(sc);
            List<ColumnRef> joinRefs = usingJoinRefs(col);
            if (joinRefs != null) {
                refs.addAll(joinRefs);
                continue;
            }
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
        if (tree instanceof MySqlParser.ScalarSubqueryContext) {
            MySqlParser.ScalarSubqueryContext subquery = (MySqlParser.ScalarSubqueryContext) tree;
            LineageResult subResult = lineageForQuery(subquery.query());
            inputTables.addAll(subResult.getInputTables());
            return;
        }
        if (tree instanceof MySqlParser.ExistsExprContext) {
            MySqlParser.ExistsExprContext exists = (MySqlParser.ExistsExprContext) tree;
            LineageResult subResult = lineageForQuery(exists.query());
            inputTables.addAll(subResult.getInputTables());
            return;
        }
        if (tree instanceof MySqlParser.PredicateContext) {
            MySqlParser.PredicateContext predicate = (MySqlParser.PredicateContext) tree;
            if (predicate.query() != null) {
                LineageResult subResult = lineageForQuery(predicate.query());
                inputTables.addAll(subResult.getInputTables());
            }
        }
        for (int i = 0; i < tree.getChildCount(); i++) {
            collectSubqueryInputs(tree.getChild(i));
        }
    }

    private boolean containsSubquery(ParseTree tree) {
        if (tree instanceof MySqlParser.ScalarSubqueryContext) {
            return true;
        }
        if (tree instanceof MySqlParser.ExistsExprContext) {
            return true;
        }
        if (tree instanceof MySqlParser.PredicateContext) {
            MySqlParser.PredicateContext predicate = (MySqlParser.PredicateContext) tree;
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

    private LineageResult lineageForQuery(MySqlParser.QueryContext query) {
        if (projectionSubqueries == null) {
            return analyzeSubquery(query);
        }
        return projectionSubqueries.computeIfAbsent(query, this::analyzeSubquery);
    }

    private LineageResult analyzeSubquery(MySqlParser.QueryContext query) {
        LineageResult queryResult = new LineageResult();
        MySqlLineageVisitor queryVisitor = new MySqlLineageVisitor(queryResult, routineParameters);
        queryVisitor.setContext(context);
        queryVisitor.cteNames.addAll(cteNames);
        queryVisitor.tableAliases.putAll(tableAliases);
        queryVisitor.derivedColumnLineage.putAll(derivedColumnLineage);
        queryVisitor.knownDerivedSchemas.addAll(knownDerivedSchemas);
        queryVisitor.derivedAliases.putAll(derivedAliases);
        queryVisitor.derivedReferences.addAll(derivedReferences);
        if (query.getParent() instanceof MySqlParser.ScalarSubqueryContext) {
            MySqlParser.QueryTermContext term = unwrapSetBranch(query.queryTerm());
            if (term instanceof MySqlParser.QueryTermDefaultContext) {
                queryVisitor.positionalOutputSelect =
                        explicitBranchSelect(((MySqlParser.QueryTermDefaultContext) term).queryPrimary());
            }
        }
        queryVisitor.visit(query);
        queryVisitor.collectTopLevelQueryProjections(query);
        queryVisitor.finalizeResult();
        return queryResult;
    }

    private void collectTopLevelQueryProjections(MySqlParser.QueryContext query) {
        if (!projections.isEmpty()) {
            return;
        }
        MySqlParser.QuerySpecificationContext specification = topLevelQuerySpecification(query);
        if (specification == null || specification.selectClause() == null) {
            return;
        }
        List<MySqlParser.SelectItemContext> items = specification.selectClause().selectItemList().selectItem();
        for (int i = 0; i < items.size(); i++) {
            MySqlParser.SelectItemContext item = items.get(i);
            if (item instanceof MySqlParser.SelectExpressionContext) {
                Projection projection = projection((MySqlParser.SelectExpressionContext) item, i, false);
                if (projection != null) {
                    projections.add(projection);
                }
            } else if (item instanceof MySqlParser.SelectStarContext) {
                projections.add(starProjection(null, item.getText(), i));
            } else if (item instanceof MySqlParser.SelectQualifiedStarContext) {
                MySqlParser.SelectQualifiedStarContext star = (MySqlParser.SelectQualifiedStarContext) item;
                projections.add(starProjection(qualifiedNameText(star.qualifiedName()), item.getText(), i));
            }
        }
    }

    private static MySqlParser.QuerySpecificationContext topLevelQuerySpecification(MySqlParser.QueryContext query) {
        if (!(query.queryTerm() instanceof MySqlParser.QueryTermDefaultContext)) {
            return null;
        }
        MySqlParser.QueryPrimaryContext primary =
                ((MySqlParser.QueryTermDefaultContext) query.queryTerm()).queryPrimary();
        if (!(primary instanceof MySqlParser.QueryPrimaryDefaultContext)) {
            return null;
        }
        return ((MySqlParser.QueryPrimaryDefaultContext) primary).querySpecification();
    }

    private Projection projection(MySqlParser.SelectExpressionContext ctx, int ordinal, boolean preserveExpressionName) {
        String expression = ctx.expression().getText();
        List<SourceColumn> sourceColumns = sourceColumns(ctx.expression());
        addNamedWindowSourceColumns(ctx.expression(), sourceColumns);
        String directColumn = sourceColumns.size() == 1 && isDirectColumnExpression(expression, sourceColumns.get(0))
                ? unqualifiedName(sourceColumns.get(0).name)
                : null;
        if (sourceColumns.isEmpty() && ctx.alias == null && !preserveExpressionName) {
            if (containsSystemVariable(ctx.expression())) {
                return new Projection(sourceColumns, expression, expression, ctx.expression(), ordinal);
            }
            return null;
        }
        String targetColumn = directColumn;
        if (ctx.alias != null) {
            targetColumn = cleanIdentifier(ctx.alias);
        } else if (preserveExpressionName && targetColumn == null) {
            targetColumn = expression;
        }
        if (targetColumn == null) {
            return null;
        }
        return new Projection(sourceColumns, targetColumn, expression, ctx.expression(), ordinal);
    }

    private Projection starProjection(String qualifier, String expression, int ordinal) {
        List<SourceColumn> sourceColumns = new ArrayList<>();
        sourceColumns.add(new SourceColumn(qualifier, "*"));
        return new Projection(sourceColumns, "*", expression, null, ordinal);
    }

    private static boolean containsSystemVariable(ParseTree tree) {
        if (tree instanceof MySqlParser.SystemVariableReferenceContext) {
            return true;
        }
        for (int i = 0; i < tree.getChildCount(); i++) {
            if (containsSystemVariable(tree.getChild(i))) return true;
        }
        return false;
    }

    private void addNamedWindowSourceColumns(ParseTree tree, List<SourceColumn> sourceColumns) {
        Set<SourceColumn> columns = new LinkedHashSet<>(sourceColumns);
        collectNamedWindowSourceColumns(tree, columns);
        sourceColumns.clear();
        sourceColumns.addAll(columns);
    }

    private void collectNamedWindowSourceColumns(ParseTree tree, Set<SourceColumn> columns) {
        if (tree instanceof MySqlParser.WindowRefContext) {
            MySqlParser.WindowRefContext windowRef = (MySqlParser.WindowRefContext) tree;
            if (windowRef.identifier() != null) {
                MySqlParser.WindowSpecContext windowSpec =
                        namedWindows.get(cleanIdentifier(windowRef.identifier()).toLowerCase(Locale.ROOT));
                if (windowSpec != null) {
                    columns.addAll(sourceColumns(windowSpec));
                }
            }
            return;
        }
        for (int i = 0; i < tree.getChildCount(); i++) {
            collectNamedWindowSourceColumns(tree.getChild(i), columns);
        }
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

    private void addScalarSubquerySourceColumns(MySqlParser.QueryContext query, Set<SourceColumn> columns) {
        LineageResult subResult = lineageForQuery(query);
        mergeInputTables(subResult);
        LineageModelUtils.mergeColumnUsages(result, subResult);
        if (subResult.getColumnLineage().isEmpty() || LineageModelUtils.hasIncompleteColumnSources(subResult)) {
            // Keep the status on the enclosing expressions without adding a synthetic source column.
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

    private List<ColumnRef> predicateSubqueryProjectionRefs(MySqlParser.QueryContext query) {
        MySqlLineageVisitor queryVisitor = new MySqlLineageVisitor(new LineageResult(), routineParameters);
        queryVisitor.setContext(context);
        queryVisitor.cteNames.addAll(cteNames);
        queryVisitor.tableAliases.putAll(tableAliases);
        queryVisitor.derivedColumnLineage.putAll(derivedColumnLineage);
        queryVisitor.knownDerivedSchemas.addAll(knownDerivedSchemas);
        queryVisitor.derivedAliases.putAll(derivedAliases);
        queryVisitor.derivedReferences.addAll(derivedReferences);
        queryVisitor.visit(query);
        MySqlParser.QuerySpecificationContext specification = topLevelQuerySpecification(query);
        if (specification == null || specification.selectClause() == null) {
            return new ArrayList<>();
        }
        List<ColumnRef> refs = new ArrayList<>();
        for (MySqlParser.SelectItemContext item : specification.selectClause().selectItemList().selectItem()) {
            if (item instanceof MySqlParser.SelectExpressionContext) {
                List<ColumnRef> itemRefs = queryVisitor.columnRefs(
                        queryVisitor.sourceColumns(((MySqlParser.SelectExpressionContext) item).expression()));
                if (itemRefs != null) {
                    refs.addAll(itemRefs);
                }
            }
        }
        return refs;
    }

    private void collectSourceColumns(ParseTree tree, Set<SourceColumn> columns) {
        if (isDefaultFunctionCall(tree)) {
            return;
        }
        if (tree instanceof MySqlParser.WindowSpecContext) {
            MySqlParser.WindowSpecContext windowSpec = (MySqlParser.WindowSpecContext) tree;
            String inheritedWindow = inheritedWindowName(windowSpec);
            if (inheritedWindow != null) {
                MySqlParser.WindowSpecContext inheritedSpec = namedWindows.get(inheritedWindow);
                if (inheritedSpec != null && inheritedSpec != windowSpec) {
                    collectSourceColumns(inheritedSpec, columns);
                }
            }
        }
        if (tree instanceof MySqlParser.ColumnReferenceContext) {
            MySqlParser.ColumnReferenceContext colRef = (MySqlParser.ColumnReferenceContext) tree;
            if (isUnquotedNonColumnLiteral(colRef.identifier())) {
                return;
            }
            String column = cleanIdentifier(colRef.identifier());
            if (!routineParameters.contains(column.toLowerCase(Locale.ROOT))) {
                columns.add(new SourceColumn(null, column));
            }
            return;
        }
        if (tree instanceof MySqlParser.DereferenceContext) {
            MySqlParser.DereferenceContext deref = (MySqlParser.DereferenceContext) tree;
            List<String> parts = collectDereferenceParts(deref);
            if (parts.size() >= 2) {
                String qualifier = qualifierKey(parts.subList(0, parts.size() - 1));
                String name = parts.get(parts.size() - 1);
                columns.add(new SourceColumn(qualifier, name));
            } else if (parts.size() == 1) {
                columns.add(new SourceColumn(null, parts.get(0)));
            }
            return;
        }
        if (tree instanceof MySqlParser.ScalarSubqueryContext) {
            MySqlParser.ScalarSubqueryContext subquery = (MySqlParser.ScalarSubqueryContext) tree;
            addScalarSubquerySourceColumns(subquery.query(), columns);
            return;
        }
        if (tree instanceof MySqlParser.ExistsExprContext) {
            MySqlParser.ExistsExprContext exists = (MySqlParser.ExistsExprContext) tree;
            LineageResult subResult = lineageForQuery(exists.query());
            mergeInputTables(subResult);
            for (io.github.linesql.core.model.ColumnUsage usage : subResult.getColumnUsages()) {
                if (usage.getColumn() != null && usage.getColumn().getTable() != null) {
                    columns.add(SourceColumn.resolved(usage.getColumn()));
                }
            }
            return;
        }
        if (tree instanceof MySqlParser.PredicateContext) {
            MySqlParser.PredicateContext predicate = (MySqlParser.PredicateContext) tree;
            if (predicate.query() != null) {
                LineageResult subResult = lineageForQuery(predicate.query());
                mergeInputTables(subResult);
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

    private static String inheritedWindowName(MySqlParser.WindowSpecContext ctx) {
        if (ctx == null || ctx.windowInheritance() == null) {
            return null;
        }
        return cleanIdentifier(ctx.windowInheritance().getText()).toLowerCase(Locale.ROOT);
    }

    private void mergeInputTables(LineageResult subResult) {
        if (inputTables.addAll(subResult.getInputTables())) {
            result.setInputTables(new ArrayList<>(inputTables));
        }
    }

    private List<String> collectDereferenceParts(MySqlParser.DereferenceContext ctx) {
        List<String> parts = new ArrayList<>();
        ParseTree base = ctx.primaryExpression();
        collectPrimaryParts(base, parts);
        parts.add(cleanIdentifier(ctx.identifier()));
        return parts;
    }

    private void collectPrimaryParts(ParseTree tree, List<String> parts) {
        if (tree instanceof MySqlParser.DereferenceContext) {
            MySqlParser.DereferenceContext deref = (MySqlParser.DereferenceContext) tree;
            collectPrimaryParts(deref.primaryExpression(), parts);
            parts.add(cleanIdentifier(deref.identifier()));
        } else if (tree instanceof MySqlParser.ColumnReferenceContext) {
            MySqlParser.ColumnReferenceContext colRef = (MySqlParser.ColumnReferenceContext) tree;
            parts.add(cleanIdentifier(colRef.identifier()));
        }
    }

    // ============ Utility ============

    private TableRef tableRef(MySqlParser.MultipartIdentifierContext ctx) {
        return qualifyTable(rawTableRef(ctx));
    }

    private TableRef qualifyTable(TableRef table) {
        if (context == null || context.getDefaultSchema() == null || table.getSchema() != null
                || table.getCatalog() != null) {
            return table;
        }
        return new TableRef(null, context.getDefaultSchema(), table.getName());
    }

    private static TableRef rawTableRef(MySqlParser.MultipartIdentifierContext ctx) {
        List<String> parts = identifierParts(ctx);
        return LineageModelUtils.tableRefFromParts(parts);
    }

    private TableRef showTableRef(
            MySqlParser.MultipartIdentifierContext table,
            MySqlParser.ShowFromSchemaContext schema) {
        List<String> parts = identifierParts(table);
        if (parts.size() == 1 && schema != null) {
            List<String> qualified = new ArrayList<>();
            qualified.add(cleanIdentifier(schema.identifier()));
            qualified.add(parts.get(0));
            return LineageModelUtils.tableRefFromParts(qualified);
        }
        return tableRef(table);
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

    private static List<String> identifierParts(MySqlParser.MultipartIdentifierContext ctx) {
        List<String> parts = new ArrayList<>();
        for (MySqlParser.IdentifierContext id : ctx.identifier()) {
            parts.add(cleanIdentifier(id));
        }
        return parts;
    }

    private static String qualifiedNameText(MySqlParser.QualifiedNameContext ctx) {
        List<String> parts = new ArrayList<>();
        for (MySqlParser.IdentifierContext id : ctx.identifier()) {
            parts.add(cleanIdentifier(id));
        }
        return qualifierKey(parts);
    }

    private static String tableAlias(MySqlParser.TableAliasContext ctx) {
        if (ctx == null || ctx.strictIdentifier() == null) {
            return null;
        }
        return cleanIdentifier(ctx.strictIdentifier().getText());
    }

    private static List<String> tableAliasColumnAliases(MySqlParser.TableAliasContext ctx) {
        List<String> aliases = new ArrayList<>();
        if (ctx != null && ctx.columnAliases != null) {
            for (MySqlParser.IdentifierContext id : ctx.columnAliases.identifier()) {
                aliases.add(cleanIdentifier(id));
            }
        }
        return aliases;
    }

    private static List<String> cteColumnAliases(MySqlParser.NamedQueryContext ctx) {
        List<String> aliases = new ArrayList<>();
        if (ctx.columnAliases != null) {
            for (MySqlParser.IdentifierContext id : ctx.columnAliases.identifier()) {
                aliases.add(cleanIdentifier(id));
            }
        }
        return aliases;
    }

    private static List<String> identifierNames(MySqlParser.IdentifierListContext ctx) {
        List<String> names = new ArrayList<>();
        for (MySqlParser.IdentifierContext id : ctx.identifier()) {
            names.add(cleanIdentifier(id));
        }
        return names;
    }

    static String cleanIdentifier(MySqlParser.IdentifierContext ctx) {
        return cleanIdentifier(ctx.getText());
    }

    private static boolean isUnquotedNonColumnLiteral(MySqlParser.IdentifierContext ctx) {
        String text = ctx.getText();
        if (text.startsWith("`")) {
            return false;
        }
        String normalized = text.toLowerCase(Locale.ROOT);
        return "true".equals(normalized)
                || "false".equals(normalized)
                || "null".equals(normalized)
                || "unknown".equals(normalized)
                || "default".equals(normalized)
                || "current_date".equals(normalized)
                || "current_time".equals(normalized)
                || "current_timestamp".equals(normalized)
                || "current_user".equals(normalized)
                || "utc_date".equals(normalized)
                || "utc_time".equals(normalized)
                || "utc_timestamp".equals(normalized)
                || "localtime".equals(normalized)
                || "localtimestamp".equals(normalized);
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
        final ParseTree expressionTree;
        final int ordinal;

        Projection(List<SourceColumn> sourceColumns, String targetColumn, String expression, ParseTree expressionTree, int ordinal) {
            this.sourceColumns = sourceColumns;
            this.targetColumn = targetColumn;
            this.expression = expression;
            this.expressionTree = expressionTree;
            this.ordinal = ordinal;
        }
        boolean wildcard() {
            return expressionTree == null && "*".equals(targetColumn);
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
            return Objects.equals(resolvedRef, that.resolvedRef)
                    && Objects.equals(qualifier, that.qualifier)
                    && Objects.equals(name, that.name);
        }

        @Override
        public int hashCode() {
            return Objects.hash(resolvedRef, qualifier, name);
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
