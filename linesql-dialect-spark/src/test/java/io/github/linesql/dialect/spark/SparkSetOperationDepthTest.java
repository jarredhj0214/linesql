package io.github.linesql.dialect.spark;

import io.github.linesql.core.LineSql;
import io.github.linesql.core.model.DiagnosticSeverity;
import io.github.linesql.core.model.LineageResult;
import io.github.linesql.core.model.SqlDialect;
import io.github.linesql.core.model.StatementType;
import org.junit.Test;

import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.Assert.*;

public class SparkSetOperationDepthTest {
    @Test(timeout = 30000)
    public void parsesLongConstantUnionWithoutOverflow() {
        StringBuilder sql = new StringBuilder("SELECT 1 AS n");
        for (int i = 2; i <= 3000; i++) {
            sql.append(" UNION ALL SELECT ").append(i).append(" AS n");
        }
        LineageResult result = LineSql.parse(sql.toString(), SqlDialect.SPARK);
        assertEquals(StatementType.SELECT, result.getStatementType());
        assertTrue(result.getInputTables().isEmpty());
        assertFalse(result.getDiagnostics().stream().anyMatch(d -> d.getSeverity() == DiagnosticSeverity.ERROR));
    }

    @Test(timeout = 30000)
    public void preservesSourcesAndOutputNamesAcrossLongUnion() {
        StringBuilder sql = new StringBuilder("SELECT id AS first_id FROM ods.source_0 WHERE id > 0");
        for (int i = 1; i < 1200; i++) {
            sql.append(" UNION ALL SELECT id AS other_id FROM ods.source_").append(i).append(" WHERE id > 0");
        }
        LineageResult result = LineSql.parse(sql.toString(), SqlDialect.SPARK);
        assertEquals(1200, result.getInputTables().size());
        assertEquals(1, result.getColumnLineage().size());
        assertEquals("first_id", result.getColumnLineage().get(0).getTarget().getName());
        Set<String> sources = result.getColumnLineage().get(0).getSources().stream()
                .map(ref -> ref.getTable().getName()).collect(Collectors.toSet());
        assertEquals(1200, sources.size());
        assertTrue(sources.contains("source_0"));
        assertTrue(sources.contains("source_1199"));
        assertEquals(1200, result.getColumnUsages().size());
        assertTrue(result.getDiagnostics().isEmpty());
    }

    @Test
    public void preservesNestedMixedSetOperationLineage() {
        LineageResult result = LineSql.parse("SELECT id AS n FROM ods.a UNION ALL "
                + "(SELECT id FROM ods.b INTERSECT SELECT id FROM ods.c) EXCEPT SELECT id FROM ods.d", SqlDialect.SPARK);
        assertEquals(4, result.getInputTables().size());
        assertEquals("n", result.getColumnLineage().get(0).getTarget().getName());
        assertEquals(4, result.getColumnLineage().get(0).getSources().size());
        assertTrue(result.getDiagnostics().isEmpty());
    }
}
