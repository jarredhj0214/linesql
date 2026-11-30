package io.github.linesql.dialect.starrocks;

import io.github.linesql.core.LineSql;
import io.github.linesql.core.model.*;
import org.junit.Test;

import static org.junit.Assert.*;

public class StarRocksSystemVariableTest {
    @Test
    public void parsesPlainAndScopedSystemVariables() {
        for (String sql : new String[]{"SELECT @@run_mode LIMIT 5000", "SELECT @@paimon_global_index_scan_stage AS stage",
                "SELECT @@enable_auto_tablet_distribution AS v", "SELECT @@session.`query_timeout`"}) {
            LineageResult result = LineSql.parse(sql, SqlDialect.STARROCKS);
            assertEquals(StatementType.SELECT, result.getStatementType());
            assertTrue(sql, result.getDiagnostics().isEmpty());
            assertTrue(result.getInputTables().isEmpty());
            assertEquals(1, result.getColumnLineage().size());
            assertTrue(result.getColumnLineage().get(0).getSources().isEmpty());
        }
    }

    @Test
    public void separatesVariablesFromPhysicalColumns() {
        LineageResult result = LineSql.parse("SELECT id, @@query_timeout AS timeout FROM ods.events WHERE id < @@query_timeout", SqlDialect.STARROCKS);
        assertTrue(result.getDiagnostics().isEmpty());
        assertEquals(1, result.getInputTables().size());
        assertEquals(2, result.getColumnLineage().size());
        assertTrue(result.getColumnLineage().get(1).getSources().isEmpty());
        assertEquals("id", result.getColumnUsages().get(0).getColumn().getName());
        assertTrue(LineSql.parse("SET @@session.query_timeout = 10", SqlDialect.STARROCKS).getDiagnostics().isEmpty());
        assertTrue(LineSql.parse("SELECT @@", SqlDialect.STARROCKS).getDiagnostics().stream()
                .anyMatch(d -> d.getSeverity() == DiagnosticSeverity.ERROR));
    }
}
