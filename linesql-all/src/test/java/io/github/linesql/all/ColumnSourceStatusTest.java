package io.github.linesql.all;

import io.github.linesql.core.LineSql;
import io.github.linesql.core.model.ColumnLineage;
import io.github.linesql.core.model.ColumnRef;
import io.github.linesql.core.model.ColumnSourceStatus;
import io.github.linesql.core.model.DiagnosticSeverity;
import io.github.linesql.core.model.LineageResult;
import io.github.linesql.core.model.SqlDialect;
import io.github.linesql.core.model.TableRef;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class ColumnSourceStatusTest {
    private static final List<SqlDialect> DIALECTS = Arrays.asList(SqlDialect.SPARK, SqlDialect.STARROCKS);
    private static final String PROJECTION = "SELECT 1 AS flag, code AS missing, o.amount + code AS total, "
            + "o.id AS order_key FROM app.orders o JOIN app.tags t ON o.id = t.order_id";
    private static final String CTE = "WITH stage AS (" + PROJECTION + ") ";

    @Test
    public void distinguishesUnresolvedOutputsWithoutFabricatingSourceEdges() {
        for (SqlDialect dialect : DIALECTS) {
            LineageResult result = LineSql.parse(PROJECTION, dialect);
            assertColumn(result.getColumnLineage(), "flag", ColumnSourceStatus.SOURCE_FREE);
            assertColumn(result.getColumnLineage(), "order_key", ColumnSourceStatus.RESOLVED, "id");
            assertColumn(result.getColumnLineage(), "total", ColumnSourceStatus.PARTIAL, "amount");
            assertColumn(result.getUnresolvedColumns(), "missing", ColumnSourceStatus.UNRESOLVED);
            assertFalse(result.getColumnLineage().stream().anyMatch(c -> "missing".equals(c.getTarget().getName())));
            assertPartialDiagnostic(result);
        }
    }

    @Test
    public void carriesSourceStatesAndKnownEdgesAcrossCteAndInsertPositions() {
        for (SqlDialect dialect : DIALECTS) {
            LineageResult forwarded = LineSql.parse(CTE + "SELECT * FROM stage", dialect);
            assertColumn(forwarded.getColumnLineage(), "flag", ColumnSourceStatus.SOURCE_FREE);
            assertColumn(forwarded.getColumnLineage(), "missing", ColumnSourceStatus.UNRESOLVED);
            assertColumn(forwarded.getColumnLineage(), "total", ColumnSourceStatus.PARTIAL, "amount");
            assertColumn(forwarded.getColumnLineage(), "order_key", ColumnSourceStatus.RESOLVED, "id");
            assertPartialDiagnostic(forwarded);

            LineageResult subset = LineSql.parse(CTE + "SELECT flag, order_key FROM stage", dialect);
            assertTrue(subset.getDiagnostics().toString(), subset.getDiagnostics().isEmpty());
            assertColumn(subset.getColumnLineage(), "flag", ColumnSourceStatus.SOURCE_FREE);
            assertColumn(subset.getColumnLineage(), "order_key", ColumnSourceStatus.RESOLVED, "id");

            for (String projection : Arrays.asList("flag, missing, total, order_key", "*")) {
                LineageResult insert = LineSql.parse("INSERT INTO app.summary (marker, unknown_col, total_amount, id) "
                        + CTE + "SELECT " + projection + " FROM stage", dialect);
                assertColumn(insert.getColumnLineage(), "marker", ColumnSourceStatus.SOURCE_FREE);
                assertColumn(insert.getColumnLineage(), "unknown_col", ColumnSourceStatus.UNRESOLVED);
                assertColumn(insert.getColumnLineage(), "total_amount", ColumnSourceStatus.PARTIAL, "amount");
                assertColumn(insert.getColumnLineage(), "id", ColumnSourceStatus.RESOLVED, "id");
                assertEquals(new TableRef(null, "app", "summary"), insert.getColumnLineage().get(2).getTarget().getTable());
                assertPartialDiagnostic(insert);
            }
        }
    }

    @Test
    public void appliesCteStarExclusionsBeforeBindingWritePositions() {
        for (SqlDialect dialect : DIALECTS) {
            String exclusion = dialect == SqlDialect.SPARK ? "EXCEPT" : "EXCLUDE";
            String sql = "INSERT INTO app.summary (unknown_col, total_amount, id, audit_marker) "
                    + CTE + "SELECT stage.* " + exclusion + " (flag), 7 AS audit FROM stage";
            LineageResult result = LineSql.parse(sql, dialect);
            assertEquals(dialect.name(), 4, result.getColumnLineage().size());
            assertColumn(result.getColumnLineage(), "unknown_col", ColumnSourceStatus.UNRESOLVED);
            assertColumn(result.getColumnLineage(), "total_amount", ColumnSourceStatus.PARTIAL, "amount");
            assertColumn(result.getColumnLineage(), "id", ColumnSourceStatus.RESOLVED, "id");
            assertColumn(result.getColumnLineage(), "audit_marker", ColumnSourceStatus.SOURCE_FREE);
            assertPartialDiagnostic(result);
        }
    }

    @Test
    public void doesNotBindTrailingConstantAcrossUnknownCteStarWidth() {
        String sql = "INSERT INTO app.summary (prefix, left_amount, right_amount, audit_marker) "
                + "WITH stage AS (SELECT o.* FROM app.orders o) "
                + "SELECT 1 AS first_value, stage.*, 7 AS audit FROM stage";
        for (SqlDialect dialect : DIALECTS) {
            LineageResult result = LineSql.parse(sql, dialect);
            assertColumn(result.getColumnLineage(), "prefix", ColumnSourceStatus.SOURCE_FREE);
            List<ColumnLineage> outputs = new ArrayList<>(result.getColumnLineage());
            outputs.addAll(result.getUnresolvedColumns());
            assertColumn(outputs, "left_amount", ColumnSourceStatus.UNRESOLVED);
            assertColumn(outputs, "right_amount", ColumnSourceStatus.UNRESOLVED);
            assertColumn(outputs, "audit_marker", ColumnSourceStatus.UNRESOLVED);
            assertFalse(outputs.stream().anyMatch(column -> "audit".equals(column.getTarget().getName())));
            assertPartialDiagnostic(result);
        }
    }

    @Test
    public void alignsMissingSetBranchPositionsBeforeCombiningSourceStatus() {
        String sql = "SELECT code AS total, 1 AS marker FROM app.orders o JOIN app.tags t ON o.id = t.order_id "
                + "UNION ALL SELECT o.amount, 2 FROM app.orders o";
        for (SqlDialect dialect : DIALECTS) {
            LineageResult result = LineSql.parse(sql, dialect);
            assertColumn(result.getColumnLineage(), "total", ColumnSourceStatus.PARTIAL, "amount");
            assertColumn(result.getColumnLineage(), "marker", ColumnSourceStatus.SOURCE_FREE);
            assertPartialDiagnostic(result);
        }
    }

    private static void assertColumn(List<ColumnLineage> columns, String name, ColumnSourceStatus status,
                                     String... sources) {
        ColumnLineage column = columns.stream().filter(c -> name.equals(c.getTarget().getName()))
                .findFirst().orElseThrow(() -> new AssertionError("Missing output " + name));
        assertEquals(name, status, column.getSourceStatus());
        assertEquals(name, Arrays.asList(sources), column.getSources().stream().map(ColumnRef::getName)
                .collect(Collectors.toList()));
        if (sources.length > 0) {
            assertEquals(Collections.singletonList(new TableRef(null, "app", "orders")),
                    column.getSources().stream().map(ColumnRef::getTable).distinct().collect(Collectors.toList()));
        }
    }

    private static void assertPartialDiagnostic(LineageResult result) {
        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().stream()
                .anyMatch(d -> "COLUMN_LINEAGE_PARTIAL".equals(d.getCode())));
        assertFalse(result.getDiagnostics().stream().anyMatch(d -> d.getSeverity() == DiagnosticSeverity.ERROR));
    }
}
