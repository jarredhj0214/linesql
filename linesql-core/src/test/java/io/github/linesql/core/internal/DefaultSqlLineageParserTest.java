package io.github.linesql.core.internal;

import io.github.linesql.core.model.LineageResult;
import io.github.linesql.core.model.DialectCandidate;
import io.github.linesql.core.model.TableRef;
import io.github.linesql.core.model.ColumnRef;
import io.github.linesql.core.model.ColumnLineage;
import io.github.linesql.core.model.ColumnSourceStatus;
import io.github.linesql.core.model.ColumnSources;
import io.github.linesql.core.util.LineageModelUtils;
import io.github.linesql.core.model.ParseContext;
import io.github.linesql.core.model.ParseOptions;
import io.github.linesql.core.model.SqlDialect;
import io.github.linesql.core.model.StatementType;
import io.github.linesql.core.spi.DialectParser;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class DefaultSqlLineageParserTest {
    @Test
    public void reusesScriptDetectionOnlyForAnIdenticalStatement() {
        List<String> inspected = new ArrayList<>();
        SimpleDialectDetector detector = new SimpleDialectDetector() {
            @Override
            public List<DialectCandidate> detectCandidates(String sql) {
                inspected.add(sql);
                return super.detectCandidates(sql);
            }
        };
        String statement = "SELECT id FROM sales.orders";
        DefaultSqlLineageParser unchanged = new DefaultSqlLineageParser(
                Collections.singletonList(new FakeParser(SqlDialect.SPARK)), detector, Collections::singletonList);
        assertEquals(SqlDialect.SPARK, unchanged.parseScript(statement).get(0).getDialect());
        assertEquals(Collections.singletonList(statement), inspected);

        inspected.clear();
        DefaultSqlLineageParser trimmed = new DefaultSqlLineageParser(
                Collections.singletonList(new FakeParser(SqlDialect.SPARK)), detector,
                script -> Collections.singletonList(statement));
        String script = " " + statement + ";";
        assertEquals(SqlDialect.SPARK, trimmed.parseScript(script).get(0).getDialect());
        assertEquals(Arrays.asList(script, statement), inspected);
    }

    @Test
    public void explainNamespaceDefaultsCopyReferencesAndPreserveExplicitNamespaces() {
        TableRef unqualified = new TableRef(null, null, "orders");
        TableRef explicit = new TableRef("other_catalog", "other_db", "events");
        ColumnRef source = new ColumnRef(unqualified, "id");
        ColumnLineage edge = LineageModelUtils.columnLineage(new ColumnRef(null, "order_id"), Collections.singletonList(source), "id");
        FakeParser oracle = new FakeParser(SqlDialect.ORACLE) {
            @Override
            public LineageResult parse(String sql, ParseOptions options, ParseContext context) {
                LineageResult result = new LineageResult();
                result.setStatementType(StatementType.READ_METADATA);
                result.setInputTables(Arrays.asList(unqualified, explicit));
                result.setColumnLineage(Collections.singletonList(edge));
                result.setReferencedColumns(Collections.singletonList(source));
                return result;
            }
        };
        DefaultSqlLineageParser parser = new DefaultSqlLineageParser(Collections.singletonList(oracle), new SimpleDialectDetector(), Collections::singletonList);
        ParseContext context = new ParseContext();
        context.setDefaultCatalog("catalog");
        context.setDefaultSchema("ods");
        LineageResult result = parser.parseStatement("EXPLAIN PLAN FOR SELECT id FROM orders", SqlDialect.ORACLE, ParseOptions.defaults(), context);
        assertEquals("ods", result.getInputTables().get(0).getSchema());
        assertEquals("catalog", result.getReferencedColumns().get(0).getTable().getCatalog());
        assertEquals("ods", result.getColumnLineage().get(0).getSources().get(0).getTable().getSchema());
        assertEquals(explicit, result.getInputTables().get(1));
        assertEquals(null, unqualified.getSchema());
        assertEquals(null, source.getTable().getCatalog());
        assertEquals(null, edge.getSources().get(0).getTable().getSchema());
        assertEquals(null, result.getColumnLineage().get(0).getTarget().getTable());
    }

    @Test
    public void appliesDetectedDialectMetadataToResult() {
        DefaultSqlLineageParser parser = new DefaultSqlLineageParser(
                Collections.singletonList(new FakeParser(SqlDialect.FLINK)),
                new SimpleDialectDetector(),
                Collections::singletonList);

        List<LineageResult> results = parser.parseScript(
                "create table ods_users(id bigint) with ('connector' = 'kafka')",
                ParseOptions.defaults(),
                new ParseContext());

        assertEquals(1, results.size());
        assertEquals(SqlDialect.FLINK, results.get(0).getDialect());
        assertEquals(0.98, results.get(0).getDialectConfidence(), 0.001);
        assertTrue(results.get(0).getDialectDetectionReason().contains("Flink"));
    }

    @Test
    public void appliesDialectHintMetadataToResult() {
        DefaultSqlLineageParser parser = new DefaultSqlLineageParser(
                Collections.singletonList(new FakeParser(SqlDialect.MYSQL)),
                new SimpleDialectDetector(),
                Collections::singletonList);

        ParseOptions options = ParseOptions.builder()
                .dialectHints(Collections.singletonList(SqlDialect.MYSQL))
                .build();
        List<LineageResult> results = parser.parseScript("select id from ods.users", options, new ParseContext());

        assertEquals(1, results.size());
        assertEquals(SqlDialect.MYSQL, results.get(0).getDialect());
        assertEquals(1.0, results.get(0).getDialectConfidence(), 0.001);
        assertTrue(results.get(0).getDialectDetectionReason().contains("hint"));
    }

    @Test
    public void inheritsStrongScriptDialectForWeakStatements() {
        DefaultSqlLineageParser parser = new DefaultSqlLineageParser(
                Arrays.asList(new FakeParser(SqlDialect.FLINK), new FakeParser(SqlDialect.SPARK)),
                new SimpleDialectDetector(),
                script -> Arrays.asList(
                        "set table.exec.state.ttl=1209600000ms",
                        "create temporary view v as select id from ods.s"));

        List<LineageResult> results = parser.parseScript(
                "set table.exec.state.ttl=1209600000ms; create temporary view v as select id from ods.s",
                ParseOptions.defaults(),
                new ParseContext());

        assertEquals(2, results.size());
        assertEquals(SqlDialect.FLINK, results.get(0).getDialect());
        assertEquals(SqlDialect.FLINK, results.get(1).getDialect());
        assertTrue(results.get(1).getDialectDetectionReason().contains("script context"));
    }

    @Test
    public void leavesCallerStateIntactWhenMultipleSpeculativeParsersAccept() {
        FakeParser failedSpark = new FakeParser(SqlDialect.SPARK) {
            @Override
            public LineageResult parse(String sql, ParseOptions options, ParseContext context) {
                return LineageResult.error(SqlDialect.SPARK, "SPARK_PARSE_ERROR", "Unsupported by Spark");
            }
        };
        FakeParser speculativeFlink = new FakeParser(SqlDialect.FLINK) {
            @Override
            public LineageResult parse(String sql, ParseOptions options, ParseContext context) {
                context.setDefaultSchema("discarded");
                context.getSessionStringVariables(SqlDialect.FLINK).put("probe", "discarded");
                return super.parse(sql, options, context);
            }
        };
        DefaultSqlLineageParser parser = new DefaultSqlLineageParser(
                Arrays.asList(failedSpark, speculativeFlink, new FakeParser(SqlDialect.HIVE)),
                new SimpleDialectDetector(), Collections::singletonList);
        ParseContext context = new ParseContext();
        context.setDefaultSchema("original");
        LineageResult result = parser.parseScript("select id from src", ParseOptions.defaults(), context).get(0);
        assertEquals(SqlDialect.SPARK, result.getDialect());
        assertEquals("original", context.getDefaultSchema());
        assertTrue(context.getSessionStringVariables(SqlDialect.FLINK).isEmpty());
    }

    @Test
    public void retainsPhysicalSourcesSharedByConflictingReadCandidates() {
        TableRef orders = new TableRef(null, "app", "orders");
        ColumnRef amount = new ColumnRef(orders, "amount");
        ColumnRef fee = new ColumnRef(orders, "fee");
        ColumnRef tax = new ColumnRef(orders, "tax");
        ColumnRef total = new ColumnRef(null, "total");
        ColumnRef different = new ColumnRef(null, "different");
        ColumnLineage marker = LineageModelUtils.columnLineage(null, "marker",
                ColumnSources.complete(Collections.emptyList()), "1");
        FakeParser spark = new FakeParser(SqlDialect.SPARK) {
            @Override
            public LineageResult parse(String sql, ParseOptions options, ParseContext context) {
                return LineageResult.error(SqlDialect.SPARK, "SPARK_PARSE_ERROR", "Unsupported by Spark");
            }
        };
        FakeParser mysql = readCandidate(SqlDialect.MYSQL, orders, Arrays.asList(
                LineageModelUtils.columnLineage(total, ColumnSources.complete(Arrays.asList(amount, fee)), "amount + fee"),
                LineageModelUtils.columnLineage(different, ColumnSources.complete(Collections.singletonList(fee)), "fee"),
                marker));
        FakeParser starRocks = readCandidate(SqlDialect.STARROCKS, orders, Arrays.asList(
                LineageModelUtils.columnLineage(total, ColumnSources.complete(Arrays.asList(amount, tax)), "amount + tax"),
                LineageModelUtils.columnLineage(different, ColumnSources.complete(Collections.singletonList(tax)), "tax"),
                marker));
        DefaultSqlLineageParser parser = new DefaultSqlLineageParser(
                Arrays.asList(spark, mysql, starRocks), new SimpleDialectDetector(), Collections::singletonList);

        LineageResult result = parser.parseScript("SELECT total, different FROM app.orders").get(0);

        assertEquals(SqlDialect.UNKNOWN, result.getDialect());
        assertTrue(result.getDiagnostics().stream().anyMatch(diagnostic ->
                "DIALECT_AMBIGUOUS".equals(diagnostic.getCode())));
        assertEquals(2, result.getColumnLineage().size());
        ColumnLineage agreed = result.getColumnLineage().get(0);
        assertEquals(total, agreed.getTarget());
        assertEquals(ColumnSourceStatus.PARTIAL, agreed.getSourceStatus());
        assertEquals(Collections.singletonList(amount), agreed.getSources());
        assertEquals(ColumnSourceStatus.SOURCE_FREE, result.getColumnLineage().get(1).getSourceStatus());
    }

    private static FakeParser readCandidate(SqlDialect dialect, TableRef input, List<ColumnLineage> outputs) {
        return new FakeParser(dialect) {
            @Override
            public LineageResult parse(String sql, ParseOptions options, ParseContext context) {
                LineageResult result = super.parse(sql, options, context);
                result.setInputTables(Collections.singletonList(input));
                result.setColumnLineage(outputs);
                return result;
            }
        };
    }

    private static class FakeParser implements DialectParser {
        private final SqlDialect dialect;

        FakeParser(SqlDialect dialect) {
            this.dialect = dialect;
        }

        @Override
        public SqlDialect dialect() {
            return dialect;
        }

        @Override
        public LineageResult parse(String sql, ParseOptions options, ParseContext context) {
            LineageResult result = new LineageResult();
            result.setDialect(dialect);
            result.setDialectConfidence(1.0);
            result.setStatementType(StatementType.SELECT);
            return result;
        }
    }
}
