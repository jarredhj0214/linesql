package io.github.linesql.cli;

import io.github.linesql.core.LineSql;
import io.github.linesql.core.model.*;
import org.junit.Test;
import java.util.*;
import java.util.stream.Collectors;
import static org.junit.Assert.*;

public class SqlReferenceRecoveryIntegrationTest {
    @Test
    public void automaticallyRecoversOrderedAggregateWithoutChoosingAnExecutionDialect() {
        String sql = "SELECT ARRAY_JOIN(ARRAY_AGG(CAST(v AS STRING) ORDER BY v ASC), ',') AS values "
                + "FROM (SELECT 2 AS v UNION ALL SELECT 1 AS v) t";
        LineageResult result = LineSql.parse(sql);
        assertEquals(StatementType.SELECT, result.getStatementType());
        assertTrue(result.getDiagnostics().stream().noneMatch(d -> d.getSeverity() == DiagnosticSeverity.ERROR));
        assertEquals(SqlDialect.UNKNOWN, result.getDialect());
        assertEquals("values", result.getOutputColumns().get(0).getName());
        assertEquals("DIALECT_AMBIGUOUS_SHARED_LINEAGE", result.getDiagnostics().get(0).getCode());
    }

    @Test
    public void keepsAgreedColumnsWhileReportingAnAmbiguousRead() {
        String query = "SELECT a.id, GROUP_CONCAT(label ORDER BY position) AS listed "
                + "FROM app.header a JOIN app.items b ON a.id = b.header_id GROUP BY a.id";
        LineageResult result = LineSql.parse(query);
        assertEquals(SqlDialect.UNKNOWN, result.getDialect());
        assertEquals(StatementType.SELECT, result.getStatementType());
        assertEquals("DIALECT_AMBIGUOUS", result.getDiagnostics().get(0).getCode());
        assertEquals(DiagnosticSeverity.ERROR, result.getDiagnostics().get(0).getSeverity());
        assertTrue(result.getDiagnostics().stream().noneMatch(d -> "SPARK_PARSE_ERROR".equals(d.getCode())));
        assertEquals(1, result.getColumnLineage().size());
        ColumnLineage agreed = result.getColumnLineage().get(0);
        assertEquals("id", agreed.getTarget().getName());
        assertEquals(ColumnSourceStatus.RESOLVED, agreed.getSourceStatus());
        assertEquals(1, agreed.getSources().size());
        assertEquals(new TableRef(null, "app", "header"), agreed.getSources().get(0).getTable());
        assertEquals("id", agreed.getSources().get(0).getName());

        LineageResult duplicate = LineSql.parse(query.replace("SELECT a.id,", "SELECT a.id, b.header_id AS id,"));
        assertTrue(duplicate.getDiagnostics().stream().anyMatch(d -> d.getCode().equals("DIALECT_AMBIGUOUS")));
        assertTrue(duplicate.getColumnLineage().stream().noneMatch(c -> c.getTarget().getName().equalsIgnoreCase("id")));
    }

    @Test
    public void automaticallyRecognizesOracleMultitableInserts() {
        String targets = "INTO mart.sale_archive (id) VALUES (id) INTO mart.sale_audit (id) VALUES (id) ";
        String source = "SELECT id FROM app.sales";
        for (String sql : Arrays.asList("INSERT ALL " + targets + source,
                "INSERT FIRST WHEN id > 10 THEN " + targets + source)) {
            LineageResult result = LineSql.parse(sql);
            assertEquals(SqlDialect.ORACLE, result.getDialect());
            assertEquals(StatementType.INSERT, result.getStatementType());
            assertEquals(Collections.singletonList(new TableRef(null, "app", "sales")), result.getInputTables());
            assertEquals(Arrays.asList(new TableRef(null, "mart", "sale_archive"),
                    new TableRef(null, "mart", "sale_audit")), result.getOutputTables());
            assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        }
        assertEquals(SqlDialect.SPARK, LineSql.parse("INSERT INTO mart.sales SELECT id FROM app.sales").getDialect());
    }

    @Test
    public void resolvesAnUnqualifiedProjectionAcrossKnownMysqlCompatibleDerivedInputs() {
        String sql = "WITH l AS (SELECT id,amount FROM app.orders), r AS (SELECT id,fee FROM app.fees) "
                + "SELECT SUM(amount) AS total, id AS ambiguous_id FROM l JOIN r ON l.id=r.id GROUP BY id";
        for (SqlDialect dialect : Arrays.asList(SqlDialect.MYSQL, SqlDialect.OCEANBASE)) {
            LineageResult result = LineSql.parse(sql, dialect);
            assertEquals(1, result.getColumnLineage().size());
            assertEquals(ColumnSourceStatus.RESOLVED, result.getColumnLineage().get(0).getSourceStatus());
            assertEquals("total", result.getColumnLineage().get(0).getTarget().getName());
            assertEquals("amount", result.getColumnLineage().get(0).getSources().get(0).getName());
            assertEquals(1, result.getUnresolvedColumns().size());
            assertEquals("ambiguous_id", result.getUnresolvedColumns().get(0).getTarget().getName());
            assertEquals(ColumnSourceStatus.UNRESOLVED, result.getUnresolvedColumns().get(0).getSourceStatus());
        }
    }

    @Test
    public void preservesAnUnnamedInsertConstantInMysqlAndOceanBase() {
        String sql = "INSERT INTO mart.summary (batch_id, total) SELECT 7, amount FROM app.orders";
        for (SqlDialect dialect : Arrays.asList(SqlDialect.MYSQL, SqlDialect.OCEANBASE)) {
            LineageResult result = LineSql.parse(sql, dialect);
            assertEquals(Arrays.asList("batch_id", "total"), result.getColumnLineage().stream()
                    .map(column -> column.getTarget().getName()).collect(Collectors.toList()));
            assertEquals(ColumnSourceStatus.SOURCE_FREE, result.getColumnLineage().get(0).getSourceStatus());
            assertEquals(ColumnSourceStatus.RESOLVED, result.getColumnLineage().get(1).getSourceStatus());
            assertEquals("amount", result.getColumnLineage().get(1).getSources().get(0).getName());
            assertTrue(result.getUnresolvedColumns().isEmpty());
        }
    }

    @Test
    public void preservesOrderedUnionWildcardLineageInMysqlAndOceanBase() {
        String query = "WITH combined AS (SELECT a.* FROM (SELECT event_id FROM app.live) a "
                + "UNION ALL SELECT b.* FROM (SELECT old_id FROM app.archived) b) SELECT c.event_id FROM combined c";
        for (SqlDialect dialect : Arrays.asList(SqlDialect.MYSQL, SqlDialect.OCEANBASE)) {
            LineageResult result = LineSql.parse(query, dialect);
            assertTrue(dialect.name(), result.getDiagnostics().stream()
                    .noneMatch(d -> d.getSeverity() == DiagnosticSeverity.ERROR || d.getCode().startsWith("COLUMN_LINEAGE_")));
            assertEquals(1, result.getColumnLineage().size());
            ColumnLineage lineage = result.getColumnLineage().get(0);
            assertEquals(ColumnSourceStatus.RESOLVED, lineage.getSourceStatus());
            List<ColumnRef> sources = lineage.getSources();
            assertEquals(Arrays.asList("event_id", "old_id"),
                    sources.stream().map(ColumnRef::getName).collect(Collectors.toList()));
            assertEquals(Arrays.asList("live", "archived"),
                    sources.stream().map(s -> s.getTable().getName()).collect(Collectors.toList()));
        }
    }

    @Test
    public void bindsMysqlCompatibleWildcardAliasesOnlyWhenTheirPositionsAreKnown() {
        String[] queries = {
            "WITH stage(order_id, total) AS (SELECT * FROM app.orders) SELECT total FROM stage",
            "SELECT stage.total FROM (SELECT * FROM app.orders) stage(order_id, total)",
            "WITH stage(marker, order_id, total) AS (SELECT 1, o.* FROM app.orders o) SELECT total FROM stage"
        };
        for (SqlDialect dialect : Arrays.asList(SqlDialect.MYSQL, SqlDialect.OCEANBASE)) {
            for (String sql : queries) {
                ParseContext context = new ParseContext();
                context.getTableColumns().put("app.orders", new LinkedHashSet<>(Arrays.asList("id", "amount")));
                LineageResult resolved = LineSql.parse(sql, dialect, context);
                ColumnLineage column = resolved.getColumnLineage().get(0);
                assertEquals(sql, ColumnSourceStatus.RESOLVED, column.getSourceStatus());
                assertEquals(sql, "amount", column.getSources().get(0).getName());
                assertEquals(sql, new TableRef(null, "app", "orders"), column.getSources().get(0).getTable());

                context.getTableColumns().put("app.orders", new HashSet<>(Arrays.asList("id", "amount")));
                LineageResult unknown = LineSql.parse(sql, dialect, context);
                ColumnLineage unbound = java.util.stream.Stream.concat(unknown.getColumnLineage().stream(),
                        unknown.getUnresolvedColumns().stream()).filter(c -> c.getTarget().getName().equals("total"))
                        .findFirst().get();
                assertEquals(sql, ColumnSourceStatus.UNRESOLVED, unbound.getSourceStatus());
                assertTrue(sql, unbound.getSources().isEmpty());
                assertTrue(sql, unknown.getDiagnostics().stream().anyMatch(d -> d.getCode().equals("COLUMN_LINEAGE_PARTIAL")));
            }
        }
    }

    @Test
    public void avoidsTreatingAnUnexpandedDerivedWildcardAsThePhysicalSchema() {
        String sql = "WITH stage(head, order_id, total) AS (SELECT q.* FROM "
                + "(SELECT 1 AS marker, o.* FROM app.orders o) q) SELECT head, total FROM stage";
        for (SqlDialect dialect : Arrays.asList(SqlDialect.MYSQL, SqlDialect.OCEANBASE)) {
            ParseContext context = new ParseContext();
            context.getTableColumns().put("app.orders", new LinkedHashSet<>(Arrays.asList("id", "amount")));
            LineageResult result = LineSql.parse(sql, dialect, context);
            assertTrue(result.getColumnLineage().isEmpty());
            assertEquals(Arrays.asList("head", "total"), result.getUnresolvedColumns().stream()
                    .map(column -> column.getTarget().getName()).collect(Collectors.toList()));
        }
    }

    @Test
    public void returnsSqlReferencesAcrossRegisteredDialectsEvenWithoutCompleteLineage() {
        for (SqlDialect dialect : new SqlDialect[]{SqlDialect.SPARK, SqlDialect.MYSQL, SqlDialect.STARROCKS,
                SqlDialect.POSTGRESQL, SqlDialect.FLINK, SqlDialect.HIVE, SqlDialect.ORACLE, SqlDialect.SQLSERVER}) {
            LineageResult result = LineSql.parse("SELECT id + amount FROM ods.orders", dialect);
            assertEquals(dialect.toString(), StatementType.SELECT, result.getStatementType());
            assertEquals(dialect.toString(), "orders", result.getInputTables().get(0).getName());
            Set<String> fields = result.getReferencedColumns().stream().map(ColumnRef::getName).collect(Collectors.toSet());
            assertTrue(dialect.toString(), fields.containsAll(Arrays.asList("id", "amount")));
            assertFalse(dialect.toString(), result.getOutputColumns().isEmpty());
        }
    }

    @Test
    public void leavesAmbiguousFieldOwnershipUnassigned() {
        LineageResult result = LineSql.parse("SELECT id + amount FROM ods.a a JOIN ods.b b ON a.id = b.id", SqlDialect.SPARK);
        assertEquals(2, result.getInputTables().size());
        assertTrue(result.getReferencedColumns().stream().anyMatch(c -> "amount".equals(c.getName()) && c.getTable() == null));
        assertTrue(result.getColumnLineage().isEmpty());
        assertFalse(result.getOutputColumns().isEmpty());
    }

    @Test
    public void keepsProjectionAliasesSeparateFromPhysicalInsertTargets() {
        LineageResult result = LineSql.parse("INSERT INTO mart.target (target_id) SELECT id AS source_alias FROM ods.source", SqlDialect.SPARK);
        assertTrue(result.getDiagnostics().isEmpty());
        assertEquals("source_alias", result.getOutputColumns().get(0).getName());
        assertNull(result.getOutputColumns().get(0).getTable());
        assertEquals("target_id", result.getColumnLineage().get(0).getTarget().getName());
        assertEquals("target", result.getColumnLineage().get(0).getTarget().getTable().getName());
    }

    @Test
    public void handlesCommentsAndNewlinesWithoutDiscardingAFollowingQuery() {
        List<LineageResult> results = LineSql.parseScript("-- 参数\r\nSET 'table.exec.sink.not-null-enforcer' = 'drop';\n"
                + "-- SQL\nSELECT/* comment */id FROM ods.events; -- tail");
        assertEquals(2, results.size());
        assertEquals(StatementType.CONTROL, results.get(0).getStatementType());
        assertEquals("events", results.get(1).getInputTables().get(0).getName());
        assertFalse(results.get(1).getReferencedColumns().isEmpty());
        assertTrue(results.stream().allMatch(r -> r.getDiagnostics().stream().noneMatch(d -> d.getSeverity() == DiagnosticSeverity.ERROR)));
    }
}
