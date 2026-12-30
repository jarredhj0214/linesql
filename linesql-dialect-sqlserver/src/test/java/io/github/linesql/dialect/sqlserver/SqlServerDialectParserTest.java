package io.github.linesql.dialect.sqlserver;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.linesql.core.LineSql;
import io.github.linesql.core.model.TableRef;
import io.github.linesql.core.model.ColumnSourceStatus;
import io.github.linesql.core.model.ColumnLineage;
import io.github.linesql.core.model.ColumnUsage;
import io.github.linesql.core.model.LineageResult;
import io.github.linesql.core.model.ParseContext;
import io.github.linesql.core.model.ParseOptions;
import io.github.linesql.core.model.SqlDialect;
import io.github.linesql.core.model.StatementType;
import io.github.linesql.dialect.sqlserver.antlr.SqlServerLineageLexer;
import io.github.linesql.dialect.sqlserver.antlr.SqlServerParser;
import org.antlr.v4.runtime.CharStreams;
import org.antlr.v4.runtime.CommonTokenStream;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class SqlServerDialectParserTest {

    @Test
    public void bindsSqlServerWildcardAliasesOnlyWithOrderedInputColumns() {
        String[] queries = {
            "WITH stage(order_id, total) AS (SELECT * FROM app.orders) SELECT total FROM stage",
            "SELECT stage.total FROM (SELECT o.* FROM app.orders o) AS stage(order_id, total)",
            "WITH stage(marker, order_id, total) AS (SELECT 1, o.* FROM app.orders o) SELECT total FROM stage"
        };
        ParseContext context = new ParseContext();
        context.getTableColumns().put("app.orders",
                new java.util.LinkedHashSet<>(java.util.Arrays.asList("id", "amount")));
        for (String sql : queries) {
            ColumnLineage resolved = outputColumn(LineSql.parse(sql, SqlDialect.SQLSERVER, context), "total");
            assertEquals(sql, ColumnSourceStatus.RESOLVED, resolved.getSourceStatus());
            assertEquals(sql, "amount", resolved.getSources().get(0).getName());
            assertEquals(sql, new TableRef(null, "app", "orders"), resolved.getSources().get(0).getTable());

            ColumnLineage unknown = outputColumn(LineSql.parse(sql, SqlDialect.SQLSERVER), "total");
            assertEquals(sql, ColumnSourceStatus.UNRESOLVED, unknown.getSourceStatus());
            assertTrue(sql, unknown.getSources().isEmpty());
        }

        String nested = "WITH stage(marker, order_id, total) AS "
                + "(SELECT q.* FROM (SELECT 1 AS marker, o.* FROM app.orders o) q) SELECT marker, total FROM stage";
        LineageResult derived = LineSql.parse(nested, SqlDialect.SQLSERVER, context);
        assertEquals(ColumnSourceStatus.UNRESOLVED, outputColumn(derived, "marker").getSourceStatus());
        assertEquals(ColumnSourceStatus.UNRESOLVED, outputColumn(derived, "total").getSourceStatus());
    }

    private static ColumnLineage outputColumn(LineageResult result, String name) {
        return java.util.stream.Stream.concat(result.getColumnLineage().stream(), result.getUnresolvedColumns().stream())
                .filter(column -> name.equals(column.getTarget().getName())).findFirst()
                .orElseThrow(() -> new AssertionError("Missing output column " + name));
    }

    @Test
    public void dropsSqlServerStatisticsAcrossMultipleTargetTables() {
        LineageResult result = LineSql.parse("DROP STATISTICS [dbo].[order history].[st_id], "
                + "[dbo].[order history].[st_day], [app].[payments].[st_amount]", SqlDialect.SQLSERVER);
        assertEquals(StatementType.ALTER_TABLE, result.getStatementType());
        assertEquals(java.util.Arrays.asList(new TableRef(null, "dbo", "order history"),
                new TableRef(null, "app", "payments")), result.getOutputTables());
        assertTrue(result.getInputTables().isEmpty());
        assertTrue(result.getDiagnostics().isEmpty());
    }

    private final SqlServerDialectParser parser = new SqlServerDialectParser();

    @Test
    public void intersectBindsMoreTightlyThanUnionAndExcept() {
        String sql = "SELECT a FROM t1 UNION SELECT b FROM t2 INTERSECT SELECT c FROM t3 EXCEPT SELECT d FROM t4";
        SqlServerLineageLexer lexer = new SqlServerLineageLexer(CharStreams.fromString(sql));
        SqlServerParser grammar = new SqlServerParser(new CommonTokenStream(lexer));
        SqlServerParser.SetOperationContext except =
                (SqlServerParser.SetOperationContext) grammar.query().queryTerm();
        SqlServerParser.SetOperationContext union = (SqlServerParser.SetOperationContext) except.left;
        SqlServerParser.SetOperationContext intersect = (SqlServerParser.SetOperationContext) union.right;

        assertEquals(0, grammar.getNumberOfSyntaxErrors());
        assertTrue(except.EXCEPT() != null);
        assertTrue(union.UNION() != null);
        assertTrue(intersect.INTERSECT() != null);
    }

    @Test
    public void manifestReferencesExistingSqlFiles() throws IOException {
        JsonNode manifest = new ObjectMapper().readTree(resource("/sql/sqlserver/manifest.json"));

        assertEquals("SQLSERVER", manifest.get("dialect").asText());
        for (JsonNode sqlCase : manifest.get("cases")) {
            String file = sqlCase.get("file").asText();
            assertTrue("Missing SQL case file: " + file, resourceExists("/sql/sqlserver/" + file));
        }
    }

    @Test
    public void manifestCasesMatchExpectedLineage() throws IOException {
        JsonNode manifest = new ObjectMapper().readTree(resource("/sql/sqlserver/manifest.json"));

        for (JsonNode sqlCase : manifest.get("cases")) {
            String caseId = sqlCase.get("id").asText();
            String sql = resource("/sql/sqlserver/" + sqlCase.get("file").asText());
            JsonNode statements = sqlCase.get("statements");
            if (statements == null) {
                assertCaseLineage(caseId, sqlCase, parser.parse(sql, ParseOptions.defaults(), new ParseContext()));
            } else {
                List<LineageResult> results = LineSql.parseScript(sql, SqlDialect.SQLSERVER);
                assertEquals(caseId, statements.size(), results.size());
                for (int index = 0; index < results.size(); index++) {
                    assertCaseLineage(caseId + "#" + (index + 1), statements.get(index), results.get(index));
                }
            }
        }
    }

    private static void assertCaseLineage(String caseId, JsonNode expected, LineageResult result) {
        assertEquals(caseId, SqlDialect.SQLSERVER, result.getDialect());
        assertEquals(caseId, StatementType.valueOf(expected.get("statementType").asText()), result.getStatementType());
        assertTables(caseId, expected.get("inputTables"), tableNames(result.getInputTables()));
        assertTables(caseId, expected.get("outputTables"), tableNames(result.getOutputTables()));
        assertColumnLineage(caseId, expected.get("columnLineage"), result);
        if (expected.has("columnUsages")) {
            assertColumnUsages(caseId, expected.get("columnUsages"), result);
        }
    }

    @Test
    public void autoDetectsSqlServerBracketIdentifierSyntax() throws IOException {
        LineageResult result = LineSql.parse(sqlCase("bracket_identifiers"));

        assertEquals(SqlDialect.SQLSERVER, result.getDialect());
    }

    private static String sqlCase(String caseId) throws IOException {
        return resource("/sql/sqlserver/cases/" + caseId + ".sql");
    }

    private static String resource(String path) throws IOException {
        try (InputStream input = SqlServerDialectParserTest.class.getResourceAsStream(path)) {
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
        try (InputStream input = SqlServerDialectParserTest.class.getResourceAsStream(path)) {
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
                    .map(SqlServerDialectParserTest::columnName)
                    .collect(Collectors.toList());
            assertEquals(caseId, expectedSources, actualSources);
        }
    }

    private static void assertColumnUsages(String caseId, JsonNode expectedNode, LineageResult result) {
        List<String> expected = new ArrayList<>();
        expectedNode.forEach(node -> expected.add(node.get("type").asText() + ":" + node.get("column").asText()));
        List<String> actual = result.getColumnUsages().stream()
                .map(SqlServerDialectParserTest::columnUsageName)
                .collect(Collectors.toList());
        assertEquals(caseId, expected, actual);
    }

    private static String columnUsageName(ColumnUsage usage) {
        return usage.getType().name() + ":" + columnName(usage.getColumn());
    }

    private static List<String> tableNames(List<io.github.linesql.core.model.TableRef> tables) {
        return tables.stream()
                .map(SqlServerDialectParserTest::tableName)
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
