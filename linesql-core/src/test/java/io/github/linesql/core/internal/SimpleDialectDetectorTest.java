package io.github.linesql.core.internal;

import io.github.linesql.core.model.DialectCandidate;
import io.github.linesql.core.model.SqlDialect;
import org.junit.Test;

import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class SimpleDialectDetectorTest {
    private final SimpleDialectDetector detector = new SimpleDialectDetector();

    @Test
    public void requiresBothActiveSignalsForStarRocksOrderedArrayAggregation() {
        assertFalse(detector.detect("SELECT array_agg(id ORDER BY ts) FROM app.events").contains(SqlDialect.STARROCKS));
        assertFalse(detector.detect("SELECT date_add(ts, interval e.n day) FROM app.events e "
                + "/* array_agg(id order by ts) */").contains(SqlDialect.STARROCKS));
        assertFalse(detector.detect("SELECT array_agg(id ORDER BY ts), 'date_add(ts, interval e.n day)' "
                + "FROM app.events e").contains(SqlDialect.STARROCKS));
    }

    @Test
    public void requiresARealGroupConcatSeparatorAndCatalogTableForStarRocks() {
        String projection = "SELECT GROUP_CONCAT(TRIM(label) ORDER BY rank_value SEPARATOR ';(') ";
        assertFirst(SqlDialect.STARROCKS, projection + "FROM `lake`.`app`.`events`");
        assertFalse(detector.detect(projection + "FROM app.events").contains(SqlDialect.STARROCKS));
        assertFalse(detector.detect("SELECT GROUP_CONCAT(label ORDER BY separator) "
                + "FROM lake.app.events").contains(SqlDialect.STARROCKS));
        assertFalse(detector.detect("SELECT 'GROUP_CONCAT(label ORDER BY rank_value SEPARATOR '','')' "
                + "FROM lake.app.events").contains(SqlDialect.STARROCKS));
        assertFalse(detector.detect("SELECT GROUP_CONCAT(label ORDER BY rank_value), "
                + "'GROUP_CONCAT(label SEPARATOR '','')' FROM lake.app.events").contains(SqlDialect.STARROCKS));
        assertFalse(detector.detect(projection + "FROM app.events /* FROM lake.app.events */")
                .contains(SqlDialect.STARROCKS));

        assertFalse(detector.detect("SELECT GROUP_CONCAT(label ORDER BY rank_value SEPARATOR ','), "
                + "EXTRACT(YEAR FROM app.events.event_time) FROM app.events").contains(SqlDialect.STARROCKS));
        assertFalse(detector.detect("SELECT GROUP_CONCAT(label ORDER BY rank_value), "
                + "GROUP_CONCAT(label SEPARATOR ',') FROM lake.app.events").contains(SqlDialect.STARROCKS));
    }

    @Test
    public void detectsDialectWithLongQuotedTokens() {
        String payload = String.join("", Collections.nCopies(16000, "a"));
        String escapedQuotes = String.join("", Collections.nCopies(8000, "''"));

        assertFirst(SqlDialect.POSTGRESQL, "INSERT INTO app.events (id, note) VALUES (1, '" + payload
                + " connector') ON CONFLICT DO NOTHING");
        assertFirst(SqlDialect.MYSQL, "PREPARE stmt FROM 'SELECT ''" + payload + "'''");
        assertFirst(SqlDialect.SPARK, "SELECT '" + escapedQuotes + "' AS payload");
        assertFirst(SqlDialect.SPARK, "SELECT `" + payload + "` FROM app.events");
        assertFirst(SqlDialect.FLINK, "CREATE TABLE app.events (id INT) WITH ('description'='" + payload
                + "', 'connector'='kafka')");
    }

    @Test
    public void detectsMySqlAnchors() {
        assertFirst(SqlDialect.MYSQL, "replace into mart.t(c1) select a from app.s");
        assertFirst(SqlDialect.MYSQL, "insert into mart.t(c1) select a from app.s on duplicate key update c1 = values(c1)");
        assertFirst(SqlDialect.MYSQL, "select id from app.users limit 10, 20");
        assertFirst(SqlDialect.MYSQL, "update mart.t join app.s on t.id = s.id set t.c = s.c");
        assertFirst(SqlDialect.MYSQL, "rename table app.old_users to app.users");
        assertFirst(SqlDialect.MYSQL, "lock tables app.users read, mart.user_summary write");
        assertFirst(SqlDialect.MYSQL, "select payload->>'$.id' from app.events");
        assertFirst(SqlDialect.MYSQL, "select id into outfile '/tmp/users.csv' from app.users");
        assertFirst(SqlDialect.MYSQL, "alter algorithm = merge view mart.v as select id from app.users");
        assertFirst(SqlDialect.MYSQL, "update low_priority ignore mart.t set c = 1");
        assertFirst(SqlDialect.MYSQL, "delete low_priority quick ignore from mart.t where id = 1");
        assertFirst(SqlDialect.MYSQL, "select jt.sku from app.orders u join json_table(u.payload, '$.items[*]' columns (sku varchar(64) path '$.sku')) jt");
        assertFirst(SqlDialect.MYSQL, "load xml local infile '/tmp/events.xml' into table ods.events rows identified by '<event>' (event_id)");
    }

    @Test
    public void detectsHiveAnchors() {
        assertFirst(SqlDialect.HIVE, "create table ods.users(id bigint) stored as parquet");
        assertFirst(SqlDialect.HIVE, "create table ods.users(id bigint) row format delimited fields terminated by ','");
        assertFirst(SqlDialect.HIVE, "create table ods.users(id bigint) clustered by (id) into 8 buckets");
    }

    @Test
    public void detectsFlinkAnchors() {
        assertFirst(SqlDialect.FLINK, "create table ods_users(id bigint) with ('connector' = 'kafka')");
        assertFirst(SqlDialect.FLINK, "create table events(ts timestamp(3), watermark for ts as ts - interval '5' second)");
        assertFirst(SqlDialect.FLINK, "compile plan '/tmp/p.json' for insert into sink select id from source");
        assertFirst(SqlDialect.FLINK, "execute plan '/tmp/p.json'");
        assertFirst(SqlDialect.FLINK, "show jobs");
        assertFirst(SqlDialect.FLINK, "stop job '8e0d' with savepoint with drain");
        assertFirst(SqlDialect.FLINK, "call `system`.generate_n(4)");
        assertFirst(SqlDialect.FLINK, "set table.exec.sink.not-null-enforcer=drop");
        assertFirst(SqlDialect.FLINK, "set 'table.exec.state.ttl'='30d'");
        assertFirst(SqlDialect.FLINK, "reset table.exec.source.cdc-events-duplicate");
        assertFirst(SqlDialect.FLINK, "create catalog myhive with ('type' = 'hive')");
        assertFirst(SqlDialect.FLINK, "create catalog c with ('type' = 'paimon'); use catalog c; insert into sink /*+ options('sink.parallelism'='2') */ select json_value(payload, '$.id' returning string) from src");
        assertFirst(SqlDialect.FLINK, "insert into sink /*+ options('sink.parallelism'='2') */ select id from src");
        assertFirst(SqlDialect.FLINK, "select json_query(payload, '$.items' returning array<string>) from src");
        assertFirst(SqlDialect.FLINK, "select floor(ts to minute), extract(epoch from ts) from src");
        assertFirst(SqlDialect.FLINK, "select tumble_start(proc_time, interval '1' minute) from src");
        assertFirst(SqlDialect.FLINK, "select * from table(hop(table src, descriptor(ts), interval '1' minute, interval '1' hour))");
        assertFirst(SqlDialect.FLINK, "create table t(id int) with ('connector.type' = 'jdbc')");
        assertFirst(SqlDialect.FLINK, "select * from src for system_time as of proctime()");
        assertFirst(SqlDialect.FLINK, "create temporary view v as select split_index(source, '/', 1) as p from src");
        assertFirst(SqlDialect.FLINK, "create view if not exist dwd.v as select id from ods.s");
        assertFirst(SqlDialect.FLINK, "create model ml.m with ('provider' = 'openai')");
        assertFirst(SqlDialect.FLINK, "create materialized table mart.t as select id from ods.s");
    }

    @Test
    public void detectsStarRocksAnchors() {
        assertFirst(SqlDialect.STARROCKS, "create table dwd.orders(id bigint) duplicate key(id) distributed by hash(id)");
        assertFirst(SqlDialect.STARROCKS, "create table agg_orders(id bigint) aggregate key(id)");
        assertFirst(SqlDialect.STARROCKS, "create table r(id bigint) properties (\"replication_num\" = \"1\")");
        assertFirst(SqlDialect.STARROCKS, "create routine load mart.job on ods.events from kafka (\"kafka_topic\" = \"events\")");
        assertFirst(SqlDialect.STARROCKS, "load label mart.job (data infile (\"s3://bucket/*.csv\") into table ods.events)");
        assertFirst(SqlDialect.STARROCKS, "refresh materialized view mart.mv_events with sync mode");
        assertFirst(SqlDialect.STARROCKS, "show proc '/dbs/crs_starrocks'");
        assertFirst(SqlDialect.STARROCKS, "show tablet from mart.orders partition(p202609) where state = 'NORMAL'");
        assertFirst(SqlDialect.STARROCKS, "show create materialized view mart.mv_events");
        assertFirst(SqlDialect.STARROCKS, "show load from mart where label = 'job_20260910'");
        assertFirst(SqlDialect.STARROCKS, "show routine load task from mart where jobname = 'job_events'");
        assertFirst(SqlDialect.STARROCKS, "admin show replica status from mart.orders partition(p202609)");
        assertFirst(SqlDialect.STARROCKS, "cancel refresh materialized view mart.mv_events force");
        assertFirst(SqlDialect.STARROCKS, "cancel alter table rollup from mart.orders (10001)");
        assertFirst(SqlDialect.STARROCKS, "recover table mart.orders");
        assertFirst(SqlDialect.STARROCKS, "submit task as insert into mart.t select id from ods.s");
        assertFirst(SqlDialect.STARROCKS, "sync");
    }

    @Test
    public void detectsOracleAnchors() {
        assertFirst(SqlDialect.ORACLE, "select id from dual");
        assertFirst(SqlDialect.ORACLE, "select id from org start with parent_id is null connect by prior id = parent_id");
        assertFirst(SqlDialect.ORACLE, "select id from ods.orders as of timestamp to_timestamp('2026-01-01', 'yyyy-mm-dd')");
        assertFirst(SqlDialect.ORACLE, "select id from ods.orders sample block (5) seed (123)");
        assertFirst(SqlDialect.ORACLE, "select id from ods.orders partition (p202609)");
        assertFirst(SqlDialect.ORACLE, "create table mart.t nologging parallel 4 as select id from ods.s");
        assertFirst(SqlDialect.ORACLE, "create global temporary table tmp.t (id number) on commit preserve rows");
        assertFirst(SqlDialect.ORACLE, "create private temporary table ora$ptt_t (id number) on commit drop definition");
        assertFirst(SqlDialect.ORACLE, "drop table mart.t cascade constraints purge");
        assertFirst(SqlDialect.ORACLE, "truncate table mart.t reuse storage");
        assertFirst(SqlDialect.ORACLE, "create sequence ods.seq_order_id start with 1 increment by 1");
        assertFirst(SqlDialect.ORACLE, "create public synonym orders_syn for ods.orders");
        assertFirst(SqlDialect.ORACLE, "create database link remote_dw connect to dw_user identified by 'secret' using 'remote_service'");
        assertFirst(SqlDialect.ORACLE, "create or replace trigger mart.trg before insert on mart.t for each row begin null; end");
        assertFirst(SqlDialect.ORACLE, "update ods.orders set status = 'DONE' where id = 1 returning status into v_status");
    }

    @Test
    public void detectsSqlServerAnchors() {
        assertFirst(SqlDialect.SQLSERVER, "select top 10 id from dbo.users");
        assertFirst(SqlDialect.SQLSERVER, "select [用户ID] from [业务库].[用户表]");
        assertFirst(SqlDialect.SQLSERVER, "select id from dbo.users with (nolock)");
        assertFirst(SqlDialect.SQLSERVER, "select j.value from dbo.events e cross apply openjson(e.payload) j");
        assertFirst(SqlDialect.SQLSERVER, "select x.id from dbo.docs d cross apply openxml(d.handle, '/root/item') with (id int '@id') x");
        assertFirst(SqlDialect.SQLSERVER, "select q.id from openquery(dw, 'select id from ods.orders') q");
        assertFirst(SqlDialect.SQLSERVER, "select r.id from openrowset('SQLNCLI', 'server=dw', 'select id from ods.orders') r");
    }

    @Test
    public void detectsPostgresDollarQuotesWithoutReadingTheirContentsAsSql() {
        List<SqlDialect> candidates = detector.detect(
                "SELECT $Body$'connector' /*!50700 REPLACE INTO t */ OPENJSON(x) FROM dual; $Body$::text FROM ods.a");
        assertEquals(SqlDialect.POSTGRESQL, candidates.get(0));
        assertFalse(candidates.contains(SqlDialect.MYSQL));
        assertFalse(candidates.contains(SqlDialect.FLINK));
        assertFalse(candidates.contains(SqlDialect.SQLSERVER));
        assertFalse(candidates.contains(SqlDialect.ORACLE));
    }

    @Test
    public void keepsDollarQuotedSparkCodeLiteralOnTheSparkPath() {
        List<SqlDialect> candidates = detector.detect(
                "CREATE VIEW mart.metric_users LANGUAGE SQL AS $$SELECT id FROM ods.users$$");
        assertEquals(SqlDialect.SPARK, candidates.get(0));
        assertFalse(candidates.contains(SqlDialect.POSTGRESQL));
    }

    @Test
    public void ignoresDollarDelimitersInCommentsStringsAndIdentifiers() {
        List<SqlDialect> candidates = detector.detect(
                "SELECT a$tag$, '$x$literal$x$', $unmatched$ FROM ods.a /* $block$comment$block$ */ -- $$comment$$");
        assertEquals(SqlDialect.SPARK, candidates.get(0));
        assertFalse(candidates.contains(SqlDialect.POSTGRESQL));
    }

    @Test
    public void keepsSparkIdentitySequenceOptionsOutOfOracleDetection() {
        List<SqlDialect> candidates = detector.detect(
                "CREATE OR REPLACE TABLE mart.orders (id BIGINT GENERATED BY DEFAULT AS IDENTITY "
                        + "(START WITH 10 INCREMENT BY 2)) USING DELTA");
        assertEquals(SqlDialect.SPARK, candidates.get(0));
        assertFalse(candidates.contains(SqlDialect.ORACLE));
    }

    @Test
    public void detectsParenthesizedTopForSqlServerSelectAndWrites() {
        assertFirst(SqlDialect.SQLSERVER, "SELECT DISTINCT TOP (10) u.id FROM dbo.users u");
        assertFirst(SqlDialect.SQLSERVER, "SELECT TOP (2.5) PERCENT WITH TIES * FROM users ORDER BY score");
        assertFirst(SqlDialect.SQLSERVER, "SELECT TOP(@count) * FROM users");
        assertFirst(SqlDialect.SQLSERVER, "UPDATE TOP (@count) dbo.users SET active = 1");
        assertFirst(SqlDialect.SQLSERVER, "INSERT TOP (10) INTO dbo.archive SELECT id FROM dbo.users");
        assertFirst(SqlDialect.SQLSERVER, "DELETE TOP (10) FROM dbo.users");
        assertFirst(SqlDialect.SQLSERVER, "MERGE TOP (10) dbo.users USING dbo.archive ON users.id = archive.id "
                + "WHEN MATCHED THEN DELETE");
    }

    @Test
    public void doesNotTreatFunctionCallsOrStringValuesAsSqlServerTopClauses() {
        assertFirst(SqlDialect.SPARK, "SELECT top(5) AS value FROM ods.t");
        assertFirst(SqlDialect.SPARK, "SELECT top(5) * quantity FROM ods.t");
        assertFirst(SqlDialect.SPARK, "SELECT 'select top (5) u.id' AS message FROM ods.t");
    }

    @Test
    public void ignoresStatementSetWordsInsideLiteralsAndQuotedIdentifiers() {
        assertFalse(detector.detect("SELECT 'x; EXECUTE STATEMENT SET BEGIN' FROM ods.t").contains(SqlDialect.FLINK));
        assertFalse(detector.detect("SELECT `x; EXECUTE STATEMENT SET BEGIN` FROM ods.t").contains(SqlDialect.FLINK));
        assertFalse(detector.detect("SELECT [x; EXECUTE STATEMENT SET BEGIN] FROM dbo.t").contains(SqlDialect.FLINK));
    }

    @Test
    public void ignoresExecutableCommentMarkersInsideLiteralText() {
        assertFalse(detector.detect("SELECT '/*!80000 SELECT id FROM t */'").contains(SqlDialect.MYSQL));
        assertFirst(SqlDialect.MYSQL, "/*!80000 SELECT id FROM t */");
    }

    @Test
    public void detectsPostgreSqlAnchors() {
        assertFirst(SqlDialect.POSTGRESQL, "insert into public.users(id) values (1) on conflict (id) do nothing");
        assertFirst(SqlDialect.POSTGRESQL, "insert into public.users(id) values (1)\non conflict (id) do nothing");
        assertFirst(SqlDialect.POSTGRESQL, "update public.users set name = 'a' returning id");
        assertFirst(SqlDialect.POSTGRESQL, "select id::text from public.users where name ilike 'a%'");
    }

    @Test
    public void detectsOceanBaseAnchors() {
        assertFirst(SqlDialect.OCEANBASE, "select id from oceanbase.__all_virtual_table");
        assertFirst(SqlDialect.OCEANBASE, "select /*+ read_consistency(weak) */ id from app.users");
        assertFirst(SqlDialect.OCEANBASE, "select /*+ query_timeout(1000000) */ id from app.users");
        assertFirst(SqlDialect.OCEANBASE, "alter proxyconfig set obproxy_read_consistency = 1");
        assertFirst(SqlDialect.OCEANBASE, "create tenant tenant_a resource_pool_list = ('pool1')");
        assertFirst(SqlDialect.OCEANBASE, "create resource pool pool1 unit = 'unit1'");
        assertFirst(SqlDialect.OCEANBASE, "create tablegroup tg1 sharding = 'partition'");
        assertFirst(SqlDialect.OCEANBASE, "alter system add server '127.0.0.1:2882' zone 'zone1'");
        assertFirst(SqlDialect.OCEANBASE, "alter system start server '127.0.0.1:2882' zone = 'zone1'");
        assertFirst(SqlDialect.OCEANBASE, "alter system cancel delete server '127.0.0.1:2882' zone = 'zone1'");
        assertFirst(SqlDialect.OCEANBASE, "alter system add zone zone1 region = 'default_region'");
        assertFirst(SqlDialect.OCEANBASE, "alter system start zone zone1");
        assertFirst(SqlDialect.OCEANBASE, "alter system stop zone zone1");
        assertFirst(SqlDialect.OCEANBASE, "alter system delete zone zone1");
        assertFirst(SqlDialect.OCEANBASE, "alter system isolate zone zone1");
        assertFirst(SqlDialect.OCEANBASE, "alter system force stop zone zone1");
        assertFirst(SqlDialect.OCEANBASE, "alter system set memory_limit = '10G' tenant = tenant_a");
        assertFirst(SqlDialect.OCEANBASE, "alter system reset enable_sql_audit");
        assertFirst(SqlDialect.OCEANBASE, "alter system major freeze tenant = all_user");
        assertFirst(SqlDialect.OCEANBASE, "alter system minor freeze");
        assertFirst(SqlDialect.OCEANBASE, "alter system archivelog");
        assertFirst(SqlDialect.OCEANBASE, "alter system noarchivelog");
        assertFirst(SqlDialect.OCEANBASE, "alter system restore tenant tenant_restore from 'file:///data,file:///archive'");
        assertFirst(SqlDialect.OCEANBASE, "stop server '127.0.0.1:2882'");
        assertFirst(SqlDialect.OCEANBASE, "show tenant");
        assertFirst(SqlDialect.OCEANBASE, "show servers");
        assertFirst(SqlDialect.OCEANBASE, "show zone");
        assertFirst(SqlDialect.OCEANBASE, "show restore preview");
        assertFirst(SqlDialect.OCEANBASE, "show tenant status");
        assertFirst(SqlDialect.OCEANBASE, "show create tenant tenant_a");
        assertFirst(SqlDialect.OCEANBASE, "show resource pool like 'pool%'");
        assertFirst(SqlDialect.OCEANBASE, "show tablegroups");
        assertFirst(SqlDialect.OCEANBASE, "show recyclebin");
        assertFirst(SqlDialect.OCEANBASE, "show parameters like 'memory_limit'");
        assertFirst(SqlDialect.OCEANBASE, "purge recyclebin");
        assertFirst(SqlDialect.OCEANBASE, "purge table app.orders");
        assertFirst(SqlDialect.OCEANBASE, "flashback table app.orders to before drop rename to app.orders_restored");
        assertFirst(SqlDialect.OCEANBASE, "flashback tenant tenant_a to before drop rename to tenant_b");
        assertFirst(SqlDialect.OCEANBASE, "rename tenant tenant_a to tenant_b");
        assertFirst(SqlDialect.OCEANBASE, "select id from app.orders as of snapshot 1582807800000000");
    }

    @Test
    public void detectsSparkAnchorsAndFallback() {
        assertFirst(SqlDialect.SPARK, "insert overwrite table ads.t select id from ods.s");
        assertFirst(SqlDialect.SPARK, "select id from ods.users lateral view explode(tags) x as tag");
        assertFirst(SqlDialect.SPARK, "create temporary view v as select id from ods.users");
        assertFirst(SqlDialect.SPARK, "set spark.sql.autoBroadcastJoinThreshold = 128m");
        assertFirst(SqlDialect.SPARK,
                "create table mart.t(id bigint)\nusing parquet\nclustered by (id) into 8 buckets");
        assertFirst(SqlDialect.SPARK, "select id from ods.users");
    }

    @Test
    public void prefersSparkForLambdaHighOrderFunctions() {
        assertFirst(SqlDialect.SPARK, "select transform(items, x -> x.id) as ids from ods.events");
        assertFirst(SqlDialect.SPARK, "select filter(signal_list, x -> x is not null) as signals from ods.events");
        assertFirst(SqlDialect.SPARK, "select array_sort(items, (x, y) -> case when x.rank < y.rank then -1 else 1 end) as sorted_items from ods.events");
    }

    @Test
    public void distinguishesMysqlJsonArrowFromSparkLambdaArrow() {
        assertFirst(SqlDialect.MYSQL, "select payload->>'$.id' as event_id from app.events");
        assertFirst(SqlDialect.MYSQL, "select payload->'$.items[0]' as first_item from app.events");
        assertFirst(SqlDialect.SPARK, "select transform(from_json(payload, 'array<struct<id:string>>'), x -> x.id) as ids from ods.events");
    }

    @Test
    public void prefersSparkWhenDivAppearsWithSparkSignals() {
        assertFirst(SqlDialect.SPARK,
                "select map_res['vin'] as vin, from_unixtime(cast(time_nano as bigint) div 1000000000, 'yyyy-MM-dd') as time_format "
                        + "from ods.events where dt = '${yyyy-MM-dd}'");
        assertFirst(SqlDialect.MYSQL, "select amount div quantity as bucket from app.orders");
    }

    @Test
    public void doesNotInferMysqlFromArithmeticInLeftSemiAndAntiJoins() {
        for (String join : new String[]{"LEFT SEMI JOIN", "LEFT ANTI JOIN"}) {
            String sql = "SELECT l.amount DIV 3 AS bucket, MOD(l.amount, 2) AS remainder "
                    + "FROM app.orders l " + join + " app.tags r ON l.id = r.order_id";
            List<SqlDialect> candidates = detector.detect(sql);
            assertEquals(SqlDialect.SPARK, candidates.get(0));
            assertFalse(candidates.contains(SqlDialect.MYSQL));
        }
        assertFirst(SqlDialect.MYSQL, "SELECT amount DIV 3, 'left semi join' FROM app.orders");
    }

    @Test
    public void doesNotMisclassifySparkMergeAsOracle() {
        List<SqlDialect> candidates = detector.detect(
                "merge into ads.users t using ods.users_delta s on t.id = s.id when matched then update set name = s.name");

        assertEquals(SqlDialect.SPARK, candidates.get(0));
        assertFalse(candidates.contains(SqlDialect.ORACLE));
        assertFalse(candidates.contains(SqlDialect.SQLSERVER));
    }

    @Test
    public void doesNotMisclassifyJsonPathArrayWildcardAsSqlServer() {
        List<SqlDialect> candidates = detector.detect(
                "select jt.item_id from ods.events, json_table(payload, '$.items[*]' columns (item_id string path '$.id')) jt");

        assertEquals(SqlDialect.SPARK, candidates.get(0));
        assertFalse(candidates.contains(SqlDialect.SQLSERVER));
    }

    @Test
    public void keepsMysqlJsonTableWithMysqlColumnTypesAheadOfSparkFallback() {
        assertFirst(SqlDialect.MYSQL,
                "select jt.sku from app.orders u join json_table(u.payload, '$.items[*]' columns (sku varchar(64) path '$.sku')) jt");
    }

    @Test
    public void doesNotMisclassifySparkMapSubscriptAsSqlServer() {
        List<SqlDialect> candidates = detector.detect(
                "select cast(t_form.check_extend_filed_map[t_extend.extend_filed_name] as string) as extend_value "
                        + "from eps_ods.ods_form t_form "
                        + "left join eps_dim.dim_extend t_extend on t_form.id = t_extend.form_id "
                        + "where t_form.dt = '${yyyy-MM-dd}'");

        assertEquals(SqlDialect.SPARK, candidates.get(0));
        assertFalse(candidates.contains(SqlDialect.SQLSERVER));
    }

    @Test
    public void prefersSparkForCommonProductionFunctionsAndVariables() {
        List<SqlDialect> candidates = detector.detect(
                "select get_json_object(event_content, '$.Spark Properties.spark.app.name') as app_name, "
                        + "regexp_replace(part_code_link, '[0-9]+::', '') as part_code, "
                        + "date_format(fault_time, 'yyyy-MM-dd') as fault_dt "
                        + "from eps_ods.ods_event_log "
                        + "where dt = '${yyyy-MM-dd}'");

        assertEquals(SqlDialect.SPARK, candidates.get(0));
    }

    @Test
    public void treatsObStyleIdentifierAsWeakOceanBaseSignal() {
        List<SqlDialect> candidates = detector.detect(
                "select ob_level, vin from eps_ods.ods_vehicle_ob_signal where dt = '${yyyy-MM-dd}'");

        assertEquals(SqlDialect.SPARK, candidates.get(0));
        assertTrue(candidates.contains(SqlDialect.OCEANBASE));
    }

    @Test
    public void doesNotInferOceanBaseOnlyFromObSubstringInSparkSchemaName() {
        List<SqlDialect> candidates = detector.detect(
                "select id from cop_apass_ob_prod.cop_consistent_dts_size where is_del = 0");

        assertEquals(SqlDialect.SPARK, candidates.get(0));
        assertTrue(candidates.contains(SqlDialect.OCEANBASE));
    }

    @Test
    public void prefersSparkForDistributeSortByAndRlike() {
        List<SqlDialect> candidates = detector.detect(
                "select * from app.events where package_name rlike '^[a-zA-Z0-9.]+$' distribute by vin sort by vin, event_time");

        assertEquals(SqlDialect.SPARK, candidates.get(0));
    }

    @Test
    public void recognizesMysqlStorageAndPartitionOptionsOnlyAtTableLevel() {
        assertFirst(SqlDialect.MYSQL,
                "CREATE TABLE app.sales (id DECIMAL(18,2), note varchar(40)) ENGINE = InnoDB");
        assertFirst(SqlDialect.MYSQL,
                "CREATE TEMPORARY TABLE app.sales (id INT) ENGINE MyISAM DEFAULT CHARSET=utf8");
        assertFirst(SqlDialect.MYSQL,
                "CREATE TABLE app.sales (id INT) PARTITION BY LINEAR KEY ALGORITHM=2 (id) PARTITIONS 8");
        assertFirst(SqlDialect.MYSQL,
                "CREATE TABLE app.sales (id INT) PARTITION BY KEY (id) PARTITIONS 8");
        assertFalse(detector.detect("CREATE TABLE app.sales (id INT) AS SELECT engine = innodb FROM app.source")
                .contains(SqlDialect.MYSQL));
        assertFalse(detector.detect("CREATE TABLE app.sales (id STRING COMMENT 'ENGINE = InnoDB') USING parquet")
                .contains(SqlDialect.MYSQL));
        assertFalse(detector.detect("CREATE TABLE app.sales AS SELECT ROW_NUMBER() OVER (PARTITION BY key(id)) "
                + "FROM app.source").contains(SqlDialect.MYSQL));
        assertFalse(detector.detect("CREATE TABLE app.sales (id INT) ENGINE=OLAP").contains(SqlDialect.MYSQL));
    }

    @Test
    public void recognizesMysqlInsertModifiersAndAlternativeValueForms() {
        assertFirst(SqlDialect.MYSQL, "INSERT IGNORE INTO app.orders (id) SELECT id FROM app.staging");
        assertFirst(SqlDialect.MYSQL, "INSERT INTO `app`.`orders` SET `id` = 1");
        assertFirst(SqlDialect.MYSQL, "INSERT INTO app.orders (id) VALUE (1)");
        assertFirst(SqlDialect.MYSQL, "INSERT INTO app.orders () VALUES ()");
        assertFalse(detector.detect("INSERT INTO app.orders (id) VALUES (1)").contains(SqlDialect.MYSQL));
        assertFalse(detector.detect("INSERT INTO app.orders SELECT value FROM app.staging").contains(SqlDialect.MYSQL));
        assertFalse(detector.detect("INSERT INTO app.item$value(id) SELECT id FROM app.staging")
                .contains(SqlDialect.MYSQL));
    }

    @Test
    public void distinguishesMysqlScheduledEventsFromPostgresqlEventTriggers() {
        assertFirst(SqlDialect.MYSQL, "CREATE EVENT app.daily_job ON SCHEDULE EVERY 1 DAY DO SELECT 1");
        assertFirst(SqlDialect.MYSQL, "ALTER EVENT app.daily_job DISABLE");
        assertFirst(SqlDialect.MYSQL, "DROP EVENT IF EXISTS app.daily_job");
        assertFirst(SqlDialect.MYSQL, "SHOW CREATE EVENT app.daily_job");
        assertFirst(SqlDialect.MYSQL, "SHOW EVENTS");
        assertFirst(SqlDialect.POSTGRESQL, "CREATE EVENT TRIGGER audit_ddl ON ddl_command_end EXECUTE FUNCTION log_ddl()");
        assertFalse(detector.detect("DROP EVENT TRIGGER audit_ddl").contains(SqlDialect.MYSQL));
    }

    @Test
    public void recognizesOnlyTheOuterMysqlDeleteLimit() {
        assertEquals(SqlDialect.MYSQL, detector.detectCandidates(
                "DELETE FROM logs WHERE expired = 1 ORDER BY event_time LIMIT 10").get(0).getDialect());
        assertEquals(SqlDialect.MYSQL, detector.detectCandidates(
                "DELETE FROM db.logs PARTITION (p0) WHERE expired = 1 LIMIT 10;").get(0).getDialect());
        assertTrue(detector.detectCandidates("DELETE FROM logs PARTITION (p0) WHERE id = 1")
                .stream().noneMatch(candidate -> candidate.getDialect() == SqlDialect.MYSQL));
        assertTrue(detector.detectCandidates("DELETE FROM logs WHERE id IN (SELECT id FROM archive LIMIT 10)")
                .stream().noneMatch(candidate -> candidate.getDialect() == SqlDialect.MYSQL));
        assertTrue(detector.detectCandidates("DELETE FROM logs WHERE note = 'limit 10'")
                .stream().noneMatch(candidate -> candidate.getDialect() == SqlDialect.MYSQL));
    }

    @Test
    public void doesNotMisclassifyMySqlOnDuplicateKeyAsStarRocks() {
        List<SqlDialect> candidates = detector.detect(
                "insert into mart.t(c1) select a from app.s on duplicate key update c1 = values(c1)");

        assertEquals(SqlDialect.MYSQL, candidates.get(0));
        assertFalse(candidates.contains(SqlDialect.STARROCKS));
    }

    @Test
    public void prefersSparkForQualifyCompatibilitySyntax() {
        List<SqlDialect> candidates = detector.detect(
                "select id::varchar from ods.user_events where event_name ilike '%login%' qualify row_number() over(order by event_time) = 1");

        assertEquals(SqlDialect.SPARK, candidates.get(0));
        assertTrue(candidates.contains(SqlDialect.POSTGRESQL));
    }

    @Test
    public void ignoresDialectAnchorsInsideComments() {
        List<SqlDialect> candidates = detector.detect(
                "select id from ods.users\n"
                        + "-- delete from t join s on t.id = s.id\n"
                        + "where status != 'delete from comment text'");

        assertEquals(SqlDialect.SPARK, candidates.get(0));
        assertFalse(candidates.contains(SqlDialect.MYSQL));
    }

    @Test
    public void detectsMysqlExecutableVersionComments() {
        assertFirst(SqlDialect.MYSQL, "/*!80000 select id from app.users where status = 'ACTIVE' */");
        assertFirst(SqlDialect.MYSQL, "/*!40101 set names utf8mb4 */");
    }

    @Test
    public void returnsStructuredDetectionMetadata() {
        List<DialectCandidate> candidates = detector.detectCandidates(
                "create table ods_users(id bigint) with ('connector' = 'kafka')");

        assertFalse(candidates.isEmpty());
        assertEquals(SqlDialect.FLINK, candidates.get(0).getDialect());
        assertEquals(0.98, candidates.get(0).getConfidence(), 0.001);
        assertTrue(candidates.get(0).getReason().contains("Flink"));
    }

    @Test
    public void returnsFallbackReasonForDialectNeutralSql() {
        DialectCandidate candidate = detector.detectCandidates("select id from ods.users").get(0);

        assertEquals(SqlDialect.SPARK, candidate.getDialect());
        assertEquals(0.50, candidate.getConfidence(), 0.001);
        assertTrue(candidate.getReason().contains("fallback"));
    }

    @Test
    public void distinguishesPostgresAtomicRoutinesFromSqlServerNativeBodies() {
        assertFirst(SqlDialect.POSTGRESQL,
                "CREATE PROCEDURE mart.sync() LANGUAGE SQL BEGIN ATOMIC SELECT 1; END;");
        assertFalse(detector.detect("CREATE PROCEDURE dbo.sync WITH NATIVE_COMPILATION AS "
                + "BEGIN ATOMIC /* options */ WITH (TRANSACTION ISOLATION LEVEL = SNAPSHOT, "
                + "LANGUAGE = N'us_english') SELECT 1; END;").contains(SqlDialect.POSTGRESQL));
    }

    @Test(timeout = 10000)
    public void detectsLongUnionsWithoutRecheckingEveryEarlierSelect() {
        String sql = String.join(" UNION ALL ",
                Collections.nCopies(5000, "SELECT id FROM ods.options"));
        assertFirst(SqlDialect.SPARK, sql);
    }

    private void assertFirst(SqlDialect expected, String sql) {
        List<SqlDialect> candidates = detector.detect(sql);

        assertFalse(candidates.isEmpty());
        assertEquals(expected, candidates.get(0));
        assertTrue(candidates.contains(SqlDialect.SPARK));
    }
}
