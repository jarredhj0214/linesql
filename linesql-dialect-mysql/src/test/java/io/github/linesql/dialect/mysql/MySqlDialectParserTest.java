package io.github.linesql.dialect.mysql;

import io.github.linesql.core.model.DiagnosticSeverity;
import io.github.linesql.core.model.ColumnRef;
import io.github.linesql.core.model.ColumnSourceStatus;
import io.github.linesql.core.model.TableRef;
import io.github.linesql.core.model.ColumnUsageType;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.linesql.core.LineSql;
import io.github.linesql.core.model.ColumnUsage;
import io.github.linesql.core.model.LineageResult;
import io.github.linesql.core.model.ParseContext;
import io.github.linesql.core.model.ParseOptions;
import io.github.linesql.core.model.SqlDialect;
import io.github.linesql.core.model.StatementType;
import io.github.linesql.dialect.mysql.antlr.MySqlLineageLexer;
import io.github.linesql.dialect.mysql.antlr.MySqlParser;
import org.antlr.v4.runtime.CharStreams;
import org.antlr.v4.runtime.CommonTokenStream;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class MySqlDialectParserTest {

    @Test
    public void resolvesNamedTableOrderingAgainstThePhysicalInput() {
        LineageResult standalone = LineSql.parse("TABLE app.orders ORDER BY metric", SqlDialect.MYSQL);
        assertEquals(Collections.singletonList(new TableRef(null, "app", "orders")), standalone.getInputTables());
        assertEquals(Collections.singletonList("ORDER_BY:app.orders.metric"),
                standalone.getColumnUsages().stream().map(MySqlDialectParserTest::columnUsageName)
                        .collect(Collectors.toList()));

        LineageResult write = LineSql.parse("INSERT INTO app.copied (id, metric) TABLE app.orders ORDER BY metric",
                SqlDialect.MYSQL);
        assertEquals(Collections.singletonList(new TableRef(null, "app", "copied")), write.getOutputTables());
        assertEquals(Collections.singletonList("ORDER_BY:app.orders.metric"),
                write.getColumnUsages().stream().map(MySqlDialectParserTest::columnUsageName)
                        .collect(Collectors.toList()));
    }

    @Test
    public void tracesTableQueriesThroughCteColumnAliasesAndWrites() {
        String cte = "WITH recent (name, score) AS (SELECT category, metric FROM app.orders) ";
        TableRef source = new TableRef(null, "app", "orders");
        LineageResult query = LineSql.parse(cte + "TABLE recent ORDER BY score", SqlDialect.MYSQL);
        assertEquals(Collections.singletonList(source), query.getInputTables());
        assertEquals(Collections.singletonList("ORDER_BY:app.orders.metric"),
                query.getColumnUsages().stream().map(MySqlDialectParserTest::columnUsageName)
                        .collect(Collectors.toList()));
        assertEquals(Arrays.asList("name", "score"), query.getColumnLineage().stream()
                .map(column -> column.getTarget().getName()).collect(Collectors.toList()));
        LineageResult positional = LineSql.parse(cte + "TABLE recent ORDER BY (2)", SqlDialect.MYSQL);
        assertEquals(Collections.singletonList("ORDER_BY:app.orders.metric"),
                positional.getColumnUsages().stream().map(MySqlDialectParserTest::columnUsageName)
                        .collect(Collectors.toList()));

        LineageResult write = LineSql.parse("INSERT INTO app.copied (description, value) " + cte
                + "TABLE recent ORDER BY score", SqlDialect.MYSQL);
        assertEquals(Collections.singletonList(source), write.getInputTables());
        assertEquals(Collections.singletonList(new TableRef(null, "app", "copied")), write.getOutputTables());
        assertEquals(Arrays.asList("description", "value"), write.getColumnLineage().stream()
                .map(column -> column.getTarget().getName()).collect(Collectors.toList()));
        assertEquals(Arrays.asList("category", "metric"), write.getColumnLineage().stream()
                .map(column -> column.getSources().get(0).getName()).collect(Collectors.toList()));
    }

    @Test
    public void resolvesMySqlWrappedOrderingAndGroupingPositions() {
        LineageResult order = LineSql.parse("SELECT o.amount, o.fee FROM app.orders o ORDER BY ((1)), +(2)",
                SqlDialect.MYSQL);
        assertEquals(Arrays.asList("ORDER_BY:app.orders.amount", "ORDER_BY:app.orders.fee"),
                order.getColumnUsages().stream().map(MySqlDialectParserTest::columnUsageName)
                        .collect(Collectors.toList()));

        LineageResult grouped = LineSql.parse("SELECT o.status, SUM(o.amount) FROM app.orders o GROUP BY (1)",
                SqlDialect.MYSQL);
        assertEquals(Collections.singletonList("GROUP_BY:app.orders.status"),
                grouped.getColumnUsages().stream().map(MySqlDialectParserTest::columnUsageName)
                        .collect(Collectors.toList()));
    }

    @Test
    public void preservesSetOrderingPositionsButDoesNotTreatMinusOrArithmeticAsOrdinals() {
        String query = "SELECT amount FROM app.orders UNION ALL SELECT total FROM app.archive ORDER BY ";
        LineageResult wrapped = LineSql.parse(query + "(1)", SqlDialect.MYSQL);
        assertEquals(Arrays.asList("ORDER_BY:app.orders.amount", "ORDER_BY:app.archive.total"),
                wrapped.getColumnUsages().stream().map(MySqlDialectParserTest::columnUsageName)
                        .collect(Collectors.toList()));
        LineageResult constant = LineSql.parse("SELECT amount, fee FROM app.orders ORDER BY -(-1), (1+0), (1.0)",
                SqlDialect.MYSQL);
        assertTrue(constant.getColumnUsages().isEmpty());
    }

    @Test
    public void alignsOrderedPhysicalWildcardsThroughAUnionCte() {
        ParseContext context = new ParseContext();
        context.getTableColumns().put("app.live", new LinkedHashSet<>(Arrays.asList("event_id", "amount")));
        context.getTableColumns().put("app.archived", new LinkedHashSet<>(Arrays.asList("old_id", "old_total")));
        String sql = "WITH combined AS (SELECT a.* FROM app.live a UNION ALL SELECT b.* FROM app.archived b) "
                + "SELECT c.event_id, COUNT(c.event_id) AS event_count FROM combined c "
                + "JOIN app.accounts d ON c.event_id=d.id GROUP BY c.event_id";

        LineageResult result = LineSql.parse(sql, SqlDialect.MYSQL, context);

        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertEquals(2, result.getColumnLineage().size());
        for (int i = 0; i < 2; i++) {
            List<ColumnRef> sources = result.getColumnLineage().get(i).getSources();
            assertEquals(2, sources.size());
            assertEquals(new TableRef(null, "app", "live"), sources.get(0).getTable());
            assertEquals("event_id", sources.get(0).getName());
            assertEquals(new TableRef(null, "app", "archived"), sources.get(1).getTable());
            assertEquals("old_id", sources.get(1).getName());
        }
    }

    @Test
    public void alignsWildcardsOverExplicitDerivedProjectionsInAUnionCte() {
        String sql = "WITH combined AS (SELECT a.* FROM (SELECT event_id, amount FROM app.live) a "
                + "UNION ALL SELECT b.* FROM (SELECT old_id, old_total FROM app.archived) b) "
                + "SELECT c.event_id, COUNT(c.event_id) AS event_count FROM combined c "
                + "JOIN app.accounts d ON c.event_id=d.id GROUP BY c.event_id";

        LineageResult result = LineSql.parse(sql, SqlDialect.MYSQL);
        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertEquals(2, result.getColumnLineage().size());
        for (int i = 0; i < 2; i++) {
            List<ColumnRef> sources = result.getColumnLineage().get(i).getSources();
            assertEquals(2, sources.size());
            assertEquals(new TableRef(null, "app", "live"), sources.get(0).getTable());
            assertEquals("event_id", sources.get(0).getName());
            assertEquals(new TableRef(null, "app", "archived"), sources.get(1).getTable());
            assertEquals("old_id", sources.get(1).getName());
        }
    }

    @Test
    public void leavesAUnionColumnUnresolvedIfEitherWildcardWidthIsUnverified() {
        ParseContext context = new ParseContext();
        context.getTableColumns().put("app.live", new LinkedHashSet<>(Arrays.asList("event_id", "amount")));
        String sql = "WITH combined AS (SELECT * FROM app.live UNION ALL SELECT * FROM app.archived) "
                + "SELECT c.event_id FROM combined c";

        LineageResult result = LineSql.parse(sql, SqlDialect.MYSQL, context);
        assertTrue(result.getColumnLineage().isEmpty());
        assertEquals(ColumnSourceStatus.UNRESOLVED, result.getUnresolvedColumns().get(0).getSourceStatus());

        context.getTableColumns().put("app.archived", new LinkedHashSet<>(Collections.singletonList("old_id")));
        LineageResult mismatched = LineSql.parse(sql, SqlDialect.MYSQL, context);
        assertTrue(mismatched.getColumnLineage().isEmpty());
        assertEquals(ColumnSourceStatus.UNRESOLVED, mismatched.getUnresolvedColumns().get(0).getSourceStatus());
    }

    @Test
    public void usesUnqualifiedMySqlHandlerNameForQualifiedOpen() {
        List<LineageResult> script = LineSql.parseScript(
                "USE sales; HANDLER sales.orders OPEN; HANDLER orders READ FIRST; "
                        + "USE archive; HANDLER orders OPEN; HANDLER orders READ FIRST; "
                        + "HANDLER orders CLOSE; HANDLER orders READ FIRST; "
                        + "HANDLER archive.orders OPEN; HANDLER orders READ FIRST;", SqlDialect.MYSQL);
        assertEquals(Collections.singletonList(new TableRef(null, "sales", "orders")), script.get(2).getInputTables());
        assertTrue(script.get(4).getDiagnostics().stream()
                .anyMatch(diagnostic -> diagnostic.getCode().equals("MYSQL_HANDLER_ALREADY_OPEN")));
        assertEquals(Collections.singletonList(new TableRef(null, "sales", "orders")), script.get(5).getInputTables());
        assertTrue(script.get(7).getInputTables().isEmpty());
        assertTrue(script.get(7).getDiagnostics().stream()
                .anyMatch(diagnostic -> diagnostic.getCode().equals("MYSQL_HANDLER_CLOSED")));
        assertEquals(Collections.singletonList(new TableRef(null, "archive", "orders")), script.get(9).getInputTables());
    }

    @Test
    public void followsMySqlHandlerAliasesUntilClose() {
        List<LineageResult> results = LineSql.parseScript(
                "HANDLER app.orders OPEN AS `report.reader`; "
                        + "HANDLER app.payments OPEN AS `report.reader`; USE reporting; "
                        + "HANDLER `report.reader` READ FIRST WHERE id > 0; "
                        + "HANDLER `report.reader` CLOSE; "
                        + "HANDLER app.orders READ FIRST; HANDLER `report.reader` READ FIRST; "
                        + "HANDLER app.payments OPEN AS `report.reader`; HANDLER `report.reader` READ FIRST;",
                SqlDialect.MYSQL);
        assertEquals(9, results.size());
        assertEquals(StatementType.CONTROL, results.get(0).getStatementType());
        assertTrue(results.get(1).getDiagnostics().stream().anyMatch(diagnostic ->
                diagnostic.getSeverity() == DiagnosticSeverity.ERROR && "MYSQL_HANDLER_ALREADY_OPEN".equals(diagnostic.getCode())));
        assertEquals(StatementType.SELECT, results.get(3).getStatementType());
        TableRef source = new TableRef(null, "app", "orders");
        assertEquals(java.util.Collections.singletonList(source), results.get(3).getInputTables());
        assertTrue(results.get(3).getColumnUsages().stream().anyMatch(usage ->
                usage.getType() == ColumnUsageType.WHERE && source.equals(usage.getColumn().getTable())
                        && "id".equals(usage.getColumn().getName())));
        assertEquals(java.util.Collections.singletonList(source), results.get(5).getInputTables());
        assertTrue(results.get(6).getInputTables().isEmpty());
        assertTrue(results.get(6).getDiagnostics().stream().anyMatch(diagnostic ->
                diagnostic.getSeverity() == DiagnosticSeverity.ERROR && "MYSQL_HANDLER_CLOSED".equals(diagnostic.getCode())));
        assertEquals(java.util.Collections.singletonList(new TableRef(null, "app", "payments")),
                results.get(8).getInputTables());
    }

    @Test
    public void resolvesFiltersAndJoinPredicatesInTheInputScope() {
        LineageResult where = LineSql.parse("SELECT amount AS status FROM app.orders "
                + "WHERE status > 0 ORDER BY status", SqlDialect.MYSQL);
        assertEquals(Arrays.asList("WHERE:app.orders.status", "ORDER_BY:app.orders.amount"),
                where.getColumnUsages().stream().map(MySqlDialectParserTest::columnUsageName)
                        .collect(Collectors.toList()));

        ParseContext schemas = new ParseContext();
        schemas.getTableColumns().put("app.orders", new LinkedHashSet<>(Arrays.asList("id", "amount", "status")));
        schemas.getTableColumns().put("app.tags", new LinkedHashSet<>(Collections.singletonList("order_id")));
        LineageResult join = LineSql.parse("SELECT o.amount AS status FROM app.orders o "
                + "JOIN app.tags t ON o.id = t.order_id AND status > 0 ORDER BY status", SqlDialect.MYSQL, schemas);
        assertEquals(Arrays.asList("JOIN_ON:app.orders.id", "JOIN_ON:app.tags.order_id",
                        "JOIN_ON:app.orders.status", "ORDER_BY:app.orders.amount"),
                join.getColumnUsages().stream().map(MySqlDialectParserTest::columnUsageName)
                        .collect(Collectors.toList()));
    }

    @Test
    public void preservesKnownMySqlUsagesInPartiallyResolvedPredicates() {
        String sql = "SELECT o.id FROM app.orders o JOIN app.tags t ON o.id = t.order_id AND active = 1 "
                + "WHERE o.amount > 0 AND code IS NOT NULL";
        LineageResult unknown = LineSql.parse(sql, SqlDialect.MYSQL);
        assertEquals(Arrays.asList("JOIN_ON:app.orders.id", "JOIN_ON:app.tags.order_id", "WHERE:app.orders.amount"),
                unknown.getColumnUsages().stream().map(MySqlDialectParserTest::columnUsageName)
                        .collect(Collectors.toList()));

        ParseContext schemas = new ParseContext();
        schemas.getTableColumns().put("app.orders", new LinkedHashSet<>(Arrays.asList("id", "amount")));
        schemas.getTableColumns().put("app.tags", new LinkedHashSet<>(Arrays.asList("order_id", "active", "code")));
        LineageResult resolved = LineSql.parse(sql, SqlDialect.MYSQL, schemas);
        assertEquals(Arrays.asList("JOIN_ON:app.orders.id", "JOIN_ON:app.tags.order_id", "JOIN_ON:app.tags.active",
                        "WHERE:app.orders.amount", "WHERE:app.tags.code"),
                resolved.getColumnUsages().stream().map(MySqlDialectParserTest::columnUsageName)
                        .collect(Collectors.toList()));
    }

    private final MySqlDialectParser parser = new MySqlDialectParser();

    @Test
    public void intersectBindsMoreTightlyThanUnionAndExcept() {
        String sql = "SELECT a FROM t1 UNION SELECT b FROM t2 INTERSECT ALL SELECT c FROM t3 EXCEPT SELECT d FROM t4";
        MySqlLineageLexer lexer = new MySqlLineageLexer(CharStreams.fromString(sql));
        MySqlParser grammar = new MySqlParser(new CommonTokenStream(lexer));
        MySqlParser.SetOperationContext except = (MySqlParser.SetOperationContext) grammar.query().queryTerm();
        MySqlParser.SetOperationContext union = (MySqlParser.SetOperationContext) except.left;
        MySqlParser.SetOperationContext intersect = (MySqlParser.SetOperationContext) union.right;

        assertEquals(0, grammar.getNumberOfSyntaxErrors());
        assertTrue(except.EXCEPT() != null);
        assertTrue(union.UNION() != null);
        assertTrue(intersect.INTERSECT() != null);
        assertEquals("ALL", intersect.setQuantifier().getText());
    }

    @Test
    public void manifestReferencesExistingSqlFiles() throws IOException {
        JsonNode manifest = new ObjectMapper().readTree(resource("/sql/mysql/manifest.json"));

        assertEquals("MYSQL", manifest.get("dialect").asText());
        for (JsonNode sqlCase : manifest.get("cases")) {
            String file = sqlCase.get("file").asText();
            assertTrue("Missing SQL case file: " + file, resourceExists("/sql/mysql/" + file));
        }
    }

    @Test
    public void manifestCasesMatchExpectedLineage() throws IOException {
        JsonNode manifest = new ObjectMapper().readTree(resource("/sql/mysql/manifest.json"));

        for (JsonNode sqlCase : manifest.get("cases")) {
            String caseId = sqlCase.get("id").asText();
            String sql = resource("/sql/mysql/" + sqlCase.get("file").asText());
            String statementType = sqlCase.get("statementType").asText();

            if ("MULTI".equals(statementType)) {
                List<LineageResult> results = LineSql.parseScript(sql, SqlDialect.MYSQL);
                assertTables(caseId, sqlCase.get("inputTables"), collectInputTables(results));
                assertTables(caseId, sqlCase.get("outputTables"), collectOutputTables(results));
                if (sqlCase.has("statements")) {
                    JsonNode statements = sqlCase.get("statements");
                    assertEquals(caseId, statements.size(), results.size());
                    for (int index = 0; index < results.size(); index++) {
                        assertCaseLineage(caseId + "#" + (index + 1), statements.get(index), results.get(index));
                    }
                }
                continue;
            }

            LineageResult result = parser.parse(sql, ParseOptions.defaults(), new ParseContext());

            assertCaseLineage(caseId, sqlCase, result);
        }
    }

    private static void assertCaseLineage(String caseId, JsonNode expected, LineageResult result) {
        assertEquals(caseId, SqlDialect.MYSQL, result.getDialect());
        assertEquals(caseId, StatementType.valueOf(expected.get("statementType").asText()), result.getStatementType());
        assertTables(caseId, expected.get("inputTables"), tableNames(result.getInputTables()));
        assertTables(caseId, expected.get("outputTables"), tableNames(result.getOutputTables()));
        if (expected.has("columnLineage")) {
            assertColumnLineage(caseId, expected.get("columnLineage"), result);
        }
        if (expected.has("columnUsages")) {
            assertColumnUsages(caseId, expected.get("columnUsages"), result);
        }
    }

    @Test
    public void autoDetectsMysqlSpecificStatements() {
        LineageResult update = LineSql.parse(sqlCase("update_join"));
        assertEquals(SqlDialect.MYSQL, update.getDialect());
        assertEquals(StatementType.UPDATE, update.getStatementType());

        LineageResult delete = LineSql.parse(sqlCase("delete_using"));
        assertEquals(SqlDialect.MYSQL, delete.getDialect());
        assertEquals(StatementType.DELETE, delete.getStatementType());

        LineageResult deleteJoin = LineSql.parse(sqlCase("delete_join"));
        assertEquals(SqlDialect.MYSQL, deleteJoin.getDialect());
        assertEquals(StatementType.DELETE, deleteJoin.getStatementType());
    }

    @Test
    public void propagatesTemporaryTableAcrossScript() {
        List<LineageResult> results = LineSql.parseScript(sqlCase("script_temp_table_lineage"), SqlDialect.MYSQL);

        assertEquals(2, results.size());
        assertEquals(StatementType.CREATE_TABLE_AS_SELECT, results.get(0).getStatementType());
        assertEquals(StatementType.INSERT, results.get(1).getStatementType());
        assertEquals("app.users", tableNames(results.get(1).getInputTables()).get(0));
        assertEquals("mart.user_summary", tableNames(results.get(1).getOutputTables()).get(0));
        assertEquals(2, results.get(1).getColumnLineage().size());
        assertEquals("mart.user_summary.user_id", columnName(results.get(1).getColumnLineage().get(0).getTarget()));
        assertEquals("app.users.id", columnName(results.get(1).getColumnLineage().get(0).getSources().get(0)));
        assertEquals("mart.user_summary.user_name", columnName(results.get(1).getColumnLineage().get(1).getTarget()));
        assertEquals("app.users.name", columnName(results.get(1).getColumnLineage().get(1).getSources().get(0)));
    }

    @Test
    public void dropsTemporaryTableFromScriptContext() {
        List<LineageResult> results = LineSql.parseScript(sqlCase("script_drop_temp_table"), SqlDialect.MYSQL);

        assertEquals(3, results.size());
        assertEquals(StatementType.CREATE_TABLE_AS_SELECT, results.get(0).getStatementType());
        assertEquals(StatementType.DROP_TABLE, results.get(1).getStatementType());
        assertEquals(StatementType.SELECT, results.get(2).getStatementType());
        assertEquals("tmp_users", tableNames(results.get(2).getInputTables()).get(0));
    }

    private static String sqlCase(String caseId) {
        String path = "/sql/mysql/cases/" + caseId + ".sql";
        try {
            return resource(path);
        } catch (IOException e) {
            throw new AssertionError("Failed to read SQL case resource: " + path, e);
        }
    }

    private static String resource(String path) throws IOException {
        try (InputStream input = MySqlDialectParserTest.class.getResourceAsStream(path)) {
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
        try (InputStream input = MySqlDialectParserTest.class.getResourceAsStream(path)) {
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

    private static void assertColumnLineage(String caseId, JsonNode expectedNode, LineageResult result) {
        assertEquals(caseId, expectedNode.size(), result.getColumnLineage().size());
        for (int i = 0; i < expectedNode.size(); i++) {
            JsonNode expected = expectedNode.get(i);
            io.github.linesql.core.model.ColumnLineage actual = result.getColumnLineage().get(i);
            assertEquals(caseId, expected.get("target").asText(), columnName(actual.getTarget()));
            List<String> expectedSources = new ArrayList<>();
            expected.get("sources").forEach(node -> expectedSources.add(node.asText()));
            List<String> actualSources = actual.getSources().stream()
                    .map(MySqlDialectParserTest::columnName)
                    .collect(Collectors.toList());
            assertEquals(caseId, expectedSources, actualSources);
        }
    }

    private static void assertColumnUsages(String caseId, JsonNode expectedNode, LineageResult result) {
        List<String> expected = new ArrayList<>();
        expectedNode.forEach(node -> expected.add(node.get("type").asText() + ":" + node.get("column").asText()));
        List<String> actual = result.getColumnUsages().stream()
                .map(MySqlDialectParserTest::columnUsageName)
                .collect(Collectors.toList());
        assertEquals(caseId, expected, actual);
    }

    private static String columnUsageName(ColumnUsage usage) {
        return usage.getType().name() + ":" + columnName(usage.getColumn());
    }

    private static List<String> tableNames(List<io.github.linesql.core.model.TableRef> tables) {
        return tables.stream()
                .map(MySqlDialectParserTest::tableName)
                .collect(Collectors.toList());
    }

    private static List<String> collectInputTables(List<LineageResult> results) {
        List<io.github.linesql.core.model.TableRef> tables = new ArrayList<>();
        for (LineageResult result : results) {
            tables.addAll(result.getInputTables());
        }
        return tableNames(tables);
    }

    private static List<String> collectOutputTables(List<LineageResult> results) {
        List<io.github.linesql.core.model.TableRef> tables = new ArrayList<>();
        for (LineageResult result : results) {
            tables.addAll(result.getOutputTables());
        }
        return tableNames(tables);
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
