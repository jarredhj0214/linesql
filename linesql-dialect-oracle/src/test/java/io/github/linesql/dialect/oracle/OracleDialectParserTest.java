package io.github.linesql.dialect.oracle;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.linesql.core.LineSql;
import io.github.linesql.core.model.ColumnLineage;
import io.github.linesql.core.model.ColumnSourceStatus;
import io.github.linesql.core.model.ColumnUsage;
import io.github.linesql.core.model.LineageResult;
import io.github.linesql.core.model.ParseContext;
import io.github.linesql.core.model.ParseOptions;
import io.github.linesql.core.model.SqlDialect;
import io.github.linesql.core.model.StatementType;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class OracleDialectParserTest {
    @Test
    public void resolvesPositionalSelectOrderingThroughConstantsAndUnnamedExpressions() {
        LineageResult result = new OracleDialectParser().parse("SELECT 0, t.amount + t.fee, t.id AS identifier "
                + "FROM app.orders t ORDER BY 2 DESC, 1, identifier", ParseOptions.defaults(), new ParseContext());
        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertEquals(Arrays.asList("ORDER_BY:app.orders.amount", "ORDER_BY:app.orders.fee", "ORDER_BY:app.orders.id"),
                result.getColumnUsages().stream().map(OracleDialectParserTest::columnUsageName)
                        .collect(Collectors.toList()));
    }

    @Test
    public void stopsPositionalSelectOrderingAtAnUnexpandedWildcard() {
        LineageResult result = new OracleDialectParser().parse("SELECT t.amount, t.*, t.fee FROM app.orders t "
                + "ORDER BY 1, 3, 20", ParseOptions.defaults(), new ParseContext());
        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertEquals(Collections.singletonList("ORDER_BY:app.orders.amount"),
                result.getColumnUsages().stream().map(OracleDialectParserTest::columnUsageName)
                        .collect(Collectors.toList()));
    }

    @Test
    public void bindsOracleFiltersAndJoinPredicatesToInputColumns() {
        LineageResult filter = LineSql.parse("SELECT amount AS status FROM app.orders "
                + "WHERE status > 0 ORDER BY status", SqlDialect.ORACLE);
        assertEquals(Arrays.asList("WHERE:app.orders.status", "ORDER_BY:app.orders.amount"),
                filter.getColumnUsages().stream().map(OracleDialectParserTest::columnUsageName)
                        .collect(Collectors.toList()));

        ParseContext schemas = new ParseContext();
        schemas.getTableColumns().put("app.orders", new LinkedHashSet<>(Arrays.asList("ID", "AMOUNT", "STATUS")));
        schemas.getTableColumns().put("app.tags", new LinkedHashSet<>(Collections.singletonList("ORDER_ID")));
        LineageResult join = LineSql.parse("SELECT o.amount AS status FROM app.orders o "
                + "JOIN app.tags t ON o.id = t.order_id AND status > 0 ORDER BY status", SqlDialect.ORACLE, schemas);
        assertEquals(Arrays.asList("JOIN_ON:app.orders.id", "JOIN_ON:app.tags.order_id",
                        "JOIN_ON:app.orders.STATUS", "ORDER_BY:app.orders.amount"),
                join.getColumnUsages().stream().map(OracleDialectParserTest::columnUsageName)
                        .collect(Collectors.toList()));
    }

    @Test
    public void usesOracleCurrentSchemaForLaterObjectsAndKeepsExplicitQualifiers() {
        String sql = "ALTER SESSION SET CURRENT_SCHEMA = mart; "
                + "WITH stage AS (SELECT id FROM orders) SELECT id FROM stage; "
                + "INSERT INTO summary SELECT id FROM other.orders; "
                + "ALTER TABLE other.orders RENAME TO orders_archive; "
                + "ALTER SESSION SET CURRENT_SCHEMA = \"Archive\"; SELECT id FROM orders; "
                + "SELECT 1 FROM DUAL;";
        List<LineageResult> results = LineSql.parseScript(sql, SqlDialect.ORACLE);
        assertEquals(7, results.size());
        assertEquals(StatementType.CONTROL, results.get(0).getStatementType());
        assertTrue(results.get(0).getInputTables().isEmpty());
        assertEquals(java.util.Collections.singletonList("mart.orders"), tableNames(results.get(1).getInputTables()));
        assertEquals("mart", results.get(1).getColumnLineage().get(0).getSources().get(0).getTable().getSchema());
        assertEquals(java.util.Collections.singletonList("other.orders"), tableNames(results.get(2).getInputTables()));
        assertEquals(java.util.Collections.singletonList("mart.summary"), tableNames(results.get(2).getOutputTables()));
        assertEquals(java.util.Collections.singletonList("other.orders_archive"), tableNames(results.get(3).getOutputTables()));
        assertEquals(java.util.Collections.singletonList("Archive.orders"), tableNames(results.get(5).getInputTables()));
        assertTrue(results.get(6).getInputTables().isEmpty());

        List<LineageResult> automatic = LineSql.parseScript(
                "ALTER SESSION SET CURRENT_SCHEMA = mart; SELECT id FROM orders;");
        assertEquals(2, automatic.size());
        assertEquals(SqlDialect.ORACLE, automatic.get(0).getDialect());
        assertEquals(SqlDialect.ORACLE, automatic.get(1).getDialect());
        assertEquals(java.util.Collections.singletonList("mart.orders"), tableNames(automatic.get(1).getInputTables()));

        List<LineageResult> remote = LineSql.parseScript(
                "ALTER SESSION SET CURRENT_SCHEMA = mart; SELECT id FROM orders@remote_link;", SqlDialect.ORACLE);
        assertEquals(java.util.Collections.singletonList("orders"), tableNames(remote.get(1).getInputTables()));
    }

    @Test
    public void bindsOracleCteWildcardAliasesWithOrderedSources() {
        String[] queries = {
            "WITH stage(order_id, total) AS (SELECT * FROM app.orders) SELECT total FROM stage",
            "WITH stage(marker, order_id, total) AS (SELECT 1, o.* FROM app.orders o) SELECT total FROM stage"
        };
        ParseContext context = new ParseContext();
        context.getTableColumns().put("app.orders",
                new java.util.LinkedHashSet<>(java.util.Arrays.asList("id", "amount")));
        for (String sql : queries) {
            ColumnLineage resolved = outputColumn(LineSql.parse(sql, SqlDialect.ORACLE, context), "total");
            assertEquals(sql, ColumnSourceStatus.RESOLVED, resolved.getSourceStatus());
            assertEquals(sql, "amount", resolved.getSources().get(0).getName());

            ColumnLineage unknown = outputColumn(LineSql.parse(sql, SqlDialect.ORACLE), "total");
            assertEquals(sql, ColumnSourceStatus.UNRESOLVED, unknown.getSourceStatus());
        }

        String derived = "WITH stage(marker, order_id, total) AS "
                + "(SELECT q.* FROM (SELECT 1 AS marker, o.* FROM app.orders o) q) SELECT marker, total FROM stage";
        LineageResult nested = LineSql.parse(derived, SqlDialect.ORACLE, context);
        assertEquals(ColumnSourceStatus.UNRESOLVED, outputColumn(nested, "marker").getSourceStatus());
        assertEquals(ColumnSourceStatus.UNRESOLVED, outputColumn(nested, "total").getSourceStatus());
    }

    private static ColumnLineage outputColumn(LineageResult result, String name) {
        return java.util.stream.Stream.concat(result.getColumnLineage().stream(), result.getUnresolvedColumns().stream())
                .filter(column -> name.equalsIgnoreCase(column.getTarget().getName())).findFirst()
                .orElseThrow(() -> new AssertionError("Missing output column " + name));
    }

    private final OracleDialectParser parser = new OracleDialectParser();

    @Test
    public void manifestReferencesExistingSqlFiles() throws IOException {
        JsonNode manifest = new ObjectMapper().readTree(resource("/sql/oracle/manifest.json"));

        assertEquals("ORACLE", manifest.get("dialect").asText());
        for (JsonNode sqlCase : manifest.get("cases")) {
            String file = sqlCase.get("file").asText();
            assertTrue("Missing SQL case file: " + file, resourceExists("/sql/oracle/" + file));
        }
    }

    @Test
    public void manifestCasesMatchExpectedLineage() throws IOException {
        JsonNode manifest = new ObjectMapper().readTree(resource("/sql/oracle/manifest.json"));

        for (JsonNode sqlCase : manifest.get("cases")) {
            String caseId = sqlCase.get("id").asText();
            String sql = resource("/sql/oracle/" + sqlCase.get("file").asText());
            LineageResult result = parser.parse(sql, ParseOptions.defaults(), new ParseContext());

            assertEquals(caseId, SqlDialect.ORACLE, result.getDialect());
            assertEquals(caseId, StatementType.valueOf(sqlCase.get("statementType").asText()), result.getStatementType());
            assertTables(caseId, sqlCase.get("inputTables"), tableNames(result.getInputTables()));
            assertTables(caseId, sqlCase.get("outputTables"), tableNames(result.getOutputTables()));
            assertColumnLineage(caseId, sqlCase.get("columnLineage"), result);
            if (sqlCase.has("columnUsages")) {
                assertColumnUsages(caseId, sqlCase.get("columnUsages"), result);
            }
        }
    }

    @Test
    public void autoDetectsOracleDualSyntax() {
        LineageResult result = LineSql.parse("select id from dual");

        assertEquals(SqlDialect.ORACLE, result.getDialect());
    }

    private static String sqlCase(String caseId) throws IOException {
        return resource("/sql/oracle/cases/" + caseId + ".sql");
    }

    private static String resource(String path) throws IOException {
        try (InputStream input = OracleDialectParserTest.class.getResourceAsStream(path)) {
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
        try (InputStream input = OracleDialectParserTest.class.getResourceAsStream(path)) {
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
                    .map(OracleDialectParserTest::columnName)
                    .collect(Collectors.toList());
            assertEquals(caseId, expectedSources, actualSources);
        }
    }

    private static void assertColumnUsages(String caseId, JsonNode expectedNode, LineageResult result) {
        List<String> expected = new ArrayList<>();
        expectedNode.forEach(node -> expected.add(node.get("type").asText() + ":" + node.get("column").asText()));
        List<String> actual = result.getColumnUsages().stream()
                .map(OracleDialectParserTest::columnUsageName)
                .collect(Collectors.toList());
        assertEquals(caseId, expected, actual);
    }

    private static String columnUsageName(ColumnUsage usage) {
        return usage.getType().name() + ":" + columnName(usage.getColumn());
    }

    private static List<String> tableNames(List<io.github.linesql.core.model.TableRef> tables) {
        return tables.stream()
                .map(OracleDialectParserTest::tableName)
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
