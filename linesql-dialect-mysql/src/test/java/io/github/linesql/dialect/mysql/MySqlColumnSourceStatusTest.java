package io.github.linesql.dialect.mysql;

import io.github.linesql.core.model.ColumnLineage;
import io.github.linesql.core.model.ColumnSourceStatus;
import io.github.linesql.core.model.LineageResult;
import io.github.linesql.core.model.ParseContext;
import io.github.linesql.core.model.ParseOptions;
import io.github.linesql.core.model.TableRef;
import org.junit.Test;

import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class MySqlColumnSourceStatusTest {
    private static final String PROJECTION = "SELECT 1 AS flag, code AS missing, o.amount + code AS total, "
            + "o.id AS order_key FROM app.orders o JOIN app.tags t ON o.id = t.order_id";
    private static final String CTE = "WITH stage(marker, unknown_col, total_amount, id) AS (" + PROJECTION + ") ";

    @Test
    public void distinguishesSourceFreeUnresolvedAndPartialProjections() {
        LineageResult result = parse(PROJECTION);
        assertColumn(result, "flag", ColumnSourceStatus.SOURCE_FREE);
        assertColumn(result, "missing", ColumnSourceStatus.UNRESOLVED);
        assertColumn(result, "total", ColumnSourceStatus.PARTIAL, "amount");
        assertColumn(result, "order_key", ColumnSourceStatus.RESOLVED, "id");
        assertFalse(result.getColumnLineage().stream().anyMatch(column -> "missing".equals(column.getTarget().getName())));
        assertTrue(hasPartialDiagnostic(result));
        assertTrue(result.getDiagnostics().stream().anyMatch(diagnostic ->
                "COLUMN_LINEAGE_PARTIAL".equals(diagnostic.getCode())
                        && diagnostic.getMessage().contains("missing") && diagnostic.getMessage().contains("total")));
    }

    @Test
    public void retainsUnnamedAggregatesAndSourceFreeProjectionsInReads() {
        LineageResult result = parse("SELECT COUNT(*), GROUP_CONCAT(o.label), 7 FROM app.orders o");
        assertColumn(result, "COUNT(*)", ColumnSourceStatus.SOURCE_FREE);
        assertColumn(result, "GROUP_CONCAT(o.label)", ColumnSourceStatus.RESOLVED, "label");
        assertColumn(result, "7", ColumnSourceStatus.SOURCE_FREE);
        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
    }

    @Test
    public void preservesMissingSourcesInAnUnnamedReadAggregate() {
        LineageResult result = parse("SELECT SUM(amount) FROM app.orders o JOIN app.payments p ON o.id = p.order_id");
        assertColumn(result, "SUM(amount)", ColumnSourceStatus.UNRESOLVED);
        assertTrue(hasPartialDiagnostic(result));
    }

    @Test
    public void forwardsKnownWildcardColumnsAlongsideOtherDerivedOutputs() {
        String sql = "WITH base AS (SELECT o.arrival_time AS arrived, o.id FROM app.orders o), "
                + "marked AS (SELECT base.*, CASE WHEN arrived IS NULL THEN 0 ELSE 1 END AS flag FROM base) "
                + "SELECT arrived, flag FROM marked";
        LineageResult result = parse(sql);
        assertColumn(result, "arrived", ColumnSourceStatus.RESOLVED, "arrival_time");
        assertColumn(result, "flag", ColumnSourceStatus.RESOLVED, "arrival_time");
        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
    }

    @Test
    public void mapsExplicitDerivedNamesAcrossMixedWildcardPositions() {
        String sql = "WITH base AS (SELECT o.arrival_time AS arrived, o.id FROM app.orders o), "
                + "marked(marker, event_time, order_id, label) AS (SELECT 7 AS version, base.*, 9 AS code FROM base) "
                + "SELECT marker, event_time, order_id, label FROM marked";
        LineageResult result = parse(sql);
        assertColumn(result, "marker", ColumnSourceStatus.SOURCE_FREE);
        assertColumn(result, "event_time", ColumnSourceStatus.RESOLVED, "arrival_time");
        assertColumn(result, "order_id", ColumnSourceStatus.RESOLVED, "id");
        assertColumn(result, "label", ColumnSourceStatus.SOURCE_FREE);
        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
    }

    @Test
    public void preservesSourcesThroughDerivedAliasesAndInsertPositions() {
        LineageResult derived = parse("SELECT d.flag, d.missing, d.total, d.order_key FROM (" + PROJECTION + ") d");
        assertColumn(derived, "flag", ColumnSourceStatus.SOURCE_FREE);
        assertColumn(derived, "missing", ColumnSourceStatus.UNRESOLVED);
        assertColumn(derived, "total", ColumnSourceStatus.PARTIAL, "amount");
        assertColumn(derived, "order_key", ColumnSourceStatus.RESOLVED, "id");

        LineageResult selected = parse(CTE + "SELECT marker, id FROM stage");
        assertColumn(selected, "marker", ColumnSourceStatus.SOURCE_FREE);
        assertColumn(selected, "id", ColumnSourceStatus.RESOLVED, "id");
        assertFalse(hasPartialDiagnostic(selected));

        for (String projection : Arrays.asList("marker, unknown_col, total_amount, id", "*")) {
            LineageResult insert = parse("INSERT INTO app.summary (write_flag, write_missing, write_total, write_id) "
                    + CTE + "SELECT " + projection + " FROM stage");
            assertColumn(insert, "write_flag", ColumnSourceStatus.SOURCE_FREE);
            assertColumn(insert, "write_missing", ColumnSourceStatus.UNRESOLVED);
            ColumnLineage total = assertColumn(insert, "write_total", ColumnSourceStatus.PARTIAL, "amount");
            assertEquals(new TableRef(null, "app", "summary"), total.getTarget().getTable());
            assertColumn(insert, "write_id", ColumnSourceStatus.RESOLVED, "id");
            assertTrue(hasPartialDiagnostic(insert));
        }
    }

    @Test
    public void keepsTheLegacySelectStarShapeAndReportsKnownAndMissingSources() {
        LineageResult result = parse(CTE + "SELECT * FROM stage");
        assertEquals(1, result.getColumnLineage().size());
        assertColumn(result, "*", ColumnSourceStatus.PARTIAL, "amount", "id");
        assertTrue(hasPartialDiagnostic(result));

        LineageResult constant = parse("WITH stage AS (SELECT 1 AS flag FROM app.orders) SELECT * FROM stage");
        assertColumn(constant, "*", ColumnSourceStatus.SOURCE_FREE);
        assertFalse(hasPartialDiagnostic(constant));
    }

    @Test
    public void classifiesANamedConstantInAnExplicitWriteSlot() {
        LineageResult result = parse("INSERT INTO app.summary (marker, id) SELECT 7 AS flag, o.id FROM app.orders o");
        assertColumn(result, "marker", ColumnSourceStatus.SOURCE_FREE);
        assertColumn(result, "id", ColumnSourceStatus.RESOLVED, "id");
        assertFalse(hasPartialDiagnostic(result));
    }

    @Test
    public void classifiesAnUnnamedConstantInAnExplicitWriteSlot() {
        LineageResult result = parse("INSERT INTO app.summary (marker, id) SELECT 7, o.id FROM app.orders o");
        assertColumn(result, "marker", ColumnSourceStatus.SOURCE_FREE);
        assertColumn(result, "id", ColumnSourceStatus.RESOLVED, "id");
        assertFalse(hasPartialDiagnostic(result));
    }

    @Test
    public void preservesTheUnresolvedSourceOfAnUnnamedScalarSubqueryInAWriteSlot() {
        LineageResult result = parse("INSERT INTO app.summary (marker, id) "
                + "SELECT (SELECT absent FROM app.tags t JOIN app.labels l ON t.id = l.id), o.id FROM app.orders o");
        assertColumn(result, "marker", ColumnSourceStatus.UNRESOLVED);
        assertColumn(result, "id", ColumnSourceStatus.RESOLVED, "id");
        assertTrue(hasPartialDiagnostic(result));
    }

    @Test
    public void mergesKnownSourcesWithAnUnresolvedSetBranchByPosition() {
        LineageResult result = parse("SELECT code AS total, 1 AS marker FROM app.orders o "
                + "JOIN app.tags t ON o.id = t.order_id UNION ALL SELECT o.amount, 2 FROM app.orders o");
        assertColumn(result, "total", ColumnSourceStatus.PARTIAL, "amount");
        assertColumn(result, "marker", ColumnSourceStatus.SOURCE_FREE);
        assertTrue(hasPartialDiagnostic(result));
    }

    private static LineageResult parse(String sql) {
        return new MySqlDialectParser().parse(sql, ParseOptions.defaults(), new ParseContext());
    }

    private static boolean hasPartialDiagnostic(LineageResult result) {
        return result.getDiagnostics().stream().anyMatch(diagnostic -> "COLUMN_LINEAGE_PARTIAL".equals(diagnostic.getCode()));
    }

    private static ColumnLineage assertColumn(LineageResult result, String name, ColumnSourceStatus status,
                                              String... sources) {
        ColumnLineage column = Stream.concat(result.getColumnLineage().stream(), result.getUnresolvedColumns().stream())
                .filter(output -> name.equals(output.getTarget().getName())).findFirst()
                .orElseThrow(() -> new AssertionError("Missing output " + name + " " + result.getDiagnostics()));
        assertEquals(name, status, column.getSourceStatus());
        assertEquals(name, Arrays.asList(sources), column.getSources().stream()
                .map(source -> source.getName()).collect(Collectors.toList()));
        List<TableRef> tables = column.getSources().stream().map(source -> source.getTable()).distinct()
                .collect(Collectors.toList());
        if (sources.length > 0) {
            assertEquals(name, Arrays.asList(new TableRef(null, "app", "orders")), tables);
        }
        return column;
    }
}
