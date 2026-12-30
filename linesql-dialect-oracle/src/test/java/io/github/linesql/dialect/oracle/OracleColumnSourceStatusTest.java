package io.github.linesql.dialect.oracle;

import io.github.linesql.core.LineSql;
import io.github.linesql.core.model.ColumnLineage;
import io.github.linesql.core.model.ColumnSourceStatus;
import io.github.linesql.core.model.LineageResult;
import io.github.linesql.core.model.SqlDialect;
import io.github.linesql.core.model.TableRef;
import org.junit.Test;

import java.util.Arrays;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class OracleColumnSourceStatusTest {
    private static final String JOIN = " FROM app.orders o JOIN app.tags t ON o.id = t.order_id";
    private static final String PROJECTION = "SELECT 7 AS flag, code AS missing, o.amount + code AS total, o.id AS key_id" + JOIN;
    private static final String CTE = "WITH stage(marker, unresolved_value, amount, source_id) AS (" + PROJECTION + ") ";

    @Test
    public void resolvesPatternVariablesInMatchRecognizeMeasures() {
        String pattern = " MATCH_RECOGNIZE (PARTITION BY user_id ORDER BY event_time "
                + "MEASURES FIRST(A.id) AS first_id, LAST(B.id) AS last_id "
                + "PATTERN (A B) DEFINE A AS A.kind = 'first', B AS B.kind = 'last') m";
        String[] inputs = {
            "SELECT m.first_id, m.last_id FROM app.events" + pattern,
            "SELECT m.first_id, m.last_id FROM app.users u JOIN app.events" + pattern + " ON u.id = m.first_id"
        };
        for (String sql : inputs) {
            LineageResult result = LineSql.parse(sql, SqlDialect.ORACLE);
            assertEquals(Arrays.asList("first_id", "last_id"), result.getColumnLineage().stream()
                    .map(output -> output.getTarget().getName()).collect(Collectors.toList()));
            for (ColumnLineage output : result.getColumnLineage()) {
                assertEquals(ColumnSourceStatus.RESOLVED, output.getSourceStatus());
                assertEquals("id", output.getSources().get(0).getName());
                assertEquals(new TableRef(null, "app", "events"), output.getSources().get(0).getTable());
            }
        }
    }

    @Test
    public void preservesIncompleteAndSourceFreeMatchRecognizeMeasuresThroughACte() {
        String sql = "WITH input_rows AS (SELECT id, kind, event_time FROM app.orders) "
                + "SELECT m.total, m.marker FROM input_rows "
                + "MATCH_RECOGNIZE (ORDER BY event_time "
                + "MEASURES FIRST(A.id) + LAST(B.missing) AS total, 7 AS marker "
                + "PATTERN (A B) DEFINE A AS A.kind = 'first', B AS B.kind = 'last') m";
        LineageResult result = parse(sql);
        assertColumn(result, "total", ColumnSourceStatus.PARTIAL, "id");
        assertColumn(result, "marker", ColumnSourceStatus.SOURCE_FREE);
    }

    @Test
    public void distinguishesSourceFreeUnresolvedPartialAndResolvedOutputs() {
        LineageResult result = parse(PROJECTION);
        assertColumn(result, "flag", ColumnSourceStatus.SOURCE_FREE);
        assertColumn(result, "missing", ColumnSourceStatus.UNRESOLVED);
        assertColumn(result, "total", ColumnSourceStatus.PARTIAL, "amount");
        assertColumn(result, "key_id", ColumnSourceStatus.RESOLVED, "id");
        assertFalse(result.getColumnLineage().stream().anyMatch(column -> "missing".equals(column.getTarget().getName())));
        assertTrue(hasPartialDiagnostic(result, "missing"));
        assertTrue(hasPartialDiagnostic(result, "total"));
    }

    @Test
    public void carriesSourceStatusThroughCteAliasesAndWritePositions() {
        LineageResult selected = parse(CTE + "SELECT marker, source_id FROM stage");
        assertColumn(selected, "marker", ColumnSourceStatus.SOURCE_FREE);
        assertColumn(selected, "source_id", ColumnSourceStatus.RESOLVED, "id");
        assertFalse(selected.getDiagnostics().stream().anyMatch(d -> "COLUMN_LINEAGE_PARTIAL".equals(d.getCode())));

        String insert = "INSERT INTO app.summary (write_flag, write_missing, write_total, write_id) ";
        LineageResult written = parse(insert + CTE + "SELECT marker, unresolved_value, amount, source_id FROM stage");
        assertColumn(written, "write_flag", ColumnSourceStatus.SOURCE_FREE);
        assertColumn(written, "write_missing", ColumnSourceStatus.UNRESOLVED);
        ColumnLineage total = assertColumn(written, "write_total", ColumnSourceStatus.PARTIAL, "amount");
        assertEquals(new TableRef(null, "app", "summary"), total.getTarget().getTable());
        assertColumn(written, "write_id", ColumnSourceStatus.RESOLVED, "id");
        assertTrue(hasPartialDiagnostic(written, "write_missing"));
    }

    @Test
    public void keepsScalarSubqueryStatusWhenSourcesAreMissing() {
        LineageResult result = parse("SELECT (SELECT code" + JOIN + ") AS missing, "
                + "(SELECT o.amount + code" + JOIN + ") AS total, (SELECT 7 FROM dual) AS flag FROM dual");
        assertColumn(result, "missing", ColumnSourceStatus.UNRESOLVED);
        assertColumn(result, "total", ColumnSourceStatus.PARTIAL, "amount");
        assertColumn(result, "flag", ColumnSourceStatus.SOURCE_FREE);
        assertTrue(hasPartialDiagnostic(result, "missing"));
    }

    @Test
    public void keepsKnownSourcesWhenOneSetOperandCannotResolveAColumn() {
        LineageResult result = parse("SELECT code AS total, 7 AS flag" + JOIN
                + " UNION ALL SELECT o.amount, 8 FROM app.orders o");
        assertColumn(result, "total", ColumnSourceStatus.PARTIAL, "amount");
        assertColumn(result, "flag", ColumnSourceStatus.SOURCE_FREE);
        assertTrue(hasPartialDiagnostic(result, "total"));
    }


    private static LineageResult parse(String sql) {
        return LineSql.parse(sql, SqlDialect.ORACLE);
    }

    private static boolean hasPartialDiagnostic(LineageResult result, String output) {
        return result.getDiagnostics().stream().anyMatch(diagnostic ->
                "COLUMN_LINEAGE_PARTIAL".equals(diagnostic.getCode()) && diagnostic.getMessage().contains(output));
    }

    private static ColumnLineage assertColumn(LineageResult result, String name, ColumnSourceStatus status, String... sources) {
        ColumnLineage column = Stream.concat(result.getColumnLineage().stream(), result.getUnresolvedColumns().stream())
                .filter(output -> name.equals(output.getTarget().getName())).findFirst()
                .orElseThrow(() -> new AssertionError("Missing output " + name + " " + result.getDiagnostics()));
        assertEquals(name, status, column.getSourceStatus());
        assertEquals(name, Arrays.asList(sources), column.getSources().stream().map(source -> {
            assertEquals(new TableRef(null, "app", "orders"), source.getTable());
            return source.getName();
        }).collect(Collectors.toList()));
        return column;
    }
}
