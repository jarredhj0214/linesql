package io.github.linesql.all;

import io.github.linesql.core.LineSql;
import io.github.linesql.core.model.ColumnLineage;
import io.github.linesql.core.model.ColumnRef;
import io.github.linesql.core.model.ColumnSourceStatus;
import io.github.linesql.core.model.LineageResult;
import io.github.linesql.core.model.SqlDialect;
import io.github.linesql.core.model.TableRef;
import org.junit.Test;

import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class ScalarSubquerySourceStatusTest {
    private static final List<SqlDialect> DIALECTS = Arrays.asList(SqlDialect.HIVE, SqlDialect.FLINK, SqlDialect.MYSQL);
    private static final String JOIN = " FROM app.orders o JOIN app.tags t ON o.id = t.order_id";
    private static final String UNRESOLVED_SCALAR = "(SELECT code" + JOIN + ")";
    private static final ColumnRef AMOUNT = new ColumnRef(new TableRef(null, "app", "orders"), "amount");

    @Test
    public void distinguishesAnUnresolvedScalarFromAConstantAndAResolvedScalar() {
        for (SqlDialect dialect : DIALECTS) {
            LineageResult result = LineSql.parse("SELECT " + UNRESOLVED_SCALAR + " AS missing, "
                    + "(SELECT 7) AS marker, (SELECT o.amount FROM app.orders o) AS known", dialect);
            assertColumn(dialect, result, "missing", ColumnSourceStatus.UNRESOLVED);
            assertColumn(dialect, result, "marker", ColumnSourceStatus.SOURCE_FREE);
            assertColumn(dialect, result, "known", ColumnSourceStatus.RESOLVED, AMOUNT);
            assertEquals(dialect.name(), 3, result.getColumnLineage().size() + result.getUnresolvedColumns().size());
            assertTrue(dialect.name(), hasPartialDiagnostic(result, "missing"));
        }
    }

    @Test
    public void keepsKnownEdgesAlongsideUnresolvedScalarDependencies() {
        for (SqlDialect dialect : DIALECTS) {
            LineageResult result = LineSql.parse("SELECT (SELECT o.amount + code" + JOIN + ") AS from_inner, "
                    + "base.amount + " + UNRESOLVED_SCALAR + " AS from_outer FROM app.orders base", dialect);
            assertColumn(dialect, result, "from_inner", ColumnSourceStatus.PARTIAL, AMOUNT);
            assertColumn(dialect, result, "from_outer", ColumnSourceStatus.PARTIAL, AMOUNT);
            assertTrue(dialect.name(), hasPartialDiagnostic(result, "from_inner"));
            assertTrue(dialect.name(), hasPartialDiagnostic(result, "from_outer"));
        }
    }

    @Test
    public void preservesNestedScalarStatusAcrossACteAndPositionalInsert() {
        String cte = "WITH stage AS (SELECT (SELECT " + UNRESOLVED_SCALAR + ") AS inner_value, "
                + "(SELECT 7) AS marker) ";
        String insert = "INSERT INTO app.summary (bad_value, audit_marker) ";
        for (SqlDialect dialect : DIALECTS) {
            String select = "SELECT inner_value, marker FROM stage";
            LineageResult result = LineSql.parse(
                    (dialect == SqlDialect.MYSQL ? insert + cte : cte + insert) + select, dialect);
            assertColumn(dialect, result, "bad_value", ColumnSourceStatus.UNRESOLVED);
            assertColumn(dialect, result, "audit_marker", ColumnSourceStatus.SOURCE_FREE);
            assertTrue(dialect.name(), hasPartialDiagnostic(result, "bad_value"));

            LineageResult subset = LineSql.parse(cte + "SELECT marker FROM stage", dialect);
            assertColumn(dialect, subset, "marker", ColumnSourceStatus.SOURCE_FREE);
            assertFalse(dialect.name(), hasPartialDiagnostic(subset, "inner_value"));
        }
    }

    private static void assertColumn(SqlDialect dialect, LineageResult result, String target,
                                     ColumnSourceStatus status, ColumnRef... sources) {
        List<ColumnLineage> columns = Stream.concat(result.getColumnLineage().stream(),
                        result.getUnresolvedColumns().stream())
                .filter(column -> target.equals(column.getTarget().getName())).collect(Collectors.toList());
        String output = dialect + " " + target;
        assertEquals(output + " " + result.getDiagnostics(), 1, columns.size());
        assertEquals(output, status, columns.get(0).getSourceStatus());
        List<ColumnRef> actual = columns.get(0).getSources();
        assertEquals(output, sources.length, actual.size());
        for (int i = 0; i < sources.length; i++) {
            assertEquals(output, sources[i].getTable(), actual.get(i).getTable());
            assertEquals(output, sources[i].getName(), actual.get(i).getName());
        }
    }

    private static boolean hasPartialDiagnostic(LineageResult result, String column) {
        return result.getDiagnostics().stream().anyMatch(diagnostic ->
                "COLUMN_LINEAGE_PARTIAL".equals(diagnostic.getCode()) && diagnostic.getMessage().contains(column));
    }
}
