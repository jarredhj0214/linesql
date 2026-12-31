package io.github.linesql.cli;

import io.github.linesql.core.LineSql;
import io.github.linesql.core.model.ColumnUsageType;
import io.github.linesql.core.model.DiagnosticSeverity;
import io.github.linesql.core.model.LineageResult;
import io.github.linesql.core.model.ParseContext;
import io.github.linesql.core.model.ParseOptions;
import io.github.linesql.core.model.SqlDialect;
import io.github.linesql.core.model.StatementType;
import io.github.linesql.core.model.TableRef;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Scanner;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class LineSqlAutoDetectionIntegrationTest {

    @Test
    public void detectsStarRocksExternalTableRefresh() {
        for (String sql : Arrays.asList(
                "REFRESH EXTERNAL TABLE warehouse.sales.orders",
                "REFRESH EXTERNAL TABLE warehouse.sales.orders PARTITION ('current')")) {
            LineageResult explicit = LineSql.parse(sql, SqlDialect.STARROCKS);
            LineageResult automatic = LineSql.parse(sql);
            assertEquals(sql, SqlDialect.STARROCKS, automatic.getDialect());
            assertEquals(sql, StatementType.READ_METADATA, automatic.getStatementType());
            assertEquals(sql, explicit.getInputTables(), automatic.getInputTables());
            assertEquals(sql, 1, automatic.getInputTables().size());
            assertTrue(sql, automatic.getOutputTables().isEmpty());
            assertTrue(sql, automatic.getDiagnostics().stream()
                    .noneMatch(diagnostic -> diagnostic.getSeverity().name().equals("ERROR")));
        }
        assertDialect(SqlDialect.SPARK, "REFRESH TABLE sales.orders");
        assertDialect(SqlDialect.SPARK, "SELECT 'REFRESH EXTERNAL TABLE warehouse.sales.orders'");
    }

    @Test
    public void detectsStarRocksColumnCommentWithoutChangingColumnOrder() {
        String change = "ALTER TABLE sales.orders MODIFY COLUMN `total` COMMENT 'Order amount'";
        LineageResult explicit = LineSql.parse(change, SqlDialect.STARROCKS);
        assertEquals(StatementType.ALTER_TABLE, explicit.getStatementType());
        assertEquals(1, explicit.getColumnUsages().size());
        assertEquals(ColumnUsageType.TABLE_MODEL, explicit.getColumnUsages().get(0).getType());
        assertEquals("total", explicit.getColumnUsages().get(0).getColumn().getName());

        LineageResult automatic = LineSql.parse(change);
        assertEquals(SqlDialect.STARROCKS, automatic.getDialect());
        assertEquals(explicit.getOutputTables(), automatic.getOutputTables());
        assertEquals(1, automatic.getColumnUsages().size());

        String script = "CREATE TABLE sales.orders (id BIGINT, total BIGINT) DUPLICATE KEY(id); "
                + change + "; SELECT * FROM sales.orders ORDER BY 2";
        List<LineageResult> statements = LineSql.parseScript(script, SqlDialect.STARROCKS);
        assertEquals(3, statements.size());
        LineageResult select = statements.get(2);
        assertEquals("total", select.getColumnLineage().get(1).getTarget().getName());
        assertTrue(select.getColumnUsages().stream().anyMatch(usage -> usage.getType() == ColumnUsageType.ORDER_BY
                && "total".equals(usage.getColumn().getName())));
        assertDialect(SqlDialect.SPARK, "ALTER TABLE sales.orders ALTER COLUMN total COMMENT 'Order amount'");
        assertDialect(SqlDialect.SPARK, "SELECT 'ALTER TABLE sales.orders MODIFY COLUMN total COMMENT x' AS example");
    }

    @Test
    public void recognizesPostgresViewSchemaMoves() {
        for (String kind : Arrays.asList("VIEW", "MATERIALIZED VIEW")) {
            String sql = "ALTER " + kind + " IF EXISTS mart.\"Daily Orders\" SET SCHEMA \"Archive Region\"";
            LineageResult explicit = LineSql.parse(sql, SqlDialect.POSTGRESQL);
            LineageResult automatic = LineSql.parse(sql);
            assertEquals(SqlDialect.POSTGRESQL, automatic.getDialect());
            assertEquals(StatementType.ALTER_VIEW, automatic.getStatementType());
            assertEquals(Collections.singletonList(new TableRef(null, "mart", "Daily Orders")),
                    automatic.getInputTables());
            assertEquals(Collections.singletonList(new TableRef(null, "Archive Region", "Daily Orders")),
                    automatic.getOutputTables());
            assertEquals(explicit.getInputTables(), automatic.getInputTables());
            assertEquals(explicit.getOutputTables(), automatic.getOutputTables());
        }
        assertDialect(SqlDialect.SPARK, "ALTER VIEW mart.daily_orders AS SELECT id FROM sales.orders");
        assertDialect(SqlDialect.SPARK, "SELECT 'ALTER VIEW mart.daily_orders SET SCHEMA archive' AS example");
    }

    @Test
    public void recognizesPostgresPartitionAttachmentAndDetachment() {
        String[] queries = {
            "ALTER TABLE IF EXISTS app.events ATTACH PARTITION app.events_default DEFAULT",
            "ALTER TABLE app.events ATTACH PARTITION app.events_y2027 FOR VALUES FROM (1) TO (2)",
            "ALTER TABLE IF EXISTS app.events DETACH PARTITION app.events_y2025 FINALIZE",
            "ALTER TABLE app.events DETACH PARTITION app.events_y2024 CONCURRENTLY"
        };
        for (String sql : queries) {
            LineageResult explicit = LineSql.parse(sql, SqlDialect.POSTGRESQL);
            LineageResult automatic = LineSql.parse(sql);
            assertEquals(sql, SqlDialect.POSTGRESQL, automatic.getDialect());
            assertEquals(sql, explicit.getStatementType(), automatic.getStatementType());
            assertEquals(sql, explicit.getInputTables(), automatic.getInputTables());
            assertEquals(sql, explicit.getOutputTables(), automatic.getOutputTables());
            assertTrue(sql, automatic.getDiagnostics().stream()
                    .noneMatch(diagnostic -> diagnostic.getSeverity().name().equals("ERROR")));
        }
        assertDialect(SqlDialect.SPARK, "SELECT 'ALTER TABLE app.events DETACH PARTITION app.old' AS note");
    }

    @Test
    public void distinguishesMysqlInfileFromSparkInpath() {
        for (String modifiers : Arrays.asList("", "LOCAL ", "LOW_PRIORITY ", "CONCURRENT LOCAL ")) {
            LineageResult mysql = LineSql.parse("LOAD DATA " + modifiers
                    + "INFILE 'records.csv' INTO TABLE app.events");
            assertEquals(SqlDialect.MYSQL, mysql.getDialect());
            assertEquals(StatementType.LOAD_DATA, mysql.getStatementType());
            assertEquals("events", mysql.getOutputTables().get(0).getName());
            assertTrue(mysql.getDiagnostics().stream().noneMatch(d -> d.getSeverity() == DiagnosticSeverity.ERROR));
        }
        LineageResult spark = LineSql.parse("LOAD DATA LOCAL INPATH 'records.csv' INTO TABLE app.events");
        assertEquals(SqlDialect.SPARK, spark.getDialect());
        assertEquals("events", spark.getOutputTables().get(0).getName());
    }

    @Test
    public void recoversSharedStarRocksTransactionAndMetadataWithoutInventingADialect() {
        LineageResult transaction = LineSql.parse("START TRANSACTION");
        assertEquals(SqlDialect.UNKNOWN, transaction.getDialect());
        assertEquals(StatementType.CONTROL, transaction.getStatementType());
        assertTrue(transaction.getInputTables().isEmpty());
        assertTrue(transaction.getOutputTables().isEmpty());
        assertSharedStaticResult(transaction);

        LineageResult inspect = LineSql.parse("SHOW INDEX FROM orders FROM sales");
        assertEquals(SqlDialect.UNKNOWN, inspect.getDialect());
        assertEquals(StatementType.READ_METADATA, inspect.getStatementType());
        assertEquals(Collections.singletonList(new TableRef(null, "sales", "orders")), inspect.getInputTables());
        assertSharedStaticResult(inspect);

        LineageResult vertical = LineSql.parse("SHOW CREATE TABLE sales.orders\\G");
        assertEquals(StatementType.READ_METADATA, vertical.getStatementType());
        assertEquals(Collections.singletonList(new TableRef(null, "sales", "orders")), vertical.getInputTables());
        assertSharedStaticResult(vertical);
    }

    @Test
    public void recoversAgreedUpdateAssignmentsWithoutPickingAnExecutionDialect() {
        String sql = "UPDATE mart.total t SET amount = o.amount FROM src.orders o WHERE t.id = o.id";
        LineageResult result = LineSql.parse(sql);
        assertEquals(SqlDialect.UNKNOWN, result.getDialect());
        assertEquals(StatementType.UPDATE, result.getStatementType());
        assertEquals(Collections.singletonList(new TableRef(null, "mart", "total")), result.getOutputTables());
        assertEquals("amount", result.getColumnLineage().get(0).getTarget().getName());
        assertEquals(new TableRef(null, "src", "orders"), result.getColumnLineage().get(0).getSources().get(0).getTable());
        assertSharedStaticResult(result);

        LineageResult explicit = LineSql.parse(sql, SqlDialect.STARROCKS);
        assertEquals(SqlDialect.STARROCKS, explicit.getDialect());
        assertTrue(explicit.getDiagnostics().isEmpty());
    }

    @Test
    public void recoversAgreedObjectOperandsFromStructuredCommandParsers() {
        for (String target : new String[] {"monthly_archive", "mart.monthly_archive"}) {
            LineageResult rename = LineSql.parse("ALTER MATERIALIZED VIEW mart.monthly RENAME TO " + target);
            assertEquals(SqlDialect.UNKNOWN, rename.getDialect());
            assertEquals(StatementType.RENAME_TABLE, rename.getStatementType());
            assertEquals(Collections.singletonList(new TableRef(null, "mart", "monthly")), rename.getInputTables());
            assertEquals(Collections.singletonList(new TableRef(null, "mart", "monthly_archive")), rename.getOutputTables());
            assertSharedStaticResult(rename);
        }

        LineageResult grant = LineSql.parse("GRANT SELECT ON TABLE mart.orders TO USER reader@'example.invalid'");
        assertEquals(SqlDialect.UNKNOWN, grant.getDialect());
        assertEquals(StatementType.CONTROL, grant.getStatementType());
        assertEquals(Collections.singletonList(new TableRef(null, "mart", "orders")), grant.getOutputTables());
        assertTrue(grant.getColumnLineage().isEmpty());
        assertSharedStaticResult(grant);
    }

    private static void assertSharedStaticResult(LineageResult result) {
        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().stream()
                .noneMatch(diagnostic -> diagnostic.getSeverity() == DiagnosticSeverity.ERROR));
        assertTrue(result.getDiagnostics().stream().anyMatch(diagnostic ->
                "DIALECT_AMBIGUOUS_SHARED_LINEAGE".equals(diagnostic.getCode())));
    }

    @Test
    public void retainsOnlyAgreedReadLineageWhenFlinkRejectsJsonWithNullSafeEquality() {
        String sql = "SELECT e.id, JSON_QUERY(e.payload, '$.label') AS label "
                + "FROM app.events e WHERE e.id <=> e.previous_id";
        LineageResult result = LineSql.parse(sql);
        assertEquals(SqlDialect.UNKNOWN, result.getDialect());
        assertEquals(StatementType.SELECT, result.getStatementType());
        assertEquals(Collections.singletonList(new TableRef(null, "app", "events")), result.getInputTables());
        assertEquals("payload", result.getColumnLineage().get(1).getSources().get(0).getName());
        assertSharedStaticResult(result);

        LineageResult forcedFlink = LineSql.parse(sql, SqlDialect.FLINK);
        assertTrue(forcedFlink.getDiagnostics().stream().anyMatch(d -> "FLINK_PARSE_ERROR".equals(d.getCode())));

        LineageResult unresolved = LineSql.parse("SELECT missing, JSON_QUERY(e.payload, '$.label') AS label "
                + "FROM app.events e JOIN app.logs l ON e.id = l.id WHERE e.id <=> e.previous_id");
        assertTrue(unresolved.getDiagnostics().stream().anyMatch(d -> "FLINK_PARSE_ERROR".equals(d.getCode())));
        assertDialect(SqlDialect.FLINK, "SELECT JSON_QUERY(payload, '$.label') FROM app.events");
    }

    @Test
    public void prefersSparkPipesOverSharedIlikePredicates() {
        LineageResult pipe = LineSql.parse("FROM ods.users |> WHERE name ILIKE 'a%' |> SELECT id");
        assertEquals(SqlDialect.SPARK, pipe.getDialect());
        assertEquals(StatementType.SELECT, pipe.getStatementType());
        assertEquals("id", pipe.getColumnLineage().get(0).getSources().get(0).getName());
        assertEquals("name", pipe.getColumnUsages().get(0).getColumn().getName());
        assertTrue(pipe.getDiagnostics().isEmpty());
        assertDialect(SqlDialect.POSTGRESQL, "SELECT '|> WHERE' FROM ods.users WHERE name ILIKE 'a%'");
    }

    @Test
    public void autoDetectsRegisteredDialectAnchorsThroughPublicApi() {
        assertDialect(SqlDialect.MYSQL,
                "update mart.t join app.s on t.id = s.id set t.c = s.c");
        assertDialect(SqlDialect.HIVE,
                "create table ods.users(id bigint) stored as parquet");
        assertDialect(SqlDialect.FLINK,
                "create table ods_users(id bigint) with ('connector' = 'kafka')");
        assertDialect(SqlDialect.STARROCKS,
                "create table dwd.orders(id bigint) duplicate key(id) distributed by hash(id)");
        assertDialect(SqlDialect.ORACLE,
                "select id from dual");
        assertDialect(SqlDialect.SQLSERVER,
                "select top (10) u.id as user_id from dbo.users u with (nolock)");
        assertDialect(SqlDialect.POSTGRESQL,
                "insert into mart.users(id) select id from staging.users_delta on conflict (id) do nothing");
        assertDialect(SqlDialect.OCEANBASE,
                "select id from oceanbase.__all_virtual_table");
    }

    @Test
    public void recognizesPostgresClientCopyAndDumpEnvelopes() {
        List<LineageResult> dump = LineSql.parseScript(scriptFixture("/sql/postgresql/pg_dump_envelope.sql"));
        assertEquals(2, dump.size());
        assertEquals(StatementType.CONTROL, dump.get(0).getStatementType());
        assertEquals(StatementType.CREATE_TABLE, dump.get(1).getStatementType());
        assertEquals(SqlDialect.POSTGRESQL, dump.get(1).getDialect());
        assertEquals("events", dump.get(1).getOutputTables().get(0).getName());

        List<LineageResult> copy = LineSql.parseScript(scriptFixture("/sql/postgresql/psql_copy_commands.sql"));
        assertEquals(3, copy.size());
        assertEquals(StatementType.LOAD_DATA, copy.get(0).getStatementType());
        assertEquals(StatementType.LOAD_DATA, copy.get(1).getStatementType());
        assertEquals(StatementType.SELECT, copy.get(2).getStatementType());
        assertEquals("notes", copy.get(0).getOutputTables().get(0).getName());
        assertEquals(0, copy.get(0).getInputTables().size());
        assertEquals("events", copy.get(1).getOutputTables().get(0).getName());
        assertEquals("events", copy.get(2).getInputTables().get(0).getName());
        for (LineageResult result : copy) {
            assertEquals(SqlDialect.POSTGRESQL, result.getDialect());
            assertFalse(result.getDiagnostics().stream().anyMatch(d -> d.getSeverity() == DiagnosticSeverity.ERROR));
        }

        assertDialect(SqlDialect.SPARK, "SELECT 'string\n\\restrict key\n' FROM ods.events");
    }

    @Test
    public void keepsPostgresCopyDataOutOfScriptLineage() {
        String script = scriptFixture("/sql/postgresql/copy_stdin_script.sql");
        assertPostgresCopyScript(LineSql.parseScript(script));
        assertPostgresCopyScript(LineSql.parseScript(script.replace("\n", "\r\n"), SqlDialect.POSTGRESQL));

        List<LineageResult> noInlineData = LineSql.parseScript(
                "COPY staging.events FROM STDIN; SELECT id FROM staging.events;", SqlDialect.POSTGRESQL);
        assertEquals(2, noInlineData.size());
        assertEquals(StatementType.SELECT, noInlineData.get(1).getStatementType());
    }

    @Test
    public void ignoresDialectSignalsInLargeCopyPayloads() {
        StringBuilder script = new StringBuilder("COPY staging.events (note) FROM STDIN;\n");
        for (int i = 0; i < 10000; i++) {
            script.append("SELECT * FROM fake; GO ' \" $\n");
        }
        script.append("DELIMITER //\n\\.\n");
        script.append("\\copy staging.notes (note) FROM STDIN\n");
        script.append("SELECT TOP 1 * FROM fake;\nGO\n\\.\n");
        script.append("SELECT id FROM staging.events;");
        List<LineageResult> results = LineSql.parseScript(script.toString());
        assertEquals(3, results.size());
        assertEquals(StatementType.LOAD_DATA, results.get(0).getStatementType());
        assertEquals(StatementType.LOAD_DATA, results.get(1).getStatementType());
        assertEquals(StatementType.SELECT, results.get(2).getStatementType());
        assertEquals("notes", results.get(1).getOutputTables().get(0).getName());
        assertEquals("events", results.get(2).getInputTables().get(0).getName());
        for (LineageResult result : results) {
            assertEquals(SqlDialect.POSTGRESQL, result.getDialect());
            assertFalse(result.getDiagnostics().stream().anyMatch(d -> d.getSeverity() == DiagnosticSeverity.ERROR));
        }
    }

    @Test
    public void ignoresQuotedMysqlDmlKeywordsInSparkSelects() {
        LineageResult change = LineSql.parse(
                "WITH filter_values AS (SELECT 1 AS wanted_status), "
                        + "filtered AS (SELECT order_id FROM app.orders o JOIN filter_values f "
                        + "ON o.status = f.wanted_status) "
                        + "SELECT 'DELETE' AS action, CAST(o.order_id AS STRING) AS order_id "
                        + "FROM filtered o JOIN filter_values f ON 1 = f.wanted_status");
        assertEquals(SqlDialect.SPARK, change.getDialect());
        assertEquals(StatementType.SELECT, change.getStatementType());
        assertTrue(change.getDiagnostics().isEmpty());
        assertEquals("orders", change.getColumnLineage().get(1).getSources().get(0).getTable().getName());
        assertEquals("order_id", change.getColumnLineage().get(1).getSources().get(0).getName());

        assertDialect(SqlDialect.SPARK, "SELECT 'UPDATE' AS action FROM app.events e "
                + "JOIN app.labels l ON e.id = l.event_id WHERE l.name = 'SET'");
        assertDialect(SqlDialect.MYSQL, "DELETE o FROM app.orders o JOIN app.expired e ON o.id = e.id");
        assertDialect(SqlDialect.MYSQL, "UPDATE app.orders o JOIN app.expired e "
                + "ON o.id = e.id SET o.status = e.status");
    }

    @Test
    public void distinguishesPostgresDmlTargetsFromSharedDeleteUsing() {
        assertDialect(SqlDialect.POSTGRESQL, "DELETE FROM ONLY (mart.orders) USING staging.expired e"
                + " WHERE orders.id = e.order_id");
        assertDialect(SqlDialect.POSTGRESQL, "DELETE FROM mart.orders * USING staging.expired e"
                + " WHERE orders.id = e.order_id");
        assertDialect(SqlDialect.POSTGRESQL, "UPDATE ONLY mart.orders SET status = e.status"
                + " FROM staging.expired AS e WHERE orders.id = e.order_id");
        assertDialect(SqlDialect.MYSQL, "DELETE FROM o USING mart.orders AS o"
                + " JOIN staging.expired AS e ON o.id = e.order_id");
        assertDialect(SqlDialect.MYSQL, "DELETE FROM mart.orders USING staging.expired e"
                + " WHERE orders.id = e.order_id");
        assertDialect(SqlDialect.SPARK, "SELECT 'DELETE FROM ONLY orders USING expired' AS message");
    }

    @Test
    public void detectsPostgresRowsFromWithoutJsonbSignals() {
        String sql = "SELECT f.item, f.ordinality FROM ods.orders o"
                + " CROSS JOIN LATERAL ROWS FROM (unnest(o.quantities)) WITH ORDINALITY AS f(item)";
        LineageResult result = LineSql.parseScript(sql).get(0);
        assertEquals(SqlDialect.POSTGRESQL, result.getDialect());
        assertEquals(StatementType.SELECT, result.getStatementType());
        assertFalse(result.getDiagnostics().stream().anyMatch(d -> d.getSeverity() == DiagnosticSeverity.ERROR));
        assertEquals("quantities", result.getColumnLineage().get(0).getSources().get(0).getName());
        assertEquals(0, result.getColumnLineage().get(1).getSources().size());
    }

    @Test
    public void retriesDeleteUsingReturningWhenMySqlRejectsIt() {
        String sql = "DELETE FROM mart.orders USING staging.expired WHERE orders.id = expired.order_id"
                + " RETURNING orders.id, expired.reason AS deleted_reason";
        LineageResult result = LineSql.parseScript(sql).get(0);
        assertEquals(SqlDialect.POSTGRESQL, result.getDialect());
        assertEquals(StatementType.DELETE, result.getStatementType());
        assertEquals("orders", result.getOutputTables().get(0).getName());
        assertEquals("expired", result.getColumnLineage().get(1).getSources().get(0).getTable().getName());
        assertEquals(2, result.getColumnUsages().size());

        LineageResult cte = LineSql.parseScript("WITH q AS (SELECT order_id FROM staging.expired)"
                + " DELETE FROM mart.orders AS o USING q WHERE o.id = q.order_id RETURNING o.id").get(0);
        assertEquals(SqlDialect.POSTGRESQL, cte.getDialect());
        assertEquals(StatementType.DELETE, cte.getStatementType());
        assertEquals(2, cte.getInputTables().size());
        assertDialect(SqlDialect.MYSQL, "DELETE FROM o USING mart.orders o JOIN staging.expired e"
                + " ON o.id = e.order_id WHERE e.returning = 1");

        LineageResult hinted = LineSql.parseScript(sql, SqlDialect.MYSQL).get(0);
        assertEquals(SqlDialect.MYSQL, hinted.getDialect());
        assertTrue(hinted.getDiagnostics().stream().anyMatch(d -> "MYSQL_PARSE_ERROR".equals(d.getCode())));
    }

    @Test
    public void detectsHiveIcebergPartitionSpecifications() {
        String script = "CREATE EXTERNAL TABLE mart.events (event_time TIMESTAMP, user_id BIGINT)"
                + " PARTITIONED BY SPEC (DAY(event_time), BUCKET(16, user_id)) STORED BY ICEBERG;"
                + " ALTER TABLE mart.events SET PARTITION SPEC (MONTH(event_time), user_id);";
        List<LineageResult> results = LineSql.parseScript(script);
        assertEquals(2, results.size());
        assertEquals(StatementType.CREATE_TABLE, results.get(0).getStatementType());
        assertEquals(StatementType.ALTER_TABLE, results.get(1).getStatementType());
        for (LineageResult result : results) {
            assertEquals(SqlDialect.HIVE, result.getDialect());
            assertEquals("events", result.getOutputTables().get(0).getName());
            assertEquals(2, result.getColumnUsages().size());
            assertFalse(result.getDiagnostics().stream().anyMatch(d -> d.getSeverity() == DiagnosticSeverity.ERROR));
        }
    }

    @Test
    public void usesHiveIcebergContextForSharedTimeTravelSyntax() {
        String query = "SELECT e.id FROM mart.events FOR SYSTEM_VERSION AS OF 3369973735913135680 AS e";
        String script = "CREATE EXTERNAL TABLE mart.events (id BIGINT) STORED BY ICEBERG;" + query + ";";
        List<LineageResult> results = LineSql.parseScript(script);
        assertEquals(2, results.size());
        assertEquals(SqlDialect.HIVE, results.get(1).getDialect());
        assertEquals(StatementType.SELECT, results.get(1).getStatementType());
        assertEquals("events", results.get(1).getInputTables().get(0).getName());
        assertEquals("id", results.get(1).getColumnLineage().get(0).getSources().get(0).getName());
        assertDialect(SqlDialect.HIVE, "ALTER TABLE mart.events EXECUTE EXPIRE_SNAPSHOTS RETAIN LAST 3");
        assertDialect(SqlDialect.HIVE, "ALTER TABLE mart.events EXECUTE CHERRY_PICK 3369973735913135680");
    }

    @Test
    public void detectsSqlServerCreateOrAlterWithoutABatchSeparator() {
        String procedure = "CREATE OR ALTER PROC dbo.refresh_orders AS BEGIN SELECT id FROM dbo.orders; END";
        assertDialect(SqlDialect.SQLSERVER, procedure);
        List<LineageResult> script = LineSql.parseScript("-- deploy the routine\n" + procedure);
        assertEquals(1, script.size());
        assertEquals(SqlDialect.SQLSERVER, script.get(0).getDialect());
        assertEquals(StatementType.CREATE_ROUTINE, script.get(0).getStatementType());
        assertEquals(Collections.singletonList(new TableRef(null, "dbo", "orders")), script.get(0).getInputTables());
        assertDialect(SqlDialect.SQLSERVER,
                "CREATE OR ALTER FUNCTION dbo.constant_value() RETURNS int AS BEGIN RETURN 1; END");
        assertDialect(SqlDialect.SQLSERVER, "CREATE OR ALTER TRIGGER dbo.orders_after_insert "
                + "ON dbo.orders AFTER INSERT AS BEGIN SET NOCOUNT ON; END");
    }

    @Test
    public void appliesSqlServerUseToTheFollowingOutputStatement() {
        String update = "UPDATE target SET total = incoming.total OUTPUT inserted.total "
                + "FROM dbo.summary AS target JOIN dbo.delta AS incoming ON target.id = incoming.id";
        for (String database : Arrays.asList("warehouse", "[warehouse]")) {
            String script = "USE " + database + ";\n-- write the new total\n" + update + ";";
            List<LineageResult> results = LineSql.parseScript(script);
            assertEquals(2, results.size());
            assertEquals(SqlDialect.SQLSERVER, results.get(0).getDialect());
            assertEquals(StatementType.USE_SCHEMA, results.get(0).getStatementType());
            LineageResult write = results.get(1);
            assertEquals(SqlDialect.SQLSERVER, write.getDialect());
            assertEquals(StatementType.UPDATE, write.getStatementType());
            assertEquals(Collections.singletonList(new TableRef("warehouse", "dbo", "summary")),
                    write.getOutputTables());
            assertTrue(write.getInputTables().contains(new TableRef("warehouse", "dbo", "delta")));
        }

        String neutral = "USE warehouse; SELECT '" + update + "' AS example; SELECT id FROM dbo.summary";
        assertTrue(LineSql.parseScript(neutral).stream().allMatch(result -> result.getDialect() == SqlDialect.SPARK));
    }

    @Test
    public void keepsSqlServerProcAndAlterFunctionBodiesInOneBatch() {
        String body = " dbo.refresh_orders AS BEGIN SELECT id FROM dbo.orders; END;";
        for (String sql : java.util.Arrays.asList("CREATE PROC" + body, "ALTER PROC" + body,
                "ALTER FUNCTION dbo.order_count() RETURNS int AS "
                        + "BEGIN DECLARE @n int; SELECT @n = COUNT(*) FROM dbo.orders; RETURN @n; END;")) {
            List<LineageResult> results = LineSql.parseScript(sql);
            assertEquals(1, results.size());
            assertEquals(SqlDialect.SQLSERVER, results.get(0).getDialect());
            assertEquals(sql.startsWith("CREATE") ? StatementType.CREATE_ROUTINE : StatementType.ALTER_ROUTINE,
                    results.get(0).getStatementType());
            assertEquals(Collections.singletonList(new TableRef(null, "dbo", "orders")),
                    results.get(0).getInputTables());
        }
        assertFalse(LineSql.parse("ALTER FUNCTION public.f(integer) IMMUTABLE").getDialect() == SqlDialect.SQLSERVER);
    }

    @Test
    public void detectsSqlServerTableAndQueryHints() {
        String script = "SELECT o.id FROM dbo.orders AS o WITH (UPDLOCK, READPAST, ROWLOCK) WHERE o.status = 1;"
                + " SELECT o.id FROM dbo.orders AS o WHERE o.status = 1 OPTION (RECOMPILE, MAXDOP 2);";
        List<LineageResult> results = LineSql.parseScript(script);
        assertEquals(2, results.size());
        for (LineageResult result : results) {
            assertEquals(SqlDialect.SQLSERVER, result.getDialect());
            assertEquals(StatementType.SELECT, result.getStatementType());
            assertEquals("orders", result.getInputTables().get(0).getName());
            assertEquals("id", result.getColumnLineage().get(0).getSources().get(0).getName());
            assertEquals("status", result.getColumnUsages().get(0).getColumn().getName());
            assertFalse(result.getDiagnostics().stream().anyMatch(d -> d.getSeverity() == DiagnosticSeverity.ERROR));
        }
        LineageResult merge = LineSql.parse("MERGE dbo.orders WITH (HOLDLOCK) AS t USING dbo.changes AS s"
                + " ON t.id = s.id WHEN MATCHED THEN UPDATE SET t.status = s.status;");
        assertEquals(SqlDialect.SQLSERVER, merge.getDialect());
        assertEquals(StatementType.MERGE, merge.getStatementType());
        assertEquals("orders", merge.getOutputTables().get(0).getName());
        assertEquals("changes", merge.getColumnLineage().get(0).getSources().get(0).getTable().getName());
        LineageResult truncate = LineSql.parse("TRUNCATE TABLE dbo.events WITH (PARTITIONS (1, 3 TO 5))");
        assertEquals(SqlDialect.SQLSERVER, truncate.getDialect());
        assertEquals(StatementType.TRUNCATE_TABLE, truncate.getStatementType());
        assertEquals("events", truncate.getOutputTables().get(0).getName());
        assertFalse(truncate.getDiagnostics().stream().anyMatch(d -> d.getSeverity() == DiagnosticSeverity.ERROR));
        assertDialect(SqlDialect.SPARK, "SELECT 'FROM t WITH (HOLDLOCK)' AS text");
        assertDialect(SqlDialect.SPARK, "SELECT id FROM ods.t WHERE option(recompile)");
    }

    @Test
    public void detectsMultilineMySqlDuplicateKeyUpdates() {
        String sql = "INSERT INTO mart.events TABLE ods.new_events ORDER BY event_id LIMIT 100"
                + " ON\nDUPLICATE /* duplicate path */ KEY\nUPDATE touches = touches + 1;";
        LineageResult result = LineSql.parse(sql);
        assertEquals(SqlDialect.MYSQL, result.getDialect());
        assertEquals(StatementType.INSERT, result.getStatementType());
        assertEquals("new_events", result.getInputTables().get(0).getName());
        assertEquals("events", result.getOutputTables().get(0).getName());
        assertEquals("touches", result.getColumnLineage().get(0).getSources().get(0).getName());
        assertEquals("event_id", result.getColumnUsages().get(0).getColumn().getName());
        assertFalse(result.getDiagnostics().stream().anyMatch(d -> d.getSeverity() == DiagnosticSeverity.ERROR));
        assertDialect(SqlDialect.SPARK, "SELECT 'log: on duplicate key update ignored' AS msg");
    }

    @Test
    public void splitsPlainSqlBuffersInSqlPlusScripts() {
        String script = scriptFixture("/sql/oracle/sqlplus_slash_statements.sql");
        assertSqlPlusSlashStatements(LineSql.parseScript(script));
        assertSqlPlusSlashStatements(LineSql.parseScript(script.replace("\n", "\r\n"), SqlDialect.ORACLE));
        assertDialect(SqlDialect.SPARK, "SELECT 10\n/\n2 AS ratio FROM ods.values_table");
        assertDialect(SqlDialect.SPARK, "SELECT 'before\n/\nSELECT inside a literal' AS text");
    }

    private void assertSqlPlusSlashStatements(List<LineageResult> results) {
        assertEquals(3, results.size());
        assertEquals(StatementType.SELECT, results.get(0).getStatementType());
        assertEquals(2, results.get(0).getColumnLineage().get(0).getSources().size());
        assertEquals(StatementType.INSERT, results.get(1).getStatementType());
        assertEquals("audit", results.get(1).getOutputTables().get(0).getName());
        assertEquals("events", results.get(1).getInputTables().get(0).getName());
        assertEquals(StatementType.SELECT, results.get(2).getStatementType());
        assertEquals("audit", results.get(2).getInputTables().get(0).getName());
        for (LineageResult result : results) {
            assertEquals(SqlDialect.ORACLE, result.getDialect());
            assertFalse(result.getDiagnostics().stream().anyMatch(d -> d.getSeverity() == DiagnosticSeverity.ERROR));
        }
    }

    @Test
    public void expandsStaticSqlServerExecuteStatements() {
        LineageResult result = LineSql.parse("EXEC @status = [sys].[sp_executesql]"
                + " @stmt=N'SELECT id FROM dbo.events WHERE id = @id', @params=N'@id int', @id=42");
        assertEquals(SqlDialect.SQLSERVER, result.getDialect());
        assertEquals(StatementType.SELECT, result.getStatementType());
        assertEquals("events", result.getInputTables().get(0).getName());
        assertEquals("id", result.getColumnLineage().get(0).getSources().get(0).getName());
        assertEquals(1, result.getColumnUsages().size());

        LineageResult opaque = LineSql.parse("EXEC sys.sp_executesql @stmt=@sql");
        assertEquals(SqlDialect.SQLSERVER, opaque.getDialect());
        assertEquals(StatementType.CONTROL, opaque.getStatementType());
        assertTrue(opaque.getDiagnostics().stream().anyMatch(d -> "DYNAMIC_SQL_NOT_EXPANDED".equals(d.getCode())));
        LineageResult nonUnicode = LineSql.parse("EXEC sys.sp_executesql 'SELECT id FROM dbo.events'");
        assertEquals(StatementType.CONTROL, nonUnicode.getStatementType());
        assertTrue(nonUnicode.getInputTables().isEmpty());
        LineageResult ordinary = LineSql.parse("EXEC dbo.sp_executesql N'SELECT id FROM dbo.events'", SqlDialect.SQLSERVER);
        assertEquals(StatementType.CONTROL, ordinary.getStatementType());
        assertTrue(ordinary.getInputTables().isEmpty());
        assertTrue(ordinary.getDiagnostics().isEmpty());
    }

    @Test
    public void usesOracleSignalsAlongsideSharedQualifySyntax() {
        String sql = "SELECT o.id, ROW_NUMBER() OVER (PARTITION BY o.customer_id ORDER BY o.created_at) AS rn"
                + " FROM ods.orders o WHERE o.status = q'[active]' QUALIFY rn = 1";
        LineageResult result = LineSql.parse(sql);
        assertEquals(SqlDialect.ORACLE, result.getDialect());
        assertEquals(StatementType.SELECT, result.getStatementType());
        assertEquals("orders", result.getInputTables().get(0).getName());
        assertEquals(2, result.getColumnLineage().get(1).getSources().size());
        assertFalse(result.getDiagnostics().stream().anyMatch(d -> d.getSeverity() == DiagnosticSeverity.ERROR));
    }

    @Test
    public void detectsOracleDirectJoinDmlWithReturningTargets() {
        String sql = "DELETE FROM mart.orders o USING staging.expired e"
                + " WHERE o.id = e.order_id RETURNING o.id INTO :deleted_id;";
        LineageResult delete = LineSql.parse(sql);
        assertEquals(SqlDialect.ORACLE, delete.getDialect());
        assertEquals(StatementType.DELETE, delete.getStatementType());
        assertEquals("orders", delete.getOutputTables().get(0).getName());
        assertEquals("expired", delete.getInputTables().get(1).getName());
        assertEquals("orders", delete.getColumnLineage().get(0).getSources().get(0).getTable().getName());
        assertFalse(delete.getDiagnostics().stream().anyMatch(d -> d.getSeverity() == DiagnosticSeverity.ERROR));
        assertDialect(SqlDialect.ORACLE, "DELETE FROM mart.orders o FROM staging.expired e"
                + " WHERE o.id = e.order_id RETURN o.id BULK COLLECT INTO deleted_ids");
    }

    @Test
    public void detectsSqlServerJsonAggregationWithDialectSpecificSyntax() {
        String top = "SELECT TOP (5) e.segment, JSON_ARRAYAGG(e.payload ORDER BY e.created_at RETURNING JSON)"
                + " AS items FROM dbo.events e GROUP BY e.segment";
        String object = "SELECT JSON_OBJECTAGG(j.[key]:j.value RETURNING JSON) AS items"
                + " FROM dbo.events e CROSS APPLY OPENJSON(e.payload) j";
        for (String sql : new String[] {top, object}) {
            LineageResult result = LineSql.parse(sql);
            assertEquals(SqlDialect.SQLSERVER, result.getDialect());
            assertEquals(StatementType.SELECT, result.getStatementType());
            assertEquals("events", result.getInputTables().get(0).getName());
            assertFalse(result.getColumnLineage().isEmpty());
            assertFalse(result.getDiagnostics().stream().anyMatch(d -> d.getSeverity() == DiagnosticSeverity.ERROR));
        }
        assertDialect(SqlDialect.SQLSERVER, "SELECT id FROM dbo.events FOR JSON PATH");
        assertDialect(SqlDialect.SQLSERVER, "SELECT id FROM dbo.events FOR XML PATH('event')");
        assertDialect(SqlDialect.FLINK, "SELECT JSON_ARRAYAGG(payload) AS items FROM ods.events");
        assertDialect(SqlDialect.FLINK, "SELECT top(5) AS cap, JSON_ARRAYAGG(payload) AS items FROM ods.events");
    }

    @Test
    public void detectsPostgresJsonbReturningWithoutClaimingOtherJsonAggregates() {
        assertDialect(SqlDialect.POSTGRESQL, "SELECT json_arrayagg(e.payload ORDER BY e.seq"
                + " ABSENT ON NULL RETURNING jsonb) FROM events e");
        assertDialect(SqlDialect.POSTGRESQL, "SELECT json_objectagg(e.key VALUE e.payload"
                + " WITH UNIQUE KEYS RETURNING pg_catalog.jsonb) FROM events e");
        assertDialect(SqlDialect.SQLSERVER, "SELECT TOP (5) JSON_ARRAYAGG(payload) FROM events");
    }

    @Test
    public void usesOracleVectorSearchOptionsWithSharedDistanceOperators() {
        LineageResult nearest = LineSql.parse("SELECT id FROM search.items ORDER BY embedding <-> "
                + "TO_VECTOR('[1,2,3]', 3, FLOAT32) FETCH APPROX FIRST 5 ROWS ONLY WITH TARGET ACCURACY 90");
        assertEquals(SqlDialect.ORACLE, nearest.getDialect());
        assertEquals(StatementType.SELECT, nearest.getStatementType());
        assertEquals("embedding", nearest.getColumnUsages().get(0).getColumn().getName());
        assertDialect(SqlDialect.POSTGRESQL,
                "SELECT id FROM search.items ORDER BY embedding <-> '[1,2,3]' LIMIT 5");
    }

    @Test
    public void detectsOracleJsonAggregateOptions() {
        assertDialect(SqlDialect.ORACLE, "SELECT JSON_ARRAYAGG(e.payload ORDER BY e.seq"
                + " RETURNING VARCHAR2(1000 CHAR) STRICT) FROM app.events e");
        assertDialect(SqlDialect.ORACLE, "SELECT JSON_OBJECTAGG(KEY e.code VALUE e.payload"
                + " RETURNING CLOB STRICT WITH UNIQUE KEYS) FROM app.events e");
    }

    @Test
    public void tracksPostgreSqlPreparedStatementsDuringAutomaticDetection() {
        List<LineageResult> results = LineSql.parseScript(
                "SELECT id FROM public.accounts; PREPARE lookup(integer) AS "
                        + "SELECT id FROM ods.events WHERE id = $1; EXECUTE lookup(2); "
                        + "DEALLOCATE ALL; EXECUTE lookup(3)");
        assertEquals(5, results.size());
        for (LineageResult result : results) {
            assertEquals(SqlDialect.POSTGRESQL, result.getDialect());
            assertTrue(result.getDiagnostics().isEmpty());
        }
        LineageResult execute = results.get(2);
        assertEquals("events", execute.getInputTables().get(0).getName());
        assertEquals("id", execute.getColumnUsages().get(0).getColumn().getName());
        assertTrue(results.get(4).getInputTables().isEmpty());
        assertDialect(SqlDialect.POSTGRESQL, "PREPARE \"CaseSensitive\" (numeric(10,2)) AS SELECT $1");
        assertDialect(SqlDialect.SPARK, "SELECT 'a; PREPARE test AS SELECT 1;' AS note");
    }

    @Test
    public void detectsPostgreSqlExplainOptions() {
        assertDialect(SqlDialect.POSTGRESQL, "EXPLAIN (GENERIC_PLAN) SELECT id FROM public.events WHERE id = $1");
        assertDialect(SqlDialect.POSTGRESQL, "EXPLAIN (ANALYZE, SERIALIZE BINARY) SELECT id FROM public.events");
        assertDialect(SqlDialect.POSTGRESQL, "EXPLAIN (MEMORY ON) SELECT id FROM public.events");
        assertDialect(SqlDialect.POSTGRESQL,
                "EXPLAIN (COSTS OFF) DECLARE event_cursor CURSOR FOR SELECT id FROM public.events");
        assertDialect(SqlDialect.SPARK, "SELECT 'EXPLAIN (GENERIC_PLAN)' AS note");
    }

    @Test
    public void detectsPostgreSqlSearchPathCommands() {
        assertDialect(SqlDialect.POSTGRESQL, "SET SCHEMA 'reporting'");
        assertDialect(SqlDialect.POSTGRESQL, "SET LOCAL search_path TO app, public");
        assertDialect(SqlDialect.POSTGRESQL, "SET SESSION search_path = DEFAULT");
        assertDialect(SqlDialect.POSTGRESQL, "RESET search_path");
        assertDialect(SqlDialect.SPARK, "SELECT 'SET LOCAL search_path TO app' AS note");
    }

    @Test
    public void detectsCatalogSwitchesFromNativeCommands() {
        assertDialect(SqlDialect.SPARK, "SET CATALOG `lake`");
        assertDialect(SqlDialect.FLINK, "USE CATALOG lake");
        assertDialect(SqlDialect.SPARK, "SET catalog=lake");
        List<LineageResult> starRocks = LineSql.parseScript(
                "SET CATALOG lake; USE CATALOG lake; USE ads; SELECT o.id FROM orders o;"
                        + "SELECT id FROM orders TEMPORARY PARTITION (p1)");
        for (LineageResult result : starRocks) {
            assertEquals(SqlDialect.STARROCKS, result.getDialect());
        }
        TableRef input = starRocks.get(3).getInputTables().get(0);
        assertEquals("lake", input.getCatalog());
        assertEquals("ads", input.getSchema());
        assertEquals("orders", input.getName());
    }

    @Test
    public void carriesMySqlSessionStateToPreparedSqlDuringAutomaticDetection() {
        List<LineageResult> results = LineSql.parseScript(
                "USE sales; SET @statement_text = 'SELECT id FROM orders WHERE state = ?'; "
                        + "PREPARE read_orders FROM @statement_text");
        assertEquals(3, results.size());
        for (LineageResult result : results) {
            assertEquals(SqlDialect.MYSQL, result.getDialect());
            assertTrue(result.getDiagnostics().isEmpty());
        }
        LineageResult prepared = results.get(2);
        TableRef source = prepared.getInputTables().get(0);
        assertEquals("sales", source.getSchema());
        assertEquals("orders", source.getName());
        assertEquals("id", prepared.getColumnLineage().get(0).getSources().get(0).getName());
        assertEquals("state", prepared.getColumnUsages().get(0).getColumn().getName());
        assertDialect(SqlDialect.SPARK, "SELECT 'text; PREPARE stmt FROM @fake;' AS note");
        assertDialect(SqlDialect.SPARK, "SELECT 1 /* PREPARE stmt FROM @fake; */");
    }

    @Test
    public void detectsPreparedSqlForms() {
        assertDialect(SqlDialect.MYSQL, "PREPARE stmt FROM 'SELECT id FROM app.users WHERE status = ?'");
        assertDialect(SqlDialect.MYSQL, "PREPARE stmt FROM @runtime_sql");
        assertDialect(SqlDialect.STARROCKS, "PREPARE stmt FROM SELECT id FROM app.users WHERE status = ?");
    }

    @Test
    public void usesStarRocksPreparedQueryEvidenceForEarlierSessionCommands() {
        String script = "USE CATALOG lake; USE staging; PREPARE lookup FROM "
                + "SELECT id FROM events WHERE kind = ?; USE reporting; EXECUTE lookup USING @kind; "
                + "PREPARE another FROM 'SELECT id FROM snapshots'; EXECUTE another";
        List<LineageResult> results = LineSql.parseScript(script);
        assertEquals(7, results.size());
        for (LineageResult result : results) {
            assertEquals(SqlDialect.STARROCKS, result.getDialect());
            assertTrue(result.getDiagnostics().isEmpty());
        }
        assertEquals(new TableRef("lake", "staging", "events"), results.get(4).getInputTables().get(0));
        assertEquals("kind", results.get(4).getColumnUsages().get(0).getColumn().getName());
        assertEquals(new TableRef("lake", "reporting", "snapshots"), results.get(6).getInputTables().get(0));
        assertDialect(SqlDialect.MYSQL, "PREPARE stmt FROM 'SELECT id FROM app.users'");
        List<LineageResult> literal = LineSql.parseScript(
                "SELECT 'x; PREPARE stmt FROM SELECT id FROM app.users;'; SELECT id FROM app.users");
        assertEquals(SqlDialect.SPARK, literal.get(1).getDialect());
    }

    @Test
    public void usesFlinkConnectorSyntaxWithoutClaimingStringData() {
        assertDialect(SqlDialect.POSTGRESQL, "INSERT INTO app.events(id, note) VALUES(1, 'connector')"
                + " ON CONFLICT DO NOTHING");
        assertDialect(SqlDialect.SPARK, "SELECT 'connector' AS note FROM app.events");
        assertDialect(SqlDialect.SPARK, "SELECT '/*+ OPTIONS (''connector''=''kafka'') */' AS note");
        assertDialect(SqlDialect.FLINK, "CREATE TABLE s (id INT)"
                + " WITH ('format'='json', 'connector.type'='kafka')");
        assertDialect(SqlDialect.FLINK, "SELECT id FROM s /*+ OPTIONS('scan.startup.mode'='latest-offset') */");
        assertDialect(SqlDialect.FLINK, "ALTER TABLE `warehouse`.`events` RESET ('format')");
        assertDialect(SqlDialect.FLINK, "ALTER TABLE IF EXISTS app.events SET ('connector'='kafka')");

        List<LineageResult> results = LineSql.parseScript("CREATE TABLE s (id INT)"
                + " WITH ('format'='json', 'connector'='kafka');"
                + " INSERT INTO t SELECT id FROM s ON CONFLICT DO NOTHING;");
        assertEquals(2, results.size());
        assertEquals(SqlDialect.FLINK, results.get(1).getDialect());
        assertEquals(StatementType.INSERT, results.get(1).getStatementType());
    }

    @Test
    public void keepsFlinkCompilePlanSetWithNativeIfNotExistsPlacement() {
        List<LineageResult> script = LineSql.parseScript(
                "COMPILE PLAN 'file:///tmp/orders;daily.json' IF NOT EXISTS FOR STATEMENT SET BEGIN "
                + "INSERT INTO mart.orders (event_id) SELECT id FROM ods.orders;"
                + "INSERT INTO mart.audit (event_id) SELECT order_id FROM ods.audit; END; "
                + "SELECT id FROM ods.events;");
        assertEquals(2, script.size());
        LineageResult plan = script.get(0);
        assertEquals(SqlDialect.FLINK, plan.getDialect());
        assertEquals(StatementType.READ_METADATA, plan.getStatementType());
        assertTrue(plan.getDiagnostics().isEmpty());
        assertEquals(2, plan.getColumnLineage().size());
        assertEquals("order_id", plan.getColumnLineage().get(1).getSources().get(0).getName());
        assertEquals(StatementType.SELECT, script.get(1).getStatementType());
    }

    @Test
    public void recordsFlinkStatisticsColumnsAndPartitionKeys() {
        List<LineageResult> results = LineSql.parseScript(
                "CREATE TABLE lake.staging.orders (id BIGINT, amount DECIMAL(12,2), day_key STRING) "
                + "PARTITIONED BY (day_key) WITH ('connector'='filesystem', 'path'='file:///tmp/orders', 'format'='csv'); "
                + "ANALYZE TABLE lake.staging.orders PARTITION (day_key='2026-11-17') COMPUTE STATISTICS FOR ALL COLUMNS; "
                + "SHOW PARTITIONS lake.staging.orders PARTITION (day_key='2026-11-17');", SqlDialect.FLINK);
        assertEquals(3, results.size());
        LineageResult analyze = results.get(1);
        assertEquals(StatementType.READ_METADATA, analyze.getStatementType());
        assertTrue(analyze.getDiagnostics().isEmpty());
        assertEquals(3, analyze.getColumnUsages().size());
        assertEquals(new TableRef("lake", "staging", "orders"), analyze.getColumnUsages().get(0).getColumn().getTable());
        assertEquals("day_key", analyze.getColumnUsages().get(0).getColumn().getName());
        assertEquals("id", analyze.getColumnUsages().get(1).getColumn().getName());
        assertEquals("amount", analyze.getColumnUsages().get(2).getColumn().getName());
        LineageResult show = results.get(2);
        assertEquals(StatementType.READ_METADATA, show.getStatementType());
        assertEquals("day_key", show.getColumnUsages().get(0).getColumn().getName());
    }

    @Test
    public void detectsAndSplitsFlinkCompileAndExecutePlans() {
        String plan = "COMPILE AND EXECUTE PLAN 'file:///tmp/daily;orders.json' FOR ";
        LineageResult single = LineSql.parse(plan
                + "INSERT INTO mart.orders (event_id) SELECT id FROM ods.orders ON CONFLICT DO NOTHING");
        assertEquals(SqlDialect.FLINK, single.getDialect());
        assertEquals(StatementType.INSERT, single.getStatementType());
        assertTrue(single.getDiagnostics().isEmpty());
        assertEquals("event_id", single.getColumnLineage().get(0).getTarget().getName());

        List<LineageResult> script = LineSql.parseScript(plan + "STATEMENT SET BEGIN "
                + "INSERT INTO mart.orders SELECT id FROM ods.orders;"
                + "INSERT INTO mart.audit SELECT order_id FROM ods.audit; END; "
                + "EXECUTE PLAN 'file:///tmp/daily;orders.json';");
        assertEquals(2, script.size());
        LineageResult combined = script.get(0);
        assertEquals(SqlDialect.FLINK, combined.getDialect());
        assertEquals(StatementType.INSERT, combined.getStatementType());
        assertTrue(combined.getDiagnostics().isEmpty());
        assertEquals(2, combined.getOutputTables().size());
        assertEquals(2, combined.getColumnLineage().size());
        assertEquals(StatementType.CONTROL, script.get(1).getStatementType());
    }

    @Test
    public void detectsFlinkExecuteQueriesWithoutClaimingPreparedExecution() {
        LineageResult result = LineSql.parse("EXECUTE SELECT id AS event_id FROM ods.events WHERE active");
        assertEquals(SqlDialect.FLINK, result.getDialect());
        assertEquals(StatementType.SELECT, result.getStatementType());
        assertTrue(result.getDiagnostics().isEmpty());
        assertEquals("event_id", result.getColumnLineage().get(0).getTarget().getName());
        assertEquals("active", result.getColumnUsages().get(0).getColumn().getName());

        LineageResult explanation = LineSql.parse("EXPLAIN PLAN FOR EXECUTE SELECT id FROM ods.events");
        assertEquals(SqlDialect.FLINK, explanation.getDialect());
        assertEquals(StatementType.READ_METADATA, explanation.getStatementType());
        assertTrue(explanation.getDiagnostics().isEmpty());

        List<LineageResult> postgres = LineSql.parseScript(
                "PREPARE \"select\" AS SELECT id FROM ods.events; EXECUTE \"select\";");
        assertEquals(2, postgres.size());
        assertEquals(SqlDialect.POSTGRESQL, postgres.get(1).getDialect());
        assertEquals("id", postgres.get(1).getColumnLineage().get(0).getTarget().getName());
    }

    @Test
    public void detectsFlinkExecuteInsertWithSharedConflictSyntax() {
        String insert = "INSERT INTO mart.events (event_id) SELECT id FROM ods.events WHERE active"
                + " ON CONFLICT DO NOTHING";
        LineageResult result = LineSql.parse("EXECUTE " + insert);
        assertEquals(SqlDialect.FLINK, result.getDialect());
        assertEquals(StatementType.INSERT, result.getStatementType());
        assertTrue(result.getDiagnostics().isEmpty());
        assertEquals("event_id", result.getColumnLineage().get(0).getTarget().getName());
        assertEquals("id", result.getColumnLineage().get(0).getSources().get(0).getName());
        assertDialect(SqlDialect.POSTGRESQL, insert);
        assertDialect(SqlDialect.FLINK, "EXECUTE INSERT OVERWRITE mart.events SELECT id FROM ods.events");
        assertDialect(SqlDialect.SPARK, "SELECT 'EXECUTE INSERT INTO mart.events' AS note");
        List<LineageResult> script = LineSql.parseScript("SELECT 1; EXECUTE " + insert + "; " + insert);
        assertEquals(3, script.size());
        assertEquals(SqlDialect.FLINK, script.get(1).getDialect());
        assertEquals(SqlDialect.FLINK, script.get(2).getDialect());
    }

    @Test
    public void usesFlinkSessionOptionsToResolveSharedConflictSyntax() {
        String insert = "INSERT INTO mart.events SELECT id FROM ods.events ON CONFLICT DO NOTHING";
        List<LineageResult> results = LineSql.parseScript("SELECT 1;"
                + " SET 'execution.runtime-mode' = 'streaming'; " + insert + "; "
                + "INSERT INTO mart.events VALUES (2) ON CONFLICT DO NOTHING RETURNING id");
        assertEquals(4, results.size());
        assertEquals(SqlDialect.FLINK, results.get(1).getDialect());
        LineageResult write = results.get(2);
        assertEquals(SqlDialect.FLINK, write.getDialect());
        assertEquals(StatementType.INSERT, write.getStatementType());
        assertTrue(write.getDiagnostics().isEmpty());
        assertEquals("events", write.getInputTables().get(0).getName());
        assertEquals("id", write.getColumnLineage().get(0).getSources().get(0).getName());
        assertEquals(SqlDialect.POSTGRESQL, results.get(3).getDialect());

        assertDialect(SqlDialect.FLINK, "SET 'sql-client.execution.result-mode' = 'tableau'");
        assertDialect(SqlDialect.FLINK, "RESET 'table.local-time-zone'");
        assertDialect(SqlDialect.POSTGRESQL, insert);
        List<LineageResult> literal = LineSql.parseScript(
                "SELECT 'note; SET ''execution.runtime-mode'' = ''streaming'';'; " + insert);
        assertEquals(SqlDialect.POSTGRESQL, literal.get(1).getDialect());
    }

    @Test
    public void distinguishesOracleUsecaseDomainDropFromPostgresIdentifiers() {
        assertDialect(SqlDialect.ORACLE, "DROP USECASE DOMAIN IF EXISTS workflow.ticket_status");
        assertDialect(SqlDialect.ORACLE, "DROP DOMAIN \"workflow\".\"force\" FORCE PRESERVE");
        assertDialect(SqlDialect.ORACLE, "DROP DOMAIN USECASE IF EXISTS workflow.ticket_status FORCE PRESERVE");
        assertDialect(SqlDialect.POSTGRESQL, "DROP DOMAIN force");
        assertDialect(SqlDialect.POSTGRESQL, "DROP DOMAIN IF EXISTS workflow.force RESTRICT");
        assertDialect(SqlDialect.POSTGRESQL, "DROP DOMAIN usecase");
    }

    @Test
    public void detectsStarRocksGroupingAliasSettingsInAutoMode() {
        assertDialect(SqlDialect.STARROCKS, "SET enable_groupby_use_output_alias = true");
        assertDialect(SqlDialect.STARROCKS, "SET @@session.enable_groupby_use_output_alias = true");
        assertDialect(SqlDialect.STARROCKS,
                "SELECT /*+ SET_VAR(enable_groupby_use_output_alias=true) */ amount AS status "
                        + "FROM sales.orders GROUP BY status");
        assertDialect(SqlDialect.SPARK, "SELECT 'SET enable_groupby_use_output_alias = true' AS note");
    }

    @Test
    public void inheritsNativeRecursiveCteSettingsAcrossScripts() {
        String recursive = "WITH RECURSIVE walk(n) AS"
                + " (SELECT 1 UNION ALL SELECT n + 1 FROM walk WHERE n < 3) SELECT n FROM walk";
        List<LineageResult> starrocks = LineSql.parseScript("SET enable_recursive_cte = TRUE; " + recursive);
        assertEquals(2, starrocks.size());
        assertEquals(SqlDialect.STARROCKS, starrocks.get(0).getDialect());
        assertEquals(SqlDialect.STARROCKS, starrocks.get(1).getDialect());
        assertEquals(StatementType.SELECT, starrocks.get(1).getStatementType());
        List<LineageResult> mysql = LineSql.parseScript("SET SESSION cte_max_recursion_depth = 8; " + recursive);
        assertEquals(2, mysql.size());
        assertEquals(SqlDialect.MYSQL, mysql.get(0).getDialect());
        assertEquals(SqlDialect.MYSQL, mysql.get(1).getDialect());
        assertEquals(StatementType.SELECT, mysql.get(1).getStatementType());
        assertDialect(SqlDialect.SPARK, "SELECT 'SET enable_recursive_cte = TRUE' AS note");
    }

    @Test
    public void detectsOracleRecursiveSubqueryFactoringOptions() {
        assertDialect(SqlDialect.ORACLE, "WITH walk(n) AS (SELECT 1 FROM dual"
                + " UNION ALL SELECT n + 1 FROM walk WHERE n < 4)"
                + " SEARCH DEPTH FIRST BY n SET seq CYCLE n SET seen TO 'Y' DEFAULT 'N'"
                + " SELECT n, seq, seen FROM walk");
        assertDialect(SqlDialect.ORACLE, "WITH walk(n) AS (SELECT id FROM app.nodes"
                + " UNION ALL SELECT n + 1 FROM walk WHERE n < 4)"
                + " CYCLE n SET seen TO 'Y' DEFAULT 'N' SELECT n, seen FROM walk");
    }

    @Test
    public void detectsPostgresRecursiveCteSearchAndCycleOptions() {
        assertDialect(SqlDialect.POSTGRESQL, "WITH RECURSIVE walk(n) AS"
                + " (SELECT 1 UNION ALL SELECT n + 1 FROM walk WHERE n < 4)"
                + " SEARCH BREADTH FIRST BY n SET seq CYCLE n SET seen USING path"
                + " SELECT n, seq, seen FROM walk");
    }

    @Test
    public void detectsSparkRecursiveCteLevelLimit() {
        assertDialect(SqlDialect.SPARK, "WITH RECURSIVE walk(n) MAX RECURSION LEVEL 8 AS"
                + " (SELECT 1 UNION ALL SELECT n + 1 FROM walk WHERE n < 4) SELECT n FROM walk");
    }

    @Test
    public void detectsSqlServerFullTextTableRelation() {
        String freetext = "SELECT hits.rank FROM FREETEXTTABLE(dbo.documents, body, 'data governance') AS hits";
        String contains = "SELECT hits.rank FROM dbo.documents AS doc "
                + "INNER JOIN CONTAINSTABLE([dbo].[documents], title, 'lineage') AS hits ON hits.[key] = doc.id";
        for (String sql : Arrays.asList(freetext, contains)) {
            LineageResult result = LineSql.parse(sql);
            assertEquals(SqlDialect.SQLSERVER, result.getDialect());
            assertEquals(StatementType.SELECT, result.getStatementType());
            TableRef documents = new TableRef(null, "dbo", "documents");
            assertEquals(Collections.singletonList(documents), result.getInputTables());
            assertTrue(result.getColumnUsages().stream().anyMatch(usage -> usage.getType() == ColumnUsageType.WHERE
                    && documents.equals(usage.getColumn().getTable())
                    && Arrays.asList("body", "title").contains(usage.getColumn().getName())));
            assertTrue(result.getDiagnostics().stream().noneMatch(diagnostic ->
                    diagnostic.getSeverity() == DiagnosticSeverity.ERROR));
        }
        assertDialect(SqlDialect.SPARK,
                "SELECT 'FROM FREETEXTTABLE(dbo.documents, body, search_term)' AS example");
        assertDialect(SqlDialect.SPARK, "SELECT 1 /* JOIN CONTAINSTABLE(dbo.documents, body, search_term) */");
    }

    @Test
    public void detectsSqlServerExternalModelsAndEmbeddingSyntax() {
        assertDialect(SqlDialect.SQLSERVER, "SELECT AI_GENERATE_EMBEDDINGS(body USE MODEL encode_text"
                + " PARAMETERS @settings) AS embedding FROM dbo.documents");
        assertDialect(SqlDialect.SQLSERVER, "SELECT chunk FROM AI_GENERATE_CHUNKS("
                + "SOURCE = @text, CHUNK_TYPE = FIXED, CHUNK_SIZE = 16)");
        assertDialect(SqlDialect.SQLSERVER, "DROP EXTERNAL MODEL encode_text");
        assertDialect(SqlDialect.SPARK, "SELECT 'AI_GENERATE_EMBEDDINGS(x USE MODEL m)' AS example");
    }

    @Test
    public void keepsOracleAnonymousBlocksWithDistinctProceduralSyntaxIntact() {
        String declare = "DECLARE threshold NUMBER := 1; BEGIN "
                + "INSERT INTO mart.audit SELECT id FROM ods.orders WHERE score > threshold; END;";
        for (String sql : java.util.Arrays.asList(declare,
                "BEGIN NULL; END;",
                "BEGIN DBMS_STATS.GATHER_TABLE_STATS(ownname => 'MART', tabname => 'USERS'); END;",
                "BEGIN RAISE; EXCEPTION WHEN OTHERS THEN NULL; END;",
                "BEGIN FOR item IN (SELECT id FROM ods.orders) LOOP NULL; END LOOP; END;",
                "BEGIN EXECUTE IMMEDIATE 'DELETE FROM mart.audit'; END;")) {
            List<LineageResult> results = LineSql.parseScript(sql);
            assertEquals(sql, 1, results.size());
            assertEquals(sql, SqlDialect.ORACLE, results.get(0).getDialect());
            assertFalse(sql, results.get(0).getDiagnostics().stream()
                    .anyMatch(diagnostic -> diagnostic.getSeverity() == DiagnosticSeverity.ERROR));
        }
        LineageResult block = LineSql.parseScript(declare).get(0);
        assertEquals(Collections.singletonList(new TableRef(null, "ods", "orders")), block.getInputTables());
        assertEquals(Collections.singletonList(new TableRef(null, "mart", "audit")), block.getOutputTables());
        assertFalse(LineSql.parse("BEGIN TRANSACTION").getDialect() == SqlDialect.ORACLE);
        assertFalse(LineSql.parse("BEGIN PRINT 'EXCEPTION WHEN OTHERS'; END;").getDialect() == SqlDialect.ORACLE);
        assertFalse(LineSql.parse("DECLARE @n int; SET @n = 1;").getDialect() == SqlDialect.ORACLE);
    }

    @Test
    public void recognizesOracleRoutineAndMaterializedViewCompilation() {
        for (String sql : Arrays.asList("ALTER PROCEDURE mart.refresh_orders COMPILE",
                "ALTER FUNCTION \"sales ops\".\"calc discount\" COMPILE DEBUG REUSE SETTINGS")) {
            LineageResult result = LineSql.parse(sql);
            assertEquals(SqlDialect.ORACLE, result.getDialect());
            assertEquals(StatementType.ALTER_ROUTINE, result.getStatementType());
            assertTrue(result.getInputTables().isEmpty());
            assertTrue(result.getOutputTables().isEmpty());
        }
        LineageResult view = LineSql.parse("ALTER MATERIALIZED VIEW mart.orders_summary COMPILE");
        assertEquals(SqlDialect.ORACLE, view.getDialect());
        assertEquals(StatementType.ALTER_TABLE, view.getStatementType());
        assertEquals(Collections.singletonList(new TableRef(null, "mart", "orders_summary")), view.getOutputTables());

        assertDialect(SqlDialect.SPARK, "SELECT 'ALTER PROCEDURE mart.refresh_orders COMPILE' AS example");
        assertDialect(SqlDialect.SQLSERVER,
                "CREATE OR ALTER PROC dbo.refresh_orders AS BEGIN SELECT id FROM dbo.orders; END");
    }

    @Test
    public void detectsOraclePackagesAndKeepsTheirBodiesTogether() {
        String specification = "CREATE OR REPLACE PACKAGE app.orders_pkg AS PROCEDURE refresh_orders; END orders_pkg;";
        String body = "CREATE OR REPLACE PACKAGE BODY app.orders_pkg AS PROCEDURE refresh_orders IS "
                + "BEGIN NULL; END refresh_orders; END orders_pkg;";
        for (String sql : new String[]{specification, body}) {
            List<LineageResult> results = LineSql.parseScript(sql);
            assertEquals(1, results.size());
            assertEquals(SqlDialect.ORACLE, results.get(0).getDialect());
            assertEquals(StatementType.CREATE_ROUTINE, results.get(0).getStatementType());
            assertTrue(results.get(0).getDiagnostics().stream().noneMatch(d -> d.getSeverity() == DiagnosticSeverity.ERROR));
        }
        assertDialect(SqlDialect.ORACLE, "ALTER PACKAGE app.orders_pkg COMPILE BODY");
        assertDialect(SqlDialect.ORACLE, "DROP PACKAGE BODY app.orders_pkg");
    }

    @Test
    public void distinguishesSqlServerAndOracleVectorSyntax() {
        assertDialect(SqlDialect.SQLSERVER, "CREATE VECTOR INDEX vec_idx ON dbo.docs (vec)"
                + " WITH (METRIC = 'cosine', TYPE = 'DiskANN')");
        assertDialect(SqlDialect.SQLSERVER, "CREATE VECTOR INDEX vec_idx ON dbo.docs (vec)");
        assertDialect(SqlDialect.ORACLE, "CREATE VECTOR INDEX vec_idx ON app.docs (vec)"
                + " ORGANIZATION INMEMORY NEIGHBOR GRAPH");
        assertDialect(SqlDialect.SQLSERVER, "SELECT search.distance FROM VECTOR_SEARCH(TABLE = dbo.docs,"
                + " COLUMN = vec, SIMILAR_TO = @needle, METRIC = 'cosine', TOP_N = 3) search");
        assertDialect(SqlDialect.SPARK, "SELECT 'VECTOR_SEARCH(TABLE = docs)' AS example");
    }

    @Test
    public void distinguishesExactVectorSignaturesFromNullSafeEquality() {
        assertDialect(SqlDialect.ORACLE, "SELECT d.embedding <=> TO_VECTOR(q.text, 8, FLOAT32, DENSE)"
                + " FROM app.docs d CROSS JOIN app.queries q");
        assertDialect(SqlDialect.ORACLE, "SELECT FROM_VECTOR(embedding RETURNING CLOB FORMAT SPARSE)"
                + " FROM app.docs");
        assertDialect(SqlDialect.POSTGRESQL, "SELECT embedding <=> '[1,2,3]'::halfvec FROM app.docs");
        assertDialect(SqlDialect.SQLSERVER, "SELECT VECTOR_DISTANCE('cosine', left_vector, right_vector)"
                + " AS distance FROM docs");
        assertDialect(SqlDialect.SQLSERVER, "CREATE TABLE dbo.docs (embedding VECTOR(32, FLOAT16))");
        assertDialect(SqlDialect.SPARK, "SELECT a <=> b AS matches FROM docs");
        assertDialect(SqlDialect.SPARK, "SELECT 'VECTOR_DISTANCE(''cosine'',a,b)' AS example");
        assertDialect(SqlDialect.SPARK, "SELECT \"VECTOR_DISTANCE('cosine',a,b)\" AS example");
    }

    @Test
    public void detectsOracleVectorSchemasWithoutClaimingOtherVectorFunctions() {
        assertDialect(SqlDialect.ORACLE, "CREATE VECTOR INDEX doc_ivf_idx ON docs (embedding)"
                + " INCLUDE (category_id) ORGANIZATION NEIGHBOR PARTITIONS"
                + " WITH TARGET ACCURACY 90 DISTANCE COSINE");
        assertDialect(SqlDialect.ORACLE, "CREATE TABLE docs (embedding VECTOR(*, FLOAT32, SPARSE))");
        assertDialect(SqlDialect.SPARK, "SELECT vector(384, float32) FROM docs");
    }

    @Test
    public void detectsPostgresVectorOperatorsWithoutStealingNullSafeEquality() {
        LineageResult nearest = LineSql.parse("SELECT id FROM search.items "
                + "ORDER BY embedding <-> '[1,2,3]' LIMIT 5");
        assertEquals(SqlDialect.POSTGRESQL, nearest.getDialect());
        assertEquals(StatementType.SELECT, nearest.getStatementType());
        assertEquals("embedding", nearest.getColumnUsages().get(0).getColumn().getName());

        assertDialect(SqlDialect.POSTGRESQL, "SELECT a OPERATOR(pg_catalog.=) b AS same_value FROM ods.pairs");
        assertDialect(SqlDialect.SPARK, "SELECT a <=> b AS same_value FROM ods.pairs");
        assertDialect(SqlDialect.SPARK, "SELECT 'embedding <-> vector' AS note");
        LineageResult index = LineSql.parse("CREATE INDEX ON search.items "
                + "USING hnsw (embedding vector_cosine_ops)");
        assertEquals(SqlDialect.POSTGRESQL, index.getDialect());
        assertEquals(StatementType.ALTER_TABLE, index.getStatementType());
        assertEquals("embedding", index.getColumnUsages().get(0).getColumn().getName());
    }

    @Test
    public void ignoresStorageAndVendorSyntaxInsideQuotedText() {
        assertDialect(SqlDialect.SPARK, "SELECT 'FROM dual CONNECT BY parent_id' AS note");
        assertDialect(SqlDialect.SPARK, "SELECT 'WITH (NOLOCK) and OPENJSON(value)' AS note");
        assertDialect(SqlDialect.SPARK, "SELECT 'row format delimited and stored as orc' AS note");
        assertDialect(SqlDialect.SPARK, "SELECT \"[warehouse]\" AS note");
        assertDialect(SqlDialect.ORACLE, "SELECT 1 FROM dual");
        assertDialect(SqlDialect.SQLSERVER, "SELECT [id] FROM dbo.orders WITH (NOLOCK)");
        assertDialect(SqlDialect.HIVE, "CREATE TABLE mart.orders (id BIGINT) STORED AS ORC");
    }

    @Test
    public void ignoresMySqlAndOceanBaseMarkersInsideQuotedText() {
        assertDialect(SqlDialect.SPARK, "SELECT 'OceanBase and ob_read_consistency' AS note");
        assertDialect(SqlDialect.SPARK, "SELECT 'DIV, MOD and LIMIT 1, 2' AS note");
        assertDialect(SqlDialect.SPARK, "SELECT \"payload ->> '$.item'\" AS note");
        assertDialect(SqlDialect.MYSQL, "SELECT payload->>'$.item' FROM ods.events");
        assertDialect(SqlDialect.MYSQL, "SELECT total DIV 3 FROM ods.events");
        assertDialect(SqlDialect.OCEANBASE, "SELECT id FROM oceanbase.__all_table");
        assertDialect(SqlDialect.OCEANBASE, "SELECT id FROM `oceanbase`.`__all_table`");
        assertDialect(SqlDialect.SPARK, "SELECT 'oceanbase.__all_table' AS note");
        assertDialect(SqlDialect.SPARK, "SELECT ob_read_consistency FROM ods.metrics");
        assertDialect(SqlDialect.OCEANBASE, "SET GLOBAL ob_read_consistency = 'STRONG'");
    }

    @Test
    public void ignoresSparkSignaturesInsidePlainStringLiterals() {
        LineageResult literal = LineSql.parse("SELECT 'using and explode(x)' AS note");
        assertEquals(SqlDialect.SPARK, literal.getDialect());
        assertEquals(0.50, literal.getDialectConfidence(), 0.001);
        assertTrue(literal.getDiagnostics().isEmpty());

        LineageResult expression = LineSql.parse("SELECT explode(items) FROM ods.orders");
        assertEquals(SqlDialect.SPARK, expression.getDialect());
        assertTrue(expression.getDialectConfidence() > 0.50);

        LineageResult substitution = LineSql.parse("SELECT '${bizdate}' AS ds");
        assertEquals(SqlDialect.SPARK, substitution.getDialect());
        assertTrue(substitution.getDialectConfidence() > 0.50);
    }

    @Test
    public void treatsExtractAsSharedSyntaxAlongsideSparkTryCast() {
        LineageResult result = LineSql.parse("SELECT EXTRACT(DAY FROM event_time) AS event_day, "
                + "TRY_CAST(NULLIF(TRIM(raw_ts), '') AS TIMESTAMP) AS parsed_at FROM app.events");
        assertEquals(SqlDialect.SPARK, result.getDialect());
        assertEquals(StatementType.SELECT, result.getStatementType());
        assertTrue(result.getDiagnostics().isEmpty());
        assertEquals("events", result.getInputTables().get(0).getName());
        assertEquals("event_time", result.getColumnLineage().get(0).getSources().get(0).getName());
        assertEquals("raw_ts", result.getColumnLineage().get(1).getSources().get(0).getName());

        assertDialect(SqlDialect.FLINK, "SELECT FLOOR(event_time TO MINUTE), "
                + "EXTRACT(DAY FROM event_time) FROM app.events");
    }

    @Test
    public void detectsStarRocksNativeIndexesAndBracketedJoinHints() {
        LineageResult join = LineSql.parse(
                "SELECT o.amount FROM ods.users u JOIN [broadcast] dwd.orders o ON u.id = o.user_id");
        assertEquals(SqlDialect.STARROCKS, join.getDialect());
        assertEquals(StatementType.SELECT, join.getStatementType());
        assertTrue(join.getDiagnostics().isEmpty());
        assertEquals("orders", join.getColumnLineage().get(0).getSources().get(0).getTable().getName());
        assertTrue(join.getColumnUsages().stream()
                .anyMatch(usage -> "user_id".equals(usage.getColumn().getName())));
        assertDialect(SqlDialect.SQLSERVER, "SELECT o.amount FROM dbo.users u JOIN [broadcast] o ON u.id = o.user_id");

        LineageResult index = LineSql.parse("ALTER TABLE mart.orders ADD INDEX idx_id (id) USING BITMAP");
        assertEquals(SqlDialect.STARROCKS, index.getDialect());
        assertEquals(StatementType.ALTER_TABLE, index.getStatementType());
        assertEquals("id", index.getColumnUsages().get(0).getColumn().getName());
        assertTrue(index.getDiagnostics().isEmpty());
        assertTrue(LineSql.parse("CREATE INDEX idx ON metrics.docs USING gin (body)").getDialect()
                != SqlDialect.STARROCKS);
        assertDialect(SqlDialect.SPARK, "CREATE TABLE raw.t (id BIGINT) USING gin");
        assertDialect(SqlDialect.SPARK, "SELECT 'JOIN [broadcast] mart.orders' AS note");
    }

    @Test
    public void detectsStarRocksDynamicSecondsIntervalInConvertTz() {
        LineageResult result = LineSql.parse("SELECT CONVERT_TZ(DATE_ADD(e.created_at, "
                + "INTERVAL (CAST(e.seconds_to_add AS BIGINT)) SECOND), 'UTC', 'Asia/Shanghai') AS local_time "
                + "FROM app.events e");
        assertEquals(SqlDialect.STARROCKS, result.getDialect());
        assertEquals(StatementType.SELECT, result.getStatementType());
        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertEquals("events", result.getInputTables().get(0).getName());
        assertEquals(2, result.getColumnLineage().get(0).getSources().size());
        assertEquals("created_at", result.getColumnLineage().get(0).getSources().get(0).getName());
        assertEquals("seconds_to_add", result.getColumnLineage().get(0).getSources().get(1).getName());

        assertDialect(SqlDialect.SPARK, "SELECT DATE_ADD(event_date, CAST(offset_days AS BIGINT)) FROM app.events");
        assertTrue(LineSql.parse("SELECT CONVERT_TZ(DATE_ADD(created_at, INTERVAL (CAST(seconds_to_add AS SIGNED)) "
                + "SECOND), 'UTC', 'Asia/Shanghai') FROM app.events").getDialect() != SqlDialect.STARROCKS);
        assertDialect(SqlDialect.SPARK, "SELECT 'CONVERT_TZ(DATE_ADD(t, INTERVAL (CAST(s AS BIGINT)) SECOND), ' AS note");
    }

    @Test
    public void detectsStarRocksVarcharCastWithCommaLimit() {
        LineageResult result = LineSql.parse("SELECT CAST(o.name AS VARCHAR) AS name, "
                + "date_format(o.created_at, '%Y-%m-%d') AS day FROM app.orders o LIMIT 0, 20");
        assertEquals(SqlDialect.STARROCKS, result.getDialect());
        assertEquals(StatementType.SELECT, result.getStatementType());
        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertEquals("orders", result.getInputTables().get(0).getName());
        assertEquals("name", result.getColumnLineage().get(0).getSources().get(0).getName());

        assertDialect(SqlDialect.MYSQL, "SELECT CAST(name AS CHAR) FROM app.orders LIMIT 0, 20");
        assertDialect(SqlDialect.MYSQL, "SELECT 'CAST(x AS VARCHAR)', name FROM app.orders LIMIT 0, 20");
        assertTrue(LineSql.parse("SELECT CAST(name AS VARCHAR) FROM app.orders LIMIT 20 OFFSET 0").getDialect()
                != SqlDialect.STARROCKS);
    }

    @Test
    public void detectsStarRocksGroupConcatOverACatalogQualifiedTable() {
        LineageResult result = LineSql.parse("WITH data AS (SELECT e.label, e.rank_value "
                + "FROM lake.app.events e) SELECT GROUP_CONCAT(TRIM(label) ORDER BY rank_value "
                + "SEPARATOR ';') AS labels FROM data");
        assertEquals(SqlDialect.STARROCKS, result.getDialect());
        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertEquals("lake", result.getInputTables().get(0).getCatalog());
        assertEquals("events", result.getInputTables().get(0).getName());
        assertTrue(result.getColumnLineage().get(0).getSources().stream()
                .anyMatch(source -> "label".equals(source.getName())));
    }

    @Test
    public void detectsStarRocksOrderedGroupConcatWithUnnest() {
        String from = " FROM app.events e%s UNNEST(e.tags) u(label)";
        for (String join : new String[] { ",", " CROSS JOIN" }) {
            String relation = String.format(from, join);
            LineageResult result = LineSql.parse("SELECT GROUP_CONCAT(TRIM(u.label) ORDER BY e.id) AS labels" + relation);
            assertEquals(SqlDialect.STARROCKS, result.getDialect());
            assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
            assertTrue(result.getColumnLineage().get(0).getSources().stream()
                    .anyMatch(source -> "tags".equals(source.getName())));
        }

        assertTrue(LineSql.parse("SELECT GROUP_CONCAT(u.label) AS labels" + String.format(from, ",") + " ORDER BY labels")
                .getDialect() != SqlDialect.STARROCKS);
        assertTrue(LineSql.parse("SELECT 'GROUP_CONCAT(label ORDER BY rank)' AS note" + String.format(from, ","))
                .getDialect() != SqlDialect.STARROCKS);
    }

    @Test
    public void detectsStarRocksOrderedArrayAggregateInsideArrayJoin() {
        String projection = "ARRAY_JOIN(ARRAY_AGG(COALESCE(CAST(e.label AS STRING), '') ORDER BY e.rank), ',') AS labels";
        String day = ", DATE_FORMAT(e.created_at, '%Y-%m-%d') AS day";
        LineageResult result = LineSql.parse("SELECT " + projection + day + " FROM app.events e");
        assertEquals(SqlDialect.STARROCKS, result.getDialect());
        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertEquals("label", result.getColumnLineage().get(0).getSources().get(0).getName());
        assertTrue(result.getColumnUsages().stream().anyMatch(usage ->
                usage.getType() == ColumnUsageType.ORDER_BY && "rank".equals(usage.getColumn().getName())));

        assertDialect(SqlDialect.SPARK, "SELECT ARRAY_JOIN(ARRAY_AGG(CAST(label AS STRING)), ',') FROM app.events");
        assertTrue(LineSql.parse("SELECT custom." + projection + day + " FROM app.events e").getDialect()
                != SqlDialect.STARROCKS);
        assertDialect(SqlDialect.SPARK, "SELECT 'ARRAY_JOIN(ARRAY_AGG(CAST(label AS STRING) ORDER BY rank), x)' AS note");
    }

    @Test
    public void detectsStarRocksBareArrayInsideArrayJoin() {
        LineageResult result = LineSql.parse("SELECT ARRAY_JOIN(['a', 'b'], e.delimiter) AS label, "
                + "JSON_QUERY(PARSE_JSON(e.payload), '$.city') AS city FROM app.events e");
        assertEquals(SqlDialect.STARROCKS, result.getDialect());
        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertEquals("delimiter", result.getColumnLineage().get(0).getSources().get(0).getName());
        assertEquals("payload", result.getColumnLineage().get(1).getSources().get(0).getName());

        assertDialect(SqlDialect.SPARK, "SELECT ARRAY_JOIN(ARRAY('a', 'b'), ',') AS label");
        assertDialect(SqlDialect.SPARK, "SELECT 'ARRAY_JOIN([''a'', ''b''], ' AS note");
        assertTrue(LineSql.parse("SELECT dbo.array_join([a,b], ',') FROM dbo.events").getDialect() != SqlDialect.STARROCKS);
    }

    @Test
    public void detectsStarRocksBareArraysWithParsedJsonAndArrayCasts() {
        String json = "JSON_QUERY(PARSE_JSON(e.payload), '$.labels')";
        for (String array : new String[] { "['a', 'b']", "CAST([] AS ARRAY<STRING>)" }) {
            LineageResult result = LineSql.parse("SELECT CAST(" + json + " AS ARRAY<STRING>) = "
                    + array + " AS matches FROM app.events e");
            assertEquals(SqlDialect.STARROCKS, result.getDialect());
            assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
            assertEquals("payload", result.getColumnLineage().get(0).getSources().get(0).getName());
        }

        assertTrue(LineSql.parse("SELECT " + json + ", '[' AS bracket, '[]' AS empty_array FROM app.events e")
                .getDialect() != SqlDialect.STARROCKS);
    }

    @Test
    public void detectsStarRocksBareArraysWithUnnestAndSharedJsonFunctions() {
        LineageResult result = LineSql.parse("WITH dimensions AS (SELECT ['a', 'b'] AS tags) "
                + "SELECT u.tag, JSON_QUERY(e.payload, '$.data') AS detail FROM app.events e "
                + "CROSS JOIN dimensions d CROSS JOIN UNNEST(d.tags) u(tag)");

        assertEquals(SqlDialect.STARROCKS, result.getDialect());
        assertEquals(StatementType.SELECT, result.getStatementType());
        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertTrue(result.getColumnLineage().get(0).getSources().isEmpty());
        assertEquals("events", result.getColumnLineage().get(1).getSources().get(0).getTable().getName());
        assertEquals("payload", result.getColumnLineage().get(1).getSources().get(0).getName());

        assertDialect(SqlDialect.FLINK, "SELECT '[1, 2]' AS note, JSON_QUERY(e.payload, '$.data') "
                + "FROM app.events e CROSS JOIN UNNEST(e.tags) u(tag)");
        assertDialect(SqlDialect.SQLSERVER, "SELECT e.[1, 2] FROM dbo.events e");
    }

    @Test
    public void detectsStarRocksBracketedJoinHintWithAliasedCteOrTable() {
        LineageResult cte = LineSql.parse("WITH recent AS (SELECT order_id FROM app.tags) "
                + "SELECT r.order_id FROM app.orders o JOIN [BROADCAST] recent r ON o.id = r.order_id");
        assertEquals(SqlDialect.STARROCKS, cte.getDialect());
        assertEquals(StatementType.SELECT, cte.getStatementType());
        assertTrue(cte.getDiagnostics().isEmpty());
        assertEquals(2, cte.getInputTables().size());
        assertEquals("tags", cte.getColumnLineage().get(0).getSources().get(0).getTable().getName());
        assertEquals("order_id", cte.getColumnLineage().get(0).getSources().get(0).getName());

        assertDialect(SqlDialect.STARROCKS,
                "SELECT t.order_id FROM app.orders o JOIN [SHUFFLE] tags AS t ON o.id = t.order_id");
        assertDialect(SqlDialect.SQLSERVER,
                "SELECT t.order_id FROM app.orders o JOIN [broadcast] AS t ON o.id = t.order_id");
        assertDialect(SqlDialect.SQLSERVER,
                "SELECT t.order_id FROM app.orders o JOIN [broadcast] t ON o.id = t.order_id");
    }

    @Test
    public void detectsStarRocksLiteralCatalogAndCompatibleSessionSwitches() {
        List<LineageResult> literal = LineSql.parseScript("USE 'CATALOG lake'; USE ops; SELECT id FROM events; "
                + "SET CATALOG 'warehouse'; USE stage; SELECT id FROM orders;");
        assertEquals(6, literal.size());
        assertTrue(literal.stream().allMatch(result -> result.getDialect() == SqlDialect.STARROCKS
                && result.getDiagnostics().isEmpty()));
        assertEquals("lake", literal.get(2).getInputTables().get(0).getCatalog());
        assertEquals("warehouse", literal.get(5).getInputTables().get(0).getCatalog());

        List<LineageResult> compatible = LineSql.parseScript("USE CATALOG lake; SET CATALOG warehouse; USE stage; "
                + "SELECT id FROM orders;");
        assertEquals(4, compatible.size());
        assertTrue(compatible.stream().allMatch(result -> result.getDialect() == SqlDialect.STARROCKS
                && result.getDiagnostics().isEmpty()));
        assertEquals("warehouse", compatible.get(3).getInputTables().get(0).getCatalog());

        assertDialect(SqlDialect.FLINK, "USE CATALOG lake; SELECT id FROM orders");
        assertDialect(SqlDialect.SPARK, "SET CATALOG 'warehouse'");
        ParseContext context = new ParseContext();
        context.setDefaultCatalog("unchanged");
        LineageResult invalid = LineSql.parse("USE 'warehouse'", SqlDialect.STARROCKS, context);
        assertEquals("STARROCKS_INVALID_CATALOG_USE", invalid.getDiagnostics().get(0).getCode());
        assertEquals("unchanged", context.getDefaultCatalog());
        assertDialect(SqlDialect.SPARK, "SELECT 'USE CATALOG lake; SET CATALOG warehouse' AS note");
    }

    @Test
    public void distinguishesStarRocksExternalCatalogsAndFlinkCatalogProperties() {
        LineageResult external = LineSql.parse("CREATE EXTERNAL CATALOG iceberg_catalog "
                + "PROPERTIES (\"type\" = \"iceberg\", \"iceberg.catalog.type\" = \"hive\")");
        assertEquals(SqlDialect.STARROCKS, external.getDialect());
        assertEquals(StatementType.CONTROL, external.getStatementType());
        assertTrue(external.getDiagnostics().isEmpty());
        assertDialect(SqlDialect.STARROCKS,
                "ALTER CATALOG `lake_catalog` RESET (\"hive.metastore.uris\")");
        assertDialect(SqlDialect.FLINK, "ALTER CATALOG `lake_catalog` RESET ('default-database')");
        assertDialect(SqlDialect.FLINK, "CREATE CATALOG mem WITH ('type' = 'generic_in_memory')");
        assertDialect(SqlDialect.SPARK, "SELECT 'CREATE EXTERNAL CATALOG iceberg_catalog' AS message");
    }

    @Test
    public void detectsStarRocksMaterializedViewOptionsAndRefreshSchedules() {
        LineageResult properties = LineSql.parse("ALTER MATERIALIZED VIEW `mart`.`orders_mv` "
                + "SET ('bloom_filter_columns' = 'user_id, order_id')");
        assertEquals(SqlDialect.STARROCKS, properties.getDialect());
        assertEquals(StatementType.ALTER_TABLE, properties.getStatementType());
        assertEquals("orders_mv", properties.getOutputTables().get(0).getName());
        assertEquals(2, properties.getColumnUsages().size());
        assertTrue(properties.getDiagnostics().isEmpty());
        assertDialect(SqlDialect.STARROCKS, "ALTER MATERIALIZED VIEW mart.orders_mv REFRESH SCHEDULE EVERY(INTERVAL 1 DAY)");
        List<LineageResult> script = LineSql.parseScript("USE mart; ALTER MATERIALIZED VIEW orders_mv INACTIVE;");
        assertEquals(SqlDialect.STARROCKS, script.get(1).getDialect());
        assertEquals("mart", script.get(1).getOutputTables().get(0).getSchema());
        assertTrue(LineSql.parse("ALTER MATERIALIZED VIEW mart.orders_mv SET SCHEMA archive")
                .getDialect() != SqlDialect.STARROCKS);
        assertDialect(SqlDialect.SPARK, "SELECT 'ALTER MATERIALIZED VIEW mart.orders_mv ACTIVE' AS note");
    }

    @Test
    public void detectsStarRocksMaterializedViewJobAndFilteredMetadata() {
        LineageResult filtered = LineSql.parse("SHOW MATERIALIZED VIEWS WHERE name = 'mv_user_orders'");
        assertEquals(SqlDialect.STARROCKS, filtered.getDialect());
        assertEquals(StatementType.READ_METADATA, filtered.getStatementType());
        assertTrue(filtered.getColumnUsages().stream().anyMatch(usage -> "name".equals(usage.getColumn().getName())));
        assertTrue(filtered.getDiagnostics().isEmpty());
        assertDialect(SqlDialect.STARROCKS, "SHOW ALTER MATERIALIZED VIEW IN mart");
        assertDialect(SqlDialect.STARROCKS, "SHOW MATERIALIZED VIEWS FROM `analytics` WHERE name LIKE 'mv_%'");
        assertDialect(SqlDialect.SPARK, "SELECT 'SHOW MATERIALIZED VIEWS WHERE name = 1' AS note");
        assertTrue(LineSql.parse("SHOW MATERIALIZED VIEWS FROM analytics LIKE 'mv_where%'")
                .getDialect() != SqlDialect.STARROCKS);
    }

    @Test
    public void detectsFilteredHivePartitionsWithLongGeneratedWhitespace() {
        String padding = String.join("", java.util.Collections.nCopies(6500, " "));
        LineageResult result = LineSql.parse("SHOW PARTITIONS mart.orders PARTITION ("
                + padding + "ds = '2026-09-10') WHERE hr >= 10");
        assertEquals(SqlDialect.HIVE, result.getDialect());
        assertEquals(StatementType.READ_METADATA, result.getStatementType());
        assertEquals("orders", result.getInputTables().get(0).getName());
        assertTrue(result.getDiagnostics().isEmpty());
        assertEquals(2, result.getColumnUsages().size());
    }

    @Test
    public void detectsStarRocksNativeOptionsInRealVariableHints() {
        LineageResult insert = LineSql.parse("INSERT /*+ SET_VAR(dynamic_overwrite = true) */ "
                + "OVERWRITE mart.summary SELECT user_id, COUNT(order_id) AS totals "
                + "FROM ods.orders WHERE amount > 0 GROUP BY user_id");
        assertEquals(SqlDialect.STARROCKS, insert.getDialect());
        assertEquals(StatementType.INSERT, insert.getStatementType());
        assertEquals("orders", insert.getInputTables().get(0).getName());
        assertEquals("summary", insert.getOutputTables().get(0).getName());
        assertTrue(insert.getColumnUsages().stream().anyMatch(usage -> "amount".equals(usage.getColumn().getName())));
        assertTrue(insert.getDiagnostics().isEmpty());
        assertDialect(SqlDialect.STARROCKS, "SELECT /*+ SET_VAR(batch_size = 4096, query_timeout = 60) */ id FROM ods.events");
        assertDialect(SqlDialect.SPARK, "SELECT '/*+ SET_VAR(query_timeout = 60) */' AS note");
        assertDialect(SqlDialect.SPARK, "SELECT /* SET_VAR(query_timeout = 60) */ id FROM ods.events");
        assertTrue(LineSql.parse("SELECT /*+ SET_VAR(max_execution_time = 1000) */ id FROM ods.events")
                .getDialect() != SqlDialect.STARROCKS);
    }

    @Test(timeout = 5000)
    public void scansLongAndMalformedStarRocksVariableHintsWithoutBacktracking() {
        String list = String.join("", java.util.Collections.nCopies(1500, "batch_size = 10, "));
        assertDialect(SqlDialect.STARROCKS,
                "SELECT /*+ SET_VAR(" + list + "query_timeout = 60) */ id FROM ods.events");
        String padding = String.join("", java.util.Collections.nCopies(9000, " "));
        assertDialect(SqlDialect.SPARK,
                "SELECT /*+ SET_VAR(batch_size =" + padding + ") */ id FROM ods.events");
    }

    @Test
    public void detectsStarRocksDatabaseOptionsAndNativeMetadata() {
        LineageResult partitions = LineSql.parse("SHOW PARTITIONS FROM `analytics`.`orders`");
        assertEquals(SqlDialect.STARROCKS, partitions.getDialect());
        assertEquals(StatementType.READ_METADATA, partitions.getStatementType());
        assertEquals("orders", partitions.getInputTables().get(0).getName());
        assertTrue(partitions.getDiagnostics().isEmpty());
        assertDialect(SqlDialect.STARROCKS, "SHOW CATALOGS ORDER BY catalog LIMIT 20");
        assertDialect(SqlDialect.STARROCKS, "SHOW CATALOGS\\G");
        assertDialect(SqlDialect.STARROCKS, "DESC FILES('path' = 's3://demo/orders', 'format' = 'parquet')");
        assertDialect(SqlDialect.STARROCKS, "ALTER DATABASE analytics SET DATA QUOTA 100 G");
        assertDialect(SqlDialect.STARROCKS, "ALTER DATABASE analytics RENAME archive");
        assertTrue(LineSql.parse("ALTER DATABASE analytics RENAME TO archive").getDialect() != SqlDialect.STARROCKS);
        assertTrue(LineSql.parse("SHOW CATALOGS LIKE 'where order by'").getDialect() != SqlDialect.STARROCKS);
    }

    @Test
    public void detectsStarRocksViewAndDatabaseWidePrivileges() {
        LineageResult grant = LineSql.parse("GRANT SELECT, REFRESH ON MATERIALIZED VIEW `mart`.`mv_orders`, "
                + "mart.mv_customers TO ROLE analyst");
        assertEquals(SqlDialect.STARROCKS, grant.getDialect());
        assertEquals(StatementType.CONTROL, grant.getStatementType());
        assertEquals(2, grant.getOutputTables().size());
        assertEquals("mv_orders", grant.getOutputTables().get(0).getName());
        assertEquals("mv_customers", grant.getOutputTables().get(1).getName());
        assertTrue(grant.getDiagnostics().isEmpty());
        LineageResult revoke = LineSql.parse("REVOKE SELECT ON ALL VIEWS IN ALL DATABASES FROM ROLE analyst");
        assertEquals(SqlDialect.STARROCKS, revoke.getDialect());
        assertTrue(revoke.getOutputTables().isEmpty());
        assertTrue(revoke.getDiagnostics().isEmpty());
        assertTrue(LineSql.parse("GRANT SELECT ON ALL TABLES IN SCHEMA mart TO analyst")
                .getDialect() != SqlDialect.STARROCKS);
        assertDialect(SqlDialect.SPARK, "SELECT 'GRANT SELECT ON VIEW mart.v TO ROLE analyst' AS note");
    }

    @Test
    public void detectsStarRocksAccountPropertiesAndHostQualifiedImpersonation() {
        LineageResult properties = LineSql.parse("ALTER USER reporter SET PROPERTIES ('session.query_timeout' = '60')");
        assertEquals(SqlDialect.STARROCKS, properties.getDialect());
        assertEquals(StatementType.CONTROL, properties.getStatementType());
        assertTrue(properties.getInputTables().isEmpty());
        assertTrue(properties.getOutputTables().isEmpty());
        assertTrue(properties.getDiagnostics().isEmpty());
        assertDialect(SqlDialect.STARROCKS, "EXECUTE AS 'reporter'@'example.invalid' WITH NO REVERT");
        assertDialect(SqlDialect.STARROCKS, "SHOW USERS");
        assertTrue(LineSql.parse("EXECUTE AS USER = 'reporter@example.invalid' WITH NO REVERT")
                .getDialect() != SqlDialect.STARROCKS);
        assertDialect(SqlDialect.SPARK, "SELECT 'ALTER USER reporter SET PROPERTIES (a=1)' AS note");
    }

    @Test
    public void detectsStarRocksAdministrativeMetadataAndItsReferences() {
        LineageResult data = LineSql.parse("SHOW DATA FROM sr_hub.sr_member");
        assertEquals(SqlDialect.STARROCKS, data.getDialect());
        assertEquals(StatementType.READ_METADATA, data.getStatementType());
        assertEquals("sr_member", data.getInputTables().get(0).getName());
        assertTrue(data.getDiagnostics().isEmpty());
        LineageResult transaction = LineSql.parse("SHOW TRANSACTION FROM mart WHERE id = 4005");
        assertEquals(SqlDialect.STARROCKS, transaction.getDialect());
        assertTrue(transaction.getColumnUsages().stream().anyMatch(usage -> "id".equals(usage.getColumn().getName())));
        assertTrue(transaction.getDiagnostics().isEmpty());
        assertDialect(SqlDialect.STARROCKS, "SHOW ALL AUTHENTICATION");
        assertDialect(SqlDialect.STARROCKS, "SHOW RUNNING QUERIES");
        assertDialect(SqlDialect.SPARK, "SELECT 'SHOW SQLBLACKLIST' AS note");
        assertDialect(SqlDialect.HIVE, "SHOW TRANSACTIONS");
    }

    @Test
    public void distinguishesSparkAsofMatchConditionFromStarRocksOnFunctions() {
        LineageResult spark = LineSql.parse("SELECT q.bid_price FROM ods.trades t LEFT ASOF JOIN "
                + "(SELECT bid_price, quote_time FROM ods.quotes WHERE bid_price > 0) q "
                + "MATCH_CONDITION (t.trade_time >= q.quote_time)");
        assertEquals(SqlDialect.SPARK, spark.getDialect());
        assertEquals("Spark ASOF JOIN MATCH_CONDITION syntax", spark.getDialectDetectionReason());
        assertTrue(spark.getDiagnostics().isEmpty());
        assertDialect(SqlDialect.STARROCKS, "SELECT t.trade_time FROM ods.trades t ASOF JOIN ods.quotes q "
                + "ON t.trade_time >= q.quote_time AND match_condition(t.symbol, q.symbol)");
    }

    @Test
    public void detectsNullableStarRocksUpdateFromEquality() {
        LineageResult result = LineSql.parse("UPDATE dwd.orders AS o SET status = s.status "
                + "FROM staging.order_status AS s WHERE o.external_id <=> s.external_id");
        assertEquals(SqlDialect.STARROCKS, result.getDialect());
        assertEquals(StatementType.UPDATE, result.getStatementType());
        assertEquals("orders", result.getOutputTables().get(0).getName());
        assertTrue(result.getInputTables().stream().anyMatch(table -> "order_status".equals(table.getName())));
        assertEquals("status", result.getColumnLineage().get(0).getSources().get(0).getName());
        assertEquals("order_status", result.getColumnLineage().get(0).getSources().get(0).getTable().getName());
        assertTrue(result.getColumnUsages().stream().anyMatch(c -> "external_id".equals(c.getColumn().getName())));
        assertTrue(result.getDiagnostics().isEmpty());
        assertTrue(LineSql.parse("UPDATE dwd.orders AS o SET status = "
                + "(SELECT s.status FROM staging.order_status s) WHERE o.id <=> 1").getDialect() != SqlDialect.STARROCKS);
        assertTrue(LineSql.parse("UPDATE dwd.orders AS o SET status = s.status "
                + "FROM staging.order_status AS s WHERE o.embedding <=> s.embedding < 0.5")
                .getDialect() != SqlDialect.STARROCKS);
    }

    @Test
    public void detectsStarRocksNativeTableOrderingRollupAndProperties() {
        LineageResult order = LineSql.parse("ALTER TABLE mart.orders ORDER BY (dt, `user_id`)");
        assertEquals(SqlDialect.STARROCKS, order.getDialect());
        assertEquals(2, order.getColumnUsages().size());
        assertTrue(order.getDiagnostics().isEmpty());
        LineageResult properties = LineSql.parse("ALTER TABLE mart.orders "
                + "SET ('dynamic_partition.enable' = 'true', 'bloom_filter_columns' = 'order_id,user_id')");
        assertEquals(SqlDialect.STARROCKS, properties.getDialect());
        assertEquals(2, properties.getColumnUsages().size());
        assertTrue(properties.getDiagnostics().isEmpty());
        assertDialect(SqlDialect.STARROCKS, "ALTER TABLE mart.orders ADD COLUMN net DECIMAL(18,2) SUM "
                + "DEFAULT '0' AFTER amount TO rollup_orders PROPERTIES ('timeout' = '3600')");
        assertDialect(SqlDialect.FLINK, "ALTER TABLE mart.orders SET ('sink.parallelism' = '4')");
        assertTrue(LineSql.parse("ALTER TABLE mart.orders ORDER BY id DESC").getDialect() != SqlDialect.STARROCKS);
    }

    @Test
    public void detectsStarRocksSchemaAndStorageMaintenance() {
        LineageResult distribution = LineSql.parse("ALTER TABLE `mart`.`orders` "
                + "DISTRIBUTED BY HASH(account_id) DEFAULT BUCKETS 10");
        assertEquals(SqlDialect.STARROCKS, distribution.getDialect());
        assertEquals(StatementType.ALTER_TABLE, distribution.getStatementType());
        assertEquals("orders", distribution.getOutputTables().get(0).getName());
        assertTrue(distribution.getColumnUsages().stream()
                .anyMatch(usage -> "account_id".equals(usage.getColumn().getName())));
        assertTrue(distribution.getDiagnostics().isEmpty());
        assertDialect(SqlDialect.STARROCKS, "ALTER TABLE mart.orders CUMULATIVE COMPACT (p1, p2)");
        assertDialect(SqlDialect.STARROCKS, "ALTER TABLE mart.orders DROP PERSISTENT INDEX ON TABLETS (10001)");
        assertDialect(SqlDialect.STARROCKS, "ALTER TABLE mart.orders MODIFY COLUMN profile ADD FIELD contact.email VARCHAR(100)");
        assertDialect(SqlDialect.STARROCKS, "ALTER TABLE mart.orders DROP COLUMN amount FROM orders_rollup");
        assertDialect(SqlDialect.SPARK, "SELECT 'ALTER TABLE mart.orders DROP PERSISTENT INDEX ON TABLETS' AS note");
    }

    @Test
    public void distinguishesStarRocksAndHiveCompactionRequests() {
        LineageResult compact = LineSql.parse("ALTER TABLE mart.orders COMPACT");
        assertEquals(SqlDialect.STARROCKS, compact.getDialect());
        assertEquals(StatementType.ALTER_TABLE, compact.getStatementType());
        assertEquals("orders", compact.getOutputTables().get(0).getName());
        assertTrue(compact.getDiagnostics().isEmpty());
        assertDialect(SqlDialect.STARROCKS, "ALTER TABLE mart.orders COMPACT (p1, p2)");
        assertDialect(SqlDialect.HIVE, "ALTER TABLE mart.orders COMPACT 'major'");
        LineageResult hive = LineSql.parse("ALTER TABLE mart.orders PARTITION (dt = '2026-11-18') "
                + "COMPACT 'major' WITH OVERWRITE TBLPROPERTIES ('tblprops.orc.compress.size'='8192')");
        assertEquals(SqlDialect.HIVE, hive.getDialect());
        assertEquals("dt", hive.getColumnUsages().get(0).getColumn().getName());
        assertTrue(hive.getDiagnostics().isEmpty());
        assertDialect(SqlDialect.SPARK, "SELECT 'ALTER TABLE mart.orders COMPACT' AS note");
    }

    @Test
    public void detectsStarRocksNamedAndBatchPartitionMaintenance() {
        LineageResult drop = LineSql.parse("ALTER TABLE mart.site_access DROP PARTITIONS "
                + "WHERE dt < current_date() - INTERVAL 3 MONTH");
        assertEquals(SqlDialect.STARROCKS, drop.getDialect());
        assertEquals(StatementType.ALTER_TABLE, drop.getStatementType());
        assertEquals("site_access", drop.getOutputTables().get(0).getName());
        assertTrue(drop.getColumnUsages().stream().anyMatch(usage -> "dt".equals(usage.getColumn().getName())));
        assertTrue(drop.getDiagnostics().isEmpty());
        assertDialect(SqlDialect.STARROCKS, "ALTER TABLE mart.site_access DROP PARTITION p1 FORCE");
        assertDialect(SqlDialect.STARROCKS, "ALTER TABLE mart.site_access MODIFY PARTITION (*) SET ('replication_num' = '3')");
        assertDialect(SqlDialect.STARROCKS, "ALTER TABLE mart.site_access ADD PARTITION p1 VALUES IN (1, 2)");
        assertDialect(SqlDialect.SPARK, "SELECT 'ALTER TABLE mart.site_access DROP PARTITIONS WHERE dt = 1' AS note");
    }

    @Test
    public void detectsStarRocksTableMaintenanceAndInheritsScriptNamespace() {
        LineageResult rollup = LineSql.parse("ALTER TABLE mart.orders ADD ROLLUP r_id (id)");
        assertEquals(SqlDialect.STARROCKS, rollup.getDialect());
        assertEquals(StatementType.ALTER_TABLE, rollup.getStatementType());
        assertEquals("id", rollup.getColumnUsages().get(0).getColumn().getName());
        assertTrue(rollup.getDiagnostics().isEmpty());

        List<LineageResult> results = LineSql.parseScript("USE unrelated; "
                + "ALTER TABLE ods.orders SWAP WITH orders_shadow; SELECT id FROM events;");
        assertEquals(3, results.size());
        assertTrue(results.stream().allMatch(result -> result.getDialect() == SqlDialect.STARROCKS));
        assertEquals("ods", results.get(1).getOutputTables().get(1).getSchema());
        assertEquals("orders_shadow", results.get(1).getOutputTables().get(1).getName());
        assertEquals("unrelated", results.get(2).getInputTables().get(0).getSchema());

        assertDialect(SqlDialect.STARROCKS, "ALTER TABLE mart.orders MERGE TABLETS (10001, 10002)");
        assertDialect(SqlDialect.SPARK, "SELECT 'ALTER TABLE mart.orders SWAP WITH orders_shadow' AS note");
    }

    @Test
    public void detectsStarRocksWarehouseKeyTableAndFormattedOutfile() {
        LineageResult unload = LineSql.parse("SELECT id FROM mart.orders WHERE active = 1 "
                + "INTO OUTFILE 's3://bucket/data' FORMAT AS parquet");
        assertEquals(SqlDialect.STARROCKS, unload.getDialect());
        assertEquals(StatementType.SELECT, unload.getStatementType());
        assertEquals("orders", unload.getInputTables().get(0).getName());
        assertTrue(unload.getColumnUsages().stream().anyMatch(usage -> "active".equals(usage.getColumn().getName())));
        assertTrue(unload.getDiagnostics().isEmpty());
        assertDialect(SqlDialect.MYSQL, "SELECT id INTO OUTFILE '/tmp/data.csv' FROM mart.orders");

        LineageResult table = LineSql.parse("CREATE TABLE mart.generated_users (id INT, "
                + "data_json JSON, city STRING AS json_query(data_json, '$.city')) "
                + "PRIMARY KEY(id) DISTRIBUTED BY HASH(id)");
        assertEquals(SqlDialect.STARROCKS, table.getDialect());
        assertEquals(StatementType.CREATE_TABLE, table.getStatementType());
        assertEquals("data_json", table.getColumnLineage().get(0).getSources().get(0).getName());
        assertTrue(table.getDiagnostics().isEmpty());
        assertDialect(SqlDialect.FLINK, "CREATE TABLE t (id INT, PRIMARY KEY (id) NOT ENFORCED) "
                + "DISTRIBUTED BY HASH(id) INTO 4 BUCKETS WITH ('connector' = 'blackhole')");
        assertDialect(SqlDialect.STARROCKS, "SUSPEND WAREHOUSE wh_etl");
        assertDialect(SqlDialect.STARROCKS, "SHOW WAREHOUSES");
        assertDialect(SqlDialect.SPARK, "SELECT 'SHOW WAREHOUSES' AS message");
    }

    @Test
    public void detectsNativeStarRocksJobAndHiveIndexMetadata() {
        LineageResult export = LineSql.parse("SHOW EXPORT FROM mart WHERE state = 'exporting' ORDER BY StartTime");
        assertEquals(SqlDialect.STARROCKS, export.getDialect());
        assertEquals(StatementType.READ_METADATA, export.getStatementType());
        assertTrue(export.getDiagnostics().isEmpty());
        assertTrue(export.getColumnUsages().stream()
                .anyMatch(usage -> "state".equalsIgnoreCase(usage.getColumn().getName())));
        assertDialect(SqlDialect.STARROCKS, "SHOW ALTER TABLE COLUMN FROM mart");
        assertDialect(SqlDialect.STARROCKS, "SHOW ANALYZE JOB");
        assertDialect(SqlDialect.STARROCKS, "SHOW ALL ROUTINE LOAD");

        LineageResult index = LineSql.parse("SHOW FORMATTED INDEXES ON mart.orders");
        assertEquals(SqlDialect.HIVE, index.getDialect());
        assertEquals(StatementType.READ_METADATA, index.getStatementType());
        assertEquals("orders", index.getInputTables().get(0).getName());
        assertTrue(index.getDiagnostics().isEmpty());
        assertDialect(SqlDialect.SPARK, "SELECT 'SHOW INDEX ON mart.orders' AS note");
    }

    @Test
    public void detectsNativeStarRocksUdfDeclarations() {
        LineageResult javaUdf = LineSql.parse("CREATE FUNCTION analytics.mask_name(VARCHAR) RETURNS VARCHAR(64) "
                + "PROPERTIES (\"type\" = \"StarrocksJar\", \"symbol\" = \"com.example.MaskName\")");
        assertEquals(SqlDialect.STARROCKS, javaUdf.getDialect());
        assertTrue(javaUdf.getDiagnostics().isEmpty());
        assertTrue(javaUdf.getInputTables().isEmpty());
        LineageResult pythonUdf = LineSql.parse("CREATE FUNCTION python_echo(INT) RETURNS INT "
                + "TYPE = 'Python' SYMBOL = 'echo' AS $$\ndef echo(x):\n    return x\n$$");
        assertEquals(SqlDialect.STARROCKS, pythonUdf.getDialect());
        assertTrue(pythonUdf.getDiagnostics().isEmpty());
        assertTrue(pythonUdf.getInputTables().isEmpty());
        assertDialect(SqlDialect.STARROCKS, "DROP GLOBAL FUNCTION IF EXISTS analytics.mask_name(VARCHAR)");
        assertDialect(SqlDialect.POSTGRESQL, "CREATE FUNCTION increment(x INT) RETURNS INT LANGUAGE plpgsql "
                + "AS $$ BEGIN RETURN x + 1; END; $$");
        assertDialect(SqlDialect.SPARK, "SELECT 'CREATE GLOBAL FUNCTION f()' AS example");
    }

    @Test
    public void detectsStarRocksDictionaryLookupsOutsideQuotedText() {
        LineageResult result = LineSql.parse("SELECT dictionary_get('product_dict', product_id).ProductName "
                + "AS product_name FROM dwd.orders");
        assertEquals(SqlDialect.STARROCKS, result.getDialect());
        assertEquals(StatementType.SELECT, result.getStatementType());
        assertTrue(result.getDiagnostics().isEmpty());
        assertEquals("product_id", result.getColumnLineage().get(0).getSources().get(0).getName());
        assertDialect(SqlDialect.STARROCKS, "SELECT dictionary_get('product_dict', product_id)[1] FROM dwd.orders");
        assertDialect(SqlDialect.SPARK, "SELECT 'dictionary_get(''product_dict'', product_id)' AS note");
        assertDialect(SqlDialect.SPARK, "SELECT dictionary_get(column_name) FROM dwd.orders");
    }

    @Test
    public void detectsStarRocksDictionaryLifecycleAndColumnLineage() {
        LineageResult dictionary = LineSql.parse("CREATE DICTIONARY user_dictionary USING dim.v_users "
                + "(user_id KEY, user_name VALUE)");
        assertEquals(SqlDialect.STARROCKS, dictionary.getDialect());
        assertEquals("v_users", dictionary.getInputTables().get(0).getName());
        assertEquals("user_dictionary", dictionary.getOutputTables().get(0).getName());
        assertEquals("user_name", dictionary.getColumnLineage().get(1).getSources().get(0).getName());
        assertTrue(dictionary.getDiagnostics().isEmpty());
        assertDialect(SqlDialect.STARROCKS, "CANCEL REFRESH DICTIONARY user_dictionary");
        assertDialect(SqlDialect.SPARK, "SELECT 'SHOW DICTIONARY' AS message");
    }

    @Test
    public void detectsStarRocksLabeledAndRoutineLoads() {
        LineageResult load = LineSql.parse("LOAD LABEL mart.load_job (DATA FROM TABLE hive_ext.user_profile "
                + "INTO TABLE ods.user_profile PARTITION (p202608) SET (user_id = user_id) WHERE dt = '2026-08-24') "
                + "WITH RESOURCE spark_resource PROPERTIES ('timeout' = '7200')");
        assertEquals(SqlDialect.STARROCKS, load.getDialect());
        assertEquals(StatementType.LOAD_DATA, load.getStatementType());
        assertEquals("hive_ext", load.getInputTables().get(0).getSchema());
        assertEquals("ods", load.getOutputTables().get(0).getSchema());
        assertEquals("user_id", load.getColumnLineage().get(0).getSources().get(0).getName());
        assertTrue(load.getDiagnostics().isEmpty());
        assertDialect(SqlDialect.STARROCKS, "PAUSE ROUTINE LOAD FOR mart.job1");
        assertDialect(SqlDialect.STARROCKS, "RESUME ROUTINE LOAD FOR mart.job1");
        assertDialect(SqlDialect.ORACLE, "SELECT id FROM mart.user_profile PARTITION (p202608)");
        assertDialect(SqlDialect.SPARK, "SELECT 'LOAD LABEL mart.load_job' AS note");
    }

    @Test
    public void detectsStarRocksSnapshotBackupAndRestoreObjects() {
        LineageResult backup = LineSql.parse("BACKUP DATABASE mart SNAPSHOT sales_snapshot TO backup_repo "
                + "ON (TABLE sales, VIEW sales_view)");
        assertEquals(SqlDialect.STARROCKS, backup.getDialect());
        assertEquals("sales", backup.getInputTables().get(0).getName());
        assertEquals("sales_view", backup.getInputTables().get(1).getName());
        assertTrue(backup.getDiagnostics().isEmpty());

        LineageResult restore = LineSql.parse("RESTORE DATABASE mart SNAPSHOT sales_snapshot FROM backup_repo "
                + "ON (TABLE sales) PROPERTIES ('backup_timestamp' = '2026-08-28-12-00-00')");
        assertEquals(SqlDialect.STARROCKS, restore.getDialect());
        assertEquals("sales", restore.getOutputTables().get(0).getName());
        assertTrue(restore.getDiagnostics().isEmpty());

        assertDialect(SqlDialect.STARROCKS, "BACKUP ALL EXTERNAL CATALOGS SNAPSHOT catalog_backup TO backup_repo");
        assertDialect(SqlDialect.SQLSERVER, "BACKUP DATABASE app TO DISK = 'app.bak'");
        assertDialect(SqlDialect.SPARK, "SELECT 'BACKUP DATABASE mart SNAPSHOT sales_snapshot' AS note");
    }

    @Test
    public void detectsStarRocksClusterResourceAndBackupMetadata() {
        LineageResult snapshot = LineSql.parse("SHOW SNAPSHOT ON repo_s3 WHERE snapshot = 'sr_core_backup'");
        assertEquals(SqlDialect.STARROCKS, snapshot.getDialect());
        assertEquals(StatementType.READ_METADATA, snapshot.getStatementType());
        assertTrue(snapshot.getDiagnostics().isEmpty());
        assertTrue(snapshot.getColumnUsages().stream()
                .anyMatch(usage -> "snapshot".equalsIgnoreCase(usage.getColumn().getName())));
        assertDialect(SqlDialect.STARROCKS, "SHOW BACKUP FROM sr_hub");
        assertDialect(SqlDialect.STARROCKS, "SHOW FRONTENDS");
        assertDialect(SqlDialect.STARROCKS, "SHOW COMPUTE NODES");
        assertDialect(SqlDialect.STARROCKS, "SHOW RESOURCE GROUPS ALL");
        assertDialect(SqlDialect.OCEANBASE, "SHOW RESTORE PREVIEW");
        assertDialect(SqlDialect.SPARK, "SELECT 'SHOW FRONTENDS' AS note");
    }

    @Test
    public void detectsStarRocksClusterAdministration() {
        LineageResult scale = LineSql.parse("ALTER SYSTEM ADD COMPUTE NODE 'cn.example.com:9050'");
        assertEquals(SqlDialect.STARROCKS, scale.getDialect());
        assertEquals(StatementType.CONTROL, scale.getStatementType());
        assertTrue(scale.getDiagnostics().isEmpty());
        assertDialect(SqlDialect.STARROCKS, "ALTER SYSTEM DROP ALL BROKER hdfs_broker");
        assertDialect(SqlDialect.STARROCKS, "ADMIN CHECK TABLET (10000)");
        assertDialect(SqlDialect.STARROCKS, "SHOW USAGE RESOURCE GROUPS");
        assertDialect(SqlDialect.OCEANBASE, "ALTER SYSTEM ADD SERVER '127.0.0.1:2882' ZONE 'zone1'");
        assertDialect(SqlDialect.SPARK, "SELECT 'ALTER SYSTEM ADD COMPUTE NODE' AS note");
    }

    @Test
    public void detectsStarRocksPipeAndStorageVolumeStatements() {
        LineageResult pipe = LineSql.parse("CREATE OR REPLACE PIPE ods.user_pipe AS "
                + "INSERT INTO ods.users (id) SELECT id FROM FILES (\"path\" = \"s3://bucket/users/\", "
                + "\"format\" = \"parquet\")");
        assertEquals(SqlDialect.STARROCKS, pipe.getDialect());
        assertEquals(StatementType.LOAD_DATA, pipe.getStatementType());
        assertTrue(pipe.getDiagnostics().isEmpty());
        assertEquals("users", pipe.getOutputTables().get(0).getName());
        assertEquals("id", pipe.getColumnLineage().get(0).getTarget().getName());
        assertEquals("$pipe1.id", pipe.getColumnLineage().get(0).getSources().get(0).getName());

        LineageResult metadata = LineSql.parse("SHOW PIPES FROM ods WHERE name = 'user_pipe' ORDER BY name");
        assertEquals(SqlDialect.STARROCKS, metadata.getDialect());
        assertEquals(StatementType.READ_METADATA, metadata.getStatementType());
        assertEquals("name", metadata.getColumnUsages().get(0).getColumn().getName());

        assertDialect(SqlDialect.STARROCKS, "ALTER PIPE ods.user_pipe SUSPEND");
        assertDialect(SqlDialect.STARROCKS, "DROP PIPE IF EXISTS ods.user_pipe");
        assertDialect(SqlDialect.STARROCKS, "SHOW STORAGE VOLUMES");
        assertDialect(SqlDialect.STARROCKS, "ALTER STORAGE VOLUME s3_volume ENABLE");
        assertDialect(SqlDialect.SPARK, "SELECT 'SHOW STORAGE VOLUMES' AS note");
        assertDialect(SqlDialect.SPARK, "CREATE TABLE pipe_events (id BIGINT)");
    }

    @Test
    public void detectsStarRocksTemporaryPartitionStatements() {
        LineageResult read = LineSql.parse("SELECT id FROM mart.events TEMPORARY PARTITION(tp1)");
        assertEquals(SqlDialect.STARROCKS, read.getDialect());
        assertEquals(StatementType.SELECT, read.getStatementType());
        assertEquals("events", read.getInputTables().get(0).getName());
        assertDialect(SqlDialect.STARROCKS, "INSERT INTO mart.events TEMPORARY PARTITION(tp1) VALUES (5)");
        assertDialect(SqlDialect.STARROCKS, "SHOW TEMPORARY PARTITIONS FROM mart.events");
        assertDialect(SqlDialect.STARROCKS, "ALTER TABLE mart.events REPLACE PARTITION(p1) "
                + "WITH TEMPORARY PARTITION(tp1) PROPERTIES ('strict_range' = 'true')");
        assertDialect(SqlDialect.ORACLE, "SELECT id FROM mart.events PARTITION (p1)");
        assertDialect(SqlDialect.SPARK, "SELECT 'FROM mart.events TEMPORARY PARTITION(tp1)' AS note");
        assertDialect(SqlDialect.SPARK, "SELECT 'FROM mart.events SAMPLE (5)' AS note");
    }

    @Test
    public void detectsOraclePartitionAndSampleOnlyOnInputRelations() {
        assertDialect(SqlDialect.ORACLE, "SELECT order_id FROM \"sales\".\"orders\" SUBPARTITION (orders_2026)");
        assertDialect(SqlDialect.ORACLE, "SELECT order_id FROM sales.orders SAMPLE BLOCK (5) SEED (42)");
        assertDialect(SqlDialect.SPARK, "SELECT order_id FROM sales.orders WHERE sample(order_id) > 0");
        LineageResult metadata = LineSql.parse(
                "SHOW TABLE EXTENDED FROM mart LIKE 'orders' PARTITION (dt = '2026-09-14')");
        assertEquals(SqlDialect.SPARK, metadata.getDialect());
        assertEquals(StatementType.READ_METADATA, metadata.getStatementType());
        assertTrue(metadata.getDiagnostics().isEmpty());
    }

    @Test
    public void detectsOraclePartitionedJoinOutsideWindowExpressions() {
        LineageResult partitioned = LineSql.parse("SELECT c.day_id, s.amount FROM dims.calendar c "
                + "LEFT JOIN facts.sales s PARTITION BY (s.region) ON s.day_id = c.day_id");
        assertEquals(SqlDialect.ORACLE, partitioned.getDialect());
        assertEquals(StatementType.SELECT, partitioned.getStatementType());
        assertTrue(partitioned.getColumnUsages().stream()
                .anyMatch(usage -> "region".equals(usage.getColumn().getName())));
        assertDialect(SqlDialect.SPARK,
                "SELECT sum(amount) OVER (PARTITION BY (region)) AS total FROM facts.sales");
    }

    @Test
    public void distinguishesHiveFileFormatFromFlinkScriptContext() {
        String sql = "ALTER TABLE mart.orders PARTITION (dt = '2026-11-18') SET FILEFORMAT parquet";
        LineageResult hive = LineSql.parse(sql);
        assertEquals(SqlDialect.HIVE, hive.getDialect());
        assertEquals(StatementType.ALTER_TABLE, hive.getStatementType());
        assertEquals("dt", hive.getColumnUsages().get(0).getColumn().getName());
        assertTrue(hive.getDiagnostics().isEmpty());

        List<LineageResult> flink = LineSql.parseScript("USE CATALOG lake; " + sql);
        assertEquals(2, flink.size());
        assertEquals(SqlDialect.FLINK, flink.get(1).getDialect());
        assertEquals(StatementType.ALTER_TABLE, flink.get(1).getStatementType());
        assertEquals("lake", flink.get(1).getOutputTables().get(0).getCatalog());
        assertTrue(flink.get(1).getDiagnostics().isEmpty());
        assertDialect(SqlDialect.HIVE, "ALTER DATABASE mart SET OWNER USER etl_user");
        LineageResult grant = LineSql.parse("SHOW GRANT USER analyst ON TABLE mart.orders");
        assertEquals(SqlDialect.HIVE, grant.getDialect());
        assertEquals("orders", grant.getInputTables().get(0).getName());
        assertTrue(grant.getDiagnostics().isEmpty());
        assertDialect(SqlDialect.SPARK, "SELECT 'SET FILEFORMAT parquet' AS note");
    }

    @Test
    public void detectsHivePartitionExchangeViewRewriteAndRoleMetadata() {
        LineageResult exchange = LineSql.parse("ALTER TABLE mart.orders EXCHANGE PARTITION "
                + "(dt = '2026-11-18') WITH TABLE staging.orders_tmp");
        assertEquals(SqlDialect.HIVE, exchange.getDialect());
        assertEquals(StatementType.ALTER_TABLE, exchange.getStatementType());
        assertEquals("orders_tmp", exchange.getInputTables().get(0).getName());
        assertTrue(exchange.getColumnUsages().stream().anyMatch(usage -> "dt".equals(usage.getColumn().getName())));
        assertTrue(exchange.getDiagnostics().isEmpty());
        assertDialect(SqlDialect.HIVE, "ALTER MATERIALIZED VIEW mart.user_totals DISABLE REWRITE");
        assertDialect(SqlDialect.HIVE, "SHOW CURRENT ROLES");
        assertDialect(SqlDialect.HIVE, "SHOW ROLE GRANT USER etl_user");
        assertDialect(SqlDialect.SPARK, "SELECT 'SHOW CURRENT ROLES' AS note");
    }

    @Test
    public void detectsHiveExplainDetailsAndSessionMetadata() {
        LineageResult dependency = LineSql.parse("EXPLAIN DEPENDENCY SELECT event_id FROM dwd.events");
        assertEquals(SqlDialect.HIVE, dependency.getDialect());
        assertEquals(StatementType.SELECT, dependency.getStatementType());
        assertEquals("events", dependency.getInputTables().get(0).getName());
        assertTrue(dependency.getDiagnostics().isEmpty());
        assertDialect(SqlDialect.HIVE, "EXPLAIN AUTHORIZATION INSERT INTO TABLE mart.t SELECT id FROM ods.t");
        assertDialect(SqlDialect.HIVE, "SHOW CONF 'hive.exec.dynamic.partition'");
        assertDialect(SqlDialect.HIVE, "SHOW TRANSACTIONS");
        assertDialect(SqlDialect.SPARK, "SELECT 'EXPLAIN DEPENDENCY SELECT id' AS note");
    }

    @Test
    public void detectsHiveTableMigrationWithoutChangingStarRocksExport() {
        LineageResult imported = LineSql.parse("IMPORT EXTERNAL TABLE `ods`.`restored_orders` "
                + "PARTITION (dt = '2026-11-18') FROM '/archive/orders' LOCATION '/warehouse/orders'");
        assertEquals(SqlDialect.HIVE, imported.getDialect());
        assertEquals(StatementType.LOAD_DATA, imported.getStatementType());
        assertEquals("restored_orders", imported.getOutputTables().get(0).getName());
        assertEquals("dt", imported.getColumnUsages().get(0).getColumn().getName());
        assertTrue(imported.getDiagnostics().isEmpty());
        LineageResult exported = LineSql.parse("EXPORT TABLE dwd.orders PARTITION (dt = '2026-11-18') "
                + "TO '/archive/orders' FOR REPLICATION('42')");
        assertEquals(SqlDialect.HIVE, exported.getDialect());
        assertEquals("orders", exported.getInputTables().get(0).getName());
        assertEquals("dt", exported.getColumnUsages().get(0).getColumn().getName());
        assertTrue(exported.getDiagnostics().isEmpty());
        LineageResult partition = LineSql.parse(
                "EXPORT TABLE dwd.orders PARTITION (dt='2026-11-18') TO '/archive/orders'");
        assertEquals(SqlDialect.HIVE, partition.getDialect());
        assertEquals("orders", partition.getInputTables().get(0).getName());
        assertEquals("dt", partition.getColumnUsages().get(0).getColumn().getName());
        assertTrue(partition.getDiagnostics().isEmpty());
        assertDialect(SqlDialect.STARROCKS, "EXPORT TABLE dwd.orders PARTITION (p20261118) "
                + "TO 's3://bucket/orders' WITH BROKER");
        assertDialect(SqlDialect.STARROCKS, "EXPORT TABLE dwd.orders TO 's3://bucket/orders' WITH BROKER");
        assertDialect(SqlDialect.SPARK, "SELECT 'IMPORT FROM ''/archive/orders''' AS note");
    }

    @Test
    public void detectsHiveColumnNameGlobWithSeparateDatabase() {
        LineageResult result = LineSql.parse("SHOW COLUMNS FROM customers IN sales LIKE 'region*'");
        assertEquals(SqlDialect.HIVE, result.getDialect());
        assertEquals(StatementType.READ_METADATA, result.getStatementType());
        assertEquals("sales", result.getInputTables().get(0).getSchema());
        assertEquals("customers", result.getInputTables().get(0).getName());
        assertTrue(result.getDiagnostics().isEmpty());
        assertDialect(SqlDialect.HIVE, "SHOW COLUMNS IN customers FROM sales LIKE 'region|market'");
        assertTrue(LineSql.parse("SHOW COLUMNS FROM customers IN sales LIKE 'region_%'")
                .getDialect() != SqlDialect.HIVE);
    }

    @Test
    public void detectsHiveColumnChangeScopeAndKeepsPartitionReferences() {
        LineageResult changed = LineSql.parse("ALTER TABLE `mart`.`users` PARTITION (dt='2026-11-18') "
                + "ADD COLUMNS (score DECIMAL(12,2) COMMENT 'may be zero; value is optional') CASCADE");
        assertEquals(SqlDialect.HIVE, changed.getDialect());
        assertEquals(StatementType.ALTER_TABLE, changed.getStatementType());
        assertEquals("users", changed.getOutputTables().get(0).getName());
        assertEquals("score", changed.getColumnUsages().get(0).getColumn().getName());
        assertEquals("dt", changed.getColumnUsages().get(1).getColumn().getName());
        assertTrue(changed.getDiagnostics().isEmpty());
        assertDialect(SqlDialect.HIVE, "ALTER TABLE mart.users PARTITION (dt='2026-11-18') REPLACE COLUMNS (id BIGINT) RESTRICT");
        assertDialect(SqlDialect.SPARK, "ALTER TABLE mart.users ADD COLUMNS (id BIGINT COMMENT 'CASCADE')");
    }

    @Test
    public void detectsHiveTableAndPartitionMaintenance() {
        LineageResult archive = LineSql.parse("ALTER TABLE mart.orders ARCHIVE PARTITION (dt = '2026-09-10')");
        assertEquals(SqlDialect.HIVE, archive.getDialect());
        assertEquals(StatementType.ALTER_TABLE, archive.getStatementType());
        assertEquals("orders", archive.getOutputTables().get(0).getName());
        assertTrue(archive.getDiagnostics().isEmpty());
        assertDialect(SqlDialect.HIVE, "ALTER TABLE mart.orders PARTITION (dt = '2026-09-10') TOUCH");
        assertDialect(SqlDialect.HIVE, "ALTER TABLE mart.orders CONCATENATE");
        assertDialect(SqlDialect.HIVE, "ALTER TABLE mart.orders PARTITION (dt = '2026-09-10') COMPACT 'major' AND WAIT");
        assertDialect(SqlDialect.SPARK, "ALTER TABLE mart.orders RENAME TO touch");
        assertDialect(SqlDialect.SPARK, "SELECT 'ALTER TABLE mart.orders CONCATENATE' AS note");
    }

    @Test
    public void detectsHiveTableLocksCompactionsAndFunctionReload() {
        LineageResult locks = LineSql.parse("SHOW LOCKS mart.orders EXTENDED");
        assertEquals(SqlDialect.HIVE, locks.getDialect());
        assertEquals(StatementType.READ_METADATA, locks.getStatementType());
        assertEquals("orders", locks.getInputTables().get(0).getName());
        assertTrue(locks.getDiagnostics().isEmpty());
        assertDialect(SqlDialect.HIVE, "LOCK TABLE mart.orders SHARED");
        assertDialect(SqlDialect.HIVE, "UNLOCK TABLE mart.orders");
        assertDialect(SqlDialect.HIVE, "SHOW COMPACTIONS");
        assertDialect(SqlDialect.HIVE, "RELOAD FUNCTION");
        assertDialect(SqlDialect.MYSQL, "LOCK TABLES mart.orders READ");
        assertDialect(SqlDialect.SPARK, "SELECT 'LOCK TABLE mart.orders SHARED' AS note");
    }

    @Test
    public void recoversFlinkExplainAfterStrongSparkDetectionFails() {
        String sql = "EXPLAIN PLAN FOR SELECT `count`, COUNT(word) AS word_count "
                + "FROM (SELECT `count`, word FROM MyTable1 WHERE word LIKE 'F%' "
                + "UNION ALL SELECT `count`, word FROM MyTable2) tmp GROUP BY `count`";
        LineageResult hinted = LineSql.parse(sql, SqlDialect.SPARK);
        assertEquals("SPARK_PARSE_ERROR", hinted.getDiagnostics().get(0).getCode());

        LineageResult actual = LineSql.parse(sql);
        assertEquals(SqlDialect.FLINK, actual.getDialect());
        assertEquals(StatementType.READ_METADATA, actual.getStatementType());
        assertEquals("MyTable1", actual.getInputTables().get(0).getName());
        assertEquals("MyTable2", actual.getInputTables().get(1).getName());
        assertTrue(actual.getDiagnostics().isEmpty());
    }

    @Test
    public void recoversGenericSparkFailureOnlyWithAnUnambiguousParser() {
        String sql = "SELECT user_id, ARRAY_AGG(amount IGNORE NULLS) AS amounts "
                + "FROM dwd.orders GROUP BY user_id";
        LineageResult recovered = LineSql.parse(sql);
        assertEquals(SqlDialect.FLINK, recovered.getDialect());
        assertEquals(StatementType.SELECT, recovered.getStatementType());
        assertTrue(recovered.getDiagnostics().isEmpty());
        assertEquals("amount", recovered.getColumnLineage().get(1).getSources().get(0).getName());
        assertTrue(recovered.getDialectDetectionReason().contains("generic Spark failed"));

        LineageResult hinted = LineSql.parse(sql, SqlDialect.SPARK);
        assertEquals(SqlDialect.SPARK, hinted.getDialect());
        assertEquals("SPARK_PARSE_ERROR", hinted.getDiagnostics().get(0).getCode());

        LineageResult ambiguous = LineSql.parse("CREATE DATABASE IF NOT EXISTS mart COMMENT 'mart layer' "
                + "LOCATION '/warehouse/mart.db' TBLPROPERTIES ('owner' = 'data')");
        assertEquals(SqlDialect.SPARK, ambiguous.getDialect());
        assertEquals("SPARK_PARSE_ERROR", ambiguous.getDiagnostics().get(0).getCode());

        List<LineageResult> routineFragments =
                LineSql.parseScript("ALTER PROCEDURE dbo.refresh_orders AS BEGIN SELECT id FROM dbo.orders; END;");
        assertTrue(routineFragments.size() > 1);
        assertTrue(routineFragments.stream().allMatch(result -> result.getDialect() == SqlDialect.SPARK));

        LineageResult dynamic = LineSql.parse("EXECUTE IMMEDIATE sql_text");
        assertEquals(SqlDialect.SPARK, dynamic.getDialect());
        assertEquals("DYNAMIC_SQL_NOT_EXPANDED", dynamic.getDiagnostics().get(0).getCode());
    }

    @Test
    public void detectsFlinkTemporaryViewLifecycleWithLaterDropEvidence() {
        List<LineageResult> results = LineSql.parseScript(
                "CREATE TEMPORARY VIEW lake.ops.Rates AS SELECT amount FROM ods.LiveRates; "
                        + "CREATE TEMPORARY VIEW lake.ops.rates AS SELECT amount FROM ods.ArchivedRates; "
                        + "DROP TEMPORARY VIEW lake.ops.Rates; SELECT amount FROM lake.ops.rates;");
        assertEquals(4, results.size());
        for (LineageResult result : results) {
            assertEquals(SqlDialect.FLINK, result.getDialect());
            assertTrue(result.getDiagnostics().isEmpty());
        }
        assertEquals(StatementType.DROP_VIEW, results.get(2).getStatementType());
        assertEquals("ArchivedRates", results.get(3).getColumnLineage().get(0).getSources().get(0).getTable().getName());
        assertDialect(SqlDialect.SPARK, "DROP VIEW IF EXISTS rates");
        assertDialect(SqlDialect.SPARK, "SELECT 'DROP TEMPORARY VIEW lake.ops.Rates' AS note");
    }

    @Test
    public void parsesSharedInheritedWindowsWithoutUnusedReferences() {
        LineageResult result = LineSql.parse("SELECT SUM(e.amount) OVER w2 AS total FROM ods.events e "
                + "WINDOW w1 AS (PARTITION BY e.user_id), w2 AS (w1 ORDER BY e.event_time), "
                + "unused AS (PARTITION BY e.tenant_id)");
        assertEquals(SqlDialect.UNKNOWN, result.getDialect());
        assertEquals(StatementType.SELECT, result.getStatementType());
        assertEquals(3, result.getColumnLineage().get(0).getSources().size());
        assertEquals(2, result.getColumnUsages().size());
        assertEquals("event_time", result.getColumnUsages().get(1).getColumn().getName());
        assertTrue(result.getDiagnostics().isEmpty());
    }

    @Test
    public void parsesSharedPaginationWithProjectionAndOrdering() {
        LineageResult result = LineSql.parse("SELECT id, amount FROM dwd.orders ORDER BY order_time FETCH NEXT ROW ONLY");
        assertEquals(SqlDialect.UNKNOWN, result.getDialect());
        assertEquals(StatementType.SELECT, result.getStatementType());
        assertEquals("orders", result.getInputTables().get(0).getName());
        assertEquals(2, result.getColumnLineage().size());
        assertEquals("order_time", result.getColumnUsages().get(0).getColumn().getName());
        assertTrue(result.getDiagnostics().isEmpty());
    }

    @Test
    public void parsesSharedSimpleRoleCommands() {
        for (String sql : new String[] {"CREATE ROLE analyst", "DROP ROLE analyst", "SHOW ROLES"}) {
            LineageResult result = LineSql.parse(sql);
            assertEquals(SqlDialect.UNKNOWN, result.getDialect());
            assertEquals(sql.startsWith("SHOW") ? StatementType.READ_METADATA : StatementType.CONTROL,
                    result.getStatementType());
            assertTrue(result.getDiagnostics().isEmpty());
            assertTrue(result.getInputTables().isEmpty());
            assertTrue(result.getOutputTables().isEmpty());
        }
    }

    @Test
    public void parsesSharedSingleColumnAddition() {
        LineageResult result = LineSql.parse("ALTER TABLE mart_users ADD age INT");
        assertEquals(SqlDialect.UNKNOWN, result.getDialect());
        assertEquals(StatementType.ALTER_TABLE, result.getStatementType());
        assertEquals("mart_users", result.getOutputTables().get(0).getName());
        assertEquals("age", result.getColumnUsages().get(0).getColumn().getName());
        assertTrue(result.getDiagnostics().isEmpty());
    }

    @Test
    public void parsesSharedColumnReplacementWithHiveStructFields() {
        LineageResult result = LineSql.parse("ALTER TABLE mart.users REPLACE COLUMNS "
                + "(user_id BIGINT, profile STRUCT<email:STRING,tags:ARRAY<STRING>>) CASCADE");
        assertEquals(SqlDialect.UNKNOWN, result.getDialect());
        assertEquals(StatementType.ALTER_TABLE, result.getStatementType());
        assertEquals("users", result.getOutputTables().get(0).getName());
        assertEquals(2, result.getColumnUsages().size());
        assertEquals("profile", result.getColumnUsages().get(1).getColumn().getName());
        assertTrue(result.getDiagnostics().isEmpty());
    }

    @Test
    public void parsesSharedColumnMaintenanceWithModelReferences() {
        LineageResult result = LineSql.parse("ALTER TABLE ods.orders CHANGE COLUMN old_price price "
                + "DECIMAL(12, 2) AFTER order_id CASCADE");
        assertEquals(SqlDialect.UNKNOWN, result.getDialect());
        assertEquals(StatementType.ALTER_TABLE, result.getStatementType());
        assertEquals("orders", result.getOutputTables().get(0).getName());
        assertEquals(3, result.getColumnUsages().size());
        assertEquals("old_price", result.getColumnUsages().get(0).getColumn().getName());
        assertEquals("price", result.getColumnUsages().get(1).getColumn().getName());
        assertEquals("order_id", result.getColumnUsages().get(2).getColumn().getName());
        assertTrue(result.getDiagnostics().isEmpty());
    }

    @Test
    public void parsesSharedParenthesizedColumnDrop() {
        LineageResult drop = LineSql.parse("ALTER TABLE ods.orders DROP (old_price, old_status)");
        assertEquals(SqlDialect.UNKNOWN, drop.getDialect());
        assertEquals(StatementType.ALTER_TABLE, drop.getStatementType());
        assertEquals("ods", drop.getOutputTables().get(0).getSchema());
        assertEquals("orders", drop.getOutputTables().get(0).getName());
        assertTrue(drop.getDiagnostics().isEmpty());
    }

    @Test
    public void parsesSharedMaterializedViewDropWithItsTarget() {
        LineageResult drop = LineSql.parse("DROP MATERIALIZED VIEW IF EXISTS `mart`.`user_totals`");
        assertEquals(SqlDialect.UNKNOWN, drop.getDialect());
        assertEquals(StatementType.DROP_VIEW, drop.getStatementType());
        assertEquals("mart", drop.getOutputTables().get(0).getSchema());
        assertEquals("user_totals", drop.getOutputTables().get(0).getName());
        assertTrue(drop.getDiagnostics().isEmpty());
    }

    @Test
    public void parsesSharedShowCreateDatabaseAsMetadata() {
        LineageResult database = LineSql.parse("SHOW CREATE DATABASE `mart`");
        assertEquals(SqlDialect.UNKNOWN, database.getDialect());
        assertEquals(StatementType.READ_METADATA, database.getStatementType());
        assertTrue(database.getInputTables().isEmpty());
        assertTrue(database.getOutputTables().isEmpty());
        assertTrue(database.getDiagnostics().isEmpty());
    }

    @Test
    public void parsesSharedShowCreateViewWithItsViewReference() {
        LineageResult view = LineSql.parse("SHOW CREATE VIEW `mart`.`daily_orders`");
        assertEquals(SqlDialect.UNKNOWN, view.getDialect());
        assertEquals(StatementType.READ_METADATA, view.getStatementType());
        assertEquals("mart", view.getInputTables().get(0).getSchema());
        assertEquals("daily_orders", view.getInputTables().get(0).getName());
        assertTrue(view.getDiagnostics().isEmpty());
    }

    @Test
    public void parsesSharedCatalogDropWithUnknownDialect() {
        LineageResult drop = LineSql.parse("DROP CATALOG /* if present */ IF EXISTS `lake`");
        assertEquals(SqlDialect.UNKNOWN, drop.getDialect());
        assertEquals(StatementType.CONTROL, drop.getStatementType());
        assertTrue(drop.getDiagnostics().isEmpty());
        assertTrue(drop.getInputTables().isEmpty());
        assertTrue(drop.getOutputTables().isEmpty());
        assertDialect(SqlDialect.SPARK, "SELECT 'DROP CATALOG IF EXISTS lake'");
    }

    @Test
    public void detectsFlinkTemporaryViewIfAbsentAndKeepsViewLineage() {
        LineageResult view = LineSql.parse("CREATE TEMPORARY VIEW IF NOT EXISTS tmp.v_orders "
                + "COMMENT 'recent orders' AS SELECT order_id FROM ods.orders");
        assertEquals(SqlDialect.FLINK, view.getDialect());
        assertEquals(StatementType.CREATE_VIEW, view.getStatementType());
        assertEquals("v_orders", view.getOutputTables().get(0).getName());
        assertEquals("order_id", view.getColumnLineage().get(0).getSources().get(0).getName());
        assertTrue(view.getDiagnostics().isEmpty());
        assertDialect(SqlDialect.SPARK, "CREATE TEMPORARY VIEW v_orders AS SELECT order_id FROM ods.orders");
        assertDialect(SqlDialect.SPARK, "CREATE VIEW IF NOT EXISTS v_orders AS SELECT order_id FROM ods.orders");
    }

    @Test
    public void detectsFlinkDistributionWatermarkAndCurrentCatalog() {
        LineageResult distribution = LineSql.parse(
                "ALTER TABLE ods.orders ADD DISTRIBUTION BY HASH(order_id) INTO 4 BUCKETS");
        assertEquals(SqlDialect.FLINK, distribution.getDialect());
        assertEquals(StatementType.ALTER_TABLE, distribution.getStatementType());
        assertEquals("orders", distribution.getOutputTables().get(0).getName());
        assertEquals("order_id", distribution.getColumnUsages().get(0).getColumn().getName());
        assertTrue(distribution.getDiagnostics().isEmpty());
        LineageResult modified = LineSql.parse("ALTER TABLE IF EXISTS `lake`.`ods`.`orders` "
                + "MODIFY DISTRIBUTION BY HASH(order_id, tenant_id)");
        assertEquals(SqlDialect.FLINK, modified.getDialect());
        assertEquals(StatementType.ALTER_TABLE, modified.getStatementType());
        assertEquals("orders", modified.getOutputTables().get(0).getName());
        assertEquals(2, modified.getColumnUsages().size());
        assertEquals("tenant_id", modified.getColumnUsages().get(1).getColumn().getName());
        assertTrue(modified.getDiagnostics().isEmpty());
        assertDialect(SqlDialect.FLINK, "ALTER TABLE ods.orders MODIFY DISTRIBUTION INTO 8 BUCKETS");
        assertDialect(SqlDialect.FLINK, "ALTER TABLE ods.orders DROP DISTRIBUTION");
        assertDialect(SqlDialect.FLINK, "ALTER TABLE ods.orders DROP WATERMARK");
        assertDialect(SqlDialect.FLINK, "SHOW CURRENT CATALOG");
        assertDialect(SqlDialect.SPARK, "SHOW CURRENT DATABASE");
        assertDialect(SqlDialect.SPARK, "SELECT current_catalog()");
        assertDialect(SqlDialect.SPARK, "SELECT 'ALTER TABLE ods.orders DROP WATERMARK' AS note");
    }

    @Test
    public void detectsFlinkRenameWithBareColumnAndPartitionOptions() {
        LineageResult rename = LineSql.parse("ALTER TABLE ods.orders RENAME request_body TO payload");
        assertEquals(SqlDialect.FLINK, rename.getDialect());
        assertEquals(StatementType.ALTER_TABLE, rename.getStatementType());
        assertEquals("orders", rename.getOutputTables().get(0).getName());
        assertTrue(rename.getDiagnostics().isEmpty());

        LineageResult partition = LineSql.parse("ALTER TABLE ods.orders ADD PARTITION (dt = '2026-08-31') "
                + "WITH ('path' = '/dt=2026-08-31') PARTITION (dt = '2026-09-01') WITH ('path' = '/dt=2026-09-01')");
        assertEquals(SqlDialect.FLINK, partition.getDialect());
        assertEquals(StatementType.ALTER_TABLE, partition.getStatementType());
        assertTrue(partition.getDiagnostics().isEmpty());
        assertDialect(SqlDialect.FLINK, "DESC CATALOG EXTENDED prod_catalog");
        assertDialect(SqlDialect.SPARK, "SELECT 'DESC CATALOG EXTENDED prod_catalog' AS note");
    }

    @Test
    public void detectsFlinkFunctionClassesAndFilteredMetadata() {
        LineageResult function = LineSql.parse("CREATE FUNCTION udf.normalize_phone "
                + "AS com.example.udf.NormalizePhone LANGUAGE JAVA USING JAR 'file:///opt/flink/udf.jar'");
        assertEquals(SqlDialect.FLINK, function.getDialect());
        assertEquals(StatementType.CREATE_ROUTINE, function.getStatementType());
        assertTrue(function.getDiagnostics().isEmpty());
        assertDialect(SqlDialect.FLINK, "ALTER FUNCTION udf.normalize_phone AS 'com.example.Phone' LANGUAGE JAVA");
        assertDialect(SqlDialect.SPARK,
                "CREATE TEMPORARY FUNCTION f AS 'com.example.F' USING JAR 'file:///opt/spark/f.jar'");

        LineageResult columns = LineSql.parse("SHOW COLUMNS FROM prod_catalog.dwd.orders NOT LIKE 'debug_%'");
        assertEquals(SqlDialect.FLINK, columns.getDialect());
        assertEquals(StatementType.READ_METADATA, columns.getStatementType());
        assertEquals("orders", columns.getInputTables().get(0).getName());
        assertTrue(columns.getDiagnostics().isEmpty());
        assertDialect(SqlDialect.FLINK, "SHOW VIEWS FROM prod_catalog.dwd NOT LIKE 'tmp_%'");
        assertDialect(SqlDialect.FLINK, "SHOW PROCEDURES FROM prod_catalog.ops_db LIKE 'refresh_%'");
        assertDialect(SqlDialect.FLINK, "SHOW CATALOGS NOT LIKE 'temporary_%'");
        assertDialect(SqlDialect.FLINK, "SHOW DATABASES IN `prod` NOT ILIKE 'temporary_%'");
        assertDialect(SqlDialect.FLINK, "SHOW PROCEDURES ILIKE 'REFRESH_%'");
        LineageResult functions = LineSql.parse("SHOW USER FUNCTIONS IN `prod`.`ops` ILIKE 'REFRESH_%'");
        assertEquals(SqlDialect.FLINK, functions.getDialect());
        assertEquals(StatementType.READ_METADATA, functions.getStatementType());
        assertTrue(functions.getInputTables().isEmpty());
        assertTrue(functions.getDiagnostics().isEmpty());
        assertDialect(SqlDialect.POSTGRESQL, "SELECT id FROM logs WHERE payload ILIKE 'REFRESH_%'");
        assertDialect(SqlDialect.SPARK, "SHOW PROCEDURES IN system");
        assertDialect(SqlDialect.SPARK, "SELECT 'SHOW VIEWS NOT LIKE tmp' AS message");
    }

    @Test
    public void detectsFlinkFunctionArtifactsWithoutClaimingSparkJarFunctions() {
        LineageResult function = LineSql.parse("CREATE TEMPORARY FUNCTION udf.parse_json "
                + "AS 'com.example.udf.ParseJson' LANGUAGE JAVA "
                + "USING ARTIFACT 'file:///opt/flink/artifacts/json-udf.jar'");
        assertEquals(SqlDialect.FLINK, function.getDialect());
        assertEquals(StatementType.CREATE_ROUTINE, function.getStatementType());
        assertTrue(function.getDiagnostics().isEmpty());
        assertDialect(SqlDialect.SPARK,
                "CREATE TEMPORARY FUNCTION f AS 'com.example.F' USING JAR 'file:///opt/spark/f.jar'");
        assertDialect(SqlDialect.SPARK, "SELECT 'CREATE FUNCTION f USING ARTIFACT' AS note");
    }

    @Test
    public void detectsHiveLateralTableValues() {
        LineageResult values = LineSql.parse("SELECT v.item FROM raw.docs d "
                + "LATERAL TABLE(VALUES(d.sku)) v(item)");
        assertEquals(SqlDialect.HIVE, values.getDialect());
        assertEquals(StatementType.SELECT, values.getStatementType());
        assertEquals("sku", values.getColumnLineage().get(0).getSources().get(0).getName());
        assertDialect(SqlDialect.SPARK, "SELECT 'FROM TABLE(VALUES(1))' AS text_value");
    }

    @Test
    public void detectsOracleDataUseCaseDomainSyntax() {
        LineageResult domain = LineSql.parse("CREATE DOMAIN workflow.state AS ENUM (queued = 1, done = 2)");
        assertEquals(SqlDialect.ORACLE, domain.getDialect());
        assertEquals(StatementType.CONTROL, domain.getStatementType());
        assertDialect(SqlDialect.ORACLE, "ALTER DOMAIN workflow.state MODIFY DISPLAY LOWER(state)");
        assertDialect(SqlDialect.ORACLE, "DROP DOMAIN workflow.state FORCE PRESERVE");
        assertDialect(SqlDialect.POSTGRESQL, "ALTER DOMAIN workflow.state VALIDATE CONSTRAINT state_check");
        assertDialect(SqlDialect.SPARK, "SELECT 'ALTER DOMAIN workflow.state DROP DISPLAY' AS message");
    }

    @Test
    public void detectsPostgresSchemaDdlWithoutGenericObjectNames() {
        assertEquals(StatementType.CONTROL, LineSql.parse("CREATE EVENT TRIGGER audit_ddl "
                + "ON ddl_command_end WHEN TAG IN ('CREATE VIEW') EXECUTE FUNCTION audit.log_ddl()")
                .getStatementType());
        assertDialect(SqlDialect.POSTGRESQL, "ALTER EVENT TRIGGER audit_ddl ENABLE REPLICA");
        assertDialect(SqlDialect.POSTGRESQL, "ALTER TYPE app.status ADD VALUE IF NOT EXISTS 'queued' AFTER 'new'");
        assertDialect(SqlDialect.POSTGRESQL, "CREATE TYPE app.time_range AS RANGE (subtype = timestamptz)");
        assertDialect(SqlDialect.POSTGRESQL, "ALTER DOMAIN app.amount VALIDATE CONSTRAINT nonnegative");
        assertDialect(SqlDialect.SPARK, "SELECT 'CREATE EVENT TRIGGER audit_ddl' AS note");
    }

    @Test
    public void detectsSqlServerNativeCursorControl() {
        LineageResult fetch = LineSql.parse("FETCH ABSOLUTE @offset FROM report_cursor INTO @amount");
        assertEquals(SqlDialect.SQLSERVER, fetch.getDialect());
        assertEquals(StatementType.CONTROL, fetch.getStatementType());
        assertDialect(SqlDialect.SQLSERVER, "FETCH LAST FROM GLOBAL report_cursor");
        assertDialect(SqlDialect.SPARK, "FETCH report_cursor INTO @amount");
        assertDialect(SqlDialect.SQLSERVER, "DECLARE report_cursor CURSOR LOCAL SCROLL STATIC TYPE_WARNING "
                + "FOR SELECT amount FROM warehouse.orders");
        assertDialect(SqlDialect.SPARK, "SELECT 'FETCH LAST FROM GLOBAL report_cursor' AS notes");
        assertDialect(SqlDialect.POSTGRESQL,
                "DECLARE report_cursor CURSOR FOR SELECT type_warning::text FROM warehouse.orders");
    }

    @Test
    public void ignoresFlinkAndPostgresSyntaxInsideQuotedText() {
        assertDialect(SqlDialect.SPARK, "SELECT 'CREATE CATALOG analytics' AS note");
        assertDialect(SqlDialect.SPARK, "SELECT 'USE CATALOG analytics' AS note");
        assertDialect(SqlDialect.SPARK, "SELECT 'WATERMARK FOR event_time AS event_time' AS note");
        assertDialect(SqlDialect.SPARK, "SELECT 'JSON_VALUE(payload)' AS note");
        assertDialect(SqlDialect.SPARK, "SELECT 'ON CONFLICT DO NOTHING' AS note");
        assertDialect(SqlDialect.SPARK, "SELECT 'RETURNING order_id' AS note");
        assertDialect(SqlDialect.SPARK, "SELECT 'name ILIKE pattern or value::text' AS note");
        assertDialect(SqlDialect.SQLSERVER, "SELECT id AS [WATERMARK FOR event_time] FROM ods.events");
        assertDialect(SqlDialect.FLINK, "CREATE CATALOG analytics WITH ('type' = 'in_memory')");
        assertDialect(SqlDialect.FLINK, "SELECT JSON_VALUE(payload, '$.code') FROM ods.events");
        assertDialect(SqlDialect.POSTGRESQL, "SELECT code::text FROM ods.events");
        assertDialect(SqlDialect.POSTGRESQL, "INSERT INTO ods.events VALUES (1) ON CONFLICT DO NOTHING");
    }

    @Test
    public void detectsFlinkCatalogAndDatabaseOptions() {
        assertDialect(SqlDialect.FLINK, "ALTER CATALOG `prod.catalog` SET ('default-database' = 'analytics')");
        assertDialect(SqlDialect.FLINK, "ALTER CATALOG production RESET ('default-database')");
        assertDialect(SqlDialect.FLINK, "ALTER CATALOG production COMMENT 'production catalog'");
        LineageResult database = LineSql.parse(
                "ALTER DATABASE production.analytics SET ('location' = 'file:///warehouse/analytics')");
        assertEquals(SqlDialect.FLINK, database.getDialect());
        assertTrue(database.getDiagnostics().isEmpty());
        LineageResult create = LineSql.parse("CREATE DATABASE IF NOT EXISTS `lake`.`analytics` "
                + "COMMENT 'team''s events; database' WITH ('owner' = 'data-platform')");
        assertEquals(SqlDialect.FLINK, create.getDialect());
        assertEquals(StatementType.CREATE_SCHEMA, create.getStatementType());
        assertTrue(create.getDiagnostics().isEmpty());
        assertDialect(SqlDialect.FLINK, "SET 'pipeline.name' = 'lineage'; "
                + "CREATE DATABASE analytics WITH ('owner' = 'data-platform');");
        assertDialect(SqlDialect.SPARK, "CREATE DATABASE analytics COMMENT 'with (fake options)'");
        assertDialect(SqlDialect.SPARK, "SELECT 'ALTER CATALOG production COMMENT' AS notes");
    }

    @Test
    public void detectsFlinkExplainDetailsAndJarManagement() {
        LineageResult plan = LineSql.parse("EXPLAIN CHANGELOG_MODE, JSON_EXECUTION_PLAN "
                + "INSERT INTO mart.rollup SELECT id FROM ods.events WHERE active");
        assertEquals(SqlDialect.FLINK, plan.getDialect());
        assertEquals(StatementType.READ_METADATA, plan.getStatementType());
        assertEquals("events", plan.getInputTables().get(0).getName());
        assertEquals("rollup", plan.getOutputTables().get(0).getName());
        assertEquals("active", plan.getColumnUsages().get(0).getColumn().getName());
        assertTrue(plan.getDiagnostics().isEmpty());
        assertDialect(SqlDialect.FLINK, "EXPLAIN PLAN_ADVICE SELECT id FROM ods.events");
        assertDialect(SqlDialect.FLINK, "SHOW JARS");
        assertDialect(SqlDialect.FLINK, "REMOVE JAR 'file:///opt/flink/extensions/example.jar'");
        assertDialect(SqlDialect.SPARK, "SELECT 'EXPLAIN CHANGELOG_MODE SELECT id; SHOW JARS' AS notes");
        assertDialect(SqlDialect.POSTGRESQL, "EXPLAIN (GENERIC_PLAN TRUE, FORMAT JSON) SELECT id FROM ods.events");
    }

    @Test
    public void detectsFlinkChangelogConversion() {
        assertDialect(SqlDialect.FLINK, "SELECT id FROM FROM_CHANGELOG(input => TABLE ods.events)");
        assertDialect(SqlDialect.FLINK, "SELECT id FROM TO_CHANGELOG(input => TABLE ods.events)");
        assertDialect(SqlDialect.SPARK, "SELECT to_changelog(value) FROM ods.events");
        assertDialect(SqlDialect.SPARK, "SELECT 'FROM FROM_CHANGELOG(input => TABLE ods.events)' AS note");
    }

    @Test
    public void detectsFlinkModelManagementAndInference() {
        assertDialect(SqlDialect.FLINK, "ALTER MODEL ml.churn RENAME TO ml.churn_v2");
        assertDialect(SqlDialect.FLINK, "SHOW CREATE MODEL ml.churn_v2");
        assertDialect(SqlDialect.FLINK, "DESCRIBE MODEL EXTENDED ml.churn_v2");
        assertDialect(SqlDialect.FLINK, "SHOW MODELS IN ml NOT LIKE 'temporary_%'");
        assertDialect(SqlDialect.FLINK, "DROP TEMPORARY MODEL IF EXISTS ml.churn");
        LineageResult inference = LineSql.parse("SELECT * FROM ML_PREDICT("
                + "TABLE dwd.user_features, MODEL ml.churn_v2, DESCRIPTOR(age))");
        assertEquals(SqlDialect.FLINK, inference.getDialect());
        assertEquals(StatementType.SELECT, inference.getStatementType());
        assertEquals("user_features", inference.getInputTables().get(0).getName());
        assertTrue(inference.getDiagnostics().isEmpty());
        assertDialect(SqlDialect.SPARK, "SELECT ml_predict(age) FROM dwd.user_features");
        assertDialect(SqlDialect.SPARK, "SELECT 'FROM ML_PREDICT(TABLE t, MODEL m)' AS notes");
        assertDialect(SqlDialect.SQLSERVER, "DROP EXTERNAL MODEL churn");
    }

    @Test
    public void detectsFlinkModuleAndTemporarySystemFunctionCommands() {
        List<LineageResult> results = LineSql.parseScript("SHOW FULL MODULES; "
                + "LOAD MODULE hive WITH ('hive-version' = '3.1.3'); USE MODULES hive, core; "
                + "CREATE TEMPORARY SYSTEM FUNCTION parse_json AS 'com.example.ParseJson'; "
                + "DROP TEMPORARY SYSTEM FUNCTION parse_json; UNLOAD MODULE hive");
        assertEquals(6, results.size());
        for (LineageResult result : results) {
            assertEquals(SqlDialect.FLINK, result.getDialect());
            assertTrue(result.getDiagnostics().isEmpty());
        }
        assertEquals(StatementType.READ_METADATA, results.get(0).getStatementType());
        assertEquals(StatementType.CONTROL, results.get(1).getStatementType());
        assertEquals(StatementType.CONTROL, results.get(2).getStatementType());
        assertEquals(StatementType.CREATE_ROUTINE, results.get(3).getStatementType());
        assertEquals(StatementType.DROP_ROUTINE, results.get(4).getStatementType());
        assertEquals(StatementType.CONTROL, results.get(5).getStatementType());
        assertDialect(SqlDialect.FLINK, "SHOW MODULES");
        assertDialect(SqlDialect.SPARK, "SELECT 'LOAD MODULE hive; SHOW FULL MODULES' AS notes");
        assertDialect(SqlDialect.SPARK, "/* CREATE TEMPORARY SYSTEM FUNCTION test */ SELECT id FROM ods.events");
    }

    @Test
    public void detectsFlinkMaterializedTableLifecycleStatements() {
        LineageResult alter = LineSql.parse("ALTER MATERIALIZED TABLE mart.sales "
                + "AS SELECT product_id FROM staging.orders");
        assertEquals(SqlDialect.FLINK, alter.getDialect());
        assertEquals(StatementType.ALTER_TABLE, alter.getStatementType());
        assertEquals("orders", alter.getInputTables().get(0).getName());
        assertDialect(SqlDialect.FLINK, "SHOW CREATE OR ALTER MATERIALIZED TABLE mart.sales");
        assertDialect(SqlDialect.FLINK, "SHOW MATERIALIZED TABLES IN mart");
        assertDialect(SqlDialect.FLINK, "DROP MATERIALIZED TABLE IF EXISTS mart.sales");
        assertDialect(SqlDialect.SPARK, "SELECT 'ALTER MATERIALIZED TABLE mart.sales SUSPEND' AS message");
    }

    @Test
    public void detectsPostgresForeignDataStatementsAcrossWhitespace() {
        LineageResult created = LineSql.parse("CREATE /* fdw */ FOREIGN\nTABLE ext.orders (id bigint) SERVER remote");
        assertEquals(SqlDialect.POSTGRESQL, created.getDialect());
        assertEquals(StatementType.CREATE_TABLE, created.getStatementType());
        assertEquals("orders", created.getOutputTables().get(0).getName());
        LineageResult imported = LineSql.parse("IMPORT FOREIGN SCHEMA sales LIMIT TO (orders, \"order.items\") "
                + "FROM SERVER remote INTO ext");
        assertEquals(SqlDialect.POSTGRESQL, imported.getDialect());
        assertEquals(StatementType.CONTROL, imported.getStatementType());
        assertEquals(2, imported.getOutputTables().size());
        assertEquals("ext", imported.getOutputTables().get(1).getSchema());
        assertEquals("order.items", imported.getOutputTables().get(1).getName());
        assertDialect(SqlDialect.POSTGRESQL, "CREATE USER MAPPING FOR CURRENT_USER SERVER remote");
        assertDialect(SqlDialect.SPARK, "SELECT 'IMPORT FOREIGN SCHEMA sales' AS message");
    }

    @Test
    public void detectsPostgresExtensionLifecycle() {
        List<LineageResult> results = LineSql.parseScript(
                "CREATE EXTENSION IF NOT EXISTS pg_trgm WITH SCHEMA tools VERSION '1.6' CASCADE; "
                + "ALTER EXTENSION pg_trgm UPDATE TO '1.7'; "
                + "ALTER EXTENSION pg_trgm SET SCHEMA search_ext; "
                + "DROP EXTENSION IF EXISTS pg_trgm");
        assertEquals(4, results.size());
        for (LineageResult result : results) {
            assertEquals(SqlDialect.POSTGRESQL, result.getDialect());
            assertEquals(StatementType.CONTROL, result.getStatementType());
            assertTrue(result.getDiagnostics().isEmpty());
        }
        assertDialect(SqlDialect.SPARK, "SELECT 'CREATE EXTENSION pg_trgm' AS message");
    }

    @Test
    public void detectsPostgresAliasForJoinUsingColumns() {
        LineageResult result = LineSql.parse("SELECT \"Join keys\".id FROM ods.orders "
                + "LEFT JOIN ods.invoices USING (ID) AS \"Join keys\"");
        assertEquals(SqlDialect.POSTGRESQL, result.getDialect());
        assertEquals(StatementType.SELECT, result.getStatementType());
        assertTrue(result.getDiagnostics().isEmpty());
        assertEquals(2, result.getColumnUsages().size());
        assertEquals(new TableRef(null, "ods", "orders"),
                result.getColumnLineage().get(0).getSources().get(0).getTable());
        assertDialect(SqlDialect.SPARK, "SELECT id FROM ods.orders JOIN ods.invoices USING (id)");
        assertDialect(SqlDialect.SPARK, "SELECT 'JOIN a USING (id) AS keys' AS note");
    }

    @Test
    public void tracesSqlServerInsertExecLiteralSelect() {
        LineageResult result = LineSql.parse("INSERT INTO report.sink (marker, source_id, total) "
                + "EXEC sys.sp_executesql @stmt = N'SELECT 7, src.id, src.price + src.tax "
                + "FROM dbo.events src WHERE src.active = 1'");
        assertEquals(SqlDialect.SQLSERVER, result.getDialect());
        assertEquals(StatementType.INSERT, result.getStatementType());
        assertTrue(result.getDiagnostics().isEmpty());
        assertEquals("events", result.getInputTables().get(0).getName());
        assertEquals("sink", result.getOutputTables().get(0).getName());
        assertEquals(3, result.getColumnLineage().size());
        assertEquals("marker", result.getColumnLineage().get(0).getTarget().getName());
        assertTrue(result.getColumnLineage().get(0).getSources().isEmpty());
        assertEquals("source_id", result.getColumnLineage().get(1).getTarget().getName());
        assertEquals("id", result.getColumnLineage().get(1).getSources().get(0).getName());
        assertEquals(2, result.getColumnLineage().get(2).getSources().size());
        assertEquals("active", result.getColumnUsages().get(0).getColumn().getName());

        LineageResult wildcard = LineSql.parse("INSERT INTO report.sink (id) "
                + "EXEC sys.sp_executesql N'SELECT * FROM dbo.events WHERE active = 1'");
        assertEquals("events", wildcard.getInputTables().get(0).getName());
        assertTrue(wildcard.getColumnLineage().isEmpty());
        assertEquals(1, wildcard.getColumnUsages().size());

        LineageResult set = LineSql.parse("INSERT INTO report.sink (event_id) "
                + "EXEC sys.sp_executesql N'SELECT id FROM dbo.live UNION ALL SELECT id FROM dbo.archive'");
        assertEquals(2, set.getInputTables().size());
        assertEquals(1, set.getColumnLineage().size());
        assertEquals("event_id", set.getColumnLineage().get(0).getTarget().getName());
        assertEquals(2, set.getColumnLineage().get(0).getSources().size());

        LineageResult mismatch = LineSql.parse("INSERT INTO report.sink (id, amount) "
                + "EXEC sys.sp_executesql N'SELECT id FROM dbo.events'");
        assertEquals(1, mismatch.getInputTables().size());
        assertTrue(mismatch.getColumnLineage().isEmpty());

        LineageResult variable = LineSql.parse("INSERT INTO report.sink EXEC sys.sp_executesql @query");
        assertEquals(StatementType.INSERT, variable.getStatementType());
        assertTrue(variable.getInputTables().isEmpty());
        assertEquals("DYNAMIC_SQL_NOT_EXPANDED", variable.getDiagnostics().get(0).getCode());

        LineageResult assignment = LineSql.parse("INSERT INTO report.sink (id) "
                + "EXEC sys.sp_executesql N'SELECT @id = e.id FROM dbo.events e', N'@id int', 0");
        assertTrue(assignment.getColumnLineage().isEmpty());
        assertEquals("DYNAMIC_SQL_NOT_EXPANDED", assignment.getDiagnostics().get(0).getCode());

        LineageResult write = LineSql.parse("INSERT INTO report.sink EXEC sys.sp_executesql "
                + "N'SELECT id INTO dbo.other FROM dbo.events'");
        assertEquals(1, write.getOutputTables().size());
        assertTrue(write.getInputTables().isEmpty());
        assertEquals("DYNAMIC_SQL_NOT_EXPANDED", write.getDiagnostics().get(0).getCode());
    }

    @Test
    public void detectsSqlServerTemporaryTableScriptsAndMaintenanceSyntax() {
        List<LineageResult> results = LineSql.parseScript("CREATE TABLE #active (event_id int); "
                + "INSERT INTO #active (event_id) SELECT id FROM dbo.events WHERE enabled = 1; "
                + "SELECT event_id FROM #active; DROP TABLE IF EXISTS #active;");
        assertEquals(4, results.size());
        for (LineageResult result : results) {
            assertEquals(SqlDialect.SQLSERVER, result.getDialect());
            assertTrue(result.getDiagnostics().isEmpty());
        }
        assertEquals(StatementType.CREATE_TABLE, results.get(0).getStatementType());
        assertEquals("#active", results.get(1).getColumnLineage().get(0).getTarget().getTable().getName());
        assertEquals("events", results.get(1).getColumnLineage().get(0).getSources().get(0).getTable().getName());
        assertEquals(StatementType.DROP_TABLE, results.get(3).getStatementType());
        assertDialect(SqlDialect.SQLSERVER, "DROP TABLE IF EXISTS ##shared_events");
        assertDialect(SqlDialect.SQLSERVER, "CREATE NONCLUSTERED COLUMNSTORE INDEX idx ON dbo.events (id)");
        assertDialect(SqlDialect.SQLSERVER, "DBCC CHECKTABLE (dbo.events)");
        assertDialect(SqlDialect.SPARK, "SELECT id FROM #events#");
        assertDialect(SqlDialect.SPARK, "SELECT 'CREATE TABLE #events (id int)' AS note");
    }

    @Test
    public void detectsSqlServerExecuteAndPreservesUnicodeMetadataNames() {
        LineageResult columns = LineSql.parse("EXEC @rc = sys.sp_columns @table_owner=N'ops.schema', "
                + "@table_qualifier=N'warehouse', @table_name=N'order.history', @column_name=N'order''id'");
        assertEquals(SqlDialect.SQLSERVER, columns.getDialect());
        assertEquals(StatementType.READ_METADATA, columns.getStatementType());
        assertTrue(columns.getDiagnostics().isEmpty());
        assertEquals(new TableRef("warehouse", "ops.schema", "order.history"), columns.getInputTables().get(0));
        assertEquals("order'id", columns.getColumnUsages().get(0).getColumn().getName());
        assertDialect(SqlDialect.SQLSERVER, "EXEC dbo.refresh_cache @force = 1");
        assertDialect(SqlDialect.SQLSERVER, "INSERT INTO audit.summary (id) EXEC dbo.fetch_ids");
        assertDialect(SqlDialect.SPARK, "SELECT 'EXEC sys.sp_columns @table_name=sample' AS note");
    }

    @Test
    public void detectsPostgresTemporalRowOverlapExpressions() {
        LineageResult result = LineSql.parse("SELECT (a.start_time, a.end_time) OVERLAPS "
                + "(b.start_time, b.end_time) AS overlaps_window "
                + "FROM ops.windows a JOIN ops.requests b ON (a.id, a.kind) = (b.id, b.kind)");
        assertEquals(SqlDialect.POSTGRESQL, result.getDialect());
        assertEquals(StatementType.SELECT, result.getStatementType());
        assertTrue(result.getDiagnostics().isEmpty());
        assertEquals(4, result.getColumnLineage().get(0).getSources().size());
        assertEquals(4, result.getColumnUsages().size());
        assertDialect(SqlDialect.SPARK, "SELECT '(a, b) OVERLAPS (c, d)' AS sample");
    }

    @Test
    public void detectsPostgresRowLockStrengthsAndTableInheritance() {
        LineageResult locks = LineSql.parse("SELECT q.id, p.owner FROM queue.pending q "
                + "JOIN queue.partitions p ON q.partition_id = p.id WHERE q.ready "
                + "FOR NO KEY UPDATE OF q SKIP LOCKED FOR KEY SHARE OF p NOWAIT");
        assertEquals(SqlDialect.POSTGRESQL, locks.getDialect());
        assertEquals(StatementType.SELECT, locks.getStatementType());
        assertTrue(locks.getDiagnostics().isEmpty());
        assertEquals(2, locks.getInputTables().size());
        assertEquals("ready", locks.getColumnUsages().get(2).getColumn().getName());

        LineageResult table = LineSql.parse("TABLE \"history.store\".\"current.orders\" *");
        assertEquals(SqlDialect.POSTGRESQL, table.getDialect());
        assertEquals(StatementType.SELECT, table.getStatementType());
        assertTrue(table.getDiagnostics().isEmpty());
        assertEquals(new TableRef(null, "history.store", "current.orders"), table.getInputTables().get(0));
        assertDialect(SqlDialect.POSTGRESQL, "TABLE ONLY queue.pending");
        assertDialect(SqlDialect.SPARK, "SELECT 'FOR KEY SHARE OF q' AS note");
    }

    @Test
    public void detectsPostgresTableLikeTemplatesAndLocalColumns() {
        LineageResult create = LineSql.parse("CREATE TABLE mart.snapshot (LIKE \"template.set\".events INCLUDING ALL, "
                + "LIKE templates.audit EXCLUDING DEFAULTS, revision int GENERATED ALWAYS AS (version + 1) STORED)");
        assertEquals(SqlDialect.POSTGRESQL, create.getDialect());
        assertEquals(StatementType.CREATE_TABLE_LIKE, create.getStatementType());
        assertTrue(create.getDiagnostics().isEmpty());
        assertEquals(new TableRef(null, "template.set", "events"), create.getInputTables().get(0));
        assertEquals(new TableRef(null, "templates", "audit"), create.getInputTables().get(1));
        assertEquals("revision", create.getColumnLineage().get(0).getTarget().getName());
        assertEquals("version", create.getColumnLineage().get(0).getSources().get(0).getName());
        assertDialect(SqlDialect.SPARK, "SELECT 'CREATE TABLE t (LIKE u INCLUDING ALL)' AS note");
    }

    @Test
    public void detectsPostgresTwoPhaseTransactionsWithDeferredConstraints() {
        List<LineageResult> results = LineSql.parseScript("BEGIN; SET CONSTRAINTS accounting.invoice_fk DEFERRED; "
                + "INSERT INTO accounting.audit (id) SELECT id FROM staging.events WHERE accepted; "
                + "PREPARE TRANSACTION 'batch;42'; COMMIT PREPARED 'batch;42';");
        assertEquals(5, results.size());
        for (LineageResult result : results) {
            assertEquals(SqlDialect.POSTGRESQL, result.getDialect());
            assertTrue(result.getDiagnostics().isEmpty());
        }
        assertEquals(StatementType.CONTROL, results.get(1).getStatementType());
        assertEquals(StatementType.INSERT, results.get(2).getStatementType());
        assertEquals("accepted", results.get(2).getColumnUsages().get(0).getColumn().getName());
        assertEquals(StatementType.CONTROL, results.get(3).getStatementType());
        assertEquals(StatementType.CONTROL, results.get(4).getStatementType());
        assertDialect(SqlDialect.POSTGRESQL, "ROLLBACK PREPARED 'batch;42'");
        assertDialect(SqlDialect.SPARK, "SELECT 'COMMIT PREPARED batch' AS note");
    }

    @Test
    public void usesPostgresDiscardToIdentifyTemporaryViewScripts() {
        List<LineageResult> results = LineSql.parseScript(
                "CREATE TEMP VIEW recent_orders AS SELECT id FROM sales.orders WHERE is_recent; "
                + "SELECT id FROM recent_orders; DISCARD TEMP; SELECT id FROM recent_orders;");
        assertEquals(4, results.size());
        for (LineageResult result : results) {
            assertEquals(SqlDialect.POSTGRESQL, result.getDialect());
            assertTrue(result.getDiagnostics().isEmpty());
        }
        assertEquals(new TableRef(null, "sales", "orders"), results.get(1).getInputTables().get(0));
        assertEquals("is_recent", results.get(1).getColumnUsages().get(0).getColumn().getName());
        assertEquals(StatementType.CONTROL, results.get(2).getStatementType());
        assertEquals(new TableRef(null, null, "recent_orders"), results.get(3).getInputTables().get(0));
        assertTrue(results.get(3).getColumnUsages().isEmpty());
        assertDialect(SqlDialect.POSTGRESQL, "DISCARD SEQUENCES");
        assertDialect(SqlDialect.SPARK, "SELECT 'x; DISCARD TEMP; y' AS note");
    }

    @Test
    public void detectsPostgresAliasedDmlAndDataModifyingCtes() {
        LineageResult delete = LineSql.parse("DELETE FROM ONLY sales.orders o USING staging.expired e "
                + "WHERE o.id = e.order_id");
        assertEquals(SqlDialect.POSTGRESQL, delete.getDialect());
        assertEquals(StatementType.DELETE, delete.getStatementType());
        assertTrue(delete.getDiagnostics().isEmpty());
        assertTrue(delete.getInputTables().contains(new TableRef(null, "staging", "expired")));
        assertEquals(new TableRef(null, "sales", "orders"), delete.getOutputTables().get(0));
        assertDialect(SqlDialect.POSTGRESQL, "DELETE FROM sales.orders AS \"target orders\" "
                + "USING staging.expired WHERE \"target orders\".id = expired.id");
        assertDialect(SqlDialect.POSTGRESQL, "UPDATE ONLY sales.orders o SET amount = o.amount + 1");
        assertDialect(SqlDialect.MYSQL, "DELETE FROM o USING sales.orders o JOIN staging.expired e ON o.id = e.id");
        assertDialect(SqlDialect.SPARK, "WITH note AS (SELECT 'DELETE FROM t' AS value) SELECT value FROM note");

        LineageResult moved = LineSql.parse("WITH moved AS (DELETE FROM sales.orders RETURNING id) "
                + "INSERT INTO archive.orders (id) SELECT id FROM moved");
        assertEquals(SqlDialect.POSTGRESQL, moved.getDialect());
        assertEquals(StatementType.INSERT, moved.getStatementType());
        assertTrue(moved.getDiagnostics().isEmpty());
        assertEquals(2, moved.getOutputTables().size());
        assertEquals(new TableRef(null, "sales", "orders"),
                moved.getColumnLineage().get(0).getSources().get(0).getTable());
    }

    @Test
    public void detectsPostgresMaintenanceWithNativeOptions() {
        LineageResult analyze = LineSql.parse("ANALYSE (SKIP_LOCKED, BUFFER_USAGE_LIMIT '128kB') "
                + "\"ops.archive\".\"daily.events\" (\"event.id\")");
        assertEquals(SqlDialect.POSTGRESQL, analyze.getDialect());
        assertEquals(StatementType.READ_METADATA, analyze.getStatementType());
        assertTrue(analyze.getDiagnostics().isEmpty());
        assertEquals(new TableRef(null, "ops.archive", "daily.events"), analyze.getInputTables().get(0));
        assertEquals("event.id", analyze.getColumnUsages().get(0).getColumn().getName());

        LineageResult cluster = LineSql.parse("CLUSTER (VERBOSE true) mart.orders USING orders_idx");
        assertEquals(SqlDialect.POSTGRESQL, cluster.getDialect());
        assertEquals(StatementType.ALTER_TABLE, cluster.getStatementType());
        assertTrue(cluster.getDiagnostics().isEmpty());
        assertEquals(new TableRef(null, "mart", "orders"), cluster.getOutputTables().get(0));
        assertDialect(SqlDialect.POSTGRESQL, "VACUUM (FULL, ANALYZE) mart.orders (id)");
        assertDialect(SqlDialect.POSTGRESQL, "REINDEX (VERBOSE) TABLE CONCURRENTLY mart.orders");
        assertDialect(SqlDialect.SPARK, "ANALYZE TABLE mart.orders COMPUTE STATISTICS");
        assertDialect(SqlDialect.SPARK, "SELECT 'CLUSTER (VERBOSE)' AS sample");
    }

    @Test
    public void detectsPostgresForeignKeyDeleteColumnsAndValidation() {
        LineageResult create = LineSql.parse("CREATE TABLE mart.links (tenant_id int, parent_id int, "
                + "FOREIGN KEY (tenant_id, parent_id) REFERENCES core.parent (tenant_id, id) "
                + "ON DELETE SET NULL (parent_id) DEFERRABLE INITIALLY DEFERRED)");
        assertEquals(SqlDialect.POSTGRESQL, create.getDialect());
        assertEquals(StatementType.CREATE_TABLE, create.getStatementType());
        assertTrue(create.getDiagnostics().isEmpty());
        assertEquals(new TableRef(null, "core", "parent"), create.getInputTables().get(0));
        assertEquals("id", create.getColumnUsages().get(3).getColumn().getName());

        LineageResult alter = LineSql.parse("ALTER TABLE IF EXISTS ONLY mart.links ADD CONSTRAINT links_fk "
                + "FOREIGN KEY (parent_id) REFERENCES core.parent (id) NOT VALID");
        assertEquals(SqlDialect.POSTGRESQL, alter.getDialect());
        assertEquals(StatementType.ALTER_TABLE, alter.getStatementType());
        assertTrue(alter.getDiagnostics().isEmpty());
        assertEquals(new TableRef(null, "core", "parent"), alter.getInputTables().get(0));
    }

    @Test
    public void detectsPostgresCopyTableAndQueryForms() {
        LineageResult output = LineSql.parse(
                "COPY \"sales.daily\".\"current.events\" (\"event.id\", payload) TO STDOUT WITH (FORMAT CSV)");
        assertEquals(SqlDialect.POSTGRESQL, output.getDialect());
        assertEquals(StatementType.SELECT, output.getStatementType());
        assertEquals("sales.daily", output.getInputTables().get(0).getSchema());
        assertEquals("current.events", output.getInputTables().get(0).getName());
        assertEquals("event.id", output.getColumnLineage().get(0).getTarget().getName());
        assertDialect(SqlDialect.POSTGRESQL, "COPY mart.events (id) FROM '/tmp/events.csv' WITH (FORMAT CSV)");
        assertDialect(SqlDialect.POSTGRESQL, "COPY (SELECT id FROM ods.events WHERE active) TO STDOUT");
        assertDialect(SqlDialect.POSTGRESQL, "COPY mart.events TO PROGRAM 'gzip'");
        assertDialect(SqlDialect.SPARK, "SELECT 'COPY mart.events TO STDOUT' AS message");
    }

    @Test
    public void detectsPostgresParenthesizedExplainOptions() {
        LineageResult explain = LineSql.parse("EXPLAIN (FORMAT JSON) SELECT id FROM ods.events WHERE active");
        assertEquals(SqlDialect.POSTGRESQL, explain.getDialect());
        assertEquals(StatementType.SELECT, explain.getStatementType());
        assertEquals("id", explain.getColumnLineage().get(0).getSources().get(0).getName());
        assertEquals("active", explain.getColumnUsages().get(0).getColumn().getName());
        assertTrue(explain.getDiagnostics().isEmpty());
        assertDialect(SqlDialect.POSTGRESQL, "EXPLAIN (ANALYZE FALSE, BUFFERS FALSE) SELECT id FROM ods.events");
        assertDialect(SqlDialect.POSTGRESQL, "EXPLAIN (SETTINGS, WAL) SELECT id FROM ods.events");
        assertDialect(SqlDialect.SPARK, "SELECT 'EXPLAIN (FORMAT JSON)' AS note");
    }

    @Test
    public void detectsPostgresDistinctOnAndCteMaterializationClauses() {
        assertDialect(SqlDialect.POSTGRESQL, "SELECT DISTINCT ON (event_id) event_id FROM ods.events "
                + "ORDER BY event_id, observed_at DESC");
        assertDialect(SqlDialect.POSTGRESQL, "WITH base AS (SELECT 1), selected AS NOT MATERIALIZED "
                + "(SELECT id FROM ods.events) SELECT id FROM selected");
        LineageResult result = LineSql.parse("WITH \"snapshot.data\" (event_key) AS MATERIALIZED "
                + "(SELECT e.id FROM ods.events AS e) SELECT s.event_key FROM \"snapshot.data\" s");
        assertEquals(SqlDialect.POSTGRESQL, result.getDialect());
        assertEquals(StatementType.SELECT, result.getStatementType());
        assertEquals("id", result.getColumnLineage().get(0).getSources().get(0).getName());
        assertDialect(SqlDialect.SPARK, "WITH q AS (SELECT id FROM ods.events AS materialized(id)) "
                + "SELECT id FROM q");
        assertDialect(SqlDialect.SPARK, "SELECT 'SELECT DISTINCT ON (id)' AS note");
    }

    @Test
    public void detectsPostgresMaterializationDataOptions() {
        LineageResult table = LineSql.parse("CREATE TEMPORARY TABLE cache (id) AS "
                + "SELECT e.event_id FROM ods.events e WITH NO DATA");
        assertEquals(SqlDialect.POSTGRESQL, table.getDialect());
        assertEquals(StatementType.CREATE_TABLE_AS_SELECT, table.getStatementType());
        assertEquals("event_id", table.getColumnLineage().get(0).getSources().get(0).getName());
        assertDialect(SqlDialect.POSTGRESQL,
                "CREATE MATERIALIZED VIEW mart.snapshot AS SELECT event_id FROM ods.events WITH DATA");
        assertDialect(SqlDialect.POSTGRESQL, "REFRESH MATERIALIZED VIEW CONCURRENTLY mart.snapshot");
        assertDialect(SqlDialect.POSTGRESQL, "REFRESH MATERIALIZED VIEW mart.snapshot WITH NO DATA");
        assertDialect(SqlDialect.POSTGRESQL, "CREATE UNLOGGED TABLE mart.snapshot AS SELECT event_id FROM ods.events");
        assertDialect(SqlDialect.SPARK, "CREATE TABLE snapshot AS SELECT 'WITH NO DATA' AS label");
        assertDialect(SqlDialect.SPARK, "CREATE TABLE snapshot AS SELECT event_id FROM ods.events /* WITH DATA */");
    }

    @Test
    public void detectsPostgresUnicodePredicateOutsideQuotedText() {
        LineageResult result = LineSql.parse("SELECT NORMALIZE(name, NFKC) AS clean_name "
                + "FROM ods.contacts WHERE name IS NOT NFKC NORMALIZED");
        assertEquals(SqlDialect.POSTGRESQL, result.getDialect());
        assertEquals("name", result.getColumnLineage().get(0).getSources().get(0).getName());
        assertDialect(SqlDialect.SPARK, "SELECT 'name IS NOT NFKC NORMALIZED' AS message");
    }

    @Test
    public void detectsPostgresXmlTableWithDialectSpecificSyntax() {
        LineageResult exists = LineSql.parse("SELECT XMLEXISTS('/row' PASSING d.payload BY REF) "
                + "AS has_row FROM raw.docs d");
        assertEquals(SqlDialect.POSTGRESQL, exists.getDialect());
        assertEquals(StatementType.SELECT, exists.getStatementType());
        assertEquals("payload", exists.getColumnLineage().get(0).getSources().get(0).getName());
        assertDialect(SqlDialect.POSTGRESQL, "SELECT xt.code FROM raw.docs d CROSS JOIN "
                + "XMLTABLE('/row' PASSING BY REF d.payload COLUMNS code text) xt");
        assertDialect(SqlDialect.POSTGRESQL, "SELECT xt.code FROM raw.docs d CROSS JOIN "
                + "XMLTABLE('/row' PASSING d.payload::xml COLUMNS code text) xt");
        assertDialect(SqlDialect.ORACLE, "SELECT xt.code FROM raw.docs d CROSS JOIN "
                + "XMLTABLE('/row' PASSING BY VALUE d.payload COLUMNS code VARCHAR2(32) "
                + "PATH 'literal ::xml BY REF COLUMNS') xt");
        assertDialect(SqlDialect.ORACLE, "SELECT xt.code FROM raw.docs d CROSS JOIN "
                + "XMLTABLE('/row' PASSING d.payload RETURNING SEQUENCE BY REF "
                + "COLUMNS code VARCHAR2(32)) xt");
    }

    @Test
    public void detectsPostgresJsonbAndTextSearchFunctions() {
        String update = "UPDATE mart.events e SET payload = pg_catalog.jsonb_set_lax(e.payload,"
                + " ARRAY['value'], to_jsonb(s.new_value)) FROM staging.event_changes s WHERE e.id = s.event_id";
        LineageResult result = LineSql.parse(update);
        assertEquals(SqlDialect.POSTGRESQL, result.getDialect());
        assertEquals(StatementType.UPDATE, result.getStatementType());
        assertEquals(2, result.getColumnLineage().get(0).getSources().size());
        assertFalse(result.getDiagnostics().stream().anyMatch(d -> d.getSeverity() == DiagnosticSeverity.ERROR));
        assertDialect(SqlDialect.POSTGRESQL, "SELECT j.sku FROM ods.orders o"
                + " CROSS JOIN LATERAL jsonb_to_recordset(o.items) AS j(sku text)");
        assertDialect(SqlDialect.POSTGRESQL, "SELECT id FROM ods.events"
                + " WHERE to_tsvector('simple', body) @@ websearch_to_tsquery('simple', query_text)");
        assertDialect(SqlDialect.SQLSERVER, "SELECT @@ROWCOUNT FROM dbo.events WITH (NOLOCK)");
        assertDialect(SqlDialect.SPARK, "SELECT 'jsonb_set(x,y,z)' AS message");
    }

    @Test
    public void distinguishesStarRocksAndSparkAsofJoins() {
        String starRocks = "SELECT h.id, p.price FROM ods.holdings h ASOF LEFT JOIN ods.prices p"
                + " ON h.ticker = p.ticker AND h.observed_at >= p.quoted_at";
        LineageResult result = LineSql.parse(starRocks);
        assertEquals(SqlDialect.STARROCKS, result.getDialect());
        assertEquals(StatementType.SELECT, result.getStatementType());
        assertEquals("prices", result.getColumnLineage().get(1).getSources().get(0).getTable().getName());
        assertEquals(4, result.getColumnUsages().size());
        assertDialect(SqlDialect.STARROCKS, "SELECT h.id FROM ods.holdings h ASOF JOIN ods.prices p"
                + " ON h.ticker = p.ticker AND h.observed_at >= p.quoted_at");
        assertDialect(SqlDialect.STARROCKS, "SELECT p.price FROM ods.holdings h RIGHT ANTI JOIN ods.prices p"
                + " ON h.ticker = p.ticker");
        assertDialect(SqlDialect.SPARK, "SELECT h.id FROM ods.holdings h LEFT ASOF JOIN ods.prices p"
                + " MATCH_CONDITION (h.observed_at >= p.quoted_at) ON h.ticker = p.ticker");
    }

    private void assertPostgresCopyScript(List<LineageResult> results) {
        assertEquals(4, results.size());
        assertEquals(StatementType.CONTROL, results.get(0).getStatementType());
        assertEquals(StatementType.LOAD_DATA, results.get(1).getStatementType());
        assertEquals(StatementType.LOAD_DATA, results.get(2).getStatementType());
        assertEquals(StatementType.SELECT, results.get(3).getStatementType());
        for (LineageResult result : results) {
            assertEquals(SqlDialect.POSTGRESQL, result.getDialect());
            assertFalse(result.getDiagnostics().stream().anyMatch(d -> d.getSeverity() == DiagnosticSeverity.ERROR));
        }
        assertEquals("notes", results.get(1).getOutputTables().get(0).getName());
        assertEquals("note", results.get(1).getColumnUsages().get(0).getColumn().getName());
        assertEquals(0, results.get(1).getInputTables().size());
        assertEquals("empty", results.get(2).getOutputTables().get(0).getName());
        assertEquals("events", results.get(3).getInputTables().get(0).getName());
    }

    @Test
    public void detectsPostgreSqlJsonbEvenWhenJsonTableIsSharedSyntax() {
        LineageResult result = LineSql.parse(
                "SELECT jt.customer FROM ods.orders o CROSS JOIN "
                        + "JSON_TABLE(o.payload::jsonb, '$' COLUMNS (customer text PATH '$.customer')) jt");
        assertEquals(SqlDialect.POSTGRESQL, result.getDialect());
        assertEquals(StatementType.SELECT, result.getStatementType());
        assertEquals("payload", result.getColumnLineage().get(0).getSources().get(0).getName());
        assertFalse(result.getDiagnostics().stream().anyMatch(d -> d.getSeverity() == DiagnosticSeverity.ERROR));

        assertDialect(SqlDialect.POSTGRESQL, "SELECT payload #>> '{customer}' AS customer FROM ods.orders");
        assertDialect(SqlDialect.POSTGRESQL, "SELECT payload::jsonb->>'$.literal_key' AS value FROM ods.orders");
        assertDialect(SqlDialect.POSTGRESQL, "SELECT jsonb_path_exists(payload, '$.id') AS present FROM ods.orders");
        assertDialect(SqlDialect.MYSQL,
                "SELECT jt.customer FROM ods.orders o CROSS JOIN "
                        + "JSON_TABLE(o.payload, '$' COLUMNS (customer varchar(100) PATH '$.cast::jsonb')) jt");
        assertDialect(SqlDialect.SQLSERVER, "GRANT SELECT ON OBJECT::jsonb TO reader");
    }

    @Test
    public void detectsOracleJsonTableColumnTypesWithinNestedColumns() {
        LineageResult result = LineSql.parse(
                "SELECT j.amount, j.\"Display Name\" AS display_name FROM ods.events e, "
                        + "JSON_TABLE(e.payload, '$' COLUMNS (NESTED PATH '$.items[*]' COLUMNS "
                        + "(amount NUMBER PATH '$.amount', \"Display Name\" VARCHAR2(100) PATH '$.name'))) j");
        assertEquals(SqlDialect.ORACLE, result.getDialect());
        assertEquals(StatementType.SELECT, result.getStatementType());
        assertEquals(2, result.getColumnLineage().size());
        assertEquals("payload", result.getColumnLineage().get(1).getSources().get(0).getName());
        assertFalse(result.getDiagnostics().stream().anyMatch(d -> d.getSeverity() == DiagnosticSeverity.ERROR));

        assertDialect(SqlDialect.MYSQL,
                "SELECT jt.label FROM ods.events e, JSON_TABLE(e.payload, '$' COLUMNS "
                        + "(label VARCHAR(100) PATH '$.\"label NUMBER\"')) jt");
    }

    @Test
    public void detectsOracleJsonScalarReturningTypes() {
        LineageResult result = LineSql.parse(
                "SELECT JSON_VALUE(e.payload, '$.sku' RETURNING VARCHAR2(100 CHAR)) AS sku, "
                        + "JSON_QUERY(e.payload, '$.cart' RETURNING CLOB WITH CONDITIONAL WRAPPER) AS cart "
                        + "FROM ods.events e");
        assertEquals(SqlDialect.ORACLE, result.getDialect());
        assertEquals(StatementType.SELECT, result.getStatementType());
        assertEquals(2, result.getColumnLineage().size());
        assertEquals("payload", result.getColumnLineage().get(0).getSources().get(0).getName());
        assertFalse(result.getDiagnostics().stream().anyMatch(d -> d.getSeverity() == DiagnosticSeverity.ERROR));
        assertDialect(SqlDialect.FLINK,
                "SELECT JSON_VALUE(e.payload, '$.\"label RETURNING NUMBER\"' RETURNING STRING) AS label "
                        + "FROM ods.events e");
    }

    @Test
    public void detectsPostgreSqlGeneratedExpressionChanges() {
        LineageResult result = LineSql.parse(
                "ALTER TABLE mart.metrics ALTER COLUMN net SET EXPRESSION AS (amount - discount)");
        assertEquals(SqlDialect.POSTGRESQL, result.getDialect());
        assertEquals(StatementType.ALTER_TABLE, result.getStatementType());
        assertEquals("net", result.getColumnLineage().get(0).getTarget().getName());
        assertEquals(2, result.getColumnLineage().get(0).getSources().size());
        assertEquals(3, result.getColumnUsages().size());
        assertDialect(SqlDialect.POSTGRESQL, "ALTER TABLE mart.metrics ALTER net DROP EXPRESSION IF EXISTS");
    }

    @Test
    public void autoDetectsPostgreSqlPolicyAndReplicationStatements() {
        LineageResult policy = LineSql.parse("CREATE POLICY tenant_view ON mart.events USING (tenant_id = 42)");
        assertEquals(SqlDialect.POSTGRESQL, policy.getDialect());
        assertEquals(StatementType.ALTER_TABLE, policy.getStatementType());
        assertEquals("tenant_id", policy.getColumnUsages().get(0).getColumn().getName());

        LineageResult publication = LineSql.parse(
                "CREATE PUBLICATION events FOR TABLE mart.events (id) WHERE (active)");
        assertEquals(SqlDialect.POSTGRESQL, publication.getDialect());
        assertEquals(StatementType.READ_METADATA, publication.getStatementType());
        assertEquals("events", publication.getInputTables().get(0).getName());
        assertEquals("id", publication.getColumnUsages().get(0).getColumn().getName());
        assertEquals("active", publication.getColumnUsages().get(1).getColumn().getName());

        assertDialect(SqlDialect.POSTGRESQL, "ALTER TABLE mart.events FORCE ROW LEVEL SECURITY");
        assertDialect(SqlDialect.POSTGRESQL, "ALTER SUBSCRIPTION events DISABLE");
        assertDialect(SqlDialect.POSTGRESQL, "ALTER DEFAULT PRIVILEGES GRANT SELECT ON TABLES TO analyst");
        assertDialect(SqlDialect.SPARK, "SELECT 'CREATE PUBLICATION ignored' FROM mart.events");
    }

    @Test
    public void detectsSqlServerTemporalSyntaxWithoutChangingFlinkAsOf() {
        LineageResult changes = LineSql.parse(
                "ALTER TABLE dbo.events SET (SYSTEM_VERSIONING = ON (HISTORY_TABLE = history.events))");
        assertEquals(SqlDialect.SQLSERVER, changes.getDialect());
        assertEquals(StatementType.ALTER_TABLE, changes.getStatementType());
        assertEquals(2, changes.getOutputTables().size());
        assertEquals("history", changes.getOutputTables().get(1).getSchema());

        assertDialect(SqlDialect.SQLSERVER, "SELECT id FROM dbo.events FOR SYSTEM_TIME ALL");
        assertDialect(SqlDialect.SQLSERVER, "SELECT id FROM dbo.events FOR SYSTEM_TIME AS OF @version_time");
        assertDialect(SqlDialect.FLINK, "SELECT id FROM lake.events FOR SYSTEM_TIME AS OF TIMESTAMP '2026-11-16 00:00:00'");
        assertDialect(SqlDialect.SPARK, "SELECT 'FOR SYSTEM_TIME ALL' FROM ods.events");
    }

    @Test
    public void autoDetectsSqlServerUpdateWithCaptureAndReturnedOutput() {
        LineageResult result = LineSql.parse(
                "UPDATE dbo.orders SET amount = a.amount "
                        + "OUTPUT deleted.amount INTO audit.changes(old_amount) OUTPUT inserted.amount AS new_amount "
                        + "FROM staging.adjustments a WHERE dbo.orders.id = a.order_id");
        assertEquals(SqlDialect.SQLSERVER, result.getDialect());
        assertEquals(StatementType.UPDATE, result.getStatementType());
        assertEquals(2, result.getOutputTables().size());
        assertEquals("changes", result.getOutputTables().get(1).getName());
        assertEquals(3, result.getColumnLineage().size());
        assertEquals("old_amount", result.getColumnLineage().get(1).getTarget().getName());
        assertEquals("new_amount", result.getColumnLineage().get(2).getTarget().getName());
        assertEquals("adjustments", result.getColumnLineage().get(2).getSources().get(0).getTable().getName());
        assertFalse(result.getDiagnostics().stream().anyMatch(d -> d.getSeverity() == DiagnosticSeverity.ERROR));

        assertDialect(SqlDialect.POSTGRESQL,
                "UPDATE ods.events SET output = inserted.value::int FROM dim.changes inserted");
    }

    @Test
    public void analyzesSparkLiteralSqlWithoutUsingItsBodyForDialectDetection() {
        LineageResult query = LineSql.parse("EXECUTE IMMEDIATE 'SELECT id FROM dual WHERE enabled = 1'");
        assertEquals(SqlDialect.SPARK, query.getDialect());
        assertEquals(StatementType.SELECT, query.getStatementType());
        assertEquals("dual", query.getInputTables().get(0).getName());
        assertEquals("id", query.getColumnLineage().get(0).getSources().get(0).getName());
        assertEquals("enabled", query.getColumnUsages().get(0).getColumn().getName());

        LineageResult bound = LineSql.parse(
                "EXECUTE IMMEDIATE 'SELECT id FROM ods.events WHERE id = ?' USING 1",
                SqlDialect.SPARK);
        assertEquals(StatementType.UNKNOWN, bound.getStatementType());
        assertEquals("DYNAMIC_SQL_NOT_EXPANDED", bound.getDiagnostics().get(0).getCode());

        LineageResult templated = LineSql.parse(
                "EXECUTE IMMEDIATE 'SELECT id FROM ${source_table}'", SqlDialect.SPARK);
        assertEquals(StatementType.UNKNOWN, templated.getStatementType());
        assertEquals("DYNAMIC_SQL_NOT_EXPANDED", templated.getDiagnostics().get(0).getCode());
        assertEquals(0, templated.getInputTables().size());
    }

    @Test
    public void mapsSparkUnnamedWriteExpressionsWithoutPartialLineage() {
        LineageResult result = LineSql.parse(
                "INSERT INTO mart.audit (bucket, net_amount, order_id) "
                        + "SELECT 1, amount - discount, id FROM ods.orders", SqlDialect.SPARK);
        assertEquals(StatementType.INSERT, result.getStatementType());
        assertEquals(3, result.getColumnLineage().size());
        assertEquals("net_amount", result.getColumnLineage().get(1).getTarget().getName());
        assertEquals(2, result.getColumnLineage().get(1).getSources().size());
        assertFalse(result.getDiagnostics().stream().anyMatch(d -> "COLUMN_LINEAGE_PARTIAL".equals(d.getCode())));
    }

    @Test
    public void detectsOracleRelationsWithDatabaseLinks() {
        LineageResult result = LineSql.parse(
                "SELECT r.id FROM ods.remote_orders@warehouse.example.com r WHERE r.active = 1");
        assertEquals(SqlDialect.ORACLE, result.getDialect());
        assertEquals(StatementType.SELECT, result.getStatementType());
        assertEquals("remote_orders", result.getInputTables().get(0).getName());
        assertEquals("id", result.getColumnLineage().get(0).getSources().get(0).getName());
        assertEquals("active", result.getColumnUsages().get(0).getColumn().getName());
        assertFalse(result.getDiagnostics().stream().anyMatch(d -> d.getSeverity() == DiagnosticSeverity.ERROR));
        assertDialect(SqlDialect.SPARK, "SELECT \"from ods.orders@warehouse\" AS label FROM ods.events");
    }

    @Test
    public void detectsSqlServerTableVariablesThroughTheScriptApi() {
        List<LineageResult> results = LineSql.parseScript(scriptFixture("/sql/sqlserver/table_variable_batch.sql"));
        assertEquals(3, results.size());
        assertEquals(StatementType.CREATE_TABLE, results.get(0).getStatementType());
        assertEquals(StatementType.INSERT, results.get(1).getStatementType());
        assertEquals(StatementType.SELECT, results.get(2).getStatementType());
        for (LineageResult result : results) {
            assertEquals(SqlDialect.SQLSERVER, result.getDialect());
            assertFalse(result.getDiagnostics().stream().anyMatch(d -> d.getSeverity() == DiagnosticSeverity.ERROR));
        }
        assertEquals("@events", results.get(1).getOutputTables().get(0).getName());
        assertEquals("events", results.get(1).getColumnLineage().get(0).getSources().get(0).getTable().getName());
        assertEquals("@events", results.get(2).getInputTables().get(0).getName());
        assertDialect(SqlDialect.SPARK, "SELECT id INTO @saved_id FROM ods.events");
    }

    @Test
    public void autoDetectedSqlServerDmlUsesRegisteredParser() {
        LineageResult result = LineSql.parse(
                "update [ads].[user_summary] set [user_name] = u.[name] "
                        + "from [ods].[users] u where [user_summary].[user_id] = u.[id]");

        assertEquals(SqlDialect.SQLSERVER, result.getDialect());
        assertEquals("ads", result.getOutputTables().get(0).getSchema());
        assertEquals("user_summary", result.getOutputTables().get(0).getName());
    }

    @Test
    public void parseScriptAutoDetectsEachStatementIndependently() {
        List<LineageResult> results = LineSql.parseScript(
                "create table ods.users(id bigint) stored as parquet;"
                        + "create table ods_users(id bigint) with ('connector' = 'kafka');"
                        + "select top 10 id from dbo.users;");

        assertEquals(3, results.size());
        assertEquals(SqlDialect.HIVE, results.get(0).getDialect());
        assertEquals(SqlDialect.FLINK, results.get(1).getDialect());
        assertEquals(SqlDialect.SQLSERVER, results.get(2).getDialect());
    }

    @Test
    public void parseScriptKeepsPartialResultsAfterBadStatement() {
        List<LineageResult> results = LineSql.parseScript(
                "select id from ods.users;"
                        + "select id from (;"
                        + "create table ods_users(id bigint) with ('connector' = 'kafka');");

        assertEquals(3, results.size());
        assertEquals(StatementType.SELECT, results.get(0).getStatementType());
        assertFalse(results.get(1).getDiagnostics().isEmpty());
        assertEquals(DiagnosticSeverity.ERROR, results.get(1).getDiagnostics().get(0).getSeverity());
        assertEquals(SqlDialect.FLINK, results.get(2).getDialect());
    }

    @Test
    public void parseScriptHandlesSqlServerGoBatchesThroughPublicApi() {
        List<LineageResult> results = LineSql.parseScript(
                "select [id] from [dbo].[customers] /* outer /* inner */\nGO\n*/\n"
                        + "GO 3 -- repeat\n"
                        + "insert into [dbo].[archive] ([id]) select [id] from [dbo].[orders]\n"
                        + "GO", SqlDialect.SQLSERVER);

        assertEquals(2, results.size());
        assertEquals("customers", results.get(0).getInputTables().get(0).getName());
        assertEquals("orders", results.get(1).getInputTables().get(0).getName());
        assertEquals("archive", results.get(1).getOutputTables().get(0).getName());
        assertFalse(results.get(1).getColumnLineage().isEmpty());
    }

    @Test
    public void detectsSqlServerGoInScriptsWithTransactSqlSyntax() {
        List<LineageResult> results = LineSql.parseScript(scriptFixture("/sql/sqlserver/go_routine_and_query.sql"));

        assertEquals(2, results.size());
        LineageResult routine = results.get(0);
        assertEquals(SqlDialect.SQLSERVER, routine.getDialect());
        assertEquals(StatementType.CREATE_ROUTINE, routine.getStatementType());
        assertEquals("events", routine.getInputTables().get(0).getName());
        assertEquals("audit", routine.getOutputTables().get(0).getName());
        assertFalse(routine.getDiagnostics().stream().anyMatch(d -> d.getSeverity() == DiagnosticSeverity.ERROR));

        assertEquals(SqlDialect.SQLSERVER, results.get(1).getDialect());
        assertEquals(StatementType.SELECT, results.get(1).getStatementType());
        assertEquals("audit", results.get(1).getInputTables().get(0).getName());

        List<LineageResult> top = LineSql.parseScript("SELECT TOP (3) id FROM dbo.events\nGO\nSELECT id FROM dbo.audit");
        assertEquals(2, top.size());
        assertEquals(SqlDialect.SQLSERVER, top.get(0).getDialect());
        assertEquals(SqlDialect.SQLSERVER, top.get(1).getDialect());

        assertDialect(SqlDialect.SPARK, "SELECT\ngo\nFROM ods.events");
    }

    @Test
    public void autoDetectsOracleQuotesWithoutSplittingLiteralContent() {
        List<LineageResult> results = LineSql.parseScript(
                "SELECT o.id FROM ods.orders o WHERE o.note = "
                        + "q'[It's paid; /*!80000 DELETE FROM ghost.orders */ $tag$]'; "
                        + "SELECT id::int FROM staging.events;");

        assertEquals(2, results.size());
        LineageResult oracle = results.get(0);
        assertEquals(SqlDialect.ORACLE, oracle.getDialect());
        assertEquals(StatementType.SELECT, oracle.getStatementType());
        assertEquals(1, oracle.getInputTables().size());
        assertEquals("orders", oracle.getInputTables().get(0).getName());
        assertEquals("note", oracle.getColumnUsages().get(0).getColumn().getName());
        assertFalse(oracle.getDiagnostics().stream().anyMatch(d -> d.getSeverity() == DiagnosticSeverity.ERROR));
        assertEquals(SqlDialect.POSTGRESQL, results.get(1).getDialect());
        assertEquals(StatementType.SELECT, results.get(1).getStatementType());
        assertDialect(SqlDialect.SPARK, "SELECT id FROM staging.events WHERE note = 'q''!not Oracle!'''");
        assertDialect(SqlDialect.SQLSERVER, "SELECT [q'!not Oracle!'] FROM dbo.orders");
    }

    @Test
    public void autoDetectsAnOracleBlockWithAlternativeQuotedText() {
        List<LineageResult> results = LineSql.parseScript(
                "BEGIN EXECUTE IMMEDIATE q'[SELECT 'literal' FROM ghost.rows;]'; "
                        + "INSERT INTO mart.audit (id) SELECT id FROM ods.orders; END;");

        assertEquals(1, results.size());
        LineageResult oracle = results.get(0);
        assertEquals(SqlDialect.ORACLE, oracle.getDialect());
        assertEquals(StatementType.CONTROL, oracle.getStatementType());
        assertEquals(1, oracle.getInputTables().size());
        assertEquals("orders", oracle.getInputTables().get(0).getName());
        assertEquals("audit", oracle.getOutputTables().get(0).getName());
        assertFalse(oracle.getDiagnostics().stream().anyMatch(d -> d.getSeverity() == DiagnosticSeverity.ERROR));
    }

    @Test
    public void oceanBaseInfersOracleForStandaloneBlocksAndKeepsTransactionsSeparate() {
        List<LineageResult> block = LineSql.parseScript(
                "BEGIN INSERT INTO mart.audit (id) SELECT id FROM ods.orders; END",
                SqlDialect.OCEANBASE);
        assertEquals(1, block.size());
        assertEquals(SqlDialect.OCEANBASE, block.get(0).getDialect());
        assertEquals(StatementType.CONTROL, block.get(0).getStatementType());
        assertEquals("orders", block.get(0).getInputTables().get(0).getName());
        assertEquals("audit", block.get(0).getOutputTables().get(0).getName());
        assertFalse(block.get(0).getDiagnostics().stream().anyMatch(d -> d.getSeverity() == DiagnosticSeverity.ERROR));

        List<LineageResult> transaction = LineSql.parseScript(
                "BEGIN; SELECT id FROM ods.orders; COMMIT;", SqlDialect.OCEANBASE);
        assertEquals(3, transaction.size());
        assertEquals(StatementType.CONTROL, transaction.get(0).getStatementType());
        assertEquals(StatementType.SELECT, transaction.get(1).getStatementType());
        assertEquals(StatementType.CONTROL, transaction.get(2).getStatementType());

        assertEquals(3, LineSql.parseScript("BEGIN; SELECT id FROM dual; END;").size());
    }

    @Test
    public void autoDetectsPlPgSqlRoutineWithBodyBeforeLanguage() {
        List<LineageResult> results = LineSql.parseScript(
                "CREATE FUNCTION mart.score(IN n int DEFAULT 0) RETURNS int AS $body$ "
                        + "BEGIN PERFORM 'CREATE PUBLICATION fake;'; RETURN n; END; "
                        + "$body$ LANGUAGE plpgsql IMMUTABLE; "
                        + "SELECT id FROM ods.events;");

        assertEquals(2, results.size());
        assertEquals(SqlDialect.POSTGRESQL, results.get(0).getDialect());
        assertEquals(StatementType.CREATE_ROUTINE, results.get(0).getStatementType());
        assertFalse(results.get(0).getDiagnostics().stream().anyMatch(d -> d.getSeverity() == DiagnosticSeverity.ERROR));
        assertEquals(StatementType.SELECT, results.get(1).getStatementType());
        assertEquals("events", results.get(1).getInputTables().get(0).getName());
    }

    @Test
    public void keepsPostgreSqlAtomicRoutinesTogetherInAutomaticMode() {
        List<LineageResult> results = LineSql.parseScript(
                "CREATE PROCEDURE mart.refresh() LANGUAGE SQL BEGIN /* body */ ATOMIC "
                        + "SELECT CASE WHEN 1 = 1 THEN 'END;' ELSE '' END; "
                        + "INSERT INTO mart.audit (id) SELECT id FROM ods.events; END; "
                        + "SELECT id FROM staging.events;");

        assertEquals(2, results.size());
        LineageResult routine = results.get(0);
        assertEquals(SqlDialect.POSTGRESQL, routine.getDialect());
        assertEquals(StatementType.CREATE_ROUTINE, routine.getStatementType());
        assertEquals("events", routine.getInputTables().get(0).getName());
        assertEquals("audit", routine.getOutputTables().get(0).getName());
        assertEquals("id", routine.getColumnLineage().get(0).getTarget().getName());
        assertFalse(routine.getDiagnostics().stream().anyMatch(d -> d.getSeverity() == DiagnosticSeverity.ERROR));
        assertEquals(StatementType.SELECT, results.get(1).getStatementType());
    }

    @Test
    public void parseScriptAutoDetectsPostgresDollarQuotesAmongOtherDialects() {
        List<LineageResult> results = LineSql.parseScript(
                "DO $Body$ BEGIN PERFORM 'from dual;'; END; $Body$;"
                        + "SELECT id FROM ods.a;"
                        + "CREATE TABLE event_sink(id bigint) WITH ('connector' = 'kafka');");

        assertEquals(3, results.size());
        assertEquals(SqlDialect.POSTGRESQL, results.get(0).getDialect());
        assertEquals(StatementType.CONTROL, results.get(0).getStatementType());
        assertEquals(SqlDialect.FLINK, results.get(1).getDialect());
        assertEquals(SqlDialect.FLINK, results.get(2).getDialect());
    }

    @Test
    public void detectsSqlServerTopWithoutTableHints() {
        LineageResult query = LineSql.parse("SELECT TOP (10) u.id AS user_id FROM dbo.users u ORDER BY u.id");
        assertEquals(SqlDialect.SQLSERVER, query.getDialect());
        assertEquals("users", query.getInputTables().get(0).getName());
        assertEquals("user_id", query.getColumnLineage().get(0).getTarget().getName());

        LineageResult write = LineSql.parse(
                "UPDATE TOP (@count) dbo.users SET retries = retries + 1 WHERE active = 1");
        assertEquals(SqlDialect.SQLSERVER, write.getDialect());
        assertEquals("users", write.getOutputTables().get(0).getName());
        assertEquals("retries", write.getColumnLineage().get(0).getSources().get(0).getName());
        assertEquals("active", write.getColumnUsages().get(0).getColumn().getName());
    }

    @Test
    public void autoDetectsSqlServerScopedPermissionsAndObjectTransfer() {
        LineageResult grant = LineSql.parse("GRANT SELECT ON OBJECT::dbo.orders TO reporting_role");
        assertEquals(SqlDialect.SQLSERVER, grant.getDialect());
        assertEquals("orders", grant.getOutputTables().get(0).getName());

        LineageResult schemaGrant = LineSql.parse("GRANT SELECT ON SCHEMA::sales TO reporting_role");
        assertEquals(SqlDialect.SQLSERVER, schemaGrant.getDialect());
        assertEquals(StatementType.CONTROL, schemaGrant.getStatementType());
        assertEquals(0, schemaGrant.getOutputTables().size());

        LineageResult transfer = LineSql.parse("ALTER SCHEMA archive TRANSFER OBJECT::dbo.orders");
        assertEquals(SqlDialect.SQLSERVER, transfer.getDialect());
        assertEquals("dbo", transfer.getInputTables().get(0).getSchema());
        assertEquals("archive", transfer.getOutputTables().get(0).getSchema());
    }

    @Test
    public void keepsSqlServerRoutineBodyTogetherUntilGo() {
        List<LineageResult> results = LineSql.parseScript(
                "ALTER /* module */ PROC dbo.rollup AS BEGIN\n"
                        + "SET NOCOUNT ON;\n"
                        + "INSERT INTO mart.rollup SELECT id FROM ods.orders;\n"
                        + "SELECT id FROM ods.customers;\n"
                        + "END;\n"
                        + "GO\n"
                        + "SELECT id FROM mart.rollup;",
                SqlDialect.SQLSERVER);

        assertEquals(2, results.size());
        assertEquals(StatementType.ALTER_ROUTINE, results.get(0).getStatementType());
        assertEquals("orders", results.get(0).getInputTables().get(0).getName());
        assertEquals("customers", results.get(0).getInputTables().get(1).getName());
        assertEquals("rollup", results.get(0).getOutputTables().get(0).getName());
        assertEquals(StatementType.SELECT, results.get(1).getStatementType());
    }

    @Test
    public void splitsSqlServerStringsWithWindowsPathsBeforeGo() {
        List<LineageResult> results = LineSql.parseScript(
                "SELECT id FROM dbo.files WHERE path = N'C:\\temp\\'\n"
                        + "GO\n"
                        + "SELECT \"order id\" FROM dbo.\"order history\";",
                SqlDialect.SQLSERVER);

        assertEquals(2, results.size());
        assertEquals("files", results.get(0).getInputTables().get(0).getName());
        assertEquals("order history", results.get(1).getInputTables().get(0).getName());
        assertEquals("order id", results.get(1).getColumnLineage().get(0).getTarget().getName());
    }

    @Test
    public void autoDetectsHiveWriteOrderingWithIcebergStorage() {
        LineageResult result = LineSql.parse("CREATE TABLE mart.events (id BIGINT, ts TIMESTAMP) "
                + "WRITE LOCALLY ORDERED BY ZORDER(id, ts) STORED BY ICEBERG");
        assertEquals(SqlDialect.HIVE, result.getDialect());
        assertEquals(StatementType.CREATE_TABLE, result.getStatementType());
        assertEquals("events", result.getOutputTables().get(0).getName());
        assertEquals("id", result.getColumnUsages().get(0).getColumn().getName());
        assertEquals("ts", result.getColumnUsages().get(1).getColumn().getName());
    }

    @Test
    public void keepsDefaultFlinkStatementSetAndTemporaryViewLineage() {
        List<LineageResult> results = LineSql.parseScript(
                "CREATE TEMPORARY VIEW staged AS SELECT order_id AS id FROM ods.orders;"
                        + "EXECUTE STATEMENT SET BEGIN "
                        + "INSERT INTO mart.order_events (id) SELECT id FROM staged; "
                        + "INSERT OVERWRITE mart.order_snapshot (id) SELECT id FROM staged; END;"
                        + "SELECT id FROM ods.footer;");

        assertEquals(3, results.size());
        assertEquals(SqlDialect.FLINK, results.get(0).getDialect());
        LineageResult statementSet = results.get(1);
        assertEquals(SqlDialect.FLINK, statementSet.getDialect());
        assertEquals(StatementType.INSERT, statementSet.getStatementType());
        assertEquals(2, statementSet.getOutputTables().size());
        assertEquals("orders", statementSet.getInputTables().get(0).getName());
        assertEquals("order_id", statementSet.getColumnLineage().get(0).getSources().get(0).getName());
        assertEquals("order_id", statementSet.getColumnLineage().get(1).getSources().get(0).getName());
        assertEquals("footer", results.get(2).getInputTables().get(0).getName());
    }

    @Test
    public void keepsMySqlExecutableCommentsAsStatementsThroughPublicApi() {
        List<LineageResult> results = LineSql.parseScript(
                "/* ordinary note */; /*!40101 SET NAMES utf8mb4 */; "
                        + "/*!80000 SELECT id FROM ods.users WHERE active = 1 */;");
        assertEquals(2, results.size());
        assertEquals(SqlDialect.MYSQL, results.get(0).getDialect());
        assertEquals(StatementType.CONTROL, results.get(0).getStatementType());
        assertEquals(SqlDialect.MYSQL, results.get(1).getDialect());
        assertEquals("users", results.get(1).getInputTables().get(0).getName());
        assertEquals("id", results.get(1).getColumnLineage().get(0).getSources().get(0).getName());
        assertEquals("active", results.get(1).getColumnUsages().get(0).getColumn().getName());

        LineageResult literal = LineSql.parse(
                "SELECT CONCAT(payload, '/*!80000 leave this literal */') AS label FROM ods.users",
                SqlDialect.MYSQL);
        assertFalse(literal.getColumnLineage().isEmpty());
        assertEquals("CONCAT(payload,'/*!80000 leave this literal */')",
                literal.getColumnLineage().get(0).getExpression());
    }

    @Test
    public void keepsOracleAndOceanBaseOracleBlocksTogether() {
        String script = "DECLARE v NUMBER;\n"
                + "BEGIN\n"
                + "  INSERT INTO mart.audit (id) SELECT id FROM ods.orders;\n"
                + "  BEGIN NULL; END;\n"
                + "END;\n/\n"
                + "SELECT id FROM mart.audit;";
        assertOracleBlockScript(LineSql.parseScript(script, SqlDialect.ORACLE), SqlDialect.ORACLE);

        ParseOptions oceanBase = ParseOptions.builder()
                .dialectHints(Collections.singletonList(SqlDialect.OCEANBASE))
                .dialectOption("oceanbase.compatibilityMode", "oracle")
                .build();
        assertOracleBlockScript(LineSql.parseScript(script, oceanBase), SqlDialect.OCEANBASE);
    }

    private static void assertOracleBlockScript(List<LineageResult> results, SqlDialect dialect) {
        assertEquals(2, results.size());
        assertEquals(dialect, results.get(0).getDialect());
        assertEquals(StatementType.CONTROL, results.get(0).getStatementType());
        assertEquals("orders", results.get(0).getInputTables().get(0).getName());
        assertEquals("audit", results.get(0).getOutputTables().get(0).getName());
        assertEquals(StatementType.SELECT, results.get(1).getStatementType());
        assertEquals("audit", results.get(1).getInputTables().get(0).getName());
    }

    @Test
    public void keepsOracleAndPostgreSqlStandardStringBoundaries() {
        String standard = "SELECT id FROM ods.files WHERE archive_path = 'C:\\exports\\'; "
                + "SELECT id FROM ods.next_file;";
        for (SqlDialect dialect : new SqlDialect[]{SqlDialect.ORACLE, SqlDialect.POSTGRESQL}) {
            List<LineageResult> results = LineSql.parseScript(standard, dialect);
            assertEquals(2, results.size());
            assertEquals("archive_path", results.get(0).getColumnUsages().get(0).getColumn().getName());
            assertEquals("next_file", results.get(1).getInputTables().get(0).getName());
        }

        List<LineageResult> escaped = LineSql.parseScript(
                "SELECT id FROM ods.files WHERE owner = E'O\\'Brien; saved'; SELECT id FROM ods.next_file;",
                SqlDialect.POSTGRESQL);
        assertEquals(2, escaped.size());
        assertEquals("owner", escaped.get(0).getColumnUsages().get(0).getColumn().getName());
        assertEquals("next_file", escaped.get(1).getInputTables().get(0).getName());
    }

    @Test
    public void keepsAlternativeOracleQuotesThroughScriptSplitting() {
        List<LineageResult> results = LineSql.parseScript(
                "SELECT id FROM ods.orders WHERE note = q'[O'Brien;\n/\ninside]';"
                        + "SELECT id FROM ods.refunds WHERE note = nq'!it's paid;!';",
                SqlDialect.ORACLE);
        assertEquals(2, results.size());
        assertEquals("orders", results.get(0).getInputTables().get(0).getName());
        assertEquals("refunds", results.get(1).getInputTables().get(0).getName());
        assertEquals("note", results.get(0).getColumnUsages().get(0).getColumn().getName());
        assertEquals("note", results.get(1).getColumnUsages().get(0).getColumn().getName());
    }

    @Test
    public void mysqlUnframedProcedureKeepsStaticStatementsAndStopsAtItsEnd() {
        List<LineageResult> results = LineSql.parseScript(
                "CREATE PROCEDURE mart.refresh(IN minimum DECIMAL(12, 2)) "
                        + "COMMENT 'reload' MODIFIES SQL DATA BEGIN "
                        + "INSERT INTO mart.audit (id) SELECT id FROM ods.events WHERE amount > minimum; "
                        + "END; SELECT CASE WHEN 1 = 1 THEN id END FROM ods.checkpoints;",
                SqlDialect.MYSQL);

        assertEquals(2, results.size());
        LineageResult routine = results.get(0);
        assertEquals(StatementType.CREATE_ROUTINE, routine.getStatementType());
        assertEquals("events", routine.getInputTables().get(0).getName());
        assertEquals("audit", routine.getOutputTables().get(0).getName());
        assertEquals("id", routine.getColumnLineage().get(0).getSources().get(0).getName());
        assertEquals(1, routine.getColumnUsages().size());
        assertEquals("amount", routine.getColumnUsages().get(0).getColumn().getName());
        assertEquals("checkpoints", results.get(1).getInputTables().get(0).getName());

        List<LineageResult> simple = LineSql.parseScript(
                "CREATE PROCEDURE mart.read_events() SELECT COUNT(*) begin FROM ods.events; "
                        + "SELECT id FROM ods.checkpoints;",
                SqlDialect.MYSQL);
        assertEquals(2, simple.size());
        assertEquals(StatementType.CREATE_ROUTINE, simple.get(0).getStatementType());
    }

    @Test
    public void mysqlClientDelimiterDirectivesPreserveRoutineAndSubsequentStatements() {
        String script = scriptFixture("/sql/mysql/client_delimiters.sql");
        assertMySqlDelimiterScript(LineSql.parseScript(script), SqlDialect.MYSQL);
        assertMySqlDelimiterScript(LineSql.parseScript(script, SqlDialect.MYSQL), SqlDialect.MYSQL);

        ParseOptions oceanBase = ParseOptions.builder()
                .dialectHints(Collections.singletonList(SqlDialect.OCEANBASE))
                .dialectOption("oceanbase.compatibilityMode", "mysql")
                .build();
        assertMySqlDelimiterScript(LineSql.parseScript(script, oceanBase), SqlDialect.OCEANBASE);

        assertDialect(SqlDialect.POSTGRESQL,
                "DO $body$ BEGIN RAISE NOTICE 'literal\nDELIMITER //\n'; END; $body$");
        assertDialect(SqlDialect.SPARK, "SELECT\ndelimiter alias\nFROM ods.events;");
    }

    private void assertMySqlDelimiterScript(List<LineageResult> results, SqlDialect dialect) {
        assertEquals(4, results.size());
        assertEquals(StatementType.DROP_ROUTINE, results.get(0).getStatementType());
        assertEquals(StatementType.CREATE_ROUTINE, results.get(1).getStatementType());
        assertEquals(StatementType.SELECT, results.get(2).getStatementType());
        assertEquals(StatementType.SELECT, results.get(3).getStatementType());
        for (LineageResult result : results) {
            assertEquals(dialect, result.getDialect());
            assertFalse(result.getDiagnostics().stream().anyMatch(d -> d.getSeverity() == DiagnosticSeverity.ERROR));
        }
        assertEquals("orders", results.get(1).getInputTables().get(0).getName());
        assertEquals("audit", results.get(1).getOutputTables().get(0).getName());
        assertEquals("id", results.get(1).getColumnLineage().get(0).getTarget().getName());
        assertEquals("sales", results.get(2).getInputTables().get(0).getName());
        assertEquals("net", results.get(2).getColumnLineage().get(0).getTarget().getName());
        assertEquals(2, results.get(2).getColumnLineage().get(0).getSources().size());
        assertEquals("refunds", results.get(3).getInputTables().get(0).getName());
    }

    @Test
    public void splitsMySqlAndOceanBaseMySqlScriptsWithHashComments() {
        String script = "# ignored; SELECT id FROM ghost.t\n"
                + "SELECT amount--discount AS net FROM ods.sales; "
                + "# ignored too;\nSELECT id FROM ods.refunds;";
        assertMySqlCommentScript(LineSql.parseScript(script, SqlDialect.MYSQL));

        ParseOptions oceanBase = ParseOptions.builder()
                .dialectHints(Collections.singletonList(SqlDialect.OCEANBASE))
                .dialectOption("oceanbase.compatibilityMode", "mysql")
                .build();
        assertMySqlCommentScript(LineSql.parseScript(script, oceanBase));
    }

    private static void assertMySqlCommentScript(List<LineageResult> results) {
        assertEquals(2, results.size());
        assertEquals("sales", results.get(0).getInputTables().get(0).getName());
        assertEquals(2, results.get(0).getColumnLineage().get(0).getSources().size());
        assertEquals("refunds", results.get(1).getInputTables().get(0).getName());
    }

    private String scriptFixture(String path) {
        try (Scanner scanner = new Scanner(getClass().getResourceAsStream(path), "UTF-8")) {
            return scanner.useDelimiter("\\A").next();
        }
    }

    @Test
    public void recognizesSqlServerTableTypesAndScopedPrincipalDdl() {
        String[] queries = {
            "CREATE TYPE dbo.OrderList AS TABLE (id bigint NOT NULL, note nvarchar(64))",
            "CREATE USER [app_reader] FOR LOGIN [app_login]",
            "ALTER ROLE db_datareader ADD MEMBER app_reader",
            "ALTER ROLE [report readers] DROP MEMBER [app_reader]",
            "CREATE DATABASE SCOPED CREDENTIAL file_cred WITH IDENTITY = 'local'",
            "ALTER DATABASE SCOPED CREDENTIAL file_cred WITH IDENTITY = 'local' SECRET = 'test'",
            "DROP DATABASE SCOPED CREDENTIAL file_cred"
        };
        for (String query : queries) {
            LineageResult result = LineSql.parse(query);
            assertEquals(query, SqlDialect.SQLSERVER, result.getDialect());
            assertTrue(query, result.getDiagnostics().stream()
                    .noneMatch(diagnostic -> diagnostic.getSeverity().name().equals("ERROR")));
        }
        assertDialect(SqlDialect.SPARK, "SELECT 'ALTER ROLE reports ADD MEMBER app_reader' AS literal");
        assertDialect(SqlDialect.POSTGRESQL, "CREATE TYPE app.priority AS ENUM ('low', 'high')");
    }

    @Test
    public void keepsSqlServerTryCatchBodiesTogetherWithoutSwallowingFollowingStatements() {
        String block = "BEGIN TRY SELECT 'END CATCH;'; SELECT 3; END TRY "
                + "BEGIN CATCH SELECT 'BEGIN TRY;'; THROW; END CATCH";
        for (List<LineageResult> script : java.util.Arrays.asList(
                LineSql.parseScript(block + "; SELECT 4;"),
                LineSql.parseScript(block + "; SELECT 4;", SqlDialect.SQLSERVER))) {
            assertEquals(2, script.size());
            assertEquals(SqlDialect.SQLSERVER, script.get(0).getDialect());
            assertEquals(StatementType.CONTROL, script.get(0).getStatementType());
            assertTrue(script.get(0).getDiagnostics().stream()
                    .noneMatch(diagnostic -> diagnostic.getSeverity().name().equals("ERROR")));
            assertEquals(StatementType.SELECT, script.get(1).getStatementType());
        }
        List<LineageResult> mixed = LineSql.parseScript("SELECT 0; " + block + "; SELECT 4;");
        assertEquals(3, mixed.size());
        assertEquals(SqlDialect.SQLSERVER, mixed.get(1).getDialect());
        assertEquals(StatementType.CONTROL, mixed.get(1).getStatementType());

        String nested = "BEGIN /* pattern boundary */ TRY " + block + "; SELECT 5; END TRY "
                + "BEGIN CATCH SELECT 6; END CATCH";
        List<LineageResult> batches = LineSql.parseScript(nested + "\nGO\nSELECT 7;");
        assertEquals(2, batches.size());
        assertEquals(SqlDialect.SQLSERVER, batches.get(0).getDialect());
        assertEquals(StatementType.CONTROL, batches.get(0).getStatementType());
        assertTrue(batches.get(0).getDiagnostics().stream()
                .noneMatch(diagnostic -> diagnostic.getSeverity().name().equals("ERROR")));

        List<LineageResult> quoted = LineSql.parseScript("SELECT 'BEGIN TRY; END CATCH' AS note; SELECT 8;");
        assertEquals(2, quoted.size());
        assertEquals(SqlDialect.SPARK, quoted.get(0).getDialect());
    }

    @Test
    public void recognizesSqlServerTableScopedMaintenance() {
        String[] queries = {
            "ALTER INDEX ix_state ON dbo.events REBUILD",
            "ALTER INDEX ALL ON [data].[daily events] REORGANIZE",
            "DROP STATISTICS dbo.events.stats_event_type",
            "ALTER DATABASE sales SET RECOVERY SIMPLE"
        };
        for (String sql : queries) {
            LineageResult explicit = LineSql.parse(sql, SqlDialect.SQLSERVER);
            LineageResult automatic = LineSql.parse(sql);
            assertEquals(sql, SqlDialect.SQLSERVER, automatic.getDialect());
            assertEquals(sql, explicit.getStatementType(), automatic.getStatementType());
            assertEquals(sql, explicit.getOutputTables(), automatic.getOutputTables());
            assertTrue(sql, automatic.getDiagnostics().stream()
                    .noneMatch(diagnostic -> diagnostic.getSeverity().name().equals("ERROR")));
        }
        assertTrue(LineSql.parse("DROP STATISTICS app.stats_event_type").getDialect() != SqlDialect.SQLSERVER);
        assertTrue(LineSql.parse("ALTER INDEX events_idx REBUILD").getDialect() != SqlDialect.SQLSERVER);
        assertDialect(SqlDialect.SPARK, "SELECT 'ALTER DATABASE sales SET RECOVERY SIMPLE' AS note");
    }

    @Test
    public void recognizesDistinctiveMySqlStorageAdministration() {
        String[] statements = {
            "CREATE TABLESPACE ts_orders ADD DATAFILE 'orders.ibd' ENGINE = InnoDB",
            "CREATE UNDO TABLESPACE undo_orders ADD DATAFILE 'orders.ibu'",
            "ALTER UNDO TABLESPACE `undo-orders` SET INACTIVE",
            "DROP UNDO TABLESPACE undo_orders",
            "DROP TABLESPACE ts_orders ENGINE = InnoDB",
            "CREATE LOGFILE GROUP logs ADD UNDOFILE 'first.und' ENGINE = NDB",
            "ALTER LOGFILE GROUP logs ADD UNDOFILE 'second.und' ENGINE = NDB",
            "DROP LOGFILE GROUP logs ENGINE = NDB"
        };
        for (String sql : statements) {
            LineageResult explicit = LineSql.parse(sql, SqlDialect.MYSQL);
            LineageResult automatic = LineSql.parse(sql);
            assertEquals(sql, SqlDialect.MYSQL, automatic.getDialect());
            assertEquals(sql, explicit.getStatementType(), automatic.getStatementType());
            assertTrue(sql, automatic.getDiagnostics().stream()
                    .noneMatch(diagnostic -> diagnostic.getSeverity().name().equals("ERROR")));
            assertTrue(sql, automatic.getInputTables().isEmpty());
            assertTrue(sql, automatic.getOutputTables().isEmpty());
        }

        assertDialect(SqlDialect.SPARK, "SELECT 'CREATE UNDO TABLESPACE undo_orders' AS note");
        assertTrue(LineSql.parse("ALTER TABLESPACE ts_orders RENAME TO ts_archive").getDialect() != SqlDialect.MYSQL);
        LineageResult plainDrop = LineSql.parse("DROP TABLESPACE ts_orders", SqlDialect.MYSQL);
        assertTrue(plainDrop.getDiagnostics().stream().noneMatch(diagnostic -> diagnostic.getSeverity().name().equals("ERROR")));
    }

    @Test
    public void recognizesMySqlHandlerAndInstanceMaintenance() {
        String[] queries = {
            "HANDLER app.orders OPEN AS open_orders",
            "HANDLER `app`.`orders` READ FIRST WHERE id > 10",
            "HANDLER app.orders CLOSE",
            "FLUSH TABLES app.orders, app.payments",
            "FLUSH TABLES WITH READ LOCK",
            "FLUSH BINARY LOGS",
            "FLUSH NO_WRITE_TO_BINLOG STATUS",
            "LOCK INSTANCE FOR BACKUP",
            "UNLOCK INSTANCE"
        };
        for (String sql : queries) {
            LineageResult explicit = LineSql.parse(sql, SqlDialect.MYSQL);
            LineageResult automatic = LineSql.parse(sql);
            assertEquals(sql, SqlDialect.MYSQL, automatic.getDialect());
            assertEquals(sql, explicit.getStatementType(), automatic.getStatementType());
            assertEquals(sql, explicit.getInputTables(), automatic.getInputTables());
            assertTrue(sql, automatic.getDiagnostics().stream()
                    .noneMatch(diagnostic -> diagnostic.getSeverity().name().equals("ERROR")));
        }
        assertDialect(SqlDialect.SPARK, "SELECT 'HANDLER app.orders OPEN' AS note");
        assertTrue(LineSql.parse("LOCK TABLE app.orders IN EXCLUSIVE MODE").getDialect() != SqlDialect.MYSQL);
    }

    @Test
    public void recognizesOracleViewDdlOptions() {
        String[] queries = {
            "CREATE OR REPLACE VIEW app.v BEQUEATH DEFINER AS SELECT id FROM app.t",
            "CREATE VIEW app.v (key_id) BEQUEATH CURRENT_USER AS SELECT id FROM app.t",
            "CREATE MATERIALIZED VIEW app.v BUILD DEFERRED REFRESH COMPLETE AS SELECT id FROM app.t",
            "CREATE MATERIALIZED VIEW app.v REFRESH FORCE ON DEMAND AS SELECT id FROM app.t",
            "DROP MATERIALIZED VIEW app.v PRESERVE TABLE"
        };
        for (String sql : queries) {
            LineageResult explicit = LineSql.parse(sql, SqlDialect.ORACLE);
            LineageResult automatic = LineSql.parse(sql);
            assertEquals(sql, SqlDialect.ORACLE, automatic.getDialect());
            assertEquals(sql, explicit.getStatementType(), automatic.getStatementType());
            assertEquals(sql, explicit.getInputTables(), automatic.getInputTables());
            assertEquals(sql, explicit.getOutputTables(), automatic.getOutputTables());
            assertTrue(sql, automatic.getDiagnostics().stream()
                    .noneMatch(diagnostic -> diagnostic.getSeverity().name().equals("ERROR")));
        }
        assertDialect(SqlDialect.SPARK, "SELECT 'CREATE VIEW app.v BEQUEATH DEFINER AS SELECT id FROM app.t'");
        assertDialect(SqlDialect.STARROCKS, "CREATE MATERIALIZED VIEW app.v REFRESH ASYNC AS SELECT id FROM app.t");
        assertDialect(SqlDialect.STARROCKS,
                "CREATE MATERIALIZED VIEW app.v BUILD DEFERRED REFRESH MANUAL AS SELECT id FROM app.t");
        assertDialect(SqlDialect.STARROCKS,
                "CREATE MATERIALIZED VIEW app.v BUILD IMMEDIATE REFRESH ASYNC AS SELECT id FROM app.t");
    }

    @Test
    public void recognizesSqlServerIdentityInsertControlAndItsTable() {
        for (String sql : Arrays.asList("SET IDENTITY_INSERT dbo.orders ON",
                "SET IDENTITY_INSERT [billing].[dbo].[manual orders] OFF")) {
            LineageResult explicit = LineSql.parse(sql, SqlDialect.SQLSERVER);
            LineageResult automatic = LineSql.parse(sql);
            assertEquals(sql, SqlDialect.SQLSERVER, automatic.getDialect());
            assertEquals(sql, StatementType.CONTROL, automatic.getStatementType());
            assertEquals(sql, explicit.getOutputTables(), automatic.getOutputTables());
            assertEquals(sql, 1, automatic.getOutputTables().size());
            assertTrue(sql, automatic.getDiagnostics().stream()
                    .noneMatch(diagnostic -> diagnostic.getSeverity().name().equals("ERROR")));
        }
        assertDialect(SqlDialect.SPARK, "SELECT 'SET IDENTITY_INSERT dbo.orders ON'");
    }

    private static void assertDialect(SqlDialect expected, String sql) {
        LineageResult result = LineSql.parse(sql);

        assertEquals(expected, result.getDialect());
    }
}
