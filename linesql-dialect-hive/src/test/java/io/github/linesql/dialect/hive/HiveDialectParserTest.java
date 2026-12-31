package io.github.linesql.dialect.hive;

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
import java.util.stream.Stream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class HiveDialectParserTest {

    @Test
    public void resolvesHiveFiltersAndJoinPredicatesFromInputColumns() {
        LineageResult filter = LineSql.parse("SELECT amount AS status FROM app.orders "
                + "WHERE status > 0 ORDER BY status", SqlDialect.HIVE);
        assertEquals(Arrays.asList("WHERE:app.orders.status", "ORDER_BY:app.orders.amount"),
                filter.getColumnUsages().stream().map(HiveDialectParserTest::columnUsageName)
                        .collect(Collectors.toList()));

        ParseContext schemas = new ParseContext();
        schemas.getTableColumns().put("app.orders", new LinkedHashSet<>(Arrays.asList("id", "amount", "status")));
        schemas.getTableColumns().put("app.tags", new LinkedHashSet<>(Collections.singletonList("order_id")));
        LineageResult join = LineSql.parse("SELECT o.amount AS status FROM app.orders o "
                + "JOIN app.tags t ON o.id = t.order_id AND status > 0 ORDER BY status", SqlDialect.HIVE, schemas);
        assertEquals(Arrays.asList("JOIN_ON:app.orders.id", "JOIN_ON:app.tags.order_id",
                        "JOIN_ON:app.orders.status", "ORDER_BY:app.orders.amount"),
                join.getColumnUsages().stream().map(HiveDialectParserTest::columnUsageName)
                        .collect(Collectors.toList()));
    }

    @Test
    public void resolvesHiveOrderPositionsAcrossConstantsAndUnnamedExpressions() {
        String select = "SELECT 0, o.amount + o.fee, o.id FROM app.orders o ";
        LineageResult order = LineSql.parse(select + "ORDER BY 2, 1, 3", SqlDialect.HIVE);
        assertEquals(Arrays.asList("ORDER_BY:app.orders.amount", "ORDER_BY:app.orders.fee", "ORDER_BY:app.orders.id"),
                order.getColumnUsages().stream().map(HiveDialectParserTest::columnUsageName)
                        .collect(Collectors.toList()));
        LineageResult localSort = LineSql.parse(select + "SORT BY 2", SqlDialect.HIVE);
        assertTrue(localSort.getColumnUsages().isEmpty());
    }

    @Test
    public void respectsHiveSessionSettingsForOrderPositions() {
        String select = "SELECT id, amount FROM app.orders ORDER BY 2";
        String sql = select + "; SET hive.orderby.position.alias=false; " + select
                + "; SET hive.groupby.orderby.position.alias=true; " + select;
        List<List<String>> usageByQuery = LineSql.parseScript(sql, SqlDialect.HIVE, new ParseContext()).stream()
                .filter(result -> result.getStatementType() == StatementType.SELECT)
                .map(result -> result.getColumnUsages().stream().map(HiveDialectParserTest::columnUsageName)
                        .collect(Collectors.toList())).collect(Collectors.toList());
        assertEquals(Arrays.asList(Collections.singletonList("ORDER_BY:app.orders.amount"),
                Collections.emptyList(), Collections.singletonList("ORDER_BY:app.orders.amount")), usageByQuery);
    }

    @Test
    public void enablesHiveGroupPositionsOnlyWithAGroupingSetting() {
        String select = "SELECT o.team, SUM(o.amount) FROM app.orders o GROUP BY 1";
        String groupingSets = "SELECT COUNT(*) FROM app.orders o GROUP BY GROUPING SETS ((1))";
        String sql = select + "; SET hive.groupby.position.alias=true; " + select + "; " + groupingSets
                + "; SET hive.groupby.position.alias=false; SET hive.groupby.orderby.position.alias=true; " + select;
        List<List<String>> usageByQuery = LineSql.parseScript(sql, SqlDialect.HIVE, new ParseContext()).stream()
                .filter(result -> result.getStatementType() == StatementType.SELECT)
                .map(result -> result.getColumnUsages().stream().map(HiveDialectParserTest::columnUsageName)
                        .collect(Collectors.toList())).collect(Collectors.toList());
        assertEquals(Arrays.asList(Collections.emptyList(), Collections.singletonList("GROUP_BY:app.orders.team"),
                Collections.emptyList(), Collections.singletonList("GROUP_BY:app.orders.team")), usageByQuery);
    }

    @Test
    public void leavesHiveWildcardOrderingPositionsUnboundEvenWithKnownColumns() {
        ParseContext schemas = new ParseContext();
        schemas.getTableColumns().put("app.orders", new LinkedHashSet<>(Arrays.asList("id", "amount")));
        LineageResult result = LineSql.parse("SELECT o.id, o.* FROM app.orders o ORDER BY 1", SqlDialect.HIVE, schemas);
        assertTrue(result.getColumnUsages().isEmpty());
    }

    @Test
    public void resolvesHiveDerivedWildcardFromItsVisiblePhysicalSource() {
        LineageResult wildcard = LineSql.parse("WITH stage AS (SELECT * FROM app.orders) "
                + "SELECT s.amount FROM stage s", SqlDialect.HIVE);
        ColumnLineage amount = outputColumn(wildcard, "amount");
        assertEquals(ColumnSourceStatus.RESOLVED, amount.getSourceStatus());
        assertEquals(new TableRef(null, "app", "orders"), amount.getSources().get(0).getTable());
        assertEquals("amount", amount.getSources().get(0).getName());

        ParseContext context = new ParseContext();
        context.getTableColumns().put("app.orders", new LinkedHashSet<>(Arrays.asList("id", "currency")));
        LineageResult schemaMismatch = LineSql.parse("SELECT d.amount FROM "
                + "(SELECT o.* FROM app.orders o) d", SqlDialect.HIVE, context);
        assertEquals(ColumnSourceStatus.UNRESOLVED, outputColumn(schemaMismatch, "amount").getSourceStatus());

        LineageResult missing = LineSql.parse("WITH stage AS (SELECT id FROM app.orders) "
                + "SELECT amount, id FROM stage", SqlDialect.HIVE);
        ColumnLineage omitted = outputColumn(missing, "amount");
        assertEquals(ColumnSourceStatus.UNRESOLVED, omitted.getSourceStatus());
        assertTrue(omitted.getSources().isEmpty());
        assertEquals(ColumnSourceStatus.RESOLVED, outputColumn(missing, "id").getSourceStatus());

        LineageResult renamed = LineSql.parse("WITH stage AS (SELECT id AS Order_ID FROM app.orders) "
                + "SELECT s.order_id FROM stage s", SqlDialect.HIVE);
        assertEquals("id", outputColumn(renamed, "order_id").getSources().get(0).getName());

        LineageResult partiallyBound = LineSql.parse("WITH stage AS (SELECT id FROM app.orders) "
                + "SELECT id + amount AS total FROM stage", SqlDialect.HIVE);
        ColumnLineage total = outputColumn(partiallyBound, "total");
        assertEquals(ColumnSourceStatus.PARTIAL, total.getSourceStatus());
        assertEquals(Arrays.asList("id"), total.getSources().stream().map(c -> c.getName())
                .collect(Collectors.toList()));

        LineageResult multiTable = LineSql.parse("SELECT d.amount FROM "
                + "(SELECT * FROM app.orders o JOIN app.payments p ON o.id = p.id) d", SqlDialect.HIVE);
        assertEquals(ColumnSourceStatus.UNRESOLVED, outputColumn(multiTable, "amount").getSourceStatus());
    }

    private static ColumnLineage outputColumn(LineageResult result, String name) {
        return Stream.concat(result.getColumnLineage().stream(), result.getUnresolvedColumns().stream())
                .filter(column -> name.equals(column.getTarget().getName())).findFirst()
                .orElseThrow(() -> new AssertionError("Missing output column " + name));
    }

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
