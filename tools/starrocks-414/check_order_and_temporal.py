"""Check LineSQL StarRocks SQL fixtures against a disposable 4.1.4 container."""

import argparse
from datetime import datetime
from pathlib import Path
import subprocess
from time import sleep
from urllib.parse import quote
from xml.etree import ElementTree
from uuid import uuid4


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("container", help="Name of the running, disposable container")
    parser.add_argument(
        "--mode", choices=("shared_nothing", "shared_data"), default="shared_nothing",
        help="Deployment mode to verify. Shared-data requires a default storage volume.",
    )
    parser.add_argument("--broker-csv", action="store_true",
                        help="Also verify Broker Load, FILES, and EXPORT against the local S3 test bucket.")
    args = parser.parse_args()
    container = args.container
    prefix = "linesql_" + uuid4().hex[:10]

    def docker(*arguments, check=True, input_text=None):
        return subprocess.run(
            ["docker", *arguments], capture_output=True, text=True, timeout=90, check=check, input=input_text
        )

    def query(sql, *, rows=None, error=None):
        result = docker(
            "exec", container, "mysql", "-h127.0.0.1", "-P9030", "-uroot", "-NB", "-e",
            "SET time_zone='+00:00'; " + sql, check=False,
        )
        output = result.stdout.rstrip("\n")
        if error is not None:
            if result.returncode == 0 or error not in result.stderr:
                raise AssertionError(f"{sql}\nexpected {error!r}\n{output}\n{result.stderr}")
        elif result.returncode != 0 or (rows is not None and output != rows):
            raise AssertionError(f"{sql}\nexpected {rows!r}\n{output}\n{result.stderr}")
        return output

    query("SELECT current_version()", rows="4.1.4-4a9848e")
    config = query("ADMIN SHOW FRONTEND CONFIG LIKE 'run_mode'").split("\t")
    if len(config) < 3 or config[2] != args.mode:
        raise AssertionError(f"Expected run_mode={args.mode}, got {config}")
    shared_data = args.mode == "shared_data"
    properties = "" if shared_data else ' PROPERTIES ("replication_num"="1")'
    query(f"CREATE DATABASE {prefix}")
    native = f"{prefix}.native"
    primary = f"{prefix}.pk"
    view = f"{prefix}.v"
    for table, key in ((native, "DUPLICATE"), (primary, "PRIMARY")):
        query(f"CREATE TABLE {table} (id INT NOT NULL, v INT) {key} KEY(id) "
              f"DISTRIBUTED BY HASH(id) BUCKETS 1{properties}")
    query(f"INSERT INTO {native} VALUES (2,1),(1,3),(1,2)")
    query(f"INSERT INTO {primary} VALUES (1,2)")
    query(f"CREATE VIEW {view} AS SELECT id,v FROM {native}")

    for statement in (f"EXPLAIN UPDATE {primary} SET v = v + 1 WHERE id = 1",
                      f"EXPLAIN DELETE FROM {primary} WHERE id = 1",
                      f"EXPLAIN SCHEDULER SELECT id FROM {primary}",
                      f"DESC SELECT id FROM {primary}"):
        plan = query(statement)
        if "PLAN FRAGMENT" not in plan:
            raise AssertionError(f"Expected a query plan for {statement}, got {plan}")
    query(f"SELECT id,v FROM {primary}", rows="1\t2")
    sorted_rows = "1\t2\n1\t3\n2\t1"
    query(f"SELECT id,v FROM {native} ORDER BY ALL", rows=sorted_rows)
    query(f"SELECT id,v FROM {native} ORDER BY ALL DESC NULLS LAST", rows="2\t1\n1\t3\n1\t2")
    query(f"SELECT id,v + 1 AS next_v,COUNT(*) FROM {native} GROUP BY 1,2 ORDER BY 1,2",
          rows="1\t3\t1\n1\t4\t1\n2\t2\t1")
    for grouping in ("ROLLUP(1)", "CUBE(1)", "GROUPING SETS ((1),())"):
        query(f"SELECT id,SUM(v) FROM {native} GROUP BY {grouping}",
              error="must be an aggregate expression or appear in GROUP BY clause")
    query("SET enable_optimize_skew_join_v1=false; SET enable_optimize_skew_join_v2=true; "
          f"SELECT n.id,p.v FROM {native} n JOIN [skew|n.id(1,2)] {primary} p ON n.id=p.id ORDER BY ALL",
          rows="1\t2\n1\t2")
    query(f"SELECT n.id,p.v FROM {native} n CROSS {primary} p ORDER BY ALL",
          rows="1\t2\n1\t2\n2\t2")
    query(f"SELECT first_c,first_s,`2_c` FROM {native} "
          "PIVOT (COUNT(*) AS c, SUM(v) AS s FOR id IN (1 AS first,2))",
          rows="2\t5\t1")
    query(f"SELECT `first_count(*)`,`first_sum({prefix}.n.v)`,`first_avg(DISTINCT {prefix}.n.v)` "
          f"FROM {native} n PIVOT (COUNT(*), SUM(n.v), AVG(DISTINCT v) FOR id IN (1 AS first))",
          rows="2\t5\t2.5")
    query(f"SELECT v,`1`,`2` FROM {native} PIVOT (COUNT(*) AS c FOR id IN (1,2)) ORDER BY v",
          rows="1\t0\t1\n2\t1\t0\n3\t1\t0")
    query("SELECT `{'north','app'}`,web FROM (SELECT 'north' r,'app' c,23 v) t "
          "PIVOT (SUM(v) AS total FOR (r,c) IN (('north','app'),('east','web') AS web))",
          rows="23\tNULL")
    query(f"SELECT id,v FROM {native} ORDER BY ALL, id",
          error="ORDER BY ALL cannot be used with other ORDER BY elements")
    query("SELECT 2 AS id UNION ALL SELECT 1 AS id ORDER BY ALL",
          error="ORDER BY position 0 is not in select list")
    query("SELECT 2 AS id UNION ALL SELECT 1 AS id ORDER BY id", rows="1\n2")

    nonexistent_time = "'2000-01-01 00:00:00'"
    ignored_periods = [
        f"SYSTEM_TIME BETWEEN {nonexistent_time} AND '2000-01-02'",
        f"SYSTEM_TIME FROM {nonexistent_time} TO '2000-01-02'",
        "SYSTEM_TIME ALL",
    ]
    periods = [f"SYSTEM_TIME AS OF {nonexistent_time}", *ignored_periods,
               "VERSION AS OF 1", f"TIMESTAMP AS OF {nonexistent_time}"]
    table_type = "CLOUD_NATIVE" if shared_data else "OLAP"
    for period in periods:
        for table in (native, primary):
            query(f"SELECT id,v FROM {table} FOR {period} ORDER BY ALL",
                  error=f"Unsupported table type for temporal clauses, table type: {table_type}")
        query(f"SELECT id,v FROM {view} FOR {period} ORDER BY ALL", rows=sorted_rows)
    query(f"WITH c AS (SELECT id,v FROM {native}) SELECT * FROM c "
          f"FOR SYSTEM_TIME AS OF {nonexistent_time} ORDER BY ALL", rows=sorted_rows)

    print(f"{args.mode}: native table and view checks passed")
    if shared_data:
        return

    def wait_for_column_change(table):
        for _ in range(60):
            job = query(f"SHOW ALTER TABLE COLUMN FROM {prefix} WHERE TableName='{table}' "
                        "ORDER BY JobId DESC LIMIT 1")
            state = job.split("\t")[9] if job else None
            if state == "FINISHED":
                return
            if state == "CANCELLED":
                raise AssertionError(job)
            sleep(1)
        raise AssertionError(f"Column alter did not finish: {job}")

    query(f"ALTER VIEW {view} SET SECURITY INVOKER")
    definition = query(f"SHOW CREATE VIEW {view}")
    if "SECURITY INVOKER" not in definition:
        raise AssertionError(f"View security did not change: {definition}")
    query(f"ALTER VIEW {view} SET PROPERTIES ('comment'='test')")
    query(f"ALTER VIEW {view} MODIFY DIALECT STARROCKS SELECT v AS id,id AS v FROM {native}")
    query(f"SELECT id,v FROM {view} ORDER BY ALL", rows="1\t2\n2\t1\n3\t1")
    query(f"CREATE VIEW {prefix}.properties_probe SECURITY INVOKER PROPERTIES ('comment'='test') "
          f"AS SELECT id FROM {native}", error="Setting properties is only supported for Iceberg views")
    query(f"CREATE TABLE {prefix}.rename_source (id INT NOT NULL, fee INT) DUPLICATE KEY(id) "
          'DISTRIBUTED BY HASH(id) BUCKETS 1 PROPERTIES ("replication_num"="1")')
    query(f"INSERT INTO {prefix}.rename_source VALUES (1,30),(2,10)")
    query(f"ALTER TABLE {prefix}.rename_source RENAME rename_target")
    query(f"SELECT * FROM {prefix}.rename_target ORDER BY 2", rows="2\t10\n1\t30")
    query(f"ALTER TABLE {prefix}.rename_target RENAME COLUMN fee TO charge")
    query(f"SELECT charge FROM {prefix}.rename_target ORDER BY charge", rows="10\n30")
    query(f"ALTER TABLE {prefix}.rename_target DROP COLUMN charge")
    query(f"SELECT * FROM {prefix}.rename_target ORDER BY id", rows="1\n2")
    query(f"ALTER TABLE {prefix}.rename_target ADD COLUMN new_fee INT DEFAULT '8' AFTER id")
    query(f"SELECT * FROM {prefix}.rename_target ORDER BY 1,2", rows="1\t8\n2\t8")
    query(f"ALTER TABLE {prefix}.rename_target ADD COLUMN (tax INT DEFAULT '4', charge INT DEFAULT '5')")
    query(f"SELECT * FROM {prefix}.rename_target ORDER BY 1",
          rows="1\t8\t4\t5\n2\t8\t4\t5")
    query(f"ALTER TABLE {prefix}.rename_target ADD COLUMN IF NOT EXISTS tax INT",
          error="No viable statement")
    query(f"ALTER TABLE {prefix}.rename_target MODIFY COLUMN new_fee INT DEFAULT '8' AFTER charge")
    wait_for_column_change("rename_target")
    query(f"SELECT * FROM {prefix}.rename_target ORDER BY 1",
          rows="1\t4\t5\t8\n2\t4\t5\t8")
    print("shared_nothing: batch ADD COLUMN and MODIFY COLUMN order passed")
    query(f"DROP TABLE {prefix}.rename_target")
    query(f"SELECT * FROM {prefix}.rename_target", error="Unknown table")
    for table, column, value in (("swap_a", "fee", 20), ("swap_b", "tax", 30)):
        query(f"CREATE TABLE {prefix}.{table} (id INT NOT NULL, {column} INT) DUPLICATE KEY(id) "
              'DISTRIBUTED BY HASH(id) BUCKETS 1 PROPERTIES ("replication_num"="1")')
        query(f"INSERT INTO {prefix}.{table} VALUES (1,{value})")
    query(f"ALTER TABLE {prefix}.swap_a SWAP WITH swap_b")
    query(f"SELECT tax FROM {prefix}.swap_a", rows="30")
    query(f"SELECT fee FROM {prefix}.swap_b", rows="20")
    nested = f"{prefix}.nested"
    query(f"CREATE TABLE {nested} (id INT NOT NULL, fx STRUCT<c1 INT,c2 ARRAY<STRUCT<v1 INT>>>) "
          'DUPLICATE KEY(id) DISTRIBUTED BY HASH(id) BUCKETS 1 PROPERTIES ("replication_num"="1")')
    query(f"ALTER TABLE {nested} MODIFY COLUMN fx ADD FIELD c2.[*].v2 STRING AFTER v1")
    if "`v2`" not in query(f"SHOW CREATE TABLE {nested}"):
        raise AssertionError("Added nested field was not present")
    query(f"ALTER TABLE {nested} MODIFY COLUMN fx DROP FIELD c2.[*].v1")
    definition = query(f"SHOW CREATE TABLE {nested}")
    if "`v1`" in definition or "`v2`" not in definition:
        raise AssertionError(f"Expected only the retained nested field, got {definition}")
    generated = f"{prefix}.generated"
    query(f"CREATE TABLE {generated} (id INT NOT NULL, amount INT, doubled BIGINT NULL AS (amount * 2)) "
          'DUPLICATE KEY(id) DISTRIBUTED BY HASH(id) BUCKETS 1 PROPERTIES ("replication_num"="1")')
    query(f"INSERT INTO {generated} (id,amount) VALUES (1,20),(2,10)")
    query(f"SELECT doubled FROM {generated} ORDER BY doubled", rows="20\n40")
    query(f"ALTER TABLE {generated} ADD COLUMN tripled BIGINT NULL AS (amount * 3)")
    wait_for_column_change("generated")
    query(f"SELECT doubled,tripled FROM {generated} ORDER BY doubled", rows="20\t30\n40\t60")
    query(f"CREATE TABLE {prefix}.generated_like LIKE {generated}")
    query(f"SELECT COUNT(*) FROM {prefix}.generated_like", rows="0")
    query(f"INSERT INTO {prefix}.generated_like (id,amount) VALUES (3,7)")
    query(f"SELECT doubled,tripled FROM {prefix}.generated_like", rows="14\t21")
    print("shared_nothing: generated columns verified after CREATE, completed ALTER, and CREATE LIKE")

    projected = f"{prefix}.projected"
    query(f"CREATE TABLE {projected} (order_id INT NOT NULL, price INT, flag INT DEFAULT '7', fee_total INT) "
          "DUPLICATE KEY(order_id) "
          'DISTRIBUTED BY HASH(order_id) BUCKETS 1 PROPERTIES ("replication_num"="1")')
    query(f"INSERT INTO {projected} (order_id,price,flag,fee_total) WITH LABEL {prefix}_projection "
          f"SELECT q.* EXCLUDE (fee), 7, q.fee * 2 FROM (SELECT id,1 AS fee,v AS amount FROM {native}) q")
    query(f"SELECT order_id,price,flag,fee_total FROM {projected} ORDER BY ALL",
          rows="1\t2\t7\t2\n1\t3\t7\t2\n2\t1\t7\t2")
    query(f"CREATE TABLE IF NOT EXISTS {projected} (ignored INT)")
    query(f'CREATE TABLE IF NOT EXISTS {projected} PROPERTIES ("replication_num"="1") '
          "AS SELECT 42 AS ignored")
    query(f"SELECT order_id,price,flag,fee_total FROM {projected} ORDER BY ALL",
          rows="1\t2\t7\t2\n1\t3\t7\t2\n2\t1\t7\t2")
    guarded_view = f"{prefix}.guarded_view"
    query(f"CREATE VIEW {guarded_view} (price COMMENT 'column comment') "
          f"COMMENT 'view comment' SECURITY NONE AS SELECT price FROM {projected}")
    query(f"CREATE VIEW IF NOT EXISTS {guarded_view} AS SELECT 42 AS ignored")
    query(f"SELECT price FROM {guarded_view} ORDER BY price", rows="1\n2\n3")
    query(f"CREATE OR REPLACE VIEW {guarded_view} AS SELECT 42 AS replaced")
    query(f"SELECT replaced FROM {guarded_view}", rows="42")
    query(f"INSERT INTO {projected} WITH LABEL {prefix}_defaults (order_id,price,flag) VALUES (3,8,DEFAULT)")
    query(f"INSERT INTO {projected} BY NAME WITH LABEL {prefix}_names SELECT 9 AS price,4 AS order_id")
    query(f"SELECT order_id,price,flag FROM {projected} WHERE order_id >= 3 ORDER BY order_id",
          rows="3\t8\t7\n4\t9\t7")
    stored = f"{prefix}.ctas_projection"
    positional_view = f"{prefix}.positional_view"
    projection = f"SELECT q.*,7,q.v*2 FROM (SELECT id,v FROM {native}) q"
    query(f'CREATE TABLE {stored} (order_id,price,flag,total) PROPERTIES ("replication_num"="1") '
          f"AS {projection}")
    query(f"CREATE VIEW {positional_view} (order_id,price,flag,total) AS {projection}")
    for relation in (stored, positional_view):
        query(f"SELECT order_id,price,flag,total FROM {relation} ORDER BY ALL",
              rows="1\t2\t7\t4\n1\t3\t7\t6\n2\t1\t7\t2")
    query(f"ALTER VIEW {positional_view} (new_id,new_price,flag,total) AS {projection}")
    query(f"SELECT new_id,new_price,flag,total FROM {positional_view} ORDER BY ALL",
          rows="1\t2\t7\t4\n1\t3\t7\t6\n2\t1\t7\t2")
    conditional = f"{prefix}.conditional"
    query(f"CREATE TABLE {conditional} (id INT NOT NULL, price INT, ver INT) PRIMARY KEY(id) "
          'DISTRIBUTED BY HASH(id) BUCKETS 1 PROPERTIES ("replication_num"="1")')
    query(f"INSERT INTO {conditional} VALUES (2,30,3)")
    for delta, expected in ((0, "2\t30\t3"), (3, "2\t10\t4")):
        query(f"INSERT INTO {conditional} (id,price,ver) PROPERTIES ('merge_condition'='ver') "
              f"SELECT id,v*10,v+{delta} FROM {native} WHERE id=2")
        query(f"SELECT * FROM {conditional}", rows=expected)
    query(f"WITH src AS (SELECT id,v*20 AS price FROM {native} WHERE id=2) "
          f"UPDATE {conditional} SET price=src.price FROM src WHERE conditional.id=src.id")
    query(f"SELECT * FROM {conditional}", rows="2\t20\t4")
    query(f"WITH src AS (SELECT id FROM {native} WHERE id=2) "
          f"DELETE FROM {conditional} USING src WHERE conditional.id=src.id")
    query(f"SELECT * FROM {conditional}", rows="")
    print("shared_nothing: UPDATE FROM and DELETE USING with CTEs changed the expected rows")
    print("shared_nothing: conditional INSERT rejected stale rows and accepted the newer version")
    print("shared_nothing: guarded creates, view comments and rewrites, INSERT/CTAS/view positions, and table lifecycle passed")
    query("SELECT EXTRACT(YEAR FROM DATE '2020-01-01'), "
          "TIMESTAMPADD(DAY,-1,'2020-01-02 00:00:00'), "
          "TIMESTAMPDIFF(DAY,'2020-01-01','2020-01-03')",
          rows="2020\t2020-01-01 00:00:00\t2")
    query("SELECT CURRENT_DATE=CURDATE(), CURRENT_TIMESTAMP IS NOT NULL, LOCALTIME IS NOT NULL, "
          "LOCALTIMESTAMP IS NOT NULL, CURRENT_USER IS NOT NULL, CURRENT_ROLE IS NOT NULL",
          rows="1\t1\t1\t1\t1\t1")
    query("SET @@session.query_timeout=60; SELECT @@query_timeout, @@session.query_timeout",
          rows="60\t60")
    print("shared_nothing: datetime functions, session values, and system variables checks passed")
    tablet_rows = query(f"SHOW TABLET FROM {native}").splitlines()
    if len(tablet_rows) != 1:
        raise AssertionError(f"Expected one replica for {native}, got {tablet_rows}")
    tablet_id, replica_id = (int(value) for value in tablet_rows[0].split("\t")[:2])
    for modifier in (f"TABLET ({tablet_id})", f"TABLETS {tablet_id}", f"REPLICA ({replica_id})"):
        query(f"SELECT o.id,o.v FROM {native} {modifier} AS o ORDER BY ALL", rows=sorted_rows)
    query(f"SELECT o.id,o.v FROM {native} SAMPLE('percent' = '10') AS o ORDER BY ALL")
    query(f"SELECT o.id,o.v FROM {native} SAMPLE('percent' = '100') AS o ORDER BY ALL",
          error="invalid percent which should in (0, 100)")
    query("SELECT u.* FROM TABLE(UNNEST([1,2],[3,4])) AS u(x,y) ORDER BY 2",
          rows="1\t3\n2\t4")
    query("SELECT v.column_0,v.column_1 FROM (VALUES (2,'b'), (1,'a')) v ORDER BY ALL",
          rows="1\ta\n2\tb")
    query("SELECT v.id,v.label FROM (VALUES (2,'b'), (1,'a')) v(id,label) ORDER BY ALL",
          rows="1\ta\n2\tb")
    query(f"INSERT INTO BLACKHOLE() SELECT id,v FROM {native} WHERE v > 0")
    query(f"SELECT id,v FROM {native} ORDER BY ALL", rows=sorted_rows)
    partitioned = f"{prefix}.partitioned"
    query(f"CREATE TABLE {partitioned} (id INT NOT NULL, v INT) DUPLICATE KEY(id) "
          'PARTITION BY RANGE(id) (PARTITION p0 VALUES LESS THAN ("10"), '
          'PARTITION p1 VALUES LESS THAN ("20")) DISTRIBUTED BY HASH(id) BUCKETS 1 '
          'PROPERTIES ("replication_num"="1")')
    query(f"INSERT INTO {partitioned} VALUES (2,10),(12,20)")
    query(f"SELECT p.id,p.v FROM {partitioned} PARTITIONS ('p0') AS p ORDER BY ALL",
          rows="2\t10")
    query(f"SELECT p.id,p.v FROM {partitioned} PARTITIONS p0,p1 AS p ORDER BY ALL",
          rows="2\t10\n12\t20")
    query(f'ALTER TABLE {partitioned} ADD TEMPORARY PARTITION tp0 VALUES LESS THAN ("10")')
    query(f"INSERT INTO {partitioned} TEMPORARY PARTITION (tp0) VALUES (3,30)")
    query(f"SELECT p.id,p.v FROM {partitioned} TEMPORARY PARTITIONS (tp0) AS p ORDER BY ALL",
          rows="3\t30")
    query(f"SELECT o.id,o.v FROM {native} AS o BEFORE '2000-01-01 00:00:00' ORDER BY ALL",
          rows=sorted_rows)
    query(f"SELECT q.id FROM ASSERT_ROWS (SELECT id FROM {native} WHERE id=2) q", rows="2")
    query(f"SELECT q.id FROM ASSERT_ROWS (SELECT id FROM {native}) q",
          error="Expected LE 1")
    if args.broker_csv:
        object_key = f"{prefix}.csv"
        docker("exec", "-i", container, "curl", "-fsS", "--aws-sigv4", "aws:amz:us-east-1:s3",
               "--user", "linesqltest:linesqltestonly", "-T", "-",
               f"http://127.0.0.1:8333/linesql/{object_key}",
               input_text="id,raw_amount\n4, |42|\n")
        query(f"""
            USE {prefix};
            LOAD LABEL {prefix}.broker_csv
            (DATA INFILE ('s3://linesql/{object_key}') INTO TABLE partitioned
              PARTITIONS ('p0') COLUMNS TERMINATED BY ',' FORMAT AS CSV
              (skip_header=1 trim_space=true enclose='|') (id,raw_amount)
              SET (v=CAST(raw_amount AS INT)) WHERE id>0)
            WITH BROKER (
              "aws.s3.endpoint"="http://127.0.0.1:8333",
              "aws.s3.region"="us-east-1",
              "aws.s3.enable_path_style_access"="true",
              "aws.s3.use_instance_profile"="false",
              "aws.s3.use_aws_sdk_default_behavior"="false",
              "aws.s3.access_key"="linesqltest",
              "aws.s3.secret_key"="linesqltestonly"
            )
        """)
        for _ in range(60):
            load = query(f"SHOW LOAD FROM {prefix} WHERE LABEL='broker_csv'")
            state = load.split("\t")[2] if load else None
            if state == "FINISHED":
                break
            if state == "CANCELLED":
                raise AssertionError(load)
            sleep(1)
        else:
            raise AssertionError(f"Broker load did not finish: {load}")
        query(f"SELECT id,v FROM {partitioned} PARTITION p0 WHERE id=4", rows="4\t42")
        read_key = f"{prefix}/dt=20261218/region=cn/files.csv"
        docker("exec", "-i", container, "curl", "-fsS", "--aws-sigv4", "aws:amz:us-east-1:s3",
               "--user", "linesqltest:linesqltestonly", "-T", "-",
               f"http://127.0.0.1:8333/linesql/{quote(read_key)}", input_text="4,42\n")
        file_properties = f"""
              "path"="s3://linesql/{read_key}", "format"="csv", "csv.column_separator"=",",
              "schema"="id INT, v INT", "aws.s3.endpoint"="http://127.0.0.1:8333",
              "aws.s3.region"="us-east-1", "aws.s3.enable_path_style_access"="true",
              "aws.s3.use_instance_profile"="false", "aws.s3.use_aws_sdk_default_behavior"="false",
              "aws.s3.access_key"="linesqltest", "aws.s3.secret_key"="linesqltestonly"
            """
        query(f"SELECT id,v FROM FILES({file_properties}) f WHERE v>0", rows="4\t42")
        query(f"SELECT * FROM FILES({file_properties}, 'columns_from_path'='dt,region') ORDER BY 4",
              rows="4\t42\t20261218\tcn")
        query(f"SELECT f.id,f.v FROM FILES({file_properties}) AS f WHERE f.v>0", error="cannot be resolved")
        query(f"SELECT PATH,SIZE,IS_DIR,MODIFICATION_TIME IS NOT NULL "
              f"FROM FILES({file_properties}, 'list_files_only'='true') ORDER BY 2",
              rows=f"s3://linesql/{read_key}\t5\t0\t1")
        query(f"DESC FILES({file_properties})", error="'schema' is not supported in DESC FILES")
        query(f"INSERT INTO FILES('path'='s3://linesql/{prefix}/unload-invalid/', "
              f"'format'='parquet', 'schema'='id INT') SELECT id FROM {native}",
              error="'schema' is not supported in INSERT INTO FILES")
        for mode in ("SYNC", "ASYNC"):
            export_path = f"{prefix}/export-{mode.lower()}/"
            query(f'''EXPORT TABLE {native} (v,id) TO "s3://linesql/{export_path}" WITH {mode} MODE
                PROPERTIES ("column_separator"=",") WITH BROKER (
                    "aws.s3.endpoint"="http://127.0.0.1:8333", "aws.s3.region"="us-east-1",
                    "aws.s3.enable_path_style_access"="true", "aws.s3.use_instance_profile"="false",
                    "aws.s3.use_aws_sdk_default_behavior"="false", "aws.s3.access_key"="linesqltest",
                    "aws.s3.secret_key"="linesqltestonly")
            ''')
            for _ in range(60):
                export = query(f"SHOW EXPORT IN {prefix} ORDER BY JobId DESC LIMIT 1").split("\t")
                if export[2] == "FINISHED":
                    break
                if export[2] == "CANCELLED":
                    raise AssertionError(export)
                sleep(1)
            else:
                raise AssertionError(f"Export did not finish: {export}")
            query(f"CANCEL EXPORT IN {prefix} WHERE QUERYID='{export[1]}'",
                  error="already finished or cancelled")
            s3_request = ("exec", container, "curl", "-fsS", "--aws-sigv4", "aws:amz:us-east-1:s3",
                          "--user", "linesqltest:linesqltestonly")
            listing = docker(*s3_request, f"http://127.0.0.1:8333/linesql?list-type=2&prefix={export_path}")
            keys = [node.text for node in ElementTree.fromstring(listing.stdout).findall("{*}Contents/{*}Key")]
            exported_rows = sorted(row for key in keys
                                   for row in docker(*s3_request, f"http://127.0.0.1:8333/linesql/{quote(key)}")
                                   .stdout.splitlines())
            if exported_rows != ["1,2", "2,1", "3,1"]:
                raise AssertionError(f"Expected exported columns v,id in {mode} mode, got {exported_rows}")
        print("shared_nothing: EXPORT SYNC/ASYNC wrote CSV with requested column order")

        print("shared_nothing: Broker Load CSV options, partition mapping, and FILES queries passed")

    print("shared_nothing: named partitions, BEFORE, and ASSERT_ROWS checks passed")

    print("shared_nothing: scan modifiers, normalized UNNEST, inline VALUES, and BLACKHOLE checks passed")

    iceberg = prefix + "_iceberg"
    paimon = prefix + "_paimon"
    iceberg_warehouse = f"/tmp/{iceberg}"
    docker("exec", container, "mkdir", "-p", iceberg_warehouse)
    query(f'CREATE EXTERNAL CATALOG {iceberg} PROPERTIES ("type"="iceberg", '
          f'"iceberg.catalog.type"="hadoop", "iceberg.catalog.warehouse"="file://{iceberg_warehouse}")')
    query(f"CREATE DATABASE {iceberg}.db")
    query(f"CREATE TABLE {iceberg}.db.t (id INT,v INT)")
    query(f"INSERT INTO {iceberg}.db.t VALUES (1,2)")
    sleep(3)  # Leave a whole-second timestamp strictly between the snapshots.
    query(f"INSERT INTO {iceberg}.db.t VALUES (2,3)")

    partition_spec = f"{iceberg}.db.partition_spec"
    query(f"CREATE TABLE {partition_spec} (id INT, ts DATETIME)")
    query(f"ALTER TABLE {partition_spec} ADD PARTITION COLUMN day(ts), bucket(id,4)")
    definition = query(f"SHOW CREATE TABLE {partition_spec}")
    if "day(`ts`)" not in definition or "bucket(`id`, 4)" not in definition:
        raise AssertionError(f"Expected both Iceberg partition transforms, got {definition}")
    query(f"ALTER TABLE {partition_spec} REPLACE PARTITION COLUMN day(ts) WITH month(ts)",
          error="No viable statement")
    query(f"ALTER TABLE {partition_spec} DROP PARTITION COLUMN bucket(id,4)")
    definition = query(f"SHOW CREATE TABLE {partition_spec}")
    if "day(`ts`)" not in definition or "bucket(`id`, 4)" in definition:
        raise AssertionError(f"Iceberg partition transform was not dropped: {definition}")
    print("Iceberg partition evolution: ADD and DROP verified, REPLACE rejected on 4.1.4")

    iceberg_nested = f"{iceberg}.db.nested"
    query(f"CREATE TABLE {iceberg_nested} (id INT, fx STRUCT<c2 ARRAY<STRUCT<v1 INT>>>)")
    query(f"ALTER TABLE {iceberg_nested} MODIFY COLUMN fx ADD FIELD c2.[*].v2 STRING AFTER v1",
          error="Add field only support olap table")
    query(f"ALTER TABLE {iceberg_nested} MODIFY COLUMN fx DROP FIELD c2.[*].v1",
          error="Drop field only support olap table")
    paimon_warehouse = f"file:///tmp/{paimon}"
    fixture = Path(__file__).with_name("LineSqlPaimonFixture.java")
    docker("cp", str(fixture), f"{container}:/tmp/{fixture.name}")
    docker("exec", container, "java", "-cp", "/data/deploy/starrocks/fe/lib/*",
           f"/tmp/{fixture.name}", paimon_warehouse)
    query(f'CREATE EXTERNAL CATALOG {paimon} PROPERTIES ("type"="paimon", '
          f'"paimon.catalog.type"="filesystem", "paimon.catalog.warehouse"="{paimon_warehouse}")')

    for catalog, timestamp_column in ((iceberg, "committed_at"), (paimon, "commit_time")):
        table = f"{catalog}.db.t"
        snapshots = query(
            f"SELECT snapshot_id,{timestamp_column} FROM {catalog}.db.`t$snapshots` "
            f"ORDER BY {timestamp_column}"
        ).splitlines()
        (snapshot, first), (_, second) = (line.split("\t") for line in snapshots)
        first_time, second_time = map(datetime.fromisoformat, (first, second))
        midpoint = (first_time + (second_time - first_time) / 2).replace(microsecond=0)
        if not first_time < midpoint < second_time:
            raise AssertionError(f"No whole-second timestamp between {first} and {second}")
        for period in [f"VERSION AS OF {snapshot}", f"TIMESTAMP AS OF '{midpoint}'",
                       f"SYSTEM_TIME AS OF '{midpoint}'"]:
            query(f"SELECT id,v FROM {table} FOR {period} ORDER BY ALL", rows="1\t2")
        query(f"SELECT id,v FROM {table} FOR SYSTEM_TIME AS OF {nonexistent_time}",
              error="Invalid temporal version")
        for period in ignored_periods:
            query(f"SELECT id,v FROM {table} FOR {period} ORDER BY ALL", rows="1\t2\n2\t3")
        print(f"{catalog}: snapshot selection and ignored ranges verified")
    print("StarRocks 4.1.4 ORDER BY ALL and temporal query checks passed")


if __name__ == "__main__":
    main()
