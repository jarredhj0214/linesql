package io.github.linesql.all;

import io.github.linesql.core.LineSql;
import io.github.linesql.core.model.ColumnUsageType;
import io.github.linesql.core.model.DiagnosticSeverity;
import io.github.linesql.core.model.LineageResult;
import io.github.linesql.core.model.ParseContext;
import io.github.linesql.core.model.ParseOptions;
import io.github.linesql.core.model.ParsedSql;
import io.github.linesql.core.model.SqlDialect;
import io.github.linesql.core.model.TableRef;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class IndependentSqlAnalysisTest {
    @Test
    public void preservesAgreedOutputLineageWhenFallbackDialectsDisagreeOnOrderByOrdinalUsage() {
        String sql = ambiguousAggregationOrderedBy("-(-1)");
        LineageResult starRocks = LineSql.parse(sql, SqlDialect.STARROCKS);
        LineageResult oracle = LineSql.parse(sql, SqlDialect.ORACLE);
        assertTrue(starRocks.getDiagnostics().toString(), starRocks.getDiagnostics().isEmpty());
        assertTrue(oracle.getDiagnostics().toString(), oracle.getDiagnostics().isEmpty());
        assertTrue(starRocks.getColumnUsages().stream().anyMatch(u -> u.getType() == ColumnUsageType.ORDER_BY));
        assertFalse(oracle.getColumnUsages().stream().anyMatch(u -> u.getType() == ColumnUsageType.ORDER_BY));
        LineageResult result = LineSql.parse(sql);

        assertEquals(SqlDialect.UNKNOWN, result.getDialect());
        assertEquals(3, result.getColumnLineage().size());
        assertEquals("create_time", result.getColumnLineage().get(0).getSources().get(0).getName());
        assertEquals("activity_code", result.getColumnLineage().get(1).getSources().get(0).getName());
        assertEquals("user_id", result.getColumnLineage().get(2).getSources().get(0).getName());
        assertTrue(result.getColumnUsages().stream().anyMatch(u -> u.getType() == ColumnUsageType.WHERE));
        assertFalse(result.getColumnUsages().stream().anyMatch(u -> u.getType() == ColumnUsageType.ORDER_BY));
        assertTrue(result.getDiagnostics().stream().anyMatch(d -> "DIALECT_AMBIGUOUS_SHARED_LINEAGE".equals(d.getCode())));
        assertFalse(result.getDiagnostics().stream().anyMatch(d -> d.getSeverity() == DiagnosticSeverity.ERROR));
    }

    @Test
    public void preservesOrderingWhenFallbackDialectsAgreeOnThePosition() {
        LineageResult result = LineSql.parse(ambiguousAggregationOrderedBy("1"));
        assertEquals(SqlDialect.UNKNOWN, result.getDialect());
        assertTrue(result.getColumnUsages().stream().anyMatch(u -> u.getType() == ColumnUsageType.ORDER_BY
                && "create_time".equals(u.getColumn().getName())));
        assertTrue(result.getDiagnostics().stream().anyMatch(d -> "DIALECT_AMBIGUOUS_SHARED_LINEAGE".equals(d.getCode())));
    }

    private static String ambiguousAggregationOrderedBy(String position) {
        String date = "SUBSTR(CAST(create_time AS VARCHAR), 1, 10)";
        return "SELECT " + date + " AS \"创建日期\", activity_code AS \"活动代码\", "
                + "COUNT(DISTINCT user_id) AS \"用户数\" FROM app.events WHERE dt = '2026-01-01' "
                + "GROUP BY " + date + ", activity_code ORDER BY " + position + " DESC";
    }

    @Test
    public void preservesMixedDerivedWildcardSourcesAcrossCompatibleDialects() {
        String sql = "WITH base AS (SELECT o.arrival_time AS arrived, o.id FROM app.orders o), "
                + "marked AS (SELECT base.*, CASE WHEN arrived IS NULL THEN 0 ELSE 1 END AS flag FROM base) "
                + "SELECT arrived, flag FROM marked";
        for (SqlDialect dialect : Arrays.asList(SqlDialect.STARROCKS, SqlDialect.MYSQL, SqlDialect.OCEANBASE)) {
            LineageResult result = LineSql.parse(sql, dialect);
            assertEquals(2, result.getColumnLineage().size());
            assertTrue(result.getColumnLineage().stream().allMatch(column -> column.getSources().size() == 1
                    && "arrival_time".equals(column.getSources().get(0).getName())));
        }
    }

    @Test
    public void agreesOnUnnamedGroupConcatAcrossCompatibleDialects() {
        String sql = "SELECT GROUP_CONCAT(t.label), t.id FROM app.tags t GROUP BY t.id";
        for (SqlDialect dialect : Arrays.asList(SqlDialect.STARROCKS, SqlDialect.MYSQL, SqlDialect.OCEANBASE)) {
            LineageResult result = LineSql.parse(sql, dialect);
            assertEquals(new TableRef(null, "app", "tags"), result.getInputTables().get(0));
            assertEquals(2, result.getColumnLineage().size());
            assertEquals("GROUP_CONCAT(t.label)", result.getColumnLineage().get(0).getTarget().getName());
            assertEquals("label", result.getColumnLineage().get(0).getSources().get(0).getName());
            assertEquals("id", result.getColumnLineage().get(1).getSources().get(0).getName());
            assertFalse(result.getDiagnostics().toString(),
                    result.getDiagnostics().stream().anyMatch(d -> d.getSeverity() == DiagnosticSeverity.ERROR));
        }
    }

    @Test
    public void autodetectsStarRocksOrderedArrayAggregationWithColumnInterval() {
        String sql = "WITH events AS (SELECT id, DATE_ADD(event_date, INTERVAL e.day_offset DAY) AS shifted_date "
                + "FROM app.events e) SELECT ARRAY_AGG(id ORDER BY shifted_date) AS ids FROM events";
        LineageResult result = LineSql.parse(sql);

        assertEquals(SqlDialect.STARROCKS, result.getDialect());
        assertEquals(new TableRef(null, "app", "events"), result.getInputTables().get(0));
        assertEquals("ids", result.getColumnLineage().get(0).getTarget().getName());
        assertTrue(result.getColumnLineage().get(0).getSources().stream()
                .anyMatch(column -> "id".equals(column.getName())));
        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
    }

    @Test
    public void reportsUnclosedNestedBlockCommentInsteadOfEmptySql() {
        String sql = "/* report header \n/* section label */ SELECT id FROM app.events;";
        LineageResult auto = LineSql.parse(sql);
        assertEquals(SqlDialect.UNKNOWN, auto.getDialect());
        assertEquals("SQL_UNTERMINATED_BLOCK_COMMENT", auto.getDiagnostics().get(0).getCode());
        assertEquals("SQL_UNTERMINATED_BLOCK_COMMENT",
                LineSql.parse(sql, SqlDialect.SPARK).getDiagnostics().get(0).getCode());
        assertEquals("SQL_UNTERMINATED_BLOCK_COMMENT",
                LineSql.parseScriptSyntax(sql, SqlDialect.SPARK).get(0).getDiagnostics().get(0).getCode());

        LineageResult starRocks = LineSql.parse(sql, SqlDialect.STARROCKS);
        assertTrue(starRocks.getDiagnostics().toString(), starRocks.getDiagnostics().isEmpty());
        assertEquals(new TableRef(null, "app", "events"), starRocks.getInputTables().get(0));
        assertTrue(LineSql.parseScript("/* outer /* nested */ closed */", SqlDialect.SPARK).isEmpty());

        LineageResult corrected = LineSql.parse(sql.replace("header", "header */"));
        assertEquals(SqlDialect.SPARK, corrected.getDialect());
        assertEquals(new TableRef(null, "app", "events"), corrected.getInputTables().get(0));
        assertTrue(corrected.getDiagnostics().toString(), corrected.getDiagnostics().isEmpty());
    }

    @Test
    public void preservesCompletedStatementsBeforeAnUnclosedBlockComment() {
        List<LineageResult> results = LineSql.parseScript("SELECT id FROM app.events; /* unfinished", SqlDialect.SPARK);
        assertEquals(2, results.size());
        assertEquals(new TableRef(null, "app", "events"), results.get(0).getInputTables().get(0));
        assertEquals("SQL_UNTERMINATED_BLOCK_COMMENT", results.get(1).getDiagnostics().get(0).getCode());
    }

    @Test
    public void autodetectsMultipleNamedPartitionsInAStarRocksRead() {
        String sql = "SELECT SUM(amount) AS total FROM lake.sales.orders PARTITION (p1, p2) WHERE day > 0";
        LineageResult result = LineSql.parse(sql);

        assertEquals(SqlDialect.STARROCKS, result.getDialect());
        assertEquals(new TableRef("lake", "sales", "orders"), result.getInputTables().get(0));
        assertEquals("amount", result.getColumnLineage().get(0).getSources().get(0).getName());
        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertEquals(SqlDialect.ORACLE, LineSql.parse("SELECT id FROM sales.orders PARTITION (p1)").getDialect());
    }

    @Test
    public void autodetectsSparkStackWithMultipleAliasesDespiteMysqlArithmetic() {
        String sql = "WITH labels AS (SELECT STACK(2, 1, 'one', 2, 'two') AS (id, label)) "
                + "SELECT e.id DIV 2 AS bucket, l.label FROM app.events e JOIN labels l ON e.id = l.id";
        LineageResult result = LineSql.parse(sql);

        assertEquals(SqlDialect.SPARK, result.getDialect());
        assertEquals(new TableRef(null, "app", "events"), result.getInputTables().get(0));
        assertEquals("id", result.getColumnLineage().get(0).getSources().get(0).getName());
        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
    }

    @Test
    public void autodetectsSparkCteReadAfterMysqlFailsOnDashComments() {
        String sql = "WITH input AS (SELECT id DIV 2 AS bucket FROM app.users) "
                + "--comment\nSELECT bucket FROM input";
        LineageResult automatic = LineSql.parse(sql);
        assertEquals(SqlDialect.SPARK, automatic.getDialect());
        assertEquals(new TableRef(null, "app", "users"), automatic.getInputTables().get(0));
        assertEquals("id", automatic.getColumnLineage().get(0).getSources().get(0).getName());
        assertTrue(automatic.getDiagnostics().isEmpty());

        LineageResult explicit = LineSql.parse(sql, SqlDialect.MYSQL);
        assertEquals(SqlDialect.MYSQL, explicit.getDialect());
        assertTrue(explicit.getDiagnostics().stream().anyMatch(d -> "MYSQL_PARSE_ERROR".equals(d.getCode())));
        LineageResult subtraction = LineSql.parse("SELECT id DIV 2--id AS x FROM app.users");
        assertEquals(SqlDialect.MYSQL, subtraction.getDialect());
        assertTrue(subtraction.getDiagnostics().isEmpty());
    }

    @Test
    public void mysqlResolvesRoleAsAColumnThroughACte() {
        ParsedSql parsed = LineSql.parseSyntax(
                "WITH projected AS (SELECT t.*, role FROM app.users t) SELECT role FROM projected",
                SqlDialect.MYSQL);
        assertTrue(parsed.getDiagnostics().toString(), parsed.isSuccess());

        LineageResult lineage = LineSql.analyze(parsed);
        assertEquals(new TableRef(null, "app", "users"), lineage.getInputTables().get(0));
        assertEquals("role", lineage.getColumnLineage().get(0).getSources().get(0).getName());
        assertEquals(new TableRef(null, "app", "users"),
                lineage.getColumnLineage().get(0).getSources().get(0).getTable());
    }

    @Test
    public void leadingBomPreservesSyntaxAndLineage() {
        String sql = "\uFEFFSELECT id FROM app.users";
        ParsedSql parsed = LineSql.parseSyntax(sql, SqlDialect.SPARK);
        assertTrue(parsed.getDiagnostics().toString(), parsed.isSuccess());
        assertEquals(1, parsed.getSyntaxTree().getStart().getStartIndex());
        assertEquals(new TableRef(null, "app", "users"),
                LineSql.parse(sql).getInputTables().get(0));
        assertEquals(1, LineSql.parseScriptSyntax(sql + ";", SqlDialect.SPARK).size());
    }

    @Test
    public void everyBundledDialectExposesSyntaxAndConsumesItForLineage() {
        for (SqlDialect dialect : new SqlDialect[] {
                SqlDialect.SPARK, SqlDialect.HIVE, SqlDialect.FLINK, SqlDialect.STARROCKS, SqlDialect.MYSQL,
                SqlDialect.ORACLE, SqlDialect.SQLSERVER, SqlDialect.POSTGRESQL, SqlDialect.OCEANBASE}) {
            String sql = "SELECT id FROM app.users";
            ParsedSql parsed = LineSql.parseSyntax(sql, dialect);
            assertTrue(dialect + " " + parsed.getDiagnostics(), parsed.isSuccess());
            assertEquals(dialect, parsed.getDialect());
            assertEquals(sql, parsed.getSql());
            assertEquals("SELECT", parsed.getSyntaxTree().getStart().getText());
            LineageResult lineage = LineSql.analyze(parsed);
            assertEquals(dialect, lineage.getDialect());
            assertEquals(new TableRef(null, "app", "users"), lineage.getInputTables().get(0));
            assertEquals("id", lineage.getColumnLineage().get(0).getSources().get(0).getName());

            ParsedSql rejected = LineSql.parseSyntax("SELECT ( FROM", dialect);
            assertFalse(dialect.toString(), rejected.isSuccess());
            assertNull(rejected.getSyntaxTree());
            assertFalse(rejected.getDiagnostics().isEmpty());
        }
    }

    @Test
    public void syntaxCanBeReusedWithDifferentSchemaContexts() {
        ParsedSql parsed = LineSql.parseSyntax("SELECT id FROM orders", SqlDialect.STARROCKS);
        ParseContext first = new ParseContext();
        first.setDefaultSchema("sales");
        ParseContext second = new ParseContext();
        second.setDefaultSchema("archive");

        assertEquals(new TableRef(null, "sales", "orders"), LineSql.analyze(parsed, first).getInputTables().get(0));
        assertEquals(new TableRef(null, "archive", "orders"), LineSql.analyze(parsed, second).getInputTables().get(0));
        assertEquals(new TableRef(null, "sales", "orders"), LineSql.analyze(parsed, first).getInputTables().get(0));
    }

    @Test
    public void independentExplainUsesTheAnalysisSessionNamespace() {
        for (SqlDialect dialect : Arrays.asList(SqlDialect.HIVE, SqlDialect.MYSQL, SqlDialect.POSTGRESQL,
                SqlDialect.OCEANBASE)) {
            String sql = "EXPLAIN SELECT amount FROM orders";
            ParsedSql parsed = LineSql.parseSyntax(sql, dialect);
            assertTrue(dialect + " " + parsed.getDiagnostics(), parsed.isSuccess());
            for (String schema : Arrays.asList("sales", "archive")) {
                ParseContext context = new ParseContext();
                context.setDefaultCatalog("warehouse");
                context.setDefaultSchema(schema);
                LineageResult combined = LineSql.parse(sql, dialect, context);
                LineageResult independent = LineSql.analyze(parsed, context);
                assertEquals(dialect.toString(), combined.getStatementType(), independent.getStatementType());
                assertEquals(dialect.toString(), Collections.singletonList(new TableRef("warehouse", schema, "orders")),
                        independent.getInputTables());
                assertEquals(dialect.toString(), combined.getInputTables(), independent.getInputTables());
                assertEquals(dialect.toString(), combined.getColumnLineage().size(),
                        independent.getColumnLineage().size());
                independent.getColumnLineage().forEach(column -> column.getSources().forEach(source ->
                        assertEquals(dialect.toString(), new TableRef("warehouse", schema, "orders"), source.getTable())));
            }
        }
    }

    @Test
    public void scriptAnalysisResolvesTemporaryViewsInStatementOrder() {
        List<ParsedSql> parsed = LineSql.parseScriptSyntax(
                "CREATE TEMPORARY VIEW active AS SELECT id FROM app.users;"
                        + "INSERT INTO app.summary SELECT id FROM active;",
                SqlDialect.SPARK);
        assertEquals(2, parsed.size());
        assertTrue(parsed.stream().allMatch(ParsedSql::isSuccess));

        ParseContext context = new ParseContext();
        assertTrue(context.getTemporaryRelations().isEmpty());
        LineageResult insert = LineSql.analyzeScript(parsed, context).get(1);
        assertEquals(new TableRef(null, "app", "users"), insert.getInputTables().get(0));
        assertEquals(new TableRef(null, "app", "summary"), insert.getOutputTables().get(0));
    }

    @Test
    public void oceanBaseOracleModeCarriesThroughToAnalysis() {
        ParseOptions options = ParseOptions.builder().dialectOption("oceanbase.compatibilityMode", "oracle").build();
        ParsedSql parsed = LineSql.parseSyntax("SELECT id FROM app.users WHERE ROWNUM < 10",
                SqlDialect.OCEANBASE, options);
        assertTrue(parsed.isSuccess());
        assertTrue(parsed.getSyntaxTree().getClass().getName().contains("OracleParser"));
        assertEquals(SqlDialect.OCEANBASE, LineSql.analyze(parsed).getDialect());
    }
}
