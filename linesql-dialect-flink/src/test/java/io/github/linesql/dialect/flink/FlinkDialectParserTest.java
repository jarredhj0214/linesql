package io.github.linesql.dialect.flink;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.linesql.core.LineSql;
import io.github.linesql.core.model.TableRef;
import io.github.linesql.core.model.ColumnSourceStatus;
import io.github.linesql.core.model.ColumnLineage;
import io.github.linesql.core.model.ColumnRef;
import io.github.linesql.core.model.ColumnUsage;
import io.github.linesql.core.model.LineageResult;
import io.github.linesql.core.model.ParseContext;
import io.github.linesql.core.model.ParseOptions;
import io.github.linesql.core.model.SqlDialect;
import io.github.linesql.core.model.StatementType;
import io.github.linesql.dialect.flink.antlr.FlinkLineageLexer;
import io.github.linesql.dialect.flink.antlr.FlinkParser;
import org.antlr.v4.runtime.CharStreams;
import org.antlr.v4.runtime.CommonTokenStream;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class FlinkDialectParserTest {

    @Test
    public void bindsFlinkWildcardAliasesOnlyWithOrderedInputColumns() {
        String sql = "WITH stage(order_id, total) AS (SELECT * FROM app.orders) SELECT total FROM stage";
        ParseContext context = new ParseContext();
        context.getTableColumns().put("app.orders",
                new java.util.LinkedHashSet<>(java.util.Arrays.asList("id", "amount")));
        LineageResult resolved = LineSql.parse(sql, SqlDialect.FLINK, context);
        assertEquals("amount", resolved.getColumnLineage().get(0).getSources().get(0).getName());
        assertEquals(new TableRef(null, "app", "orders"),
                resolved.getColumnLineage().get(0).getSources().get(0).getTable());

        LineageResult unknown = LineSql.parse(sql, SqlDialect.FLINK);
        ColumnLineage output = java.util.stream.Stream.concat(unknown.getColumnLineage().stream(),
                unknown.getUnresolvedColumns().stream()).filter(c -> c.getTarget().getName().equals("total"))
                .findFirst().get();
        assertEquals(ColumnSourceStatus.UNRESOLVED, output.getSourceStatus());
        assertTrue(output.getSources().isEmpty());
    }


    @Test
    public void preservesKnownFlinkUsagesInPartiallyResolvedPredicates() {
        String sql = "SELECT o.id FROM app.orders o JOIN app.tags t ON o.id = t.order_id AND active = 1 "
                + "WHERE o.amount > 0 AND code IS NOT NULL";
        LineageResult unknown = LineSql.parse(sql, SqlDialect.FLINK);
        assertEquals(Arrays.asList("JOIN_ON:app.orders.id", "JOIN_ON:app.tags.order_id", "WHERE:app.orders.amount"),
                unknown.getColumnUsages().stream().map(FlinkDialectParserTest::columnUsageName)
                        .collect(Collectors.toList()));

        ParseContext schemas = new ParseContext();
        schemas.getTableColumns().put("app.orders", new LinkedHashSet<>(Arrays.asList("id", "amount")));
        schemas.getTableColumns().put("app.tags", new LinkedHashSet<>(Arrays.asList("order_id", "active", "code")));
        LineageResult resolved = LineSql.parse(sql, SqlDialect.FLINK, schemas);
        assertEquals(Arrays.asList("JOIN_ON:app.orders.id", "JOIN_ON:app.tags.order_id", "JOIN_ON:app.tags.active",
                        "WHERE:app.orders.amount", "WHERE:app.tags.code"),
                resolved.getColumnUsages().stream().map(FlinkDialectParserTest::columnUsageName)
                        .collect(Collectors.toList()));
    }

    @Test
    public void bindsFlinkMergeInsertValuesToOrderedTargetColumns() {
        String sql = "MERGE INTO mart.orders t USING stage.orders s ON t.order_key = s.id "
                + "WHEN NOT MATCHED THEN INSERT VALUES (s.id, s.base_amount + s.tax_amount)";
        ParseContext context = new ParseContext();
        context.getTableColumns().put("mart.orders", new LinkedHashSet<>(Arrays.asList("order_key", "total_amount")));

        List<ColumnLineage> columns = LineSql.parse(sql, SqlDialect.FLINK, context).getColumnLineage();
        assertEquals(Arrays.asList("order_key", "total_amount"), columns.stream()
                .map(lineage -> lineage.getTarget().getName()).collect(Collectors.toList()));
        assertEquals("id", columns.get(0).getSources().get(0).getName());
        assertEquals(Arrays.asList("base_amount", "tax_amount"), columns.get(1).getSources().stream()
                .map(ColumnRef::getName).collect(Collectors.toList()));
        assertTrue(columns.stream().flatMap(column -> column.getSources().stream())
                .allMatch(source -> source.getTable().equals(new TableRef(null, "stage", "orders"))));

        String explicit = sql.replace("INSERT VALUES", "INSERT (source_key, computed_amount) VALUES");
        assertEquals(Arrays.asList("source_key", "computed_amount"),
                LineSql.parse(explicit, SqlDialect.FLINK, context).getColumnLineage().stream()
                        .map(lineage -> lineage.getTarget().getName()).collect(Collectors.toList()));

        context.getTableColumns().put("mart.orders", new HashSet<>(Arrays.asList("order_key", "total_amount")));
        assertEquals("*", LineSql.parse(sql, SqlDialect.FLINK, context).getColumnLineage().get(0).getTarget().getName());
        context.getTableColumns().put("mart.orders", new LinkedHashSet<>(Arrays.asList("order_key")));
        assertEquals("*", LineSql.parse(sql, SqlDialect.FLINK, context).getColumnLineage().get(0).getTarget().getName());
        assertEquals("*", LineSql.parse(sql, SqlDialect.FLINK).getColumnLineage().get(0).getTarget().getName());
    }

    private final FlinkDialectParser parser = new FlinkDialectParser();

    @Test
    public void intersectBindsMoreTightlyThanUnionAndExcept() {
        String sql = "SELECT a FROM t1 UNION SELECT b FROM t2 INTERSECT ALL SELECT c FROM t3 EXCEPT SELECT d FROM t4";
        FlinkLineageLexer lexer = new FlinkLineageLexer(CharStreams.fromString(sql));
        FlinkParser grammar = new FlinkParser(new CommonTokenStream(lexer));
        FlinkParser.SetOperationContext except = (FlinkParser.SetOperationContext) grammar.query().queryTerm();
        FlinkParser.SetOperationContext union = (FlinkParser.SetOperationContext) except.left;
        FlinkParser.SetOperationContext intersect = (FlinkParser.SetOperationContext) union.right;

        assertEquals(0, grammar.getNumberOfSyntaxErrors());
        assertTrue(except.EXCEPT() != null);
        assertTrue(union.UNION() != null);
        assertTrue(intersect.INTERSECT() != null);
        assertEquals("ALL", intersect.setQuantifier().getText());
    }

    @Test
    public void manifestReferencesExistingSqlFiles() throws IOException {
        JsonNode manifest = new ObjectMapper().readTree(resource("/sql/flink/manifest.json"));

        assertEquals("FLINK", manifest.get("dialect").asText());
        for (JsonNode sqlCase : manifest.get("cases")) {
            String file = sqlCase.get("file").asText();
            assertTrue("Missing SQL case file: " + file, resourceExists("/sql/flink/" + file));
        }
    }

    @Test
    public void manifestCasesMatchExpectedLineage() throws IOException {
        JsonNode manifest = new ObjectMapper().readTree(resource("/sql/flink/manifest.json"));

        for (JsonNode sqlCase : manifest.get("cases")) {
            String caseId = sqlCase.get("id").asText();
            String sql = resource("/sql/flink/" + sqlCase.get("file").asText());
            JsonNode statements = sqlCase.get("statements");
            if (statements == null) {
                assertCaseLineage(caseId, sqlCase, parser.parse(sql, ParseOptions.defaults(), new ParseContext()));
            } else {
                List<LineageResult> results = LineSql.parseScript(sql, SqlDialect.FLINK);
                assertEquals(caseId, statements.size(), results.size());
                for (int index = 0; index < results.size(); index++) {
                    assertCaseLineage(caseId + "#" + (index + 1), statements.get(index), results.get(index));
                }
            }
        }
    }

    private static void assertCaseLineage(String caseId, JsonNode expected, LineageResult result) {
        assertEquals(caseId, SqlDialect.FLINK, result.getDialect());
        assertEquals(caseId, StatementType.valueOf(expected.get("statementType").asText()), result.getStatementType());
        assertTables(caseId, expected.get("inputTables"), tableNames(result.getInputTables()));
        assertTables(caseId, expected.get("outputTables"), tableNames(result.getOutputTables()));
        assertColumnLineage(caseId, expected.get("columnLineage"), result);
        if (expected.has("columnUsages")) {
            assertColumnUsages(caseId, expected.get("columnUsages"), result);
        }
    }

    @Test
    public void appliesDeclaredDefaultDatabaseWhenSelectingACatalog() throws IOException {
        List<LineageResult> results = LineSql.parseScript(sqlCase("script_catalog_declared_default_database"));
        assertEquals(3, results.size());
        assertEquals(SqlDialect.FLINK, results.get(2).getDialect());
        assertEquals("catalog.prod", results.get(2).getInputTables().get(0).getCatalog());
        assertEquals("daily.events", results.get(2).getInputTables().get(0).getSchema());
        assertEquals("orders", results.get(2).getInputTables().get(0).getName());
        assertEquals(results.get(2).getInputTables().get(0),
                results.get(2).getColumnLineage().get(0).getSources().get(0).getTable());
    }

    @Test
    public void distinguishesTemporaryViewsWithQuotedNamespaceComponents() throws IOException {
        List<LineageResult> results = LineSql.parseScript(sqlCase("script_temporary_views_quoted_paths"));
        assertEquals(6, results.size());
        assertEquals("sales.daily", results.get(1).getOutputTables().get(0).getSchema());
        assertEquals("events", results.get(1).getOutputTables().get(0).getName());
        assertEquals("sales", results.get(2).getOutputTables().get(0).getSchema());
        assertEquals("daily.events", results.get(2).getOutputTables().get(0).getName());
        assertEquals("raw_events", results.get(3).getColumnLineage().get(0).getSources().get(0).getTable().getName());
        assertEquals("archive_events", results.get(3).getColumnLineage().get(1).getSources().get(0).getTable().getName());
        assertEquals("archive_events", results.get(5).getColumnLineage().get(0).getSources().get(0).getTable().getName());
    }

    @Test
    public void separatesCaseDistinctRelationsFromLegacyRegistryEntries() {
        ParseContext context = new ParseContext();
        LineageResult legacy = LineSql.parse("CREATE VIEW lake.ops.Rates AS SELECT amount FROM ods.LiveRates",
                SqlDialect.FLINK);
        context.getTemporaryRelations().put("lake.ops.rates", legacy);
        LineageResult upper = LineSql.parse("SELECT amount FROM lake.ops.Rates", SqlDialect.FLINK, context);
        assertEquals("LiveRates", upper.getInputTables().get(0).getName());

        LineageResult lower = LineSql.parse("SELECT amount FROM lake.ops.rates", SqlDialect.FLINK, context);
        assertEquals("rates", lower.getInputTables().get(0).getName());
        LineSql.parse("CREATE VIEW lake.ops.rates AS SELECT amount FROM ods.ArchivedRates", SqlDialect.FLINK, context);
        LineageResult both = LineSql.parse("SELECT lake.ops.Rates.amount AS recent, lake.ops.rates.amount AS archived "
                + "FROM lake.ops.Rates CROSS JOIN lake.ops.rates", SqlDialect.FLINK, context);
        assertEquals("LiveRates", both.getColumnLineage().get(0).getSources().get(0).getTable().getName());
        assertEquals("ArchivedRates", both.getColumnLineage().get(1).getSources().get(0).getTable().getName());
        LineSql.parse("DROP VIEW lake.ops.Rates", SqlDialect.FLINK, context);
        LineageResult retained = LineSql.parse("SELECT amount FROM lake.ops.rates", SqlDialect.FLINK, context);
        assertEquals("ArchivedRates", retained.getInputTables().get(0).getName());
    }

    @Test
    public void readsLegacyDottedRegistryKeyWhenStoredViewIdentifiesItsTarget() {
        ParseContext context = new ParseContext();
        LineageResult legacy = LineSql.parse("CREATE VIEW `sales.daily`.events AS SELECT id FROM ods.raw_events",
                SqlDialect.FLINK);
        context.getTemporaryRelations().put("sales.daily.events", legacy);
        LineageResult result = LineSql.parse("SELECT e.id FROM `sales.daily`.events e", SqlDialect.FLINK, context);
        assertEquals("raw_events", result.getInputTables().get(0).getName());
        LineSql.parse("DROP VIEW `sales.daily`.events", SqlDialect.FLINK, context);
        assertTrue(context.getTemporaryRelations().isEmpty());
    }

    @Test
    public void sortsByExactFlinkProjectionAlias() {
        LineageResult result = LineSql.parse("SELECT active_value AS Metric, archived_value AS metric "
                + "FROM ods.metrics ORDER BY metric", SqlDialect.FLINK);
        assertTrue(result.getDiagnostics().isEmpty());
        assertEquals(1, result.getColumnUsages().size());
        assertEquals("archived_value", result.getColumnUsages().get(0).getColumn().getName());
    }

    @Test
    public void autoDetectsFlinkConnectorSyntax() throws IOException {
        LineageResult result = LineSql.parse(sqlCase("create_table_connector"));

        assertEquals(SqlDialect.FLINK, result.getDialect());
    }

    @Test
    public void propagatesWildcardLineageAcrossTemporaryViewScript() throws IOException {
        List<LineageResult> results = LineSql.parseScript(
                resource("/sql/flink/scripts/temp_view_select_star_propagation.sql"),
                SqlDialect.FLINK);

        assertEquals(2, results.size());
        assertEquals(2, results.get(0).getColumnLineage().size());
        assertEquals("ads.orders_copy.id", columnName(results.get(1).getColumnLineage().get(0).getTarget()));
        List<String> sources = results.get(1).getColumnLineage().get(0).getSources().stream()
                .map(FlinkDialectParserTest::columnName)
                .collect(Collectors.toList());
        assertEquals(list("ods.orders.id"), sources);
    }

    @Test
    public void expandsWildcardLineageFromScriptCreateTableSchema() {
        List<LineageResult> results = LineSql.parseScript(
                "CREATE TABLE ods.orders (id BIGINT, amount DECIMAL(10, 2)) WITH ('connector' = 'datagen');"
                        + "CREATE TABLE ads.orders_copy (id BIGINT, amount DECIMAL(10, 2)) WITH ('connector' = 'blackhole');"
                        + "INSERT INTO ads.orders_copy SELECT * FROM ods.orders;",
                SqlDialect.FLINK);

        assertEquals(3, results.size());
        assertEquals("ads.orders_copy.id", columnName(results.get(2).getColumnLineage().get(0).getTarget()));
        List<String> sources = results.get(2).getColumnLineage().get(0).getSources().stream()
                .map(FlinkDialectParserTest::columnName)
                .collect(Collectors.toList());
        assertEquals(list("ods.orders.id"), sources);
    }

    @Test
    public void resolvesWindowTvfColumnsFromScriptSchema() {
        List<LineageResult> results = LineSql.parseScript(
                "CREATE TEMPORARY TABLE orders (id BIGINT, ts TIMESTAMP(3));"
                        + "SELECT w.order_id, w.start_time FROM "
                        + "TUMBLE(TABLE orders, DESCRIPTOR(ts), INTERVAL '1' HOUR) "
                        + "AS w(order_id, event_time, start_time, end_time, window_time);",
                SqlDialect.FLINK);

        assertEquals(2, results.size());
        LineageResult query = results.get(1);
        assertEquals(list("orders"), tableNames(query.getInputTables()));
        assertEquals(list("order_id", "start_time"), query.getColumnLineage().stream()
                .map(lineage -> columnName(lineage.getTarget()))
                .collect(Collectors.toList()));
        assertEquals(list("orders.id", "orders.ts"), query.getColumnLineage().stream()
                .flatMap(lineage -> lineage.getSources().stream())
                .map(FlinkDialectParserTest::columnName)
                .collect(Collectors.toList()));
    }

    @Test
    public void resolvesQualifiedColumnsFromDerivedSelectStar() {
        LineageResult result = parser.parse(
                "INSERT INTO ads.orders_copy (id, amount) "
                        + "SELECT s.id, s.amount FROM (SELECT * FROM ods.orders) s",
                ParseOptions.defaults(),
                new ParseContext());

        assertEquals(2, result.getColumnLineage().size());
        assertEquals("ads.orders_copy.id", columnName(result.getColumnLineage().get(0).getTarget()));
        assertEquals(list("ods.orders.id"), result.getColumnLineage().get(0).getSources().stream()
                .map(FlinkDialectParserTest::columnName)
                .collect(Collectors.toList()));
        assertEquals("ads.orders_copy.amount", columnName(result.getColumnLineage().get(1).getTarget()));
        assertEquals(list("ods.orders.amount"), result.getColumnLineage().get(1).getSources().stream()
                .map(FlinkDialectParserTest::columnName)
                .collect(Collectors.toList()));
    }

    @Test
    public void infersUnaliasedSingleSourceExpressionTarget() {
        List<LineageResult> results = LineSql.parseScript(
                "CREATE TEMPORARY VIEW v AS SELECT ifnull(workshop_code, 'N/A'), count(1) num_pass "
                        + "FROM ods.orders GROUP BY ifnull(workshop_code, 'N/A');"
                        + "INSERT INTO ads.order_summary SELECT * FROM v;",
                SqlDialect.FLINK);

        assertEquals(2, results.size());
        assertEquals("v.workshop_code", columnName(results.get(0).getColumnLineage().get(0).getTarget()));
        assertEquals(list("ods.orders.workshop_code"), results.get(0).getColumnLineage().get(0).getSources().stream()
                .map(FlinkDialectParserTest::columnName)
                .collect(Collectors.toList()));
        assertEquals("ads.order_summary.workshop_code", columnName(results.get(1).getColumnLineage().get(0).getTarget()));
        assertEquals(list("ods.orders.workshop_code"), results.get(1).getColumnLineage().get(0).getSources().stream()
                .map(FlinkDialectParserTest::columnName)
                .collect(Collectors.toList()));
    }

    @Test
    public void resolvesStructFieldDereferenceFromSingleInputTable() {
        LineageResult result = parser.parse(
                "CREATE TEMPORARY VIEW v AS "
                        + "SELECT DATE_FORMAT(data_json.publish_time, 'yyyyMMdd') AS dt, "
                        + "data_json.work_id AS work_id "
                        + "FROM lake_stage_rt.topic_events "
                        + "WHERE data_json.publish_time >= CURRENT_TIMESTAMP - INTERVAL '48' HOUR",
                ParseOptions.defaults(),
                new ParseContext());

        assertEquals(2, result.getColumnLineage().size());
        assertEquals("v.dt", columnName(result.getColumnLineage().get(0).getTarget()));
        assertEquals(list("lake_stage_rt.topic_events.data_json.publish_time"),
                result.getColumnLineage().get(0).getSources().stream()
                        .map(FlinkDialectParserTest::columnName)
                        .collect(Collectors.toList()));
        assertEquals("v.work_id", columnName(result.getColumnLineage().get(1).getTarget()));
        assertEquals(list("lake_stage_rt.topic_events.data_json.work_id"),
                result.getColumnLineage().get(1).getSources().stream()
                        .map(FlinkDialectParserTest::columnName)
                        .collect(Collectors.toList()));
    }

    @Test
    public void expandsQualifiedStarFromKnownTemporaryViewColumns() {
        List<LineageResult> results = LineSql.parseScript(
                "CREATE TEMPORARY VIEW v1 AS SELECT id AS order_id, amount FROM ods.orders;"
                        + "CREATE TEMPORARY VIEW passthrough AS SELECT *, PROCTIME() AS proc FROM v1;"
                        + "CREATE TEMPORARY VIEW v2 AS SELECT p.*, dim.name AS customer_name "
                        + "FROM passthrough p LEFT JOIN dim.customer dim ON p.order_id = dim.order_id;"
                        + "INSERT INTO ads.orders SELECT order_id, customer_name FROM v2;",
                SqlDialect.FLINK);

        assertEquals(4, results.size());
        List<String> v2Targets = results.get(2).getColumnLineage().stream()
                .map(lineage -> columnName(lineage.getTarget()))
                .collect(Collectors.toList());
        assertTrue(v2Targets.contains("v2.order_id"));
        assertTrue(v2Targets.contains("v2.amount"));
        assertTrue(v2Targets.contains("v2.customer_name"));
        assertEquals("ads.orders.order_id", columnName(results.get(3).getColumnLineage().get(0).getTarget()));
        assertEquals(list("ods.orders.id"), results.get(3).getColumnLineage().get(0).getSources().stream()
                .map(FlinkDialectParserTest::columnName)
                .collect(Collectors.toList()));
    }

    @Test
    public void keepsSetOutputPositionsThroughTemporaryViewAliases() {
        List<LineageResult> results = LineSql.parseScript(
                "CREATE TEMPORARY VIEW history (batch_id, amount) AS "
                        + "SELECT 0, a.amount FROM ods.a a UNION ALL SELECT 1, b.total FROM ods.b b;"
                        + "INSERT INTO mart.rollup (batch_id, amount) SELECT h.batch_id, h.amount FROM history h;",
                SqlDialect.FLINK);

        assertEquals(2, results.size());
        assertTrue(results.get(0).getDiagnostics().isEmpty());
        LineageResult insert = results.get(1);
        assertTrue(insert.getDiagnostics().isEmpty());
        assertEquals(2, insert.getColumnLineage().size());
        assertEquals("mart.rollup.batch_id", columnName(insert.getColumnLineage().get(0).getTarget()));
        assertTrue(insert.getColumnLineage().get(0).getSources().isEmpty());
        assertEquals("mart.rollup.amount", columnName(insert.getColumnLineage().get(1).getTarget()));
        assertEquals(list("ods.a.amount", "ods.b.total"), insert.getColumnLineage().get(1).getSources().stream()
                .map(FlinkDialectParserTest::columnName)
                .collect(Collectors.toList()));
    }

    private static String sqlCase(String caseId) throws IOException {
        return resource("/sql/flink/cases/" + caseId + ".sql");
    }

    private static String resource(String path) throws IOException {
        try (InputStream input = FlinkDialectParserTest.class.getResourceAsStream(path)) {
            if (input == null) {
                throw new AssertionError("Missing test resource: " + path);
            }
            byte[] bytes = readAllBytes(input);
            return new String(bytes, StandardCharsets.UTF_8);
        }
    }

    private static byte[] readAllBytes(InputStream input) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        int read;
        while ((read = input.read(buffer)) != -1) {
            output.write(buffer, 0, read);
        }
        return output.toByteArray();
    }

    private static boolean resourceExists(String path) {
        try (InputStream input = FlinkDialectParserTest.class.getResourceAsStream(path)) {
            return input != null;
        } catch (IOException e) {
            return false;
        }
    }

    private static void assertTables(String caseId, JsonNode expectedNode, List<String> actual) {
        List<String> expected = new ArrayList<>();
        expectedNode.forEach(node -> expected.add(node.asText()));
        assertEquals(caseId, expected, actual);
    }

    private static List<String> list(String... values) {
        List<String> result = new ArrayList<>();
        for (String value : values) {
            result.add(value);
        }
        return result;
    }

    private static void assertColumnLineage(String caseId, JsonNode expectedNode, LineageResult result) {
        assertEquals(caseId, expectedNode.size(), result.getColumnLineage().size());
        for (int i = 0; i < expectedNode.size(); i++) {
            JsonNode expected = expectedNode.get(i);
            io.github.linesql.core.model.ColumnLineage actual = result.getColumnLineage().get(i);
            assertEquals(caseId, expected.get("target").asText(), columnName(actual.getTarget()));
            List<String> expectedSources = new ArrayList<>();
            expected.get("sources").forEach(node -> expectedSources.add(node.asText()));
            List<String> actualSources = actual.getSources().stream()
                    .map(FlinkDialectParserTest::columnName)
                    .collect(Collectors.toList());
            assertEquals(caseId, expectedSources, actualSources);
        }
    }

    private static void assertColumnUsages(String caseId, JsonNode expectedNode, LineageResult result) {
        List<String> expected = new ArrayList<>();
        expectedNode.forEach(node -> expected.add(node.get("type").asText() + ":" + node.get("column").asText()));
        List<String> actual = result.getColumnUsages().stream()
                .map(FlinkDialectParserTest::columnUsageName)
                .collect(Collectors.toList());
        assertEquals(caseId, expected, actual);
    }

    private static String columnUsageName(ColumnUsage usage) {
        return usage.getType().name() + ":" + columnName(usage.getColumn());
    }

    private static List<String> tableNames(List<io.github.linesql.core.model.TableRef> tables) {
        return tables.stream()
                .map(FlinkDialectParserTest::tableName)
                .collect(Collectors.toList());
    }

    private static String tableName(io.github.linesql.core.model.TableRef table) {
        List<String> parts = new ArrayList<>();
        if (table.getCatalog() != null) {
            parts.add(table.getCatalog());
        }
        if (table.getSchema() != null) {
            parts.add(table.getSchema());
        }
        parts.add(table.getName());
        return String.join(".", parts);
    }

    private static String columnName(io.github.linesql.core.model.ColumnRef column) {
        if (column.getTable() == null) {
            return column.getName();
        }
        return tableName(column.getTable()) + "." + column.getName();
    }
}
