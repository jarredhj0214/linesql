![LineSQL — SQL parsing and column lineage for nine dialects](docs/assets/banner.svg)

[**Run the example**](#run-the-example) · [**Java API**](#java-api) · [**Dialect coverage**](#dialect-coverage) · [**Output reference**](#output-reference) · [**Contributing**](#contributing)

LineSQL is a Java library and CLI for tracing SQL dependencies without executing queries. Use it to inspect a syntax tree, map source columns to outputs, or find the filters and joins that decide which rows reach a report.

## Can a column change a report without appearing in it?

Yes. Change which payments have `state = 'OK'` and a different set of orders can enter the report. The report contains only an order ID and a net amount. Neither output gets its value from `payments.state`.

![Solid arrows connect order fields to report values. Dashed arrows connect payment state and net amount to filters, and order keys to the join.](docs/assets/lineage.svg)

This Spark SQL example has two CTEs, an unnamed calculation, and a wildcard. The CTE column list names the calculation `net` by position. LineSQL follows it through `SELECT *` to the two physical columns behind `revenue`.

```sql
WITH priced (oid, net) AS (
  SELECT id, gross - discount FROM demo.orders
), kept AS (
  SELECT * FROM priced WHERE net > 0
)
INSERT OVERWRITE TABLE demo.report
SELECT k.oid, k.net AS revenue
FROM kept k JOIN demo.payments p ON k.oid = p.order_id
WHERE p.state = 'OK';
```

## Run the example

With Java 8 or later, save the [SQL above](docs/examples/report.sql) as `report.sql` and run these commands in the same directory. No Spark installation or database credentials are needed.

```bash
base=https://repo.maven.apache.org/maven2/io/github/jarredhj0214
curl -fLO "$base/linesql-cli/2.0.1/linesql-cli-2.0.1.jar"
java -jar linesql-cli-2.0.1.jar --dialect SPARK < report.sql
```

The CLI prints a JSON array with one result per statement. Here are the relevant fields from the [complete output](docs/examples/report.json), with the `demo` schema omitted for readability.

| Field | Target or clause | Source columns |
| --- | --- | --- |
| `columnLineage` | `report.oid` | `orders.id` |
| `columnLineage` | `report.revenue` | `orders.gross`, `orders.discount` |
| `columnUsages` | `WHERE` | `orders.gross`, `orders.discount`, **`payments.state`** |
| `columnUsages` | `JOIN_ON` | `orders.id`, `payments.order_id` |

**Try a change.** Replace subtraction with addition and compare the JSON. In 2.0.1, this example produces identical results from LineSQL. The same columns feed the same outputs, and the outer expression is still `k.net`. To check whether amounts or row membership changed, compare the inner expressions or run a data test.

## Java API

[![Build](https://github.com/jarredhj0214/linesql/actions/workflows/maven.yml/badge.svg)](https://github.com/jarredhj0214/linesql/actions/workflows/maven.yml)
[![Maven Central](https://img.shields.io/maven-central/v/io.github.jarredhj0214/linesql-all.svg?label=Maven%20Central)](https://central.sonatype.com/artifact/io.github.jarredhj0214/linesql-all)
[![Java 8+](https://img.shields.io/badge/Java-8%2B-blue.svg)](pom.xml)
[![License](https://img.shields.io/github/license/jarredhj0214/linesql.svg)](LICENSE)

Add all nine dialects with one Maven dependency. For a smaller classpath, use `linesql-core` plus the specific modules you need, such as `linesql-dialect-spark`, at the same version.

```xml
<dependency>
    <groupId>io.github.jarredhj0214</groupId>
    <artifactId>linesql-all</artifactId>
    <version>2.0.1</version>
</dependency>
```

For a single result, call `LineSql.parse(sql, SqlDialect.SPARK)`. For syntax checks or repeated analysis, keep the parsed tree.

![LineSql.parseSyntax returns a ParsedSql tree. LineSql.analyze combines the tree with a ParseContext to produce a LineageResult.](docs/assets/architecture.svg)

### Reuse a syntax tree

When two tables are joined, an unqualified column can be difficult to resolve from SQL alone. Here the catalog tells LineSQL that only `tags` contains `code`. The query is parsed once.

```java
import io.github.linesql.core.LineSql;
import io.github.linesql.core.model.*;
import java.util.Arrays;
import java.util.LinkedHashSet;

public class Trace {
    public static void main(String[] args) {
        String sql = "SELECT code FROM demo.orders o "
                   + "JOIN demo.tags t ON o.id = t.order_id";
        ParsedSql tree = LineSql.parseSyntax(sql, SqlDialect.SPARK);
        if (!tree.isSuccess()) {
            tree.getDiagnostics().forEach(d -> System.err.println(d.getMessage()));
            return;
        }

        LineageResult baseline = LineSql.analyze(tree);
        ParseContext catalog = new ParseContext();
        catalog.getTableColumns().put("demo.orders",
            new LinkedHashSet<>(Arrays.asList("id", "gross", "discount")));
        catalog.getTableColumns().put("demo.tags",
            new LinkedHashSet<>(Arrays.asList("order_id", "code")));

        LineageResult enriched = LineSql.analyze(tree, catalog);
        System.out.println(baseline.getColumnLineage().size()); // 0
        ColumnRef source = enriched.getColumnLineage().get(0).getSources().get(0);
        System.out.println(source.getTable().getName() + "." + source.getName()); // tags.code
    }
}
```

Provide **complete** column lists keyed by lowercase table names, including the schema and catalog when applicable. Omit unknown tables. A partial list can make a column appear unique when it actually exists in both tables.

### Choose an entry point

| Task | API |
| --- | --- |
| Check syntax in a known dialect | `LineSql.parseSyntax(sql, dialect)` |
| Resolve lineage with catalog metadata | `LineSql.analyze(tree, context)` |
| Parse and analyze in one call | `LineSql.parse(sql, dialect)` |
| Infer the dialect and analyze | `LineSql.parse(sql)` |
| Carry temporary views across statements | `LineSql.parseScript(script, dialect)` |
| Inspect a script before analysis | `LineSql.parseScriptSyntax(script, dialect)`, then `LineSql.analyzeScript(trees, context)` |

Keep statements in execution order. Share a context within one session and create a fresh context for unrelated sessions. The Spark parser returns an ANTLR parse tree. Treat that tree as read-only.

## Dialect coverage

Each dialect has its own grammar and analysis rules. The examples below illustrate the scope of the regression suite. Follow the [scenario guide](docs/supported-scenarios.md) for individual cases and the [grammar matrix](docs/grammar-coverage-matrix.md) for gaps.

| Dialect | Selected scenarios |
| --- | --- |
| Spark | CTEs, positional writes, correlated projections, windows |
| StarRocks | Temporary partitions, `FILES`, load mappings, table model clauses |
| Hive | Multi-insert, lateral views, partition writes |
| Flink | Temporal joins, window TVFs, pattern measures |
| MySQL | CTEs, DML, directional `JOIN USING` keys |
| PostgreSQL | `ON CONFLICT`, `RETURNING`, lateral joins, aggregate filters |
| Oracle | Recursive factoring, `JSON_TABLE`, `MATCH_RECOGNIZE` |
| SQL Server | Temporal reads, `OUTPUT`, `OPENJSON`, pivot and unpivot |
| OceanBase | MySQL and Oracle compatibility modes |

Prefer an explicit dialect when the engine is known. Automatic detection uses syntax clues and defaults to Spark for dialect-neutral SQL. Check the selected dialect and detection reason before trusting a result.

## Output reference

| Field | What to inspect |
| --- | --- |
| `version` | JSON model version, independent of the library release |
| `dialect`, `dialectConfidence`, `dialectDetectionReason` | Which parser ran and how it was selected |
| `statementType` | Statement category such as `SELECT` or `INSERT` |
| `inputTables`, `outputTables` | Physical inputs and affected tables |
| `columnLineage` | Target, physical sources and projection expression |
| `sourceStatus` | Per-column source resolution, available in Java and in JSON with `--source-status` |
| `unresolvedColumns` | Outputs with known names and unresolved sources omitted from the legacy edge list, available in Java and in JSON with `--source-status` |
| `columnUsages` | Roles such as `WHERE`, `JOIN_ON`, `GROUP_BY` and `ORDER_BY` |
| `referencedColumns`, `outputColumns` | Referenced and projected columns |
| `diagnostics` | Errors, warnings and reported gaps |

The CLI and the standard Jackson bean serializer keep the existing JSON fields by default. Use `linesql --source-status ...` for the extended CLI output, or use `getSourceStatus()` and `getUnresolvedColumns()` from Java.

### Where static analysis stops

- **Unknown schemas.** A wildcard can expand over a known CTE projection. For an unknown physical table, it may remain a wildcard.
- **Missing sources.** Spark, StarRocks, Hive, Flink, and MySQL projection analysis reports `SOURCE_FREE` for expressions without source columns, `UNRESOLVED` when no source could be resolved, and `PARTIAL` when some sources were resolved. Fully resolved projections report `RESOLVED`. Other analysis paths can return `UNKNOWN`. Inspect both output lists to distinguish an unresolved output from an empty source list that is expected.
- **Runtime behavior.** Dynamic SQL, procedural code and complex nested queries can yield partial results. LineSQL does not validate runtime types, evaluate predicates or compute row counts.

## Build from source

```bash
git clone https://github.com/jarredhj0214/linesql.git
cd linesql
./scripts/mvn-jdk11 clean test
./scripts/mvn-jdk11 -q -pl linesql-cli -am package
```

Build with JDK 11. The runtime target is Java 8. The [architecture guide](docs/design/architecture.md) describes the design. Start with [LineSql](linesql-core/src/main/java/io/github/linesql/core/LineSql.java) for the facade and [SparkLineageVisitor](linesql-dialect-spark/src/main/java/io/github/linesql/dialect/spark/SparkLineageVisitor.java) for a dialect implementation.

| Module | Responsibility |
| --- | --- |
| `linesql-core` | API, models, parser SPI, statement splitting, detection and diagnostics |
| `linesql-dialect-*` | Dialect-specific grammar and lineage analysis |
| `linesql-all` | Aggregate dependency for all bundled parsers |
| `linesql-cli` | Command-line interface and JSON serialization |

## Contributing

Found a missing edge or an unexpected parser choice? [Open an issue](https://github.com/jarredhj0214/linesql/issues/new) with an anonymized SQL sample, engine version, expected sources and targets, and the actual result. Include only the schema metadata needed to reproduce it.

For a regression test, add the SQL under `linesql-dialect-*/src/test/resources/sql/<dialect>/cases/`, update the adjacent `manifest.json` in the dialect directory, and document the scenario. See the [contributor guide](CONTRIBUTING.md), [development notes](docs/development.md) and [case corpus](docs/benchmark.md).

## License

[Apache License 2.0](LICENSE) · [Third-party notices](THIRD_PARTY_NOTICES.md) · [License policy](docs/legal/license-policy.md) · [Release notes](docs/releases/2.0.1.md)
