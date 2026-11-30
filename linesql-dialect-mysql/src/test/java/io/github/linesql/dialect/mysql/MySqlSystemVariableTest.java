package io.github.linesql.dialect.mysql;

import io.github.linesql.core.LineSql;
import io.github.linesql.core.model.*;
import org.junit.Test;

import static org.junit.Assert.*;

public class MySqlSystemVariableTest {
    @Test
    public void systemVariablesHaveOutputColumnsWithoutPhysicalSources() {
        for (String sql : new String[]{"SELECT @@run_mode LIMIT 5000", "SELECT @@paimon_global_index_scan_stage AS stage",
                "SELECT @@global.sql_mode", "SELECT 1 + @@session.`max_execution_time` AS timeout"}) {
            LineageResult result = LineSql.parse(sql, SqlDialect.MYSQL);
            assertEquals(sql, StatementType.SELECT, result.getStatementType());
            assertTrue(sql, result.getDiagnostics().isEmpty());
            assertTrue(result.getInputTables().isEmpty());
            assertEquals(1, result.getColumnLineage().size());
            assertTrue(result.getColumnLineage().get(0).getSources().isEmpty());
        }
    }

    @Test
    public void variablesDoNotPollutePhysicalColumnLineage() {
        LineageResult result = LineSql.parse("SELECT id, @@session.sql_mode AS mode FROM ods.events WHERE id < @@max_connections", SqlDialect.MYSQL);
        assertTrue(result.getDiagnostics().isEmpty());
        assertEquals(1, result.getInputTables().size());
        assertEquals(2, result.getColumnLineage().size());
        assertEquals("id", result.getColumnLineage().get(0).getSources().get(0).getName());
        assertTrue(result.getColumnLineage().get(1).getSources().isEmpty());
        assertEquals(1, result.getColumnUsages().size());
        assertEquals("id", result.getColumnUsages().get(0).getColumn().getName());
    }

    @Test
    public void supportsSetAndRejectsMissingVariableName() {
        assertTrue(LineSql.parse("SET @@session.sql_mode = 'ANSI'", SqlDialect.MYSQL).getDiagnostics().isEmpty());
        assertTrue(LineSql.parse("SELECT @@", SqlDialect.MYSQL).getDiagnostics().stream()
                .anyMatch(d -> d.getSeverity() == DiagnosticSeverity.ERROR));
    }
}
