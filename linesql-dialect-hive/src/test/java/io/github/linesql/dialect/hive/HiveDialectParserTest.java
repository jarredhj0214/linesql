package io.github.linesql.dialect.hive;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.linesql.core.LineSql;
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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class HiveDialectParserTest {

    @Test
    public void preservesKnownHiveUsagesInPartiallyResolvedPredicates() {
        String sql = "SELECT o.id FROM app.orders o JOIN app.tags t ON o.id = t.order_id AND active = 1 "
                + "WHERE o.amount > 0 AND code IS NOT NULL";
        LineageResult unknown = LineSql.parse(sql, SqlDialect.HIVE);
        assertEquals(Arrays.asList("JOIN_ON:app.orders.id", "JOIN_ON:app.tags.order_id", "WHERE:app.orders.amount"),
                unknown.getColumnUsages().stream().map(HiveDialectParserTest::columnUsageName)
                        .collect(Collectors.toList()));

        ParseContext schemas = new ParseContext();
        schemas.getTableColumns().put("app.orders", new LinkedHashSet<>(Arrays.asList("id", "amount")));
        schemas.getTableColumns().put("app.tags", new LinkedHashSet<>(Arrays.asList("order_id", "active", "code")));
        LineageResult resolved = LineSql.parse(sql, SqlDialect.HIVE, schemas);
        assertEquals(Arrays.asList("JOIN_ON:app.orders.id", "JOIN_ON:app.tags.order_id", "JOIN_ON:app.tags.active",
                        "WHERE:app.orders.amount", "WHERE:app.tags.code"),
                resolved.getColumnUsages().stream().map(HiveDialectParserTest::columnUsageName)
                        .collect(Collectors.toList()));
    }

    private final HiveDialectParser parser = new HiveDialectParser();

    @Test
    public void manifestReferencesExistingSqlFiles() throws IOException {
        JsonNode manifest = new ObjectMapper().readTree(resource("/sql/hive/manifest.json"));

        assertEquals("HIVE", manifest.get("dialect").asText());
        for (JsonNode sqlCase : manifest.get("cases")) {
            String file = sqlCase.get("file").asText();
            assertTrue("Missing SQL case file: " + file, resourceExists("/sql/hive/" + file));
        }
    }

    @Test
    public void manifestCasesMatchExpectedLineage() throws IOException {
        JsonNode manifest = new ObjectMapper().readTree(resource("/sql/hive/manifest.json"));

        for (JsonNode sqlCase : manifest.get("cases")) {
            String caseId = sqlCase.get("id").asText();
            String sql = resource("/sql/hive/" + sqlCase.get("file").asText());
            JsonNode statements = sqlCase.get("statements");
            if (statements == null) {
                assertCaseLineage(caseId, sqlCase, parser.parse(sql, ParseOptions.defaults(), new ParseContext()));
            } else {
                List<LineageResult> results = LineSql.parseScript(sql, SqlDialect.HIVE);
                assertEquals(caseId, statements.size(), results.size());
                for (int index = 0; index < results.size(); index++) {
                    assertCaseLineage(caseId + "#" + (index + 1), statements.get(index), results.get(index));
                }
            }
        }
    }

    private static void assertCaseLineage(String caseId, JsonNode expected, LineageResult result) {
        assertEquals(caseId, SqlDialect.HIVE, result.getDialect());
        assertEquals(caseId, StatementType.valueOf(expected.get("statementType").asText()), result.getStatementType());
        assertTables(caseId, expected.get("inputTables"), tableNames(result.getInputTables()));
        assertTables(caseId, expected.get("outputTables"), tableNames(result.getOutputTables()));
        assertColumnLineage(caseId, expected.get("columnLineage"), result);
        if (expected.has("columnUsages")) {
            assertColumnUsages(caseId, expected.get("columnUsages"), result);
        }
    }

    @Test
    public void autoDetectsHiveStoredAsSyntax() throws IOException {
        LineageResult result = LineSql.parse(sqlCase("create_table_stored_as"));

        assertEquals(SqlDialect.HIVE, result.getDialect());
    }

    private static String sqlCase(String caseId) throws IOException {
        return resource("/sql/hive/cases/" + caseId + ".sql");
    }

    private static String resource(String path) throws IOException {
        try (InputStream input = HiveDialectParserTest.class.getResourceAsStream(path)) {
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
        try (InputStream input = HiveDialectParserTest.class.getResourceAsStream(path)) {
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
                    .map(HiveDialectParserTest::columnName)
                    .collect(Collectors.toList());
            assertEquals(caseId, expectedSources, actualSources);
        }
    }

    private static void assertColumnUsages(String caseId, JsonNode expectedNode, LineageResult result) {
        List<String> expected = new ArrayList<>();
        expectedNode.forEach(node -> expected.add(node.get("type").asText() + ":" + node.get("column").asText()));
        List<String> actual = result.getColumnUsages().stream()
                .map(HiveDialectParserTest::columnUsageName)
                .collect(Collectors.toList());
        assertEquals(caseId, expected, actual);
    }

    private static String columnUsageName(ColumnUsage usage) {
        return usage.getType().name() + ":" + columnName(usage.getColumn());
    }

    private static List<String> tableNames(List<io.github.linesql.core.model.TableRef> tables) {
        return tables.stream()
                .map(HiveDialectParserTest::tableName)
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
