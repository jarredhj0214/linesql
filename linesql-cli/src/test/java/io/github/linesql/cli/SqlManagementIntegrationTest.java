package io.github.linesql.cli;

import io.github.linesql.core.LineSql;
import io.github.linesql.core.model.*;
import org.junit.Test;
import java.util.*;
import static org.junit.Assert.*;

public class SqlManagementIntegrationTest {

    @Test
    public void recoversAllTargetsForSharedMultiObjectDrops() {
        String[] commands = {"DROP TABLE", "DROP VIEW", "DROP TEMPORARY TABLE"};
        for (String command : commands) {
            LineageResult result = LineSql.parse(command + " IF EXISTS app.old_orders, app.old_items");
            assertEquals(command, SqlDialect.UNKNOWN, result.getDialect());
            assertEquals(command,
                    command.equals("DROP VIEW") ? StatementType.DROP_VIEW : StatementType.DROP_TABLE,
                    result.getStatementType());
            assertEquals(command, java.util.Arrays.asList(new TableRef(null, "app", "old_orders"),
                    new TableRef(null, "app", "old_items")), result.getOutputTables());
            assertTrue(command, result.getInputTables().isEmpty());
            assertTrue(command, result.getDiagnostics().stream().noneMatch(d -> d.getSeverity() == DiagnosticSeverity.ERROR));
        }
    }

    private void noErrors(LineageResult result) {
        assertTrue(result.getDialect() + ": " + result.getDiagnostics(), result.getDiagnostics().stream().noneMatch(d -> d.getSeverity() == DiagnosticSeverity.ERROR));
    }

    @Test
    public void extractsInnerExplainQueryAndRetainsDialectSpecificOptions() {
        for (String prefix : new String[]{"EXPLAIN ", "EXPLAIN FORMATTED ", "EXPLAIN EXTENDED ", "EXPLAIN PLAN FOR ", "EXPLAIN VERBOSE "}) {
            LineageResult result = LineSql.parse(prefix + "WITH t AS (SELECT id FROM ods.orders) SELECT id AS order_id FROM t");
            noErrors(result);
            assertEquals("orders", result.getInputTables().get(0).getName());
            assertEquals("order_id", result.getOutputColumns().get(0).getName());
            assertFalse(result.getColumnLineage().isEmpty());
        }
    }

    @Test
    public void recoversExplainInsideMultiStatementScriptsWithoutLosingNamespace() {
        List<LineageResult> results = LineSql.parseScript("USE ods; EXPLAIN PLAN FOR SELECT id FROM orders; EXPLAIN VERBOSE SELECT id FROM orders");
        assertEquals(3, results.size());
        for (LineageResult result : results.subList(1, 3)) {
            noErrors(result);
            assertEquals("ods", result.getInputTables().get(0).getSchema());
            assertFalse(result.getColumnLineage().isEmpty());
        }
    }

    @Test
    public void rejectsOpaqueExplainAndMalformedRefreshInsteadOfSilentlyAcceptingThem() {
        for (String sql : new String[]{"EXPLAIN ) c ON c.id = a.id", "EXPLAIN SELECT id FROM (", "REFRESH TABLE TABLE db.t", "REFRESH TABLE db.t SELECT id FROM db.other"}) {
            LineageResult result = LineSql.parse(sql);
            assertTrue(sql, result.getDiagnostics().stream().anyMatch(d -> d.getSeverity() == DiagnosticSeverity.ERROR));
        }
    }

    @Test
    public void retainsSharedTransactionControlsWithoutGuessingAnExecutionDialect() {
        for (String sql : new String[]{"BEGIN TRANSACTION", "COMMIT AND CHAIN", "ROLLBACK WORK AND NO CHAIN",
                "SAVEPOINT sp_orders", "ROLLBACK TO SAVEPOINT sp_orders", "RELEASE SAVEPOINT sp_orders"}) {
            LineageResult result = LineSql.parse(sql);
            noErrors(result);
            assertEquals(sql, StatementType.CONTROL, result.getStatementType());
            assertEquals(sql, SqlDialect.UNKNOWN, result.getDialect());
            assertTrue(sql, result.getInputTables().isEmpty());
            assertTrue(sql, result.getOutputTables().isEmpty());
            assertTrue(sql, result.getColumnUsages().isEmpty());
            assertTrue(sql, result.getDiagnostics().stream().anyMatch(d ->
                    "DIALECT_AMBIGUOUS_SHARED_LINEAGE".equals(d.getCode())));
        }
        List<LineageResult> script = LineSql.parseScript("BEGIN TRANSACTION; SAVEPOINT sp_orders; "
                + "SELECT id FROM app.orders; ROLLBACK TO SAVEPOINT sp_orders; COMMIT AND CHAIN;");
        assertEquals(Arrays.asList(StatementType.CONTROL, StatementType.CONTROL, StatementType.SELECT,
                StatementType.CONTROL, StatementType.CONTROL), script.stream()
                .map(LineageResult::getStatementType).collect(java.util.stream.Collectors.toList()));
        for (LineageResult statement : script) {
            noErrors(statement);
        }
        assertEquals(Collections.singletonList(new TableRef(null, "app", "orders")), script.get(2).getInputTables());
    }

    @Test
    public void extractsRefreshTableWithoutTreatingItAsAWrite() {
        for (String sql : new String[]{"REFRESH TABLE cat.db.orders", "REFRESH EXTERNAL TABLE cat.db.orders", "REFRESH EXTERNAL TABLE cat.db.orders PARTITION ('dt=2026-11-19')"}) {
            LineageResult result = LineSql.parse(sql);
            noErrors(result);
            assertEquals(StatementType.READ_METADATA, result.getStatementType());
            assertEquals("orders", result.getInputTables().get(0).getName());
            assertTrue(result.getOutputTables().isEmpty());
            assertTrue(result.getColumnLineage().isEmpty());
        }
    }

    @Test
    public void sharesCatalogDefaultsAndSchemaAcrossAutomaticallyDetectedStatements() {
        ParseContext context = new ParseContext();
        for (String sql : new String[]{"CREATE CATALOG c WITH ('type'='hive', 'default-database'='initial')", "USE CATALOG c", "USE next_db"}) {
            noErrors(LineSql.parse(sql, ParseOptions.defaults(), context));
        }
        LineageResult result = LineSql.parse("EXPLAIN SELECT id FROM orders", ParseOptions.defaults(), context);
        noErrors(result);
        assertEquals("c", result.getInputTables().get(0).getCatalog());
        assertEquals("next_db", result.getInputTables().get(0).getSchema());
        assertNull(LineSql.parse("SELECT id FROM orders").getInputTables().get(0).getCatalog());
    }
}
