package io.github.linesql.core.internal;

import io.github.linesql.core.facade.SqlLineageParser;
import io.github.linesql.core.model.ColumnLineage;
import io.github.linesql.core.model.ColumnRef;
import io.github.linesql.core.model.ColumnSourceStatus;
import io.github.linesql.core.model.ColumnSources;
import io.github.linesql.core.model.ColumnUsage;
import io.github.linesql.core.model.Diagnostic;
import io.github.linesql.core.model.DiagnosticSeverity;
import io.github.linesql.core.model.DialectCandidate;
import io.github.linesql.core.model.LineageResult;
import io.github.linesql.core.model.ParseContext;
import io.github.linesql.core.model.ParseOptions;
import io.github.linesql.core.model.ParsedSql;
import io.github.linesql.core.model.SqlDialect;
import io.github.linesql.core.model.StatementType;
import io.github.linesql.core.model.TableRef;
import io.github.linesql.core.spi.DialectDetector;
import io.github.linesql.core.spi.DialectParser;
import io.github.linesql.core.spi.SplitDialectParser;
import io.github.linesql.core.spi.StatementSplitter;
import io.github.linesql.core.util.LineageModelUtils;
import io.github.linesql.core.util.SqlTextNormalizer;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.ServiceLoader;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

public class DefaultSqlLineageParser implements SqlLineageParser {
    private static final Pattern SHARED_TRANSACTION_CONTROL = Pattern.compile(
            "^(?:START\\s+TRANSACTION|BEGIN(?:\\s+(?:WORK|TRANSACTION))?"
                    + "|(?:COMMIT|ROLLBACK)(?:\\s+(?:WORK|TRANSACTION))?(?:\\s+AND\\s+(?:NO\\s+)?CHAIN)?"
                    + "|(?:(?:RELEASE\\s+)?SAVEPOINT|ROLLBACK\\s+TO(?:\\s+SAVEPOINT)?)\\s+[\\p{L}_][\\p{L}\\p{N}_$]*"
                    + ")\\s*;?$", Pattern.CASE_INSENSITIVE);


    private static final Pattern EXPLAIN_PREFIX = Pattern.compile("^EXPLAIN\\b", Pattern.CASE_INSENSITIVE);

    private final Map<SqlDialect, DialectParser> parsers = new EnumMap<>(SqlDialect.class);
    private final DialectDetector dialectDetector;
    private final StatementSplitter statementSplitter;

    public DefaultSqlLineageParser() {
        this(ServiceLoader.load(DialectParser.class), new SimpleDialectDetector(), new SimpleStatementSplitter());
    }

    DefaultSqlLineageParser(Iterable<DialectParser> dialectParsers,
                            DialectDetector dialectDetector,
                            StatementSplitter statementSplitter) {
        for (DialectParser parser : dialectParsers) {
            this.parsers.put(parser.dialect(), parser);
        }
        this.dialectDetector = dialectDetector;
        this.statementSplitter = statementSplitter;
    }

    @Override
    public List<LineageResult> parseScript(String script) {
        return parseScript(script, ParseOptions.defaults(), new ParseContext());
    }

    @Override
    public List<LineageResult> parseScript(String script, ParseOptions options, ParseContext context) {
        script = SqlTextNormalizer.maskLeadingBom(script);
        List<LineageResult> results = new ArrayList<>();
        DialectCandidate scriptCandidate = selectScriptDialect(script, options);
        SimpleStatementSplitter.ScriptStatements split = splitScript(script, options, scriptCandidate);
        List<String> statements = split.statements;
        for (String statement : statements) {
            DialectCandidate statementCandidate = scriptCandidate != null && statements.size() == 1 && script.equals(statement)
                    ? scriptCandidate : selectStatementDialect(statement, options);
            DialectCandidate candidate = statementCandidate;
            if (shouldUseScriptDialect(scriptCandidate, statementCandidate, statement)) {
                candidate = new DialectCandidate(
                        scriptCandidate.getDialect(),
                        scriptCandidate.getConfidence(),
                        scriptCandidate.getReason() + "; inherited from script context");
            }
            LineageResult result = parseStatement(statement, candidate.getDialect(), options, context);
            DialectCandidate fallbackCandidate = postgresFallback(statement, options, candidate, statementCandidate, result);
            if (fallbackCandidate != null) {
                LineageResult fallback = parseStatement(statement, SqlDialect.POSTGRESQL, options, context);
                if (fallback.getDiagnostics().stream().noneMatch(d -> d.getSeverity() == DiagnosticSeverity.ERROR)) {
                    result = fallback;
                    candidate = fallbackCandidate;
                }
            }
            LineageResult sparkRead = recoverSparkReadWithDashComments(statement, options, context, candidate, result);
            if (sparkRead != null) {
                results.add(sparkRead);
                continue;
            }
            // The generic splitter can split stored routine bodies that belong to one statement.
            if (statements.size() == 1 && canRecoverSpark(options, candidate, result)) {
                LineageResult shared = recoverSharedStatement(statement, options, context);
                if (shared != null) {
                    results.add(shared);
                    continue;
                }
            }

            boolean transactionControl = canRecoverSpark(options, candidate, result)
                    && SHARED_TRANSACTION_CONTROL.matcher(SqlTextNormalizer.normalize(statement).trim()).matches();
            LineageResult recovered = (statements.size() == 1 || transactionControl || isExplainStatement(statement))
                    ? recoverDetectedAlternative(statement, options, context, candidate, result) : null;
            if (recovered != null) {
                results.add(recovered);
                continue;
            }
            applyDetection(result, candidate);
            results.add(result);
        }
        if (split.unterminatedCommentOffset >= 0) {
            SqlDialect dialect = SqlDialect.UNKNOWN;
            if (!options.getDialectHints().isEmpty()) {
                dialect = options.getDialectHints().get(0);
            } else if (scriptCandidate != null
                    && scriptCandidate.getConfidence() > SimpleDialectDetector.GENERIC_SPARK_CONFIDENCE) {
                dialect = scriptCandidate.getDialect();
            }
            Diagnostic diagnostic = unterminatedComment(split.unterminatedCommentOffset);
            results.add(LineageResult.error(dialect, diagnostic.getCode(), diagnostic.getMessage()));
        }
        return results;
    }

    private static Diagnostic unterminatedComment(int offset) {
        return Diagnostic.error("SQL_UNTERMINATED_BLOCK_COMMENT",
                "Unterminated SQL block comment at character offset " + offset + " (zero-based).");
    }

    private DialectCandidate postgresFallback(String statement, ParseOptions options, DialectCandidate candidate,
                                               DialectCandidate statementCandidate, LineageResult result) {
        if (!parsers.containsKey(SqlDialect.POSTGRESQL) || !options.getDialectHints().isEmpty()) {
            return null;
        }
        if (candidate != statementCandidate && statementCandidate.getDialect() == SqlDialect.POSTGRESQL
                && result.getDiagnostics().stream().anyMatch(d -> "FLINK_PARSE_ERROR".equals(d.getCode()))) {
            return statementCandidate;
        }
        if (candidate.getDialect() == SqlDialect.MYSQL
                && result.getDiagnostics().stream().anyMatch(d -> "MYSQL_PARSE_ERROR".equals(d.getCode()))
                && SimpleDialectDetector.hasDeleteUsingReturning(statement)) {
            return dialectDetector.detectCandidates(statement).stream()
                    .filter(alternative -> alternative.getDialect() == SqlDialect.POSTGRESQL)
                    .findFirst()
                    .orElse(null);
        }
        return null;
    }

    private LineageResult recoverSparkReadWithDashComments(String statement, ParseOptions options, ParseContext context,
                                                           DialectCandidate candidate, LineageResult result) {
        if (candidate.getDialect() != SqlDialect.MYSQL || !options.getDialectHints().isEmpty()
                || !options.isDialectDetectionEnabled() || !parsers.containsKey(SqlDialect.SPARK)
                || result.getStatementType() != StatementType.UNKNOWN
                || result.getDiagnostics().stream().noneMatch(d -> "MYSQL_PARSE_ERROR".equals(d.getCode()))
                || !SqlTextNormalizer.hasSparkOnlyDashComment(statement)
                || SqlTextNormalizer.hasSemanticComments(statement)) {
            return null;
        }

        LineageResult trial;
        try {
            trial = parseStatement(statement, SqlDialect.SPARK, options, trialContext(context));
        } catch (RuntimeException | StackOverflowError failure) {
            return null;
        }
        if (trial.getStatementType() != StatementType.SELECT
                || trial.getDiagnostics().stream().anyMatch(d -> d.getSeverity() == DiagnosticSeverity.ERROR)) {
            return null;
        }
        applyDetection(trial, new DialectCandidate(SqlDialect.SPARK, 0.75,
                "Spark read parsed with dash comments after MySQL syntax failed"));
        return trial;
    }

    private LineageResult recoverDetectedAlternative(String statement, ParseOptions options, ParseContext context,
                                                     DialectCandidate primary, LineageResult result) {
        boolean sharedFlinkRead = primary.getDialect() == SqlDialect.FLINK && options.getDialectHints().isEmpty()
                && options.isDialectDetectionEnabled()
                && result.getDiagnostics().stream().anyMatch(d -> "FLINK_PARSE_ERROR".equals(d.getCode()))
                && SimpleDialectDetector.hasJsonFunctionWithNullSafeEquality(statement);
        if ((!sharedFlinkRead && !canRecoverSpark(options, primary, result))
                || SqlTextNormalizer.hasSemanticComments(statement)) {
            return null;
        }

        Map<SqlDialect, LineageResult> accepted = new LinkedHashMap<>();
        for (SqlDialect dialect : parsers.keySet()) {
            if (dialect == primary.getDialect() || dialect == SqlDialect.UNKNOWN) {
                continue;
            }
            LineageResult trial;
            try {
                trial = parseStatement(statement, dialect, options, trialContext(context));
            } catch (RuntimeException | StackOverflowError failure) {
                return null;
            }
            if (trial.getStatementType() != StatementType.UNKNOWN
                    && trial.getDiagnostics().stream().noneMatch(d -> d.getSeverity() == DiagnosticSeverity.ERROR)) {
                accepted.put(dialect, trial);
            }
        }
        String failedParser = primary.getConfidence() == SimpleDialectDetector.GENERIC_SPARK_CONFIDENCE
                ? "generic Spark" : "Spark";
        if (accepted.size() == 1 && !sharedFlinkRead) {
            SqlDialect dialect = accepted.keySet().iterator().next();
            LineageResult recovered = parseStatement(statement, dialect, options, context);
            applyDetection(recovered, new DialectCandidate(dialect, 0.75,
                    "Only this registered dialect parsed the statement after " + failedParser + " failed"));
            return recovered;
        }
        if (accepted.size() > 1) {
            String normalized = SqlTextNormalizer.normalize(statement).trim();
            boolean explainedRead = EXPLAIN_PREFIX.matcher(normalized).find();
            LineageResult agreedStatement = sharedFlinkRead ? null : recoverAgreedStatement(normalized, accepted, explainedRead);
            if (agreedStatement != null) {
                return agreedStatement;
            }
            LineageResult common = accepted.values().iterator().next();
            List<ColumnSourceStatus> sharedStatuses = sharedFlinkRead ? sourceStatuses(common) : Collections.emptyList();
            if (sharedFlinkRead && (common.getStatementType() != StatementType.SELECT
                    || sharedStatuses.stream().anyMatch(status -> status != ColumnSourceStatus.RESOLVED
                            && status != ColumnSourceStatus.SOURCE_FREE))) {
                return null;
            }
            // Reads only: speculative parsers must not choose a session dialect or
            // mutate caller state. Empty/partial extraction cannot establish agreement.
            boolean agrees = (common.getStatementType() == StatementType.SELECT || common.getStatementType() == StatementType.READ_METADATA)
                    && common.getOutputTables().isEmpty() && !common.getColumnLineage().isEmpty()
                    && accepted.values().stream().allMatch(trial -> trial.getDiagnostics().stream().allMatch(diagnostic ->
                            diagnostic.getSeverity() == DiagnosticSeverity.INFO
                                    || "OCEANBASE_COMPATIBILITY_MODE_INFERRED".equals(diagnostic.getCode()))
                        && (trial.getStatementType() == common.getStatementType()
                            || (explainedRead && (trial.getStatementType() == StatementType.SELECT
                                || trial.getStatementType() == StatementType.READ_METADATA)))
                        && trial.getInputTables().equals(common.getInputTables())
                        && trial.getOutputTables().equals(common.getOutputTables())
                        && sameColumnLineage(trial.getColumnLineage(), common.getColumnLineage())
                        && (!sharedFlinkRead || trial.getUnresolvedColumns().isEmpty()
                            && sourceStatuses(trial).equals(sharedStatuses)));
            if (agrees) {
                boolean sameUsages = accepted.values().stream().allMatch(trial ->
                        sameColumnUsages(trial.getColumnUsages(), common.getColumnUsages()));
                if (!sameUsages) {
                    common.setColumnUsages(sharedColumnUsages(common.getColumnUsages(), accepted.values()));
                    common.setReferencedColumns(commonFields(common.getReferencedColumns(), accepted, false));
                }
                if (explainedRead) common.setStatementType(StatementType.READ_METADATA);
                common.setDialect(SqlDialect.UNKNOWN);
                common.setDialectConfidence(0.5);
                common.setDialectDetectionReason("Shared read lineage across candidate dialects: " + accepted.keySet());
                String evidence = sameUsages ? " agree on read lineage"
                        : " agree on output lineage and only shared column usages were retained";
                common.getDiagnostics().add(Diagnostic.warning("DIALECT_AMBIGUOUS_SHARED_LINEAGE",
                        "Candidate dialects " + accepted.keySet() + evidence + "; no execution dialect was selected."));
                return common;
            }
            if (sharedFlinkRead) {
                return null;
            }
            result.getDiagnostics().add(Diagnostic.error("DIALECT_AMBIGUOUS",
                    "Candidate dialects " + accepted.keySet() + " produce different or incomplete lineage."));
            if (accepted.values().stream().allMatch(trial -> trial.getStatementType() == StatementType.SELECT
                    && trial.getOutputTables().isEmpty())) {
                List<io.github.linesql.core.model.TableRef> tables = new ArrayList<>(common.getInputTables());
                tables.removeIf(table -> accepted.values().stream().anyMatch(trial -> !trial.getInputTables().contains(table)));
                List<ColumnRef> fields = commonFields(common.getReferencedColumns(), accepted, false);
                List<ColumnRef> outputs = commonFields(common.getOutputColumns(), accepted, true);
                if (!tables.isEmpty() || !fields.isEmpty() || !outputs.isEmpty()) {
                    // The rejected primary parser did not determine syntax validity when
                    // accepted alternatives agree on the physical read scope.
                    if (!tables.isEmpty() && accepted.values().stream().allMatch(trial -> trial.getInputTables().equals(tables))) {
                        result.getDiagnostics().removeIf(diagnostic -> "SPARK_PARSE_ERROR".equals(diagnostic.getCode()));
                    }
                    result.setStatementType(StatementType.SELECT);
                    result.setDialect(SqlDialect.UNKNOWN);
                    result.setDialectConfidence(0.0);
                    result.setDialectDetectionReason("Only shared SQL references retained after conflicting candidate parses");
                    result.setInputTables(tables);
                    result.setOutputTables(new ArrayList<>());
                    result.setReferencedColumns(fields);
                    result.setOutputColumns(outputs);
                    result.setColumnLineage(agreedReadColumnLineage(accepted.values(), tables));
                    List<ColumnUsage> usages = sharedColumnUsages(common.getColumnUsages(), accepted.values());
                    usages.removeIf(usage -> {
                        ColumnRef column = usage.getColumn();
                        return column == null || column.getTable() == null || !tables.contains(column.getTable())
                                || column.getName() == null || "*".equals(column.getName());
                    });
                    result.setColumnUsages(usages);
                    return result;
                }
            }
        }
        return null;
    }

    /**
     * Reuses static facts from agreeing parsers. Trials run with isolated session state, and a
     * shared result does not pick an execution dialect or replay mutations into the caller's context.
     */
    private static LineageResult recoverAgreedStatement(String normalized, Map<SqlDialect, LineageResult> accepted,
                                                        boolean explained) {
        boolean tableMetadata = normalized.matches("(?is)^SHOW\\s+(?:(?:FULL\\s+)?COLUMNS\\s+(?:FROM|IN)"
                + "|(?:INDEX(?:ES)?|KEYS)\\s+(?:FROM|IN)|CREATE\\s+(?:TABLE|VIEW))\\b.*");
        boolean viewRename = normalized.matches("(?is)^ALTER\\s+MATERIALIZED\\s+VIEW\\b.*\\bRENAME\\s+TO\\b.*");
        boolean tablePrivilege = normalized.matches("(?is)^(?:GRANT|REVOKE)\\s+.+?\\s+ON\\s+"
                + "(?:TABLE\\s+[^\\s]+|[^\\s.]+(?:\\.[^\\s.]+)+)\\s+(?:TO|FROM)\\b.*");
        if (tableMetadata || viewRename || tablePrivilege) {
            Map<SqlDialect, LineageResult> structured = new LinkedHashMap<>();
            for (Map.Entry<SqlDialect, LineageResult> entry : accepted.entrySet()) {
                LineageResult result = entry.getValue();
                StatementType type = result.getStatementType();
                boolean recognized = (tableMetadata && type == StatementType.READ_METADATA
                            && !result.getInputTables().isEmpty())
                        || (viewRename && (type == StatementType.RENAME_TABLE || type == StatementType.ALTER_VIEW)
                            && result.getInputTables().size() == 1 && result.getOutputTables().size() == 1)
                        || (tablePrivilege && (type == StatementType.CONTROL || type == StatementType.ALTER_TABLE)
                            && result.getInputTables().isEmpty() && result.getOutputTables().size() == 1);
                if (recognized) {
                    structured.put(entry.getKey(), result);
                }
            }
            // Generic command handlers may recognize the statement but omit the object operands.
            boolean oldNameAgrees = viewRename && structured.size() == 1
                    && hasAgreedRenameSource(accepted, structured.values().iterator().next());
            if (structured.size() > 1 || oldNameAgrees || (tableMetadata && structured.size() == 1
                    && normalized.matches("(?s).*\\\\G\\s*;?"))) {
                if (!oldNameAgrees && !hasOnlyOpaqueCommandAlternatives(accepted, structured,
                        tableMetadata, viewRename, tablePrivilege)) {
                    return null;
                }
                accepted = structured;
            } else if (viewRename || tablePrivilege) {
                return null;
            }
        }
        final Map<SqlDialect, LineageResult> candidates = accepted;
        LineageResult common = candidates.values().iterator().next();
        boolean explainedWrite = explained && candidates.values().stream()
                .anyMatch(candidate -> candidate.getStatementType() == StatementType.READ_METADATA)
                && candidates.values().stream().allMatch(candidate -> candidate.getStatementType() == StatementType.READ_METADATA
                        || candidate.getStatementType() == StatementType.INSERT);
        StatementType type = explainedWrite ? StatementType.READ_METADATA
                : viewRename ? StatementType.RENAME_TABLE
                : tablePrivilege ? StatementType.CONTROL : common.getStatementType();
        switch (type) {
            case CONTROL:
                if (tablePrivilege) {
                    break;
                }
                if ((!SHARED_TRANSACTION_CONTROL.matcher(normalized).matches()
                        && !normalized.matches("(?is)^(?:EXECUTE|DEALLOCATE|DROP\\s+USER|SET\\s+ROLE|KILL)\\b.*$"))
                        || !common.getInputTables().isEmpty() || !common.getOutputTables().isEmpty()
                        || !common.getColumnLineage().isEmpty() || !common.getColumnUsages().isEmpty()) {
                    return null;
                }
                break;
            case READ_METADATA:
                if (!explainedWrite && (!common.getOutputTables().isEmpty() || !common.getColumnLineage().isEmpty())) {
                    return null;
                }
                break;
            case UPDATE:
                if (common.getOutputTables().size() != 1 || common.getColumnLineage().isEmpty()) {
                    return null;
                }
                break;
            case RENAME_TABLE:
                if (!viewRename) {
                    return null;
                }
                break;
            case CREATE_TABLE_AS_SELECT:
                if (common.getInputTables().isEmpty() || common.getOutputTables().size() != 1) {
                    return null;
                }
                break;
            case ALTER_TABLE:
            case CREATE_TABLE_LIKE:
                if (common.getOutputTables().size() != 1 || !common.getColumnLineage().isEmpty()) {
                    return null;
                }
                break;
            case DROP_TABLE:
            case DROP_VIEW:
                int minimumTargets = type == StatementType.DROP_VIEW ? 2 : 1;
                if (common.getOutputTables().size() < minimumTargets || !common.getInputTables().isEmpty()
                        || !common.getColumnLineage().isEmpty() || !common.getColumnUsages().isEmpty()) {
                    return null;
                }
                break;
            case CREATE_ROUTINE:
            case DROP_ROUTINE:
                if (!common.getInputTables().isEmpty() || !common.getOutputTables().isEmpty()
                        || !common.getColumnLineage().isEmpty()) {
                    return null;
                }
                break;
            default:
                return null;
        }

        if (!candidates.values().stream().allMatch(candidate ->
                (explainedWrite || viewRename || tablePrivilege || candidate.getStatementType() == type)
                        && candidate.getInputTables().equals(common.getInputTables())
                        && candidate.getOutputTables().equals(common.getOutputTables())
                        && candidate.getDiagnostics().stream().allMatch(diagnostic ->
                                diagnostic.getSeverity() == DiagnosticSeverity.INFO
                                        || "OCEANBASE_COMPATIBILITY_MODE_INFERRED".equals(diagnostic.getCode())))) {
            return null;
        }
        boolean sameLineage = candidates.values().stream().allMatch(candidate ->
                sameColumnLineage(candidate.getColumnLineage(), common.getColumnLineage()));
        if (!sameLineage && (type != StatementType.CREATE_TABLE_AS_SELECT
                || hasConflictingColumnLineage(candidates.values()))) {
            return null;
        }
        boolean sameUsages = candidates.values().stream().allMatch(candidate ->
                sameColumnUsages(candidate.getColumnUsages(), common.getColumnUsages()));
        if (!sameUsages && (type == StatementType.UPDATE || type == StatementType.CREATE_TABLE_AS_SELECT)
                && hasConflictingColumnUsages(candidates.values())) {
            return null;
        }

        LineageResult shared = new LineageResult();
        shared.setStatementType(type);
        shared.setInputTables(new ArrayList<>(common.getInputTables()));
        shared.setOutputTables(new ArrayList<>(common.getOutputTables()));
        if (sameLineage) {
            shared.setColumnLineage(new ArrayList<>(common.getColumnLineage()));
        }
        shared.setColumnUsages(sameUsages ? new ArrayList<>(common.getColumnUsages())
                : sharedColumnUsages(common.getColumnUsages(), candidates.values()));
        shared.setReferencedColumns(commonFields(common.getReferencedColumns(), candidates, false));
        shared.setOutputColumns(commonFields(common.getOutputColumns(), candidates, true));
        shared.setDialectConfidence(0.5);
        shared.setDialectDetectionReason("Shared static result across candidate dialects: " + candidates.keySet());
        String evidence = candidates.size() == 1 ? "The structured parser supplied the object operands"
                : "Candidate dialects " + candidates.keySet() + " agree on statement type and table lineage";
        shared.getDiagnostics().add(Diagnostic.warning("DIALECT_AMBIGUOUS_SHARED_LINEAGE",
                evidence + "; no execution dialect was selected."));
        if (!sameLineage || !sameUsages) {
            shared.getDiagnostics().add(Diagnostic.warning("COLUMN_LINEAGE_PARTIAL",
                    sameLineage ? "Only column usages shared by all candidate dialects were retained."
                            : "Candidate dialects differ on column lineage. The shared table lineage was retained."));
        }
        return shared;
    }

    private static boolean hasOnlyOpaqueCommandAlternatives(Map<SqlDialect, LineageResult> accepted,
                                                             Map<SqlDialect, LineageResult> structured,
                                                             boolean tableMetadata, boolean viewRename,
                                                             boolean tablePrivilege) {
        LineageResult first = structured.values().iterator().next();
        for (Map.Entry<SqlDialect, LineageResult> entry : accepted.entrySet()) {
            if (structured.containsKey(entry.getKey())) {
                continue;
            }
            LineageResult candidate = entry.getValue();
            StatementType type = candidate.getStatementType();
            if (!candidate.getInputTables().isEmpty() || !candidate.getColumnLineage().isEmpty()
                    || !candidate.getColumnUsages().isEmpty()) {
                return false;
            }
            boolean opaqueShow = tableMetadata && type == StatementType.READ_METADATA
                    && candidate.getOutputTables().isEmpty();
            boolean opaquePrivilege = tablePrivilege && type == StatementType.CONTROL
                    && candidate.getOutputTables().isEmpty();
            boolean renameSourceOnly = viewRename && (type == StatementType.ALTER_TABLE || type == StatementType.ALTER_VIEW)
                    && candidate.getOutputTables().equals(first.getInputTables());
            if (!opaqueShow && !opaquePrivilege && !renameSourceOnly) {
                return false;
            }
        }
        return true;
    }

    private static boolean hasConflictingColumnLineage(Collection<LineageResult> candidates) {
        List<ColumnLineage> known = Collections.emptyList();
        for (LineageResult candidate : candidates) {
            List<ColumnLineage> current = candidate.getColumnLineage();
            if (current.isEmpty()) {
                continue;
            }
            if (!known.isEmpty() && !sameColumnLineage(known, current)) {
                return true;
            }
            known = current;
        }
        return false;
    }

    private static boolean hasConflictingColumnUsages(Collection<LineageResult> candidates) {
        // Missing clause usages can be omitted. Competing positive claims cannot be reconciled that way.
        for (LineageResult left : candidates) {
            for (LineageResult right : candidates) {
                List<ColumnUsage> a = left.getColumnUsages();
                List<ColumnUsage> b = right.getColumnUsages();
                if (!containsColumnUsages(a, b) && !containsColumnUsages(b, a)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean containsColumnUsages(List<ColumnUsage> available, List<ColumnUsage> required) {
        return required.stream().allMatch(usage -> available.stream().anyMatch(other -> sameColumnUsage(usage, other)));
    }

    private static boolean hasAgreedRenameSource(Map<SqlDialect, LineageResult> accepted, LineageResult rename) {
        return accepted.values().stream().allMatch(candidate -> candidate == rename
                || ((candidate.getStatementType() == StatementType.ALTER_TABLE
                        || candidate.getStatementType() == StatementType.ALTER_VIEW)
                        && candidate.getInputTables().isEmpty()
                        && candidate.getOutputTables().equals(rename.getInputTables())
                        && candidate.getColumnLineage().isEmpty()));
    }

    private static List<ColumnLineage> agreedReadColumnLineage(Collection<LineageResult> candidates,
                                                              List<TableRef> sharedTables) {
        List<Map<String, List<ColumnLineage>>> indexed = candidates.stream()
                .map(DefaultSqlLineageParser::readOutputColumns).collect(Collectors.toList());
        List<ColumnLineage> agreed = new ArrayList<>();
        for (Map.Entry<String, List<ColumnLineage>> output : indexed.get(0).entrySet()) {
            if (output.getValue().size() != 1) {
                continue;
            }
            ColumnLineage column = output.getValue().get(0);
            List<ColumnLineage> peers = new ArrayList<>();
            for (Map<String, List<ColumnLineage>> candidate : indexed) {
                List<ColumnLineage> matches = candidate.get(output.getKey());
                if (matches == null || matches.size() != 1
                        || !sameColumnRef(matches.get(0).getTarget(), column.getTarget())) {
                    break;
                }
                peers.add(matches.get(0));
            }
            if (peers.size() == indexed.size()) {
                ColumnLineage consensus = commonReadColumn(column, peers, sharedTables);
                if (consensus != null) {
                    agreed.add(consensus);
                }
            }
        }
        return agreed;
    }

    private static Map<String, List<ColumnLineage>> readOutputColumns(LineageResult candidate) {
        Map<String, List<ColumnLineage>> columns = new LinkedHashMap<>();
        List<ColumnLineage> projections = new ArrayList<>(candidate.getColumnLineage());
        projections.addAll(candidate.getUnresolvedColumns());
        for (ColumnLineage projection : projections) {
            ColumnRef target = projection.getTarget();
            if (target != null && target.getTable() == null && target.getName() != null
                    && !"*".equals(target.getName())) {
                columns.computeIfAbsent(target.getName().toLowerCase(Locale.ROOT), name -> new ArrayList<>())
                        .add(projection);
            }
        }
        return columns;
    }

    private static ColumnLineage commonReadColumn(ColumnLineage column, List<ColumnLineage> peers,
                                                  List<TableRef> sharedTables) {
        if (peers.stream().allMatch(peer -> peer.getSourceStatus() == ColumnSourceStatus.SOURCE_FREE
                && peer.getSources().isEmpty())) {
            return LineageModelUtils.columnLineage(column.getTarget(), ColumnSources.complete(Collections.emptyList()), null);
        }
        if (peers.stream().anyMatch(peer -> peer.getSourceStatus() != ColumnSourceStatus.RESOLVED
                && peer.getSourceStatus() != ColumnSourceStatus.PARTIAL)) {
            return null;
        }
        List<ColumnRef> sharedSources = column.getSources().stream()
                .filter(source -> source.getTable() != null && sharedTables.contains(source.getTable())
                        && source.getName() != null && !"*".equals(source.getName()))
                .filter(source -> peers.stream().allMatch(peer -> peer.getSources().stream()
                        .anyMatch(other -> sameColumnRef(source, other))))
                .collect(Collectors.toList());
        if (sharedSources.isEmpty()) {
            return null;
        }
        boolean complete = peers.stream().allMatch(peer -> peer.getSourceStatus() == ColumnSourceStatus.RESOLVED
                && sameSourceSet(peer.getSources(), sharedSources));
        ColumnLineage consensus = LineageModelUtils.columnLineage(column.getTarget(), sharedSources, null);
        consensus.setSourceStatus(complete ? ColumnSourceStatus.RESOLVED : ColumnSourceStatus.PARTIAL);
        return consensus;
    }

    private static boolean sameSourceSet(List<ColumnRef> left, List<ColumnRef> right) {
        return left.stream().allMatch(source -> right.stream().anyMatch(other -> sameColumnRef(source, other)));
    }

    private static List<ColumnRef> commonFields(List<ColumnRef> fields, Map<SqlDialect, LineageResult> candidates,
                                               boolean outputs) {
        List<ColumnRef> common = new ArrayList<>();
        for (ColumnRef field : fields) {
            if (candidates.values().stream().allMatch(candidate ->
                    (outputs ? candidate.getOutputColumns() : candidate.getReferencedColumns()).stream()
                            .anyMatch(other -> sameColumnRef(field, other)))) common.add(field);
        }
        return common;
    }

    private static boolean isExplainStatement(String statement) {
        return EXPLAIN_PREFIX.matcher(SqlTextNormalizer.normalize(statement).trim()).find();
    }

    private static boolean canRecoverSpark(ParseOptions options, DialectCandidate primary, LineageResult result) {
        return primary.getDialect() == SqlDialect.SPARK
                && options.getDialectHints().isEmpty() && options.isDialectDetectionEnabled()
                && (result.getDiagnostics().stream().anyMatch(d -> "SPARK_PARSE_ERROR".equals(d.getCode()))
                    || (result.getStatementType() == StatementType.UNKNOWN && result.getDiagnostics().isEmpty()));
    }

    private LineageResult recoverSharedStatement(String statement, ParseOptions options, ParseContext context) {
        StatementType expected;
        int inputTableCount;
        int outputTableCount = 0;
        SqlDialect firstDialect = SqlDialect.FLINK;
        SqlDialect secondDialect = SqlDialect.STARROCKS;
        String command;
        if (SimpleDialectDetector.isSharedDropCatalog(statement)) {
            expected = StatementType.CONTROL;
            inputTableCount = 0;
            command = "DROP CATALOG";
        } else if (SimpleDialectDetector.isSharedShowCreateDatabase(statement)) {
            expected = StatementType.READ_METADATA;
            inputTableCount = 0;
            firstDialect = SqlDialect.MYSQL;
            command = "SHOW CREATE DATABASE";
        } else if (SimpleDialectDetector.isSharedShowCreateView(statement)) {
            expected = StatementType.READ_METADATA;
            inputTableCount = 1;
            command = "SHOW CREATE VIEW";
        } else if (SimpleDialectDetector.isSharedDropMaterializedView(statement)) {
            expected = StatementType.DROP_VIEW;
            inputTableCount = 0;
            outputTableCount = 1;
            firstDialect = SqlDialect.HIVE;
            command = "DROP MATERIALIZED VIEW";
        } else if (SimpleDialectDetector.isSharedDropColumnList(statement)) {
            expected = StatementType.ALTER_TABLE;
            inputTableCount = 0;
            outputTableCount = 1;
            secondDialect = SqlDialect.ORACLE;
            command = "ALTER TABLE DROP (columns)";
        } else if (SimpleDialectDetector.isSharedRoleControl(statement)) {
            expected = StatementType.CONTROL;
            inputTableCount = 0;
            firstDialect = SqlDialect.HIVE;
            command = "CREATE or DROP ROLE";
        } else if (SimpleDialectDetector.isSharedShowRoles(statement)) {
            expected = StatementType.READ_METADATA;
            inputTableCount = 0;
            firstDialect = SqlDialect.HIVE;
            command = "SHOW ROLES";
        } else if (SimpleDialectDetector.isSharedInheritedWindow(statement)) {
            expected = StatementType.SELECT;
            inputTableCount = -1;
            secondDialect = SqlDialect.HIVE;
            command = "inherited WINDOW";
        } else if (SimpleDialectDetector.isSharedQueryPagination(statement)) {
            expected = StatementType.SELECT;
            inputTableCount = -1;
            secondDialect = SqlDialect.POSTGRESQL;
            command = "SELECT pagination";
        } else if (SimpleDialectDetector.isSharedAddColumn(statement)) {
            expected = StatementType.ALTER_TABLE;
            inputTableCount = 0;
            outputTableCount = 1;
            secondDialect = SqlDialect.HIVE;
            command = "ALTER TABLE ADD column";
        } else if (SimpleDialectDetector.isSharedColumnChangeScope(statement)) {
            expected = StatementType.ALTER_TABLE;
            inputTableCount = 0;
            outputTableCount = 1;
            secondDialect = SqlDialect.HIVE;
            command = "ALTER TABLE column maintenance scope";
        } else {
            return null;
        }
        LineageResult first = parseSharedStatement(statement, firstDialect, options, context,
                expected, inputTableCount, outputTableCount);
        LineageResult second = parseSharedStatement(statement, secondDialect, options, context,
                expected, inputTableCount, outputTableCount);
        if (first == null || second == null || !first.getInputTables().equals(second.getInputTables())
                || !first.getOutputTables().equals(second.getOutputTables())
                || !sameColumnUsages(first.getColumnUsages(), second.getColumnUsages())
                || !sameColumnLineage(first.getColumnLineage(), second.getColumnLineage())) {
            return null;
        }
        LineageResult shared = new LineageResult();
        shared.setStatementType(expected);
        shared.setInputTables(new ArrayList<>(first.getInputTables()));
        shared.setOutputTables(new ArrayList<>(first.getOutputTables()));
        shared.setColumnUsages(new ArrayList<>(first.getColumnUsages()));
        shared.setColumnLineage(new ArrayList<>(first.getColumnLineage()));
        String firstName = firstDialect == SqlDialect.HIVE ? "Hive"
                : firstDialect == SqlDialect.MYSQL ? "MySQL" : "Flink";
        String secondName = secondDialect == SqlDialect.HIVE ? "Hive"
                : secondDialect == SqlDialect.ORACLE ? "Oracle"
                : secondDialect == SqlDialect.POSTGRESQL ? "PostgreSQL" : "StarRocks";
        shared.setDialectDetectionReason(firstName + " and " + secondName + " both support this " + command + " syntax");
        return shared;
    }

    private LineageResult parseSharedStatement(String statement, SqlDialect dialect, ParseOptions options,
                                               ParseContext context, StatementType expected, int inputTableCount,
                                               int outputTableCount) {
        if (!parsers.containsKey(dialect)) {
            return null;
        }
        try {
            LineageResult trial = parseStatement(statement, dialect, options, trialContext(context));
            if (trial.getStatementType() == expected && trial.getDiagnostics().isEmpty()
                    && (inputTableCount < 0 || trial.getInputTables().size() == inputTableCount)
                    && trial.getOutputTables().size() == outputTableCount
                    && (expected == StatementType.SELECT || trial.getColumnLineage().isEmpty())) {
                return trial;
            }
        } catch (RuntimeException | StackOverflowError failure) {
            return null;
        }
        return null;
    }

    private static List<ColumnUsage> sharedColumnUsages(List<ColumnUsage> usages, Collection<LineageResult> candidates) {
        List<ColumnUsage> shared = new ArrayList<>(usages);
        shared.removeIf(usage -> candidates.stream().anyMatch(candidate ->
                candidate.getColumnUsages().stream().noneMatch(other -> sameColumnUsage(usage, other))));
        return shared;
    }

    private static boolean sameColumnUsages(List<ColumnUsage> first, List<ColumnUsage> second) {
        if (first.size() != second.size()) {
            return false;
        }
        for (int i = 0; i < first.size(); i++) {
            ColumnUsage left = first.get(i);
            ColumnUsage right = second.get(i);
            if (!sameColumnUsage(left, right)) {
                return false;
            }
        }
        return true;
    }

    private static boolean sameColumnUsage(ColumnUsage left, ColumnUsage right) {
        return left.getType() == right.getType() && sameColumnRef(left.getColumn(), right.getColumn());
    }

    private static List<ColumnSourceStatus> sourceStatuses(LineageResult result) {
        return result.getColumnLineage().stream().map(ColumnLineage::getSourceStatus).collect(Collectors.toList());
    }

    private static boolean sameColumnLineage(List<ColumnLineage> first, List<ColumnLineage> second) {
        if (first.size() != second.size()) {
            return false;
        }
        for (int i = 0; i < first.size(); i++) {
            ColumnLineage left = first.get(i);
            ColumnLineage right = second.get(i);
            if (!sameColumnRef(left.getTarget(), right.getTarget())
                    || !Objects.equals(left.getExpression(), right.getExpression())
                    || left.getSources().size() != right.getSources().size()) {
                return false;
            }
            for (int j = 0; j < left.getSources().size(); j++) {
                if (!sameColumnRef(left.getSources().get(j), right.getSources().get(j))) {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean sameColumnRef(ColumnRef first, ColumnRef second) {
        return first == second || (first != null && second != null
                && Objects.equals(first.getName(), second.getName())
                && Objects.equals(first.getTable(), second.getTable()));
    }

    private static ParseContext trialContext(ParseContext context) {
        if (context == null) {
            return null;
        }
        ParseContext trial = new ParseContext();
        trial.setDefaultCatalog(context.getDefaultCatalog());
        trial.setDefaultSchema(context.getDefaultSchema());
        trial.getTableColumns().putAll(context.getTableColumns());
        trial.getMySqlOpenHandlers().putAll(context.getMySqlOpenHandlers());
        Map<String, LineageResult> temporaryRelations = context.getTemporaryRelations();
        trial.setTemporaryRelations(temporaryRelations == null ? null : new LinkedHashMap<>(temporaryRelations));
        for (SqlDialect dialect : SqlDialect.values()) {
            trial.getSessionTemporaryRelations(dialect).putAll(context.getSessionTemporaryRelations(dialect));
            trial.getPreparedStatements(dialect).putAll(context.getPreparedStatements(dialect));
            trial.getSessionStringVariables(dialect).putAll(context.getSessionStringVariables(dialect));
            trial.getCatalogDefaultSchemas(dialect).putAll(context.getCatalogDefaultSchemas(dialect));
        }
        return trial;
    }

    @Override
    public LineageResult parseStatement(String sql, SqlDialect dialect, ParseOptions options, ParseContext context) {
        DialectParser parser = parsers.get(dialect);
        if (parser == null) {
            return LineageResult.error(dialect, "DIALECT_NOT_REGISTERED", "No parser registered for dialect: " + dialect);
        }
        LineageResult result = parser.parse(SqlTextNormalizer.normalize(sql, dialect), options, context);
        return withExplainNamespace(sql, result, context);
    }

    private static LineageResult withExplainNamespace(String sql, LineageResult result, ParseContext context) {
        if (context != null && (context.getDefaultCatalog() != null || context.getDefaultSchema() != null)
                && isExplainStatement(sql)) {
            applyExplainNamespace(result, context);
        }
        return result;
    }

    private static void applyExplainNamespace(LineageResult result, ParseContext context) {
        // Some dialect visitors do not consume ParseContext defaults. EXPLAIN is
        // analyzed in the current session namespace, just like its inner query.
        // Copy result nodes so speculative trials cannot mutate session definitions.
        Function<TableRef, TableRef> table = ref -> {
            if (ref == null) return null;
            String catalog = ref.getCatalog() == null ? context.getDefaultCatalog() : ref.getCatalog();
            String schema = ref.getSchema();
            if (schema == null && ref.getCatalog() == null) schema = context.getDefaultSchema();
            return new TableRef(catalog, schema, ref.getName());
        };
        Function<ColumnRef, ColumnRef> column = ref -> ref == null ? null : new ColumnRef(table.apply(ref.getTable()), ref.getName());
        result.setInputTables(result.getInputTables().stream().map(table).collect(Collectors.toList()));
        result.setOutputTables(result.getOutputTables().stream().map(table).collect(Collectors.toList()));
        result.setReferencedColumns(result.getReferencedColumns().stream().map(column).collect(Collectors.toList()));
        result.setOutputColumns(result.getOutputColumns().stream().map(column).collect(Collectors.toList()));
        result.setColumnUsages(result.getColumnUsages().stream()
                .map(usage -> new ColumnUsage(usage.getType(), column.apply(usage.getColumn()))).collect(Collectors.toList()));
        result.setColumnLineage(remapColumnLineage(result.getColumnLineage(), column));
        result.setUnresolvedColumns(remapColumnLineage(result.getUnresolvedColumns(), column));
    }

    private static List<ColumnLineage> remapColumnLineage(List<ColumnLineage> originals,
                                                          Function<ColumnRef, ColumnRef> column) {
        List<ColumnLineage> lineages = new ArrayList<>();
        for (ColumnLineage original : originals) {
            ColumnLineage copy = new ColumnLineage();
            copy.setTarget(column.apply(original.getTarget()));
            copy.setSources(original.getSources().stream().map(column).collect(Collectors.toList()));
            copy.setSourceStatus(original.getSourceStatus());
            copy.setExpression(original.getExpression());
            lineages.add(copy);
        }
        return lineages;
    }

    public ParsedSql parseSyntax(String sql, SqlDialect dialect, ParseOptions options) {
        DialectParser parser = parsers.get(dialect);
        if (parser instanceof SplitDialectParser) {
            return ((SplitDialectParser) parser).parseSyntax(SqlTextNormalizer.maskLeadingBom(sql), options);
        }
        List<Diagnostic> diagnostics = new ArrayList<>();
        diagnostics.add(Diagnostic.error("SYNTAX_PARSER_NOT_REGISTERED",
                "No independent syntax parser registered for dialect: " + dialect));
        return new ParsedSql(dialect, sql, null, diagnostics);
    }

    public List<ParsedSql> parseScriptSyntax(String script, SqlDialect dialect, ParseOptions options) {
        List<ParsedSql> parsed = new ArrayList<>();
        SimpleStatementSplitter.ScriptStatements split = splitScript(SqlTextNormalizer.maskLeadingBom(script), options, null);
        for (String statement : split.statements) {
            parsed.add(parseSyntax(statement, dialect, options));
        }
        if (split.unterminatedCommentOffset >= 0) {
            parsed.add(new ParsedSql(dialect, script.substring(split.unterminatedCommentOffset), null,
                    java.util.Collections.singletonList(unterminatedComment(split.unterminatedCommentOffset))));
        }
        return parsed;
    }

    public LineageResult analyze(ParsedSql parsed, ParseOptions options, ParseContext context) {
        DialectParser parser = parsers.get(parsed.getDialect());
        if (parser instanceof SplitDialectParser) {
            LineageResult result = ((SplitDialectParser) parser).analyze(parsed, options, context);
            return withExplainNamespace(parsed.getSql(), result, context);
        }
        return LineageResult.error(parsed.getDialect(), "LINEAGE_ANALYZER_NOT_REGISTERED",
                "No independent lineage analyzer registered for dialect: " + parsed.getDialect());
    }

    private SimpleStatementSplitter.ScriptStatements splitScript(String script, ParseOptions options,
                                                                  DialectCandidate scriptCandidate) {
        if (statementSplitter.getClass() != SimpleStatementSplitter.class) {
            return new SimpleStatementSplitter.ScriptStatements(statementSplitter.split(script), -1,
                    false, false, false, false);
        }
        if (!options.getDialectHints().isEmpty()) {
            SqlDialect dialect = options.getDialectHints().get(0);
            if (dialect == SqlDialect.OCEANBASE) {
                String mode = options.getDialectOptions() == null
                        ? null : options.getDialectOptions().get("oceanbase.compatibilityMode");
                String normalizedMode = mode == null ? "" : mode.trim();
                if ("mysql".equalsIgnoreCase(normalizedMode)) {
                    dialect = SqlDialect.MYSQL;
                } else if ("oracle".equalsIgnoreCase(normalizedMode)
                        || SimpleStatementSplitter.isOracleBlockScript(script)) {
                    dialect = SqlDialect.ORACLE;
                }
            }
            return SimpleStatementSplitter.splitWithDelimiters(script, dialect);
        }
        if (scriptCandidate != null && scriptCandidate.getDialect() == SqlDialect.SQLSERVER) {
            return ((SimpleStatementSplitter) statementSplitter).splitDetectedSqlServerBatches(script);
        }
        if (scriptCandidate != null && scriptCandidate.getDialect() == SqlDialect.ORACLE
                && (SimpleStatementSplitter.containsOracleSlashLine(script)
                    || SimpleStatementSplitter.isOracleBlockScript(script))) {
            return SimpleStatementSplitter.splitWithDelimiters(script, SqlDialect.ORACLE);
        }
        return SimpleStatementSplitter.splitWithDelimiters(script, SqlDialect.UNKNOWN);
    }

    private DialectCandidate selectStatementDialect(String statement, ParseOptions options) {
        if (!options.getDialectHints().isEmpty()) {
            return new DialectCandidate(options.getDialectHints().get(0), 1.0, "Dialect selected from parse options hint");
        }
        if (!options.isDialectDetectionEnabled()) {
            return new DialectCandidate(SqlDialect.UNKNOWN, 0.0, "Dialect detection is disabled");
        }
        List<DialectCandidate> candidates = dialectDetector.detectCandidates(statement);
        return candidates.isEmpty()
                ? new DialectCandidate(SqlDialect.UNKNOWN, 0.0, "No dialect candidate detected")
                : candidates.get(0);
    }

    private DialectCandidate selectScriptDialect(String script, ParseOptions options) {
        if (!options.getDialectHints().isEmpty() || !options.isDialectDetectionEnabled()) {
            return null;
        }
        List<DialectCandidate> candidates = dialectDetector.detectCandidates(script);
        return candidates.isEmpty() ? null : candidates.get(0);
    }

    private boolean shouldUseScriptDialect(DialectCandidate scriptCandidate, DialectCandidate statementCandidate,
                                           String statement) {
        if (scriptCandidate == null
                || scriptCandidate.getDialect() == statementCandidate.getDialect()
                || scriptCandidate.getConfidence() < 0.95
                || scriptCandidate.getConfidence() <= statementCandidate.getConfidence()
                || !parsers.containsKey(scriptCandidate.getDialect())) {
            return false;
        }
        return isContextOverridable(statementCandidate.getDialect())
                || (scriptCandidate.getDialect() == SqlDialect.FLINK
                    && statementCandidate.getDialect() == SqlDialect.POSTGRESQL
                    && SimpleDialectDetector.hasSharedConflictDoNothing(statement))
                || (scriptCandidate.getDialect() == SqlDialect.FLINK
                    && statementCandidate.getDialect() == SqlDialect.HIVE
                    && SimpleDialectDetector.hasSharedHiveSetFileFormat(statement))
                || (scriptCandidate.getDialect() == SqlDialect.STARROCKS
                    && statementCandidate.getDialect() == SqlDialect.FLINK
                    && SimpleDialectDetector.hasSharedCatalogUse(statement));
    }

    private static boolean isContextOverridable(SqlDialect dialect) {
        return dialect == SqlDialect.SPARK
                || dialect == SqlDialect.MYSQL
                || dialect == SqlDialect.UNKNOWN;
    }

    private void applyDetection(LineageResult result, DialectCandidate candidate) {
        result.setDialectConfidence(candidate.getConfidence());
        result.setDialectDetectionReason(candidate.getReason());
    }
}
