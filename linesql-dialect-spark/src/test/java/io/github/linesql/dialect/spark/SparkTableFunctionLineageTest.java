package io.github.linesql.dialect.spark;

import io.github.linesql.core.LineSql;
import io.github.linesql.core.model.*;
import org.junit.Test;
import static org.junit.Assert.*;

public class SparkTableFunctionLineageTest {
    @Test
    public void preservesConstantLateralViewOutputColumns() {
        for (String selected : new String[]{"group_name", "item.group_name"}) {
            LineageResult result = LineSql.parse("SELECT " + selected + " LATERAL VIEW explode(split('A,B', ',')) item AS group_name", SqlDialect.SPARK);
            assertTrue(result.getDiagnostics().isEmpty());
            assertTrue(result.getInputTables().isEmpty());
            assertEquals(1, result.getColumnLineage().size());
            assertEquals("group_name", result.getColumnLineage().get(0).getTarget().getName());
            assertTrue(result.getColumnLineage().get(0).getSources().isEmpty());
        }
    }

    @Test
    public void usesDeclaredOutputSchemaForConstantTableFunctions() {
        for (String selected : new String[]{"x", "t.x", "*"}) {
            LineageResult result = LineSql.parse("SELECT " + selected + " FROM TABLE(generate_series(1, 10)) AS t(x)", SqlDialect.SPARK);
            assertTrue(result.getDiagnostics().isEmpty());
            assertTrue(result.getInputTables().isEmpty());
            assertEquals(1, result.getColumnLineage().size());
            assertEquals("x", result.getColumnLineage().get(0).getTarget().getName());
            assertTrue(result.getColumnLineage().get(0).getSources().isEmpty());
        }
    }

    @Test
    public void retainsPhysicalDependenciesAndDoesNotInventMissingSources() {
        LineageResult result = LineSql.parse("SELECT item.name FROM ods.events e LATERAL VIEW explode(e.names) item AS name", SqlDialect.SPARK);
        assertTrue(result.getDiagnostics().isEmpty());
        assertEquals("events", result.getColumnLineage().get(0).getSources().get(0).getTable().getName());
        assertEquals("names", result.getColumnLineage().get(0).getSources().get(0).getName());
        LineageResult unresolved = LineSql.parse("SELECT name LATERAL VIEW explode(missing_column) item AS name", SqlDialect.SPARK);
        assertTrue(unresolved.getColumnLineage().isEmpty());
        assertFalse(unresolved.getDiagnostics().isEmpty());
    }
}
