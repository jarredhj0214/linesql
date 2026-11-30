package io.github.linesql.dialect.spark;

import io.github.linesql.core.LineSql;
import io.github.linesql.core.model.*;
import org.junit.Test;
import java.util.*;
import java.util.stream.Collectors;
import static org.junit.Assert.*;

public class SparkScriptTransformTest {
    private void assertPartial(LineageResult result, String... outputs) {
        assertTrue(result.getDiagnostics().stream().noneMatch(d -> d.getSeverity() == DiagnosticSeverity.ERROR));
        assertTrue(result.getDiagnostics().stream().anyMatch(d -> "COLUMN_LINEAGE_EXTERNAL_SCRIPT".equals(d.getCode())));
        assertTrue("Script mappings cannot be inferred from position", result.getColumnLineage().isEmpty());
        assertEquals(Arrays.asList(outputs), result.getOutputColumns().stream().map(ColumnRef::getName).collect(Collectors.toList()));
    }

    @Test
    public void extractsPhysicalInputsAndDeclaredOutputsWithoutInventingEdges() {
        LineageResult result = LineSql.parse("SELECT TRANSFORM (o.id, o.amount + 1) USING 'cat' AS (out_id STRING, out_amount BIGINT) FROM ods.orders o WHERE o.active = 1", SqlDialect.SPARK);
        assertPartial(result, "out_id", "out_amount");
        assertEquals("orders", result.getInputTables().get(0).getName());
        Set<String> refs = result.getReferencedColumns().stream().map(ColumnRef::getName).collect(Collectors.toSet());
        assertTrue(refs.containsAll(Arrays.asList("id", "amount", "active")));
        assertTrue(result.getReferencedColumns().stream().allMatch(c -> c.getTable() != null && "orders".equals(c.getTable().getName())));
    }

    @Test
    public void supportsNamesOnlyDefaultSchemaAndFromFirstMapReduce() {
        assertPartial(LineSql.parse("SELECT TRANSFORM (1) USING 'cat' AS (x, y)", SqlDialect.SPARK), "x", "y");
        assertPartial(LineSql.parse("SELECT TRANSFORM (1) USING 'cat'", SqlDialect.SPARK), "key", "value");
        for (String operation : new String[]{"MAP", "REDUCE"}) {
            LineageResult result = LineSql.parse("FROM ods.orders " + operation + " id USING 'cat' AS result STRING", SqlDialect.SPARK);
            assertPartial(result, "result");
            assertEquals("id", result.getReferencedColumns().get(0).getName());
        }
    }

    @Test
    public void retainsReferencesThroughCteAndInsertWithoutFabricatingScriptOutputOwnership() {
        LineageResult result = LineSql.parse("WITH t AS (SELECT TRANSFORM(id) USING 'cat' AS (x STRING) FROM ods.orders) INSERT INTO mart.target SELECT x FROM t", SqlDialect.SPARK);
        assertPartial(result, "x");
        assertEquals("target", result.getOutputTables().get(0).getName());
        assertTrue(result.getReferencedColumns().stream().anyMatch(c -> "id".equals(c.getName()) && c.getTable() != null && "orders".equals(c.getTable().getName())));
        assertFalse(result.getReferencedColumns().stream().anyMatch(c -> "x".equals(c.getName()) && c.getTable() != null));
    }

    @Test
    public void preservesConstantDerivedInputsAndQuotedScriptContents() {
        LineageResult result = LineSql.parse("SELECT TRANSFORM (probe_id) USING 'python -c \"print(1); print(2)\"' AS (probe STRING) FROM (SELECT 1 AS probe_id) p", SqlDialect.SPARK);
        assertPartial(result, "probe");
        assertTrue(result.getInputTables().isEmpty());
    }

    @Test
    public void propagatesPartialStatusAcrossTemporaryViewAndUnion() {
        List<LineageResult> results = LineSql.parseScript("CREATE TEMPORARY VIEW v AS SELECT TRANSFORM(id) USING 'cat' AS (x STRING) FROM ods.orders; SELECT x FROM v", SqlDialect.SPARK);
        assertPartial(results.get(1), "x");
        LineageResult union = LineSql.parse("SELECT TRANSFORM(id) USING 'cat' AS (x STRING) FROM ods.orders UNION ALL SELECT id AS x FROM ods.other", SqlDialect.SPARK);
        assertPartial(union, "x");
    }
}
