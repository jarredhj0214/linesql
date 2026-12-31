package io.github.linesql.dialect.flink;

import io.github.linesql.core.model.ColumnLineage;
import io.github.linesql.core.model.ColumnSourceStatus;
import io.github.linesql.core.model.LineageResult;
import io.github.linesql.core.model.ParseContext;
import io.github.linesql.core.model.ParseOptions;
import io.github.linesql.core.model.TableRef;
import org.junit.Test;

import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class FlinkColumnSourceStatusTest {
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
            LineageResult insert = parse(CTE + "INSERT INTO app.summary (write_flag, write_missing, write_total, write_id) "
                    + "SELECT " + projection + " FROM stage");
            assertColumn(insert, "write_flag", ColumnSourceStatus.SOURCE_FREE);
            assertColumn(insert, "write_missing", ColumnSourceStatus.UNRESOLVED);
            ColumnLineage total = assertColumn(insert, "write_total", ColumnSourceStatus.PARTIAL, "amount");
            assertEquals(new TableRef(null, "app", "summary"), total.getTarget().getTable());
            assertColumn(insert, "write_id", ColumnSourceStatus.RESOLVED, "id");
            assertTrue(hasPartialDiagnostic(insert));
        }
    }

    @Test
    public void classifiesANamedConstantInAnExplicitWriteSlot() {
        LineageResult result = parse("INSERT INTO app.summary (marker, id) SELECT 7 AS flag, o.id FROM app.orders o");
        assertColumn(result, "marker", ColumnSourceStatus.SOURCE_FREE);
        assertColumn(result, "id", ColumnSourceStatus.RESOLVED, "id");
        assertFalse(hasPartialDiagnostic(result));
    }

    @Test
    public void mergesKnownSourcesWithAnUnresolvedSetBranchByPosition() {
        LineageResult result = parse("SELECT code AS total, 1 AS marker FROM app.orders o "
                + "JOIN app.tags t ON o.id = t.order_id UNION ALL SELECT o.amount, 2 FROM app.orders o");
        assertColumn(result, "total", ColumnSourceStatus.PARTIAL, "amount");
        assertColumn(result, "marker", ColumnSourceStatus.SOURCE_FREE);
        assertTrue(hasPartialDiagnostic(result));
    }

    @Test
    public void disambiguatesMixedJoinColumnsWithCompleteInputSchemas() {
        String sql = CTE + "SELECT marker, unknown_col, total_amount, lookup_id, missing "
                + "FROM stage CROSS JOIN app.lookups";
        ParseContext context = new ParseContext();
        context.getTableColumns().put("app.lookups", new LinkedHashSet<>(Arrays.asList("lookup_id")));
        LineageResult result = new FlinkDialectParser().parse(sql, ParseOptions.defaults(), context);
        assertColumn(result, "marker", ColumnSourceStatus.SOURCE_FREE);
        assertColumn(result, "unknown_col", ColumnSourceStatus.UNRESOLVED);
        assertColumn(result, "total_amount", ColumnSourceStatus.PARTIAL, "amount");
        ColumnLineage lookup = result.getColumnLineage().stream()
                .filter(column -> "lookup_id".equals(column.getTarget().getName())).findFirst()
                .orElseThrow(() -> new AssertionError("Missing resolved lookup_id"));
        assertEquals(ColumnSourceStatus.RESOLVED, lookup.getSourceStatus());
        assertEquals(new TableRef(null, "app", "lookups"), lookup.getSources().get(0).getTable());
        assertColumn(result, "missing", ColumnSourceStatus.UNRESOLVED);

        context.getTableColumns().get("app.lookups").add("marker");
        assertColumn(new FlinkDialectParser().parse(sql, ParseOptions.defaults(), context),
                "marker", ColumnSourceStatus.UNRESOLVED);

        context.getTableColumns().clear();
        assertColumn(new FlinkDialectParser().parse(sql, ParseOptions.defaults(), context),
                "marker", ColumnSourceStatus.UNRESOLVED);
    }

    @Test
    public void timestampUnitsDoNotBecomeColumnSources() {
        LineageResult result = parse("SELECT TIMESTAMPDIFF(MINUTE, o.started_at, o.finished_at) AS elapsed, "
                + "TIMESTAMPADD(hour, o.duration, o.started_at) AS expires_at, "
                + "TIMESTAMPDIFF(DAY, TIMESTAMP '2024-01-01 00:00:00', "
                + "TIMESTAMP '2024-01-02 00:00:00') AS constant_delta, "
                + "SUM(MINUTE) AS recorded_minutes, TIMESTAMPADD(SQL_TSI_MINUTE, o.minute, o.started_at) AS adjusted, "
                + "TIMESTAMPDIFF(MICROSECOND, o.started_at, o.finished_at) AS elapsed_micros "
                + "FROM app.orders o");
        assertColumn(result, "elapsed", ColumnSourceStatus.RESOLVED, "started_at", "finished_at");
        assertColumn(result, "expires_at", ColumnSourceStatus.RESOLVED, "duration", "started_at");
        assertColumn(result, "constant_delta", ColumnSourceStatus.SOURCE_FREE);
        assertColumn(result, "recorded_minutes", ColumnSourceStatus.RESOLVED, "MINUTE");
        assertColumn(result, "adjusted", ColumnSourceStatus.RESOLVED, "minute", "started_at");
        assertColumn(result, "elapsed_micros", ColumnSourceStatus.RESOLVED, "started_at", "finished_at");
    }

    private static LineageResult parse(String sql) {
        return new FlinkDialectParser().parse(sql, ParseOptions.defaults(), new ParseContext());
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
