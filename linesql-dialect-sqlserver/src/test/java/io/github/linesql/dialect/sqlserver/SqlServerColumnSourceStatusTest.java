package io.github.linesql.dialect.sqlserver;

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

public class SqlServerColumnSourceStatusTest {
    private static final String JOIN = " FROM app.orders o JOIN app.tags t ON o.id = t.order_id";
    private static final String PROJECTION = "SELECT 7 AS flag, code AS missing, o.amount + code AS total, o.id AS key_id" + JOIN;
    private static final String CTE = "WITH stage(marker, unresolved_value, amount, source_id) AS (" + PROJECTION + ") ";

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
        LineageResult written = parse(CTE + insert + "SELECT marker, unresolved_value, amount, source_id FROM stage");
        assertColumn(written, "write_flag", ColumnSourceStatus.SOURCE_FREE);
        assertColumn(written, "write_missing", ColumnSourceStatus.UNRESOLVED);
        ColumnLineage total = assertColumn(written, "write_total", ColumnSourceStatus.PARTIAL, "amount");
        assertEquals(new TableRef(null, "app", "summary"), total.getTarget().getTable());
        assertColumn(written, "write_id", ColumnSourceStatus.RESOLVED, "id");
        assertTrue(hasPartialDiagnostic(written, "write_missing"));
    }

    @Test
    public void fullTextRankUsesSearchedColumnsAndKeyNeedsIndexMetadata() {
        String sql = "WITH ranked AS (SELECT hits.rank AS score, hits.[key] AS index_key "
                + "FROM CONTAINSTABLE(app.orders, (title, body), 'lineage') AS hits) "
                + "SELECT score, index_key FROM ranked";
        LineageResult result = parse(sql);
        assertColumn(result, "score", ColumnSourceStatus.RESOLVED, "title", "body");
        assertColumn(result, "index_key", ColumnSourceStatus.UNRESOLVED);
        assertTrue(hasPartialDiagnostic(result, "index_key"));

        LineageResult all = parse("SELECT hits.rank FROM FREETEXTTABLE(app.orders, *, 'lineage') AS hits");
        assertColumn(all, "rank", ColumnSourceStatus.UNRESOLVED, "*");
    }

    @Test
    public void keepsScalarSubqueryStatusWhenSourcesAreMissing() {
        LineageResult result = parse("SELECT (SELECT code" + JOIN + ") AS missing, "
                + "(SELECT o.amount + code" + JOIN + ") AS total, (SELECT 7) AS flag");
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
        return LineSql.parse(sql, SqlDialect.SQLSERVER);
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
