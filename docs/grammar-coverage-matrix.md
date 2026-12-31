# Grammar Coverage Matrix

This document defines the grammar-driven development plan for LineSQL.

LineSQL should not grow only by patching one production SQL case at a time. SQL cases are compatibility assets and regression tests. The implementation roadmap is driven by dialect grammar domains first, then validated by SQL cases.

## Development Rule

For every dialect capability, keep these artifacts aligned:

| Artifact | Role |
| --- | --- |
| ANTLR grammar | Defines the syntax surface LineSQL accepts. |
| Lineage visitor | Maps grammar nodes to table lineage, column lineage, and column usages. |
| SQL case file | Captures a real or representative SQL shape. |
| Manifest entry | Records expected behavior and compatibility contract. |
| Supported scenarios doc | Explains the user-visible capability. |

The preferred implementation order is:

1. Extend or verify the dialect grammar rule.
2. Add or update visitor behavior for the grammar node.
3. Add focused SQL cases under the dialect test resources.
4. Update the manifest expected lineage.
5. Update user-facing support documentation.

## Status Legend

| Status | Meaning |
| --- | --- |
| `COVERED` | Grammar, visitor behavior, and SQL cases exist for common lineage needs. |
| `PARTIAL` | Some common shapes are supported, but grammar or lineage behavior is incomplete. |
| `GRAMMAR_ONLY` | Syntax is recognized, but lineage behavior is limited or missing. |
| `PLANNED` | Targeted for implementation, not yet covered. |
| `N/A` | Not expected for the dialect or not relevant to lineage. |

## Lineage Dimensions

Each grammar domain should be evaluated across these lineage outputs:

| Dimension | Meaning |
| --- | --- |
| Table lineage | Source tables and target or affected tables. |
| Column lineage | Source-to-target column mappings for projections, inserts, CTAS, views, updates, and merge actions. |
| Column usage | Clause-level columns used in `WHERE`, `JOIN`, `GROUP_BY`, `HAVING`, `ORDER_BY`, and DML predicates. |
| Degradation | Partial result and diagnostics when syntax or lineage is incomplete. |

In automatic mode, an ambiguous read can retain an individual output column when each accepted parser reports a unique output name and agrees on the complete source set. The result keeps the unknown dialect and the ambiguity error. For a shared multi-object `DROP TABLE` or `DROP VIEW`, agreeing parsers preserve all named targets in the static result.

## Grammar Domains

These domains are the shared planning vocabulary across dialects.

| Domain | Representative grammar rules | Expected lineage behavior |
| --- | --- | --- |
| Statement dispatch | `statement`, statement alternatives | Detect statement type and route to the correct visitor path. |
| Query core | `query`, `queryTerm`, `queryPrimary`, `querySpecification` | Resolve SELECT inputs and projection lineage. |
| CTE | `WITH`, named query rules | Propagate table and column lineage through CTE references. |
| Relation | `relation`, `relationPrimary`, table name, alias, derived query | Track visible tables, aliases, derived relations, and scopes. |
| Join | join relation and join criteria rules | Track join source tables and join predicate column usages. |
| Set operation | `UNION`, `INTERSECT`, `EXCEPT` | Merge branch table lineage and column lineage by projection position. |
| Expression | column reference, dereference, function, arithmetic, cast, case | Extract source columns from expressions and build dependency edges. |
| Predicate subquery | `IN`, `EXISTS`, scalar subquery | Track both outer predicate columns and subquery source columns. |
| Aggregation | aggregate functions, `GROUP BY`, `HAVING` | Map aggregate inputs and group/having column usages. |
| Window | window function, over clause | Map function arguments and partition/order column usages. |
| Insert | `INSERT`, target columns, query/values | Track target tables and target-column mappings. |
| Update | `UPDATE`, assignments, optional source relations | Track affected table, assignment lineage, and predicate usages. |
| Delete | `DELETE`, optional source relations | Track affected table and predicate usages. |
| Merge | `MERGE`, source, matched/not-matched actions | Track target/source tables, merge predicates, update assignments, and insert values. |
| Create table | `CREATE TABLE` without query | Track the created table without pretending column lineage exists. |
| CTAS | `CREATE TABLE AS SELECT` | Track target table and output column lineage. |
| Create view | `CREATE VIEW AS SELECT` | Track target view and output column lineage. |
| Schema and routine DDL | `CREATE/DROP SCHEMA`, `USE`, `CREATE/DROP FUNCTION`, triggers/events | Classify known non-table statements without inventing table or column lineage. |
| Control statements | Session, transaction, resource, admin, account, and dynamic execution wrappers | Preserve that a statement was recognized while avoiding unsupported lineage guesses. |
| DDL affected table | `ALTER`, `DROP`, `TRUNCATE`, `RENAME`, comments, table maintenance | Track affected tables without pretending query lineage exists. |
| Dialect extensions | Engine-specific syntax | Preserve dialect-specific anchors and lineage where relevant. |

## Current Dialect Grammar Sources

| Dialect | Grammar source | Notes |
| --- | --- | --- |
| Spark | `linesql-dialect-spark/src/main/antlr4/io/github/linesql/dialect/spark/antlr/SqlBaseParser.g4` | Broad Spark grammar baseline. |
| MySQL | `linesql-dialect-mysql/src/main/antlr4/io/github/linesql/dialect/mysql/antlr/MySqlParser.g4` | Lightweight lineage grammar for common MySQL platform SQL. |
| Hive | `linesql-dialect-hive/src/main/antlr4/io/github/linesql/dialect/hive/antlr/HiveParser.g4` | Lightweight lineage grammar with Hive DDL extensions. |
| Flink | `linesql-dialect-flink/src/main/antlr4/io/github/linesql/dialect/flink/antlr/FlinkParser.g4` | Lightweight lineage grammar with Flink connector DDL, model DDL signatures, SQL Client utility statements, temporal joins, window table-valued functions, MATCH_RECOGNIZE, DESCRIBE variants, and Hive-compatible DDL extensions. |
| StarRocks | `linesql-dialect-starrocks/src/main/antlr4/io/github/linesql/dialect/starrocks/antlr/StarRocksParser.g4` | Lightweight lineage grammar with StarRocks table model, load/unload, task, metadata, resource, warehouse, and lifecycle syntax. |
| Oracle | `linesql-dialect-oracle/src/main/antlr4/io/github/linesql/dialect/oracle/antlr/OracleParser.g4` | Lightweight lineage grammar with Oracle query, DML, schema object, synonym reference, and materialized-view refresh/build anchors. |
| SQL Server | `linesql-dialect-sqlserver/src/main/antlr4/io/github/linesql/dialect/sqlserver/antlr/SqlServerParser.g4` | Lightweight lineage grammar with SQL Server query, temporal-table reads, JSON/XML output suffixes, DML, APPLY/table-valued functions, OPENJSON WITH schema, full-text table search, table hints, DML OUTPUT, synonym, trigger, and online index option anchors. |
| PostgreSQL | `linesql-dialect-postgresql/src/main/antlr4/io/github/linesql/dialect/postgresql/antlr/PostgreSqlParser.g4` | Dedicated lightweight lineage grammar for common PostgreSQL query, DML, materialized-view lifecycle, and maintenance syntax. |
| OceanBase | `linesql-dialect-oceanbase/src/main/java/io/github/linesql/dialect/oceanbase/OceanBaseDialectParser.java` | Compatibility-mode parser that delegates to MySQL or Oracle lineage domains, including Oracle-style DBLink, synonym, flashback, and materialized-view patterns. |

## Dialect Variant Policy

LineSQL keeps one public dialect when syntax differences are mostly connector options, feature flags, or version-gated extensions. It introduces a separate dialect or dialect profile only when grammar routing, identifier rules, statement forms, or lineage semantics materially differ.

| Topic | Decision | Reason |
| --- | --- | --- |
| Flink SQL vs Flink CDC SQL | Keep `FLINK` as the dialect and model CDC as Flink connector/table options. | CDC source connectors are expressed through Flink SQL DDL and `WITH` connector options; lineage should treat them as Flink table definitions plus connector metadata. |
| Flink CDC pipeline YAML | Out of SQL parser scope for now. | It is a declarative integration format, not SQL grammar. It can become a separate parser family later if required. |
| Spark versions | Keep one `SPARK` dialect with a documented version baseline and future version profiles. | Most lineage-critical grammar domains are stable enough to share visitor logic; version differences should be handled as feature gates before splitting modules. |
| OceanBase | Track as OceanBase with two compatibility modes: MySQL mode and Oracle mode. | The grammar surface follows different compatibility families, so reuse should come from MySQL/Oracle lineage domains with OceanBase-specific extensions. |
| PostgreSQL | Keep PostgreSQL as an independent dialect. | PostgreSQL has distinct DML forms, `RETURNING`, CTE semantics, conflict handling, and modern `MERGE` behavior that should not be hidden under generic SQL. |

## Dialect Matrix

### Spark

| Domain | Grammar status | Table lineage | Column lineage | Column usage | Priority |
| --- | --- | --- | --- | --- | --- |
| Statement dispatch | COVERED | COVERED | PARTIAL | PARTIAL | P0 |
| Query core | COVERED | COVERED | COVERED | COVERED | P0 |
| CTE | COVERED | COVERED | COVERED | PARTIAL | P0 |
| Relation and aliases | COVERED | COVERED | COVERED | COVERED | P0 |
| Join | COVERED | COVERED | COVERED | COVERED | P0 |
| Set operation | COVERED | COVERED | COVERED | COVERED | P1 |
| Expression | COVERED | COVERED | COVERED | PARTIAL | P0 |
| Predicate subquery | PARTIAL | COVERED | PARTIAL | COVERED | P0 |
| Aggregation | COVERED | COVERED | COVERED | COVERED | P1 |
| Window | COVERED | COVERED | COVERED | COVERED | P1 |
| Insert | COVERED | COVERED | COVERED | PARTIAL | P0 |
| Update | PARTIAL | COVERED | PARTIAL | PARTIAL | P1 |
| Delete | PARTIAL | COVERED | N/A | PARTIAL | P1 |
| Merge | PARTIAL | COVERED | PARTIAL | PARTIAL | P1 |
| Create table | PARTIAL | COVERED | PARTIAL | COVERED | P1 |
| CTAS | COVERED | COVERED | COVERED | PARTIAL | P0 |
| Create view | COVERED | COVERED | COVERED | PARTIAL | P0 |
| Schema and routine DDL | PARTIAL | COVERED | N/A | N/A | P1 |
| Control statements | PARTIAL | COVERED | N/A | COVERED | P1 |
| DDL affected table | PARTIAL | COVERED | N/A | N/A | P2 |
| Spark extensions | PARTIAL | PARTIAL | PARTIAL | PARTIAL | P1 |

Spark pipe `SET` resolves replacement expressions in order and preserves original values when a column is qualified by its existing table alias. Spark inline `VALUES` maps explicit INSERT targets by position when every row matches the target width. A row with a different width leaves the destination positions unresolved. The parser records `QUALIFY` window dependencies through direct expressions and projection aliases.

Spark can bind a single physical-table wildcard to explicit CTE and derived-table column aliases when `ParseContext` supplies the complete schema in column order as a `LinkedHashSet`.

If a wildcard has unknown width within an explicitly renamed CTE or derived table, Spark preserves the positions before it. Referencing an alias at or after the wildcard returns `COLUMN_LINEAGE_PARTIAL`. A constant in the resolved prefix remains a source-free output.

Ordered schemas also let Spark expand set-operation wildcards and bind branch and INSERT outputs by position. For a scalar INSERT projection without a target column list, Spark uses the ordered target schema only when the projection width matches. A width mismatch retains the observed sources and reports partial lineage. When a branch has an unknown-width wildcard, Spark retains proven edges and reports partial lineage where positions are uncertain. If multiple derived inputs use the same qualifier, Spark resolves uniquely named columns and keeps duplicate names unresolved.

Spark `ORDER BY` positions follow a wildcard over a single derived relation or a uniquely qualified derived relation in a join. Binding uses the known output positions, including repeated output names and explicit CTE column aliases. The wildcard width and visible relation must both be verified before resolving the sort position.

Spark expands a qualified derived wildcard such as `d.*` when the derived projection is a single unchanged physical wildcard and the context supplies the source columns in schema order.

Spark `NATURAL JOIN` resolves equality-key usage and merged key lineage for flat two-input joins when both column sets are known. Unqualified wildcards over two derived inputs with known output positions place shared keys first in left input order, then the remaining columns from each side. The four natural join types and case-sensitive intersection of output names were checked on Spark 3.3.2. [Spark JOIN syntax](https://archive.apache.org/dist/spark/docs/3.3.2/sql-ref-syntax-qry-select-join.html)

Spark expands unqualified `SELECT *` after a standalone `PIVOT` when a derived input has explicit output positions or a physical input has an ordered schema. Grouping columns retain input order. Generated columns follow pivot-value order and then aggregate order, using a value name alone for a single aggregate. The pivot key is recorded as a grouping usage. An unknown input width leaves the wildcard incomplete. [Spark PIVOT clause](https://spark.apache.org/docs/3.5.6/sql-ref-syntax-qry-select-pivot.html)

For a bare column in a mixed join, Spark uses complete physical schemas and known derived projections to find the sole owner. Resolved, source-free, partial, and unresolved states carry through that lookup. When projections are identified but every source is unresolved, Spark reports `COLUMN_LINEAGE_PARTIAL`. Supported statement forms with no extracted projection information can report `COLUMN_LINEAGE_NOT_IMPLEMENTED`.

Spark carries `* EXCEPT (...)` exclusions through CTEs, derived tables, passthrough wildcards, and temporary view statements in the same script. Nested names such as `address.zip` are distinct from a quoted column name that contains a dot. An explicit projection or a replacement view can reintroduce a removed name.

Spark resolves projected columns and wildcards against the left output of semi and anti joins. Join predicate usages retain sources from both sides. [Spark JOIN reference](https://spark.apache.org/docs/3.5.6/sql-ref-syntax-qry-select-join.html)

Spark analyzes recursive UNION ALL outputs by position and resolves correlated scalar projections. Literal SQL stored in a STRING session variable can be expanded by EXECUTE IMMEDIATE.

Spark resolves default generator output names for LATERAL VIEW with STACK and with direct ARRAY or MAP input to EXPLODE and POSEXPLODE. INLINE and INLINE_OUTER over an array of named structs preserve field order and combine each field's sources across array elements. Explicit aliases retain the field positions, including source-free fields. Spark also traces each field in a struct wildcard after `LATERAL VIEW EXPLODE` over a `COLLECT_LIST(STRUCT(...))` or `COLLECT_SET(STRUCT(...))` result, including when the collection is forwarded through a CTE. A qualified reference stays unresolved when the generator's layout is unknown. [Spark table-valued functions](https://spark.apache.org/docs/4.1.0/sql-ref-syntax-qry-select-tvf.html)

Spark keeps the field order of `INLINE` and `INLINE_OUTER` over a literal array of named structs or a `TRANSFORM` lambda that returns a named struct. A field can depend on the input array, captured columns, or a source-free value. When a named input struct has known field sources, a lambda field reference uses only the matching field. Exact projection aliases and INSERT targets preserve that order when the full output width and target order are known. Scalar columns before or after a generator keep their write positions.

CACHE TABLE for an existing relation reports the affected table. CACHE TABLE AS SELECT analyzes its query and retains diagnostic coverage for unresolved projection sources. [Spark CACHE TABLE reference](https://spark.apache.org/docs/4.1.4/sql-ref-syntax-aux-cache-cache-table.html)

### MySQL

[MySQL select-list positions](https://dev.mysql.com/doc/refman/8.0/en/select.html) accept a positive integer in parentheses or with unary plus in query ordering and grouping. Arithmetic expressions and unary minus remain expressions. Native MySQL 8.0.28 verified the ordering behavior, parenthesized grouping, and set ordering on synthetic data; OceanBase MySQL mode uses the same LineSQL parser.

[MySQL TABLE queries](https://dev.mysql.com/doc/refman/8.0/en/table.html) retain the physical inputs of CTEs and known temporary relations. A known derived output supplies column positions for a read or explicit INSERT target. Physical TABLE wildcards remain symbolic when visibility cannot be verified.

| Domain | Grammar status | Table lineage | Column lineage | Column usage | Priority |
| --- | --- | --- | --- | --- | --- |
| Statement dispatch | COVERED | COVERED | PARTIAL | PARTIAL | P0 |
| Query core | PARTIAL | COVERED | COVERED | COVERED | P0 |
| CTE | PARTIAL | COVERED | COVERED | COVERED | P1 |
| Relation and aliases | PARTIAL | COVERED | COVERED | COVERED | P0 |
| Join | PARTIAL | COVERED | COVERED | COVERED | P0 |
| Set operation | PARTIAL | COVERED | COVERED | COVERED | P1 |
| Expression | PARTIAL | COVERED | COVERED | COVERED | P0 |
| Predicate subquery | PARTIAL | COVERED | COVERED | COVERED | P0 |
| Aggregation | PARTIAL | COVERED | COVERED | COVERED | P1 |
| Window | PARTIAL | COVERED | COVERED | COVERED | P1 |
| Insert | PARTIAL | COVERED | COVERED | COVERED | P0 |
| Update | PARTIAL | COVERED | PARTIAL | PARTIAL | P0 |
| Delete | PARTIAL | COVERED | N/A | PARTIAL | P0 |
| Merge | N/A | N/A | N/A | N/A | N/A |
| Create table | PARTIAL | COVERED | PARTIAL | PARTIAL | P1 |
| CTAS | PARTIAL | COVERED | COVERED | COVERED | P1 |
| Create view | PARTIAL | COVERED | COVERED | COVERED | P1 |
| Schema and routine DDL | PARTIAL | COVERED | N/A | N/A | P1 |
| Control statements | PARTIAL | COVERED | N/A | N/A | P1 |
| DDL affected table | PARTIAL | COVERED | N/A | N/A | P2 |
| MySQL extensions | PARTIAL | COVERED | PARTIAL | PARTIAL | P0 |

MySQL routine cursor controls are accepted; `DECLARE CURSOR FOR SELECT` preserves embedded query lineage while `OPEN`, `FETCH`, and `CLOSE` remain control statements.

MySQL `VALUES ROW(...)` resolves default and explicit output names, scalar subqueries across rows, and sorting by output alias.

MySQL resolves recursive CTE column dependencies and preserves directional `JOIN USING` keys in queries and DML. Literal prepared queries and writes retain physical table and column dependencies in MySQL and OceanBase MySQL mode.

Automatic detection recognizes MySQL-compatible insert modifiers, scheduled events, explicit storage engines and key partitioning, top-level `DELETE ... LIMIT`, and `LOAD DATA ... INFILE`. Spark and Hive use `LOAD DATA ... INPATH`.

MySQL projection lineage distinguishes source-free expressions, unresolved outputs, and partial lineage. Standalone MySQL and OceanBase MySQL-mode reads retain unnamed projections under their expression-based output labels. Named CTE outputs and explicit INSERT target positions retain these states, including unnamed constants and scalar subqueries mapped to named write targets. Standalone wildcard results retain their aggregate output shape. A derived MySQL wildcard interleaved with other projections retains the known output names and positions when the wildcard scope is fully known and the resulting names are unique. Scalar subqueries preserve incomplete source status and any known physical sources in the enclosing projection. Complete physical schemas and known derived projections disambiguate bare names in joins when exactly one input owns the column. A join whose inputs are all explicitly projected derived relations can establish ownership directly from those projections. Duplicate names and incomplete input shapes keep the source unresolved.

MySQL and OceanBase MySQL mode can expand an aliased CTE or derived-table wildcard using ordered columns from a directly visible physical source. When the wildcard width is unknown, aliases before the wildcard keep their original sources and affected aliases stay unresolved. For a binary UNION, each wildcard can use the declared order of its derived projection or an ordered physical schema. Branch outputs are paired only after both widths are established and equal.

MySQL `HANDLER` binds a physical table under the declared handle for subsequent reads. Without an explicit alias, the handle uses the unqualified table name and keeps its original database through later `USE` statements. `CLOSE` ends the binding, and a later open can reuse the name.

### StarRocks

[StarRocks 4.0.2+ JOIN USING](https://docs.starrocks.io/docs/sql-reference/sql-statements/table_bucket_part_index/SELECT/SELECT_JOIN/#join-with-the-using-clause) orders unqualified wildcard output by merged keys followed by left and right non-key columns. LineSQL uses that order for binary inner and outer joins with known input layouts and keeps repeated non-key names in their positions. With ordered schemas, wildcard `EXCLUDE` and `EXCEPT` filter the expansion before alias, set, or write binding. An `EXCEPT` following a complete query remains a set operation. If the wildcard width is unknown, LineSQL retains symbolic sources and reports partial lineage for `EXCLUDE`. In positional writes and set operations, only the proven prefix is bound; later source evidence stays symbolic.

Spark and StarRocks regression coverage includes CTE aliases applied by output position, derived expressions resolved through an outer query, and constant projections with no source columns. Spark can bind a derived column name when the same unaliased direct attribute is projected repeatedly. Explicitly repeated labels and repeated struct field expressions remain ambiguous. When a wildcard has unknown width, lineage keeps the verified prefix and reports a partial result for outputs whose position depends on the wildcard.

StarRocks preserves projection positions through CTEs and derived tables, including constants and unnamed expressions. An unnamed expression in a standalone SELECT keeps the same expression-based label as the syntax output. A constant is source-free, and an aggregate keeps its value-column dependencies or unresolved status. Ordered physical schemas in `ParseContext` let supported wildcard projections keep repeated column names in their original positions. A wildcard of unknown width limits alias binding to the preceding positions and produces `COLUMN_LINEAGE_PARTIAL` when unresolved aliases are selected. Set queries keep the same position rules when one branch expands a known wildcard and the other projects unnamed expressions. In mixed joins, complete physical schemas and known derived projections resolve a bare column with a single owner and retain its source status.

Use the [StarRocks SQL Reference](https://docs.starrocks.io/docs/sql-reference/) as the inventory of user-facing syntax, and the [StarRocks 4.1.4 FE grammar](https://github.com/StarRocks/starrocks/blob/4.1.4/fe/fe-grammar/src/main/antlr/com/starrocks/grammar/StarRocks.g4) to check grammar alternatives and token boundaries. The live 4.1 documentation can describe features ahead of that tag. Record them separately until the minimum engine version is verified.

At `9e9004f`, all 669 StarRocks manifest cases were recognized with both an explicit dialect and automatic detection. The 60 cases that failed automatic detection at `81bf600` now match explicit StarRocks parsing in statement type and physical input and output tables. When multiple candidate dialects support the syntax, automatic mode may report ambiguity and retain the verified common lineage.

Track syntax acceptance, table and column lineage, and clause usage independently. Validate each new grammar alternative with a representative SQL example and its expected diagnostics and lineage. An upstream grammar alternative may still require engine-specific semantic validation.

| Official syntax | LineSQL coverage and remaining gap |
| --- | --- |
| [CAST](https://docs.starrocks.io/docs/sql-reference/sql-functions/cast/) | Tested chained `::` casts with scalar targets. The live reference documents this shorthand, which is absent from the pinned 4.1.4 grammar. |
| FE `CONVERT(expr, type)` and `FROM DUAL` | Tested conversion to an array type and table-free constant reads. |
| FE `sortItem` and the [ASOF JOIN example](https://docs.starrocks.io/docs/sql-reference/sql-statements/table_bucket_part_index/SELECT/SELECT_JOIN/#asof-join) | LineSQL resolves `ORDER BY ALL` from projection sources, honors `EXCLUDE` on known derived outputs, and retains symbolic wildcards without schemas. Positional `ORDER BY` counts explicit projections and known derived wildcard outputs after `EXCLUDE`. For ordinary `GROUP BY`, `ORDER BY`, and set-query `ORDER BY`, the position may be a positive integer wrapped in parentheses or unary signs, such as `(1)` or `+(1)`. An unresolved wildcard prevents positional resolution at that item and beyond. StarRocks 4.1.4 executed `ORDER BY ALL` for ordinary SELECT, but rejected it after UNION ALL and when mixed with other sort keys. |
| [StarRocks named ordering](https://docs.starrocks.io/docs/sql-reference/System_variable/#enable_strict_order_by) | With the default `enable_strict_order_by` setting, a repeated ordering alias stays unresolved when it identifies different output expressions. Explicit session or statement settings can enable the legacy first-match behavior. |
| [GROUP BY](https://docs.starrocks.io/docs/sql-reference/sql-statements/table_bucket_part_index/SELECT/SELECT_GROUP_BY/) positional grouping | Top-level `GROUP BY 1,2` tracks the corresponding projection sources, including expressions and known derived wildcard outputs. Numeric arguments of `ROLLUP`, `CUBE`, and `GROUPING SETS` remain literals. Verified both behaviors on the 4.1.4 engine. |
| FE parenthesized relation lists | Parses comma-separated relations inside a parenthesized FROM item and keeps separate physical inputs, join and filter references, and ordered known wildcard columns. Checked against the 4.1.4 grammar and lineage regressions. |
| FE table read modifiers | Parses `TABLET`, `TABLETS`, `REPLICA`, and `SAMPLE` on native reads. Scan modifiers leave source table, projected column, and predicate lineage intact. The 4.1.4 shared-nothing regression checks actual tablet and replica IDs, accepts 10% sampling, and rejects 100%. |
| FE sort positions through physical wildcards | Ordered physical schemas supply the offsets for `ORDER BY` through `*` and qualified `t.*`. The projection representation stays the same. An unresolved wildcard stops positional binding beyond its known prefix. |
| FE normalized table functions | Parses `TABLE(function(...))`, including a qualified function name and named argument syntax. Positional `UNNEST` outputs retain per-array dependencies. Explicit aliases define the wildcard expansion and sort positions. Constant arrays yield columns with no external dependencies. Repeated default names retain separate wildcard positions. A direct reference to a repeated name remains unresolved. Named argument labels do not become source columns. The 4.1.4 runtime regression verifies positional `TABLE(UNNEST(...))`. |
| [JSON_EACH](https://docs.starrocks.io/docs/sql-reference/sql-functions/json-functions/json-query-and-processing-functions/json_each/) | The default `key` and `value` outputs both trace to the JSON argument. Explicit aliases and qualified wildcard expansion retain their positions through a CTE. Constant JSON arguments yield source-free outputs. |
| FE inline `VALUES` | Parses multi-row `VALUES` in FROM with default `column_0`, `column_1`, … or explicit aliases. Constant rows introduce no physical inputs or source-column dependencies, including when joined to a native table. The 4.1.4 runtime regression checks both column naming forms. |
| FE `INSERT INTO BLACKHOLE()` | Keeps SELECT table sources, projected column dependencies, and filter usages without reporting a destination table. Verified execution on 4.1.4 shared-nothing. Auto detection recognizes `INSERT INTO BLACKHOLE()`. |
| FE named partition selectors and [temporary partitions](https://docs.starrocks.io/docs/table_design/data_distribution/Temporary_partition/) | Parses singular and plural selectors, quoted partition names, unparenthesized name lists, and temporary partitions. The 4.1.4 shared-nothing regression verifies the selected partition's actual rows. Lineage retains the underlying table and its columns. |
| FE read suffixes and `ASSERT_ROWS` | Parses `BEFORE '…'`, comma-separated table hints, and `ASSERT_ROWS (SELECT …)`. The 4.1.4 shared-nothing regression observed current rows for the tested native `BEFORE` read and a cardinality error when `ASSERT_ROWS` received more than one row. Table hint coverage here is verified by LineSQL regression. Auto detection recognizes the unquoted `FROM ASSERT_ROWS (SELECT …)` form. |
| FE `EXPLAIN` wrappers | Parses `EXPLAIN UPDATE`, `EXPLAIN DELETE`, `EXPLAIN SCHEDULER`, and `DESC`/`DESCRIBE` query shorthand. Records planned DML inputs, outputs, assignments, and predicate usages under `READ_METADATA`. The 4.1.4 runtime regression confirms plans are returned and the tested table stays unchanged. |
| FE joins and [Skew Join V2](https://docs.starrocks.io/docs/using_starrocks/skew_join_v2/) | Parses `JOIN [skew\|t.key(1,2)]` and the `CROSS` spelling without `JOIN`. Keeps both input tables and real projection and join-predicate dependencies. Both forms returned the expected rows in 4.1.4 shared-nothing. |
| Chained `JOIN USING` wildcards | Applies each join's key order to the known positions from the previous join. Preserves repeated non-key names through a CTE alias list. `EXCLUDE` filters the final expansion. With unknown input widths, ordinary binary USING joins between physical tables can still carry their merged keys into a positional prefix and leave the remaining wildcard partial. |
| [PIVOT](https://docs.starrocks.io/docs/sql-reference/sql-statements/table_bucket_part_index/SELECT/SELECT_PIVOT/) generated names | Matches the tested 4.1.4 analyzer: one aggregate uses the pivot value or alias alone, and multiple explicitly aliased aggregates use value first (for example, `first_s`). The reference example shows aggregate first. Added tuple value aliases and `COUNT(*)` lineage from the pivot key. Unaliased `COUNT(*)` and single-column aggregates use FE-style names for known input qualifiers, including `DISTINCT`. The engine regression selects those exact names as quoted identifiers. Complex unaliased arguments still need analyzer-style expression rendering. |
| FE `PIVOT` over joined relations | Parses `PIVOT` after an explicit join or a comma-separated FROM list. With complete ordered inputs, wildcard lineage through CTE aliases and INSERT targets places grouping columns before measures and omits pivot selectors and aggregate inputs. Unknown input widths leave positional aliases unresolved. Synthetic JOIN, CTE, and INSERT examples pass the pinned 4.1.4 grammar. |
| FE date expressions and [TIMESTAMPADD](https://docs.starrocks.io/docs/sql-reference/sql-functions/date-time-functions/timestampadd/) | Parses `EXTRACT(unit FROM value)`, `TIMESTAMPADD(unit, interval, value)`, and `TIMESTAMPDIFF(unit, start, end)`. Tracks input expressions and predicate columns without including the unit as a source. 4.1.4 regression checks actual results for all three forms. |
| FE session date/time and identity values | Bare `CURRENT_DATE`, `CURRENT_TIMESTAMP`, `LOCALTIMESTAMP`, and related values no longer look like physical columns. Qualified or quoted column names still resolve normally. Runtime regression checks date/time and identity examples with parentheses omitted. |
| [System variables](https://docs.starrocks.io/docs/sql-reference/System_variable/) | Parses unscoped and scoped `@@` reads and `SET @@session.…`. System variable references do not become source columns. The 4.1.4 regression verifies assignment and both read spellings within one session. |
| FE qualified function names | Parses schema-qualified scalar functions and calls in FROM, using arguments for static dependencies. The function namespace does not become an input table. Qualified functions do not inherit implicit positional mappings from built-in `UNNEST`. Verified with LineSQL regression; no UDF binaries were installed on the engine. |
| [Broker Load CSV options](https://docs.starrocks.io/docs/sql-reference/sql-statements/loading_unloading/BROKER_LOAD/) | Parses unquoted formats, consecutive CSV options such as `skip_header`, `trim_space`, and `enclose`, and named partition selectors. File-column mappings and filter usage retain their external source references. 4.1.4 shared-nothing loaded the CSV into its selected partition via a local SeaweedFS S3 test endpoint. |
| [FILES](https://docs.starrocks.io/docs/sql-reference/sql-functions/table-functions/files/) inferred columns | Qualified or single-relation unqualified references can resolve to symbolic `$filesN.column` even without a column alias list. Wildcards remain symbolic, including through CREATE PIPE. The 4.1.4 CSV fixture returned rows for unqualified references and rejected alias-qualified references even with an alias. LineSQL keeps qualified static lineage as a grammar-level result. An explicit `schema` string expands to an ordered inventory using the dialect type grammar, with `columns_from_path` appended. The 4.1.4 integration verifies actual file and path-derived columns. Unknown, malformed, or ambiguous schemas retain symbolic dependencies. `list_files_only=true` selects the fixed `PATH`, `SIZE`, `IS_DIR`, and `MODIFICATION_TIME` metadata schema even when a data schema is provided. LineSQL warns when `schema` appears in `DESC FILES` or an unload target, both rejected by the 4.1.4 analyzer. |
| [ALTER VIEW](https://docs.starrocks.io/docs/sql-reference/sql-statements/View/ALTER_VIEW/) and FE view options | Supports security and property changes without inventing input columns, and tracks lineage for `ADD/MODIFY DIALECT STARROCKS` query rewrites. Subsequent statements in a script pick up rewritten definitions, retain them after metadata-only alterations, and discard them after DROP VIEW. Accepts CREATE VIEW properties after SECURITY. The 4.1.4 analyzer rejects that CREATE form on native views, while the tested ALTER options and dialect rewrite execute. |
| [ALTER TABLE RENAME/SWAP](https://docs.starrocks.io/docs/sql-reference/sql-statements/table_bucket_part_index/ALTER_TABLE/) script state | Moves a known table schema to the new qualified name, rebinds self-references, and preserves CTAS upstream dependencies. SWAP exchanges known schemas and DROP TABLE removes the cached definition. The 4.1.4 regression checks real data after both rename and swap. |
| ALTER TABLE column lifecycle | Known script schemas reflect ordinary and parenthesized batch `ADD COLUMN`, `MODIFY COLUMN` position changes, `RENAME COLUMN`, and base-table `DROP COLUMN` in subsequent wildcard and order-position resolution. Reordering or renaming a CTAS output retains its upstream dependency. The shared-nothing 4.1.4 fixture checks the new physical order after the schema-change task finishes. The current reference documents `ADD COLUMN IF NOT EXISTS`, which parses statically and is rejected by 4.1.4. Asynchronous engine schema-change completion is separate from static script lineage. |
| [Iceberg partition evolution](https://docs.starrocks.io/docs/data_source/catalog/iceberg/DDL/#alter-table-to-evolve-partition-spec) | Parses `ADD`, `DROP`, and `REPLACE PARTITION COLUMN` and traces transform input columns as table-model usages. The 4.1.4 Hadoop Iceberg fixture verified ADD and DROP via SHOW CREATE TABLE, but rejected the currently documented REPLACE syntax. |
| [Nested schema evolution](https://docs.starrocks.io/docs/data_source/catalog/iceberg/DDL/#alter-table-to-add-or-drop-a-nested-field) | Parses `ADD FIELD` with `FIRST` or `AFTER`, and `DROP FIELD`, including array element paths. Records the owning physical column as a table-model usage. The 4.1.4 native OLAP fixture applied both changes; the tested Iceberg Hadoop table rejected both as OLAP-only despite the live reference describing Iceberg support. |
| [Generated columns](https://docs.starrocks.io/docs/sql-reference/sql-statements/generated_columns/) | Parses nullability before `AS` and keeps expression sources for subsequent reads after CREATE TABLE or ADD COLUMN. The runtime fixture checks generated values after inserting base data and after the background schema change finishes. |
| [CREATE TABLE LIKE](https://docs.starrocks.io/docs/sql-reference/sql-statements/table_bucket_part_index/CREATE_TABLE_LIKE/) script schema | Subsequent reads can expand the known source definition under the new physical table name, including generated expressions. A CTAS template supplies shape without transferring its data lineage to the empty clone. The 4.1.4 engine regression verifies an empty clone and its generated values after inserting new data. |
| [INSERT target positions](https://docs.starrocks.io/docs/sql-reference/sql-statements/loading_unloading/INSERT/) | With a complete projection width, explicit target lists map known wildcard expansions and `EXCLUDE` by output position in INSERT, CTAS, CREATE VIEW, and ALTER VIEW. Unknown-width wildcards prevent expanded remapping. The 4.1.4 fixture checks differently named destination columns, a constant between sourced outputs, and a label after the explicit column list or `BY NAME`. Labels before the column list also work with `VALUES` and `DEFAULT`. |
| [CREATE VIEW](https://docs.starrocks.io/docs/sql-reference/sql-statements/View/CREATE_VIEW/) comments and conditional creation | Recognizes view and column comments before security options. When a table, CTAS target, or view is already known from the script, `IF NOT EXISTS` preserves its definition for subsequent lineage. Statement-level lineage still describes the SQL as written. The 4.1.4 shared-nothing regression verifies unchanged rows and schema after guarded creates, then verifies actual replacement with `OR REPLACE`. |
| [EXPORT](https://docs.starrocks.io/docs/sql-reference/sql-statements/loading_unloading/unloading/EXPORT/) execution modes | Supports FE `WITH SYNC MODE` and `WITH ASYNC MODE`, plus `IN` on export job status and cancellation. Output lineage follows the requested column order. Job predicates refer to metadata. The 4.1.4 shared-nothing fixture downloads CSV from local S3 in both modes and checks the physical column order. It checks status lookups and the engine's rejection of cancellation for a finished job. |
| [Conditional INSERT](https://docs.starrocks.io/docs/loading/Load_to_Primary_Key_tables/) | `PROPERTIES ('merge_condition'='column')` records the destination comparison column and the resolved source dependencies of its incoming value. Ordinary assignment lineage stays available. The 4.1.4 native Primary Key fixture checks that a stale update leaves existing data intact and a newer update changes it. |
| [UPDATE](https://docs.starrocks.io/docs/sql-reference/sql-statements/table_bucket_part_index/UPDATE/) and DELETE with CTEs | Regression coverage connects the source CTE to its underlying physical columns, tracks the two sides of the filter, and maps the UPDATE assignment. The 4.1.4 native Primary Key fixture verifies changed and deleted rows after `UPDATE FROM` and `DELETE USING`. |
| FE `queryPeriod` and [Iceberg time travel](https://docs.starrocks.io/docs/data_source/catalog/iceberg/iceberg_timetravel/) | LineSQL parses the FE period forms and records the underlying table and columns. Engine execution varies by relation type and period form. See the [4.1.4 execution matrix](#starrocks-414-execution-matrix). |
| External-table refresh | Automatic mode recognizes REFRESH EXTERNAL TABLE and its partition-scoped form. Both explicit and automatic parsing report a READ_METADATA statement with the refreshed table as its input. Both spellings were checked against the 4.1.4 FE grammar. |
| [Iceberg table procedures](https://docs.starrocks.io/docs/data_source/catalog/iceberg/procedures/) | ALTER TABLE EXECUTE records the affected Iceberg table. WHERE predicate columns are associated with that table. Procedure arguments supply maintenance options. The tested spellings were checked against the 4.1.4 FE grammar. |
| [Column comments](https://docs.starrocks.io/docs/sql-reference/sql-statements/table_bucket_part_index/ALTER_TABLE/) | The comment-only MODIFY COLUMN form is recognized in automatic mode. It records the affected column as TABLE_MODEL usage and leaves the known column order intact. The form was checked against the 4.1.4 FE grammar. |

| Domain | Grammar status | Table lineage | Column lineage | Column usage | Priority |
| --- | --- | --- | --- | --- | --- |
| Statement dispatch | PARTIAL | COVERED | PARTIAL | PARTIAL | P0 |
| Query core | PARTIAL | COVERED | COVERED | COVERED | P0 |
| CTE | PARTIAL | COVERED | COVERED | PARTIAL | P1 |
| Relation and aliases | PARTIAL | COVERED | COVERED | COVERED | P0 |
| Join | PARTIAL | COVERED | COVERED | COVERED | P0 |
| Set operation | PARTIAL | COVERED | COVERED | COVERED | P1 |
| Expression | PARTIAL | COVERED | COVERED | PARTIAL | P0 |
| Predicate subquery | PARTIAL | COVERED | PARTIAL | COVERED | P0 |
| Aggregation | PARTIAL | COVERED | COVERED | COVERED | P1 |
| Window | PARTIAL | COVERED | COVERED | COVERED | P1 |
| Insert | PARTIAL | COVERED | COVERED | PARTIAL | P0 |
| Update | PARTIAL | COVERED | PARTIAL | COVERED | P0 |
| Delete | PARTIAL | COVERED | N/A | COVERED | P0 |
| Merge | PARTIAL | COVERED | COVERED | COVERED | P1 |
| Create table | PARTIAL | COVERED | N/A | N/A | P1 |
| CTAS | PARTIAL | COVERED | COVERED | PARTIAL | P1 |
| Create view | PARTIAL | COVERED | COVERED | PARTIAL | P1 |
| Schema and routine DDL | PARTIAL | COVERED | N/A | N/A | P1 |
| Control statements | PARTIAL | COVERED | N/A | N/A | P1 |
| DDL affected table | PARTIAL | COVERED | PARTIAL | PARTIAL | P1 |
| StarRocks extensions | PARTIAL | COVERED | PARTIAL | COVERED | P0 |

StarRocks tracks local `ORDER BY` in `ARRAY_AGG` and `GROUP_CONCAT`, and supports positional `UNNEST` outputs from multiple arrays.

StarRocks preserves configured catalog and schema through session switches, nested and recursive queries, and scalar projections. Prepared SELECT statements preserve the dependencies of their literal or direct query. Native temporary partition syntax identifies StarRocks for reads, writes and maintenance.

StarRocks resolves `UPDATE ... FROM` assignments and `UPDATE ... FROM` or `DELETE ... USING` predicates against the target and source scope. Complete schemas and explicit derived projections can establish unique ownership. Qualified operands can retain their source when another operand is unresolved. Fields removed by `* EXCLUDE (...)` remain excluded through derived scopes unless an explicit projection reintroduces them. In an asymmetric set operation, an unknown-width wildcard preserves proven left-hand sources with partial status. Ordered schemas allow the right-hand source to bind by position. Scalar subqueries preserve known sources and incomplete dependencies for both named and unnamed value expressions. A scalar literal remains source-free.

#### StarRocks 4.1.4 execution matrix

Verified with `starrocks/allin1-ubuntu:4.1.4` (`current_version() = 4.1.4-4a9848e`).
Iceberg Hadoop and Paimon filesystem tables each had two snapshots with distinguishable rows.
The historical timestamp was strictly between the commits. The range bounds were in 2000,
before either table had a snapshot. Native tables were populated and read in both cluster modes.
The shared-data fixture used one FE, one CN, and a SeaweedFS 4.58 S3-compatible default
storage volume.

| Relation tested | `VERSION AS OF` | `TIMESTAMP AS OF` / `SYSTEM_TIME AS OF` | `SYSTEM_TIME BETWEEN` / `FROM … TO` | `SYSTEM_TIME ALL` |
| --- | --- | --- | --- | --- |
| Shared-nothing native Duplicate Key and Primary Key | Rejected (`OLAP`) | Rejected (`OLAP`) | Rejected (`OLAP`) | Rejected (`OLAP`) |
| Shared-data native Duplicate Key and Primary Key | Rejected (`CLOUD_NATIVE`) | Rejected (`CLOUD_NATIVE`) | Rejected (`CLOUD_NATIVE`) | Rejected (`CLOUD_NATIVE`) |
| Ordinary view over a native table in either mode | Accepted, current view rows | Accepted, current view rows | Accepted, current view rows | Accepted, current view rows |
| Iceberg Hadoop catalog table | Read the first snapshot | Read the first snapshot | Returned current snapshot even with an out-of-history range | Returned current snapshot |
| Paimon filesystem catalog table | Read the first snapshot | Read the first snapshot | Returned current snapshot even with an out-of-history range | Returned current snapshot |

`SYSTEM_TIME AS OF` with a timestamp before the first snapshot failed on both lake tables.
A CTE over a native table also returned current rows with the tested `SYSTEM_TIME AS OF` clause.
For both native key models, the same statements failed with
`Unsupported table type for temporal clauses` in both modes. The error changed only in the
reported table type. Ordinary `ORDER BY ALL` produced the same rows in both modes.
The results are specific to these fixtures and do not cover other native key models or
external catalog types.

The 4.1.4 [AST builder](https://github.com/StarRocks/starrocks/blob/4.1.4/fe/fe-core/src/main/java/com/starrocks/sql/parser/AstBuilder.java)
forms a query period from the labeled `AS OF` endpoint and maps `SYSTEM_TIME` to the timestamp type.
LineSQL's grammar and lineage tests intentionally preserve source dependencies for FE grammar forms,
including statements that the engine rejects or executes without applying the period.

Run the engine regression against a disposable container because it creates local tables and catalogs:

```sh
docker run -d --name linesql-starrocks-414 starrocks/allin1-ubuntu:4.1.4
# Wait until FE is accepting queries and the BE is listed as alive.
python3 tools/starrocks-414/check_order_and_temporal.py linesql-starrocks-414
```

For shared-data, follow the [shared-data setup](https://docs.starrocks.io/docs/quick_start/shared-data/),
pin the FE and CN to 4.1.4, and configure a default storage volume. Pass the FE container
name (it must have the MySQL client) once a CN is alive:

```sh
python3 tools/starrocks-414/check_order_and_temporal.py linesql-414-shared-data --mode shared_data
```

The script checks the active FE mode and engine version. The shared-data run covers native
tables and their view. To include the optional Broker Load, FILES, and EXPORT integration, start SeaweedFS within
the disposable shared-nothing container with a bucket named `linesql`, S3 on loopback port
8333, and test credentials `linesqltest` / `linesqltestonly`, then pass `--broker-csv`.
The default shared-nothing run also covers scan modifiers, normalized
`UNNEST`, inline `VALUES`, `BLACKHOLE()` writes, PIVOT output names, conditional
writes, schema changes, and the Iceberg and Paimon fixtures.


### Hive

[Hive projection positions](https://hive.apache.org/docs/latest/user/configuration-properties/#hiveorderbypositionalias) follow the Hive 2.2 and later defaults. `ORDER BY` positions are enabled by default, and ordinary `GROUP BY` positions require an explicit setting. `SORT BY` numeric expressions stay literals, and an `ORDER BY` position with a select-list wildcard stays unbound. The Hive 2.3.9 analyzer verified these behaviors on synthetic statements.

| Domain | Grammar status | Table lineage | Column lineage | Column usage | Priority |
| --- | --- | --- | --- | --- | --- |
| Statement dispatch | PARTIAL | COVERED | PARTIAL | PARTIAL | P0 |
| Query core | PARTIAL | COVERED | COVERED | COVERED | P0 |
| CTE | PARTIAL | COVERED | COVERED | PARTIAL | P1 |
| Relation and aliases | PARTIAL | COVERED | COVERED | COVERED | P0 |
| Join | PARTIAL | COVERED | COVERED | COVERED | P0 |
| Set operation | PARTIAL | COVERED | COVERED | COVERED | P1 |
| Expression | PARTIAL | COVERED | COVERED | PARTIAL | P0 |
| Predicate subquery | PARTIAL | COVERED | PARTIAL | COVERED | P0 |
| Aggregation | PARTIAL | COVERED | COVERED | COVERED | P1 |
| Window | PARTIAL | COVERED | COVERED | COVERED | P1 |
| Insert | PARTIAL | COVERED | COVERED | PARTIAL | P0 |
| Update | PARTIAL | COVERED | PARTIAL | COVERED | P1 |
| Delete | PARTIAL | COVERED | N/A | COVERED | P1 |
| Merge | PARTIAL | COVERED | PARTIAL | COVERED | P2 |
| Create table | PARTIAL | COVERED | N/A | N/A | P1 |
| CTAS | PARTIAL | COVERED | COVERED | PARTIAL | P1 |
| Create view | PARTIAL | COVERED | COVERED | PARTIAL | P1 |
| Schema and routine DDL | PARTIAL | COVERED | N/A | N/A | P1 |
| Control statements | PARTIAL | COVERED | N/A | N/A | P1 |
| DDL affected table | PARTIAL | COVERED | N/A | N/A | P1 |
| Hive extensions | PARTIAL | COVERED | N/A | N/A | P1 |

Hive script coverage includes database lifecycle statements including `ALTER DATABASE ... SET LOCATION/DBPROPERTIES/OWNER`, `USE` schema switching, `SET` / `RESET`, `DFS`, table metadata reads such as `SHOW CREATE TABLE`, `SHOW TBLPROPERTIES`, `SHOW PARTITIONS`, `SHOW COLUMNS`, `SHOW TABLES`, and `SHOW VIEWS`, database metadata reads such as `SHOW DATABASES` and `SHOW CREATE DATABASE`, function metadata reads such as `SHOW FUNCTIONS`, lock metadata/control statements such as `SHOW LOCKS`, `LOCK TABLE`, and `UNLOCK TABLE`, authorization controls such as `GRANT`, `REVOKE`, `SHOW GRANT ON TABLE`, `CREATE ROLE`, `DROP ROLE`, and `SHOW ROLES`, resource controls such as `ADD` / `DELETE` / `LIST` for JAR, FILE, and ARCHIVE resources, UDF lifecycle controls such as `CREATE FUNCTION`, `DROP FUNCTION`, and `RELOAD FUNCTION`, regular/materialized view creation and drop, CREATE TABLE storage formats including `ROW FORMAT SERDE` and explicit `INPUTFORMAT` / `OUTPUTFORMAT`, nested `STRUCT`/`ARRAY`/`MAP`/`UNIONTYPE` definitions, primary/unique/check/foreign-key constraints, partition/bucket/sort/skew table models through `PARTITIONED BY`, `CLUSTERED BY`, `SORTED BY`, and `SKEWED BY`, `ALTER TABLE SET/UNSET TBLPROPERTIES`, `MSCK REPAIR TABLE`, `ANALYZE TABLE ... COMPUTE STATISTICS`, `DROP TABLE ... PURGE`, partition maintenance with `ADD` / `DROP` / `RENAME` / `SET LOCATION` / `TOUCH` / `CONCATENATE` / `COMPACT` / `EXCHANGE PARTITION`, guarded partition inserts, `INSERT OVERWRITE [LOCAL] DIRECTORY` export queries, FROM-first multi-insert with branch-specific column mappings, `LEFT SEMI JOIN` with base or derived right relations, `LATERAL VIEW` propagation for `explode`, `posexplode`, `inline`, chained UDTFs, and positional `stack` outputs, Hive `TABLESAMPLE` bucket/percentage/row/byte forms, analytic `ROWS`/`RANGE` window frames and referenced named-window inheritance, `DATE`/`TIMESTAMP` typed literals, array/Map subscripts, integer/bitwise operators, bang/keyword boolean negation, `IS TRUE/FALSE`, `RLIKE`/`REGEXP` and `<=>` predicates, and Hive query organization forms including `SORT BY`, `DISTRIBUTE BY`, `CLUSTER BY`, and `LIMIT offset, rows`.

Hive tracks inherited named-window references in projections and filter dependencies in `QUALIFY`.

Hive covers Iceberg time-travel queries and snapshot commands and preserves positional sources from TABLE(VALUES) and its lateral form.

Hive projection lineage distinguishes source-free expressions, unresolved outputs, and partial lineage. Explicit derived aliases and known-width CTE wildcards preserve these states in positional INSERT mappings. Scalar subqueries preserve incomplete source status and any known physical sources in the enclosing projection. Complete physical schemas and known derived projections disambiguate bare names in joins when exactly one input owns the column. Duplicate names and incomplete input shapes keep the source unresolved.

A named Hive output can follow a plain wildcard from a CTE or derived table with one physical source. A supplied schema can rule out a missing column. An omitted output or a wildcard with multiple possible sources remains unresolved.

### Flink

| Domain | Grammar status | Table lineage | Column lineage | Column usage | Priority |
| --- | --- | --- | --- | --- | --- |
| Statement dispatch | PARTIAL | COVERED | PARTIAL | PARTIAL | P0 |
| Query core | PARTIAL | COVERED | COVERED | COVERED | P0 |
| CTE | PARTIAL | COVERED | COVERED | PARTIAL | P1 |
| Relation and aliases | PARTIAL | COVERED | COVERED | COVERED | P0 |
| Join | PARTIAL | COVERED | COVERED | COVERED | P0 |
| Set operation | PARTIAL | COVERED | COVERED | COVERED | P1 |
| Expression | PARTIAL | COVERED | COVERED | PARTIAL | P0 |
| Predicate subquery | PARTIAL | COVERED | PARTIAL | COVERED | P0 |
| Aggregation | PARTIAL | COVERED | COVERED | COVERED | P1 |
| Window | PARTIAL | COVERED | COVERED | COVERED | P1 |
| Insert | PARTIAL | COVERED | COVERED | PARTIAL | P0 |
| Update | PARTIAL | COVERED | PARTIAL | COVERED | P1 |
| Delete | PARTIAL | COVERED | N/A | COVERED | P1 |
| Merge | PARTIAL | COVERED | PARTIAL | COVERED | P2 |
| Create table | PARTIAL | COVERED | N/A | N/A | P1 |
| CTAS | PARTIAL | COVERED | COVERED | COVERED | P1 |
| Create view | PARTIAL | COVERED | COVERED | COVERED | P1 |
| Schema and routine DDL | PARTIAL | COVERED | N/A | N/A | P1 |
| Control statements | PARTIAL | COVERED | N/A | N/A | P1 |
| DDL affected table | PARTIAL | COVERED | N/A | N/A | P1 |
| Flink extensions | PARTIAL | COVERED | COVERED | COVERED | P1 |

Flink window table functions trace generated time fields to descriptors and partition keys, including CTE and script-defined inputs. `UNNEST WITH ORDINALITY` distinguishes generated ordinality from input-derived values.

Flink parses additional materialized-table operations and traces merged JOIN USING keys through writes. Connector, statement-set, and native session-option syntax can identify Flink for shared `ON CONFLICT DO NOTHING`. Catalog and database switches qualify following physical relations and scope temporary views.

Script-declared Flink schemas retain column order through supported `ALTER TABLE` operations. CTAS column lists reorder query outputs by name. `TABLE` shorthand, known wildcard writes, named windows used by `QUALIFY`, and positional set ordering have executable cases.

Flink materialized table distribution changes retain key references, and dropping named constraints preserves the prior column layout.

Flink projection lineage distinguishes source-free expressions, unresolved outputs, and partial lineage. The same states propagate through derived aliases, known-width CTE wildcards, and explicit INSERT column lists. Scalar subqueries preserve incomplete source status and any known physical sources in the enclosing projection. Complete physical schemas and known CTE or derived outputs resolve bare names with a single visible owner. Duplicate names and incomplete input shapes keep the source unresolved.

With ordered source metadata, Flink binds explicit CTE column lists across a direct wildcard. A derived wildcard without a known width keeps subsequent aliases unresolved.

Flink Paimon-style `MERGE ... WHEN NOT MATCHED THEN INSERT VALUES` binds expressions to the exact target positions when ordered target metadata matches the value count. Missing, unordered, or mismatched metadata yields a symbolic target. Explicit target columns take precedence.

### Oracle

Oracle projection lineage distinguishes source-free expressions, unresolved columns, and partial sources. Known edges and the source status carry through named CTE outputs, scalar subqueries, set operations, and explicit INSERT projections. Complete physical schemas and derived inputs with provable output names resolve a bare column to its sole owner. Supply column names in their catalog spelling so Oracle can fold unquoted names and match quoted names exactly. OceanBase verifies the same ownership rules in both explicit compatibility modes.

OceanBase preserves those statuses and diagnostics through the Oracle and MySQL compatibility delegates.

Oracle and OceanBase Oracle mode resolve a positive integer `ORDER BY` key through explicit select-list positions, including an expression without an alias. A wildcard of unknown width blocks positions at and beyond that item. A numeric expression in an analytic window stays source-free.

| Domain | Grammar status | Table lineage | Column lineage | Column usage | Priority |
| --- | --- | --- | --- | --- | --- |
| Statement dispatch | PARTIAL | COVERED | PARTIAL | PARTIAL | P0 |
| Query core | PARTIAL | COVERED | COVERED | COVERED | P0 |
| CTE | PARTIAL | COVERED | COVERED | PARTIAL | P1 |
| Relation and aliases | PARTIAL | COVERED | COVERED | COVERED | P0 |
| Join | PARTIAL | COVERED | COVERED | COVERED | P0 |
| Set operation | PARTIAL | COVERED | COVERED | COVERED | P1 |
| Expression | PARTIAL | COVERED | COVERED | PARTIAL | P0 |
| Predicate subquery | PARTIAL | COVERED | PARTIAL | COVERED | P0 |
| Aggregation | PARTIAL | COVERED | COVERED | COVERED | P1 |
| Window | PARTIAL | COVERED | COVERED | COVERED | P1 |
| Insert | PARTIAL | COVERED | COVERED | PARTIAL | P0 |
| Update | PARTIAL | COVERED | PARTIAL | COVERED | P1 |
| Delete | PARTIAL | COVERED | N/A | COVERED | P1 |
| Merge | PARTIAL | COVERED | PARTIAL | COVERED | P1 |
| Create table | PARTIAL | COVERED | N/A | N/A | P1 |
| CTAS | PARTIAL | COVERED | COVERED | PARTIAL | P1 |
| Create view | PARTIAL | COVERED | COVERED | PARTIAL | P1 |
| Schema and routine DDL | PARTIAL | COVERED | N/A | N/A | P1 |
| Control statements | PARTIAL | COVERED | N/A | N/A | P1 |
| DDL affected table | PARTIAL | COVERED | N/A | N/A | P1 |
| Oracle extensions | PARTIAL | COVERED | PARTIAL | PARTIAL | P1 |

Oracle extensions currently include hierarchical queries, `DATE`/`TIMESTAMP` typed literals, flashback reads, `FLASHBACK TABLE` object recovery, DBLink table references, sequence pseudocolumns, TABLE(function), CROSS/OUTER APPLY table functions, JSON_TABLE/XMLTABLE relation sources, `ROLLUP`/`CUBE`/`GROUPING SETS`, `GROUPING_ID`, `DECODE`/`NVL2` expression dependencies, analytic window frames, analytic `IGNORE NULLS` / `RESPECT NULLS`, `KEEP (DENSE_RANK ... ORDER BY ...)`, ordered aggregates with `WITHIN GROUP`, `LISTAGG ON OVERFLOW`, and `PERCENTILE_CONT` analytic forms, `SELECT INTO` and `BULK COLLECT INTO` variable targets, MATCH_RECOGNIZE relation usage, MODEL clause usage, materialized-view lifecycle DDL, PIVOT/UNPIVOT, SAMPLE, partition table extensions, column/table maintenance DDL, transaction controls, user/role principal DDL, `FOR UPDATE NOWAIT/WAIT/SKIP LOCKED`, `LOCK TABLE ... IN ... MODE`, table object `GRANT`/`REVOKE`, package DDL, DBMS_STATS table metadata calls, and anonymous PL/SQL block envelopes with conservative static table-reference extraction.

Oracle `JSON_TABLE` and `XMLTABLE` trace generated columns to the input expressions. Qualified wildcards expand known document columns and preserve explicit write positions.

Oracle recursive SEARCH and CYCLE columns retain their key dependencies. Vector types, exact and approximate searches, serializers, HNSW and IVF indexes, and SQL/JSON aggregates are covered by corpus cases.

Automatic detection preserves Oracle package definitions and anonymous PL/SQL blocks with distinct procedural syntax. The Oracle splitter keeps statements inside a block together for static lineage extraction.

Automatic detection recognizes Oracle `BEQUEATH`, materialized-view `REFRESH FAST`, `REFRESH COMPLETE`, and `REFRESH FORCE`, and `DROP MATERIALIZED VIEW ... PRESERVE TABLE`. A shared `BUILD IMMEDIATE` or `BUILD DEFERRED` prefix requires an Oracle refresh method for this signature.

An unqualified destination in Oracle ALTER TABLE RENAME inherits the renamed table's schema. The regression also verifies this binding in OceanBase with Oracle compatibility explicitly selected.

### SQL Server

SQL Server projection lineage distinguishes source-free expressions, unresolved columns, and partial sources. Known edges and the source status carry through named CTE outputs, scalar subqueries, set operations, and explicit INSERT projections. Complete physical schemas and known derived projections resolve exact names in joins with a single owner. Case-only matches and case variants in competing inputs remain unresolved when the database identifier collation is unknown.

| Domain | Grammar status | Table lineage | Column lineage | Column usage | Priority |
| --- | --- | --- | --- | --- | --- |
| Statement dispatch | PARTIAL | COVERED | PARTIAL | PARTIAL | P0 |
| Query core | PARTIAL | COVERED | COVERED | COVERED | P0 |
| CTE | PARTIAL | COVERED | COVERED | PARTIAL | P1 |
| Relation and aliases | PARTIAL | COVERED | COVERED | COVERED | P0 |
| Join | PARTIAL | COVERED | COVERED | COVERED | P0 |
| Set operation | PARTIAL | COVERED | COVERED | COVERED | P1 |
| Expression | PARTIAL | COVERED | COVERED | PARTIAL | P0 |
| Predicate subquery | PARTIAL | COVERED | PARTIAL | COVERED | P0 |
| Aggregation | PARTIAL | COVERED | COVERED | COVERED | P1 |
| Window | PARTIAL | COVERED | COVERED | COVERED | P1 |
| Insert | PARTIAL | COVERED | COVERED | PARTIAL | P0 |
| Update | PARTIAL | COVERED | PARTIAL | COVERED | P0 |
| Delete | PARTIAL | COVERED | N/A | COVERED | P0 |
| Merge | PARTIAL | COVERED | PARTIAL | COVERED | P1 |
| Create table | PARTIAL | COVERED | N/A | N/A | P1 |
| CTAS | PARTIAL | COVERED | COVERED | PARTIAL | P1 |
| Create view | PARTIAL | COVERED | COVERED | PARTIAL | P1 |
| Schema and routine DDL | PARTIAL | COVERED | N/A | N/A | P1 |
| Control statements | PARTIAL | COVERED | N/A | N/A | P1 |
| DDL affected table | PARTIAL | COVERED | N/A | N/A | P1 |
| SQL Server extensions | PARTIAL | COVERED | PARTIAL | PARTIAL | P1 |

SQL Server relation coverage includes regular table references, derived tables, `VALUES` derived tables, `CROSS/OUTER APPLY`, `CROSS APPLY (VALUES ...)`, table-valued functions, XML `nodes()` APPLY, external query functions such as `OPENQUERY`/`OPENROWSET` with parseable embedded remote SQL lineage, local/global temporary tables, table variables, parameterized table hints, query `OPTION` hints, `TOP PERCENT WITH TIES`, and PIVOT/UNPIVOT source table preservation. T-SQL expression/control/DML/DDL coverage includes `ROLLUP`/`CUBE`/`GROUPING SETS`, `GROUPING_ID`, legacy `GROUP BY ... WITH ROLLUP`, `TRY_CAST`, `CONVERT`, `TRY_CONVERT`, `NEXT VALUE FOR` sequence expressions, datepart functions such as `DATEADD`/`DATEDIFF`/`DATEPART`, `COLLATE`, `IIF`, `CHOOSE`, ordered aggregates with `WITHIN GROUP`, scalar variable `DECLARE`, cursor lifecycle control with `DECLARE CURSOR FOR SELECT` query lineage, `SET` variable reads from scalar subqueries, session `SET` options, `SET TRANSACTION ISOLATION LEVEL`, `BULK INSERT`, sequence lifecycle control, principal lifecycle DDL, `CREATE VIEW WITH SCHEMABINDING`, `ALTER VIEW`, `UPDATE TOP`, alias-target `UPDATE ... FROM`, `DELETE TOP`, alias-target `DELETE ... OUTPUT ... FROM`, MERGE `WHEN MATCHED AND` predicates, matched `DELETE`, `MERGE WHEN NOT MATCHED BY SOURCE`, bare `OUTPUT` result lineage, `OUTPUT INTO` audit-column lineage including inserted/deleted expressions, `OUTPUT $action`, conservative static table-reference extraction from procedure/function bodies, transaction controls, procedure execution, `THROW`, `WAITFOR`, `KILL`, backup/restore utilities, DBCC metadata/control handling, SQL Server `sp_*` metadata procedures, trigger lifecycle DDL, synonym object references, table object grants/revokes, `DROP INDEX IF EXISTS`, partition-scoped `TRUNCATE TABLE`, identity columns, and computed columns.

SQL Server `OPENJSON` and `STRING_SPLIT` trace generated columns to input expressions. `TABLESAMPLE` preserves source aliases and join dependencies.

SQL Server preserves scalar-subquery scope and recursive CTE member dependencies. Native vector searches, generated embeddings and chunk columns, and DiskANN index inputs retain their physical sources.

Automatic detection preserves SQL Server `CREATE OR ALTER` routine bodies, the short `CREATE PROC` and `ALTER PROC` forms, and `ALTER FUNCTION ... RETURNS` bodies as batches. Internal semicolons stay inside the routine.

SQL Server binds CTE and derived-table aliases by position when a wildcard has an ordered, directly visible physical schema. An explicit expression before the wildcard keeps its position when later aliases are unresolved.

Automatic mode recognizes SQL Server SET IDENTITY_INSERT, FREETEXTTABLE and CONTAINSTABLE in relation positions, and an initial USE followed by DML with OUTPUT row images. A database selected by USE qualifies the subsequent statement's input and output tables.

### PostgreSQL

PostgreSQL projection lineage distinguishes source-free expressions, unresolved columns, and partial sources. Known edges and the source status carry through named CTE outputs, scalar subqueries, set operations, and explicit INSERT projections. Complete physical schemas and known derived projections resolve a bare column to its sole join input. PostgreSQL normalizes unquoted names and matches quoted names exactly.

| Domain | Grammar status | Table lineage | Column lineage | Column usage | Priority |
| --- | --- | --- | --- | --- | --- |
| Statement dispatch | PARTIAL | COVERED | PARTIAL | PARTIAL | P0 |
| Query core | PARTIAL | COVERED | COVERED | COVERED | P0 |
| CTE | PARTIAL | COVERED | COVERED | PARTIAL | P0 |
| Relation and aliases | PARTIAL | COVERED | COVERED | COVERED | P0 |
| Join | PARTIAL | COVERED | COVERED | COVERED | P0 |
| Set operation | PARTIAL | COVERED | COVERED | PARTIAL | P1 |
| Expression | PARTIAL | COVERED | COVERED | PARTIAL | P0 |
| Predicate subquery | PARTIAL | COVERED | PARTIAL | COVERED | P0 |
| Aggregation | PARTIAL | COVERED | COVERED | COVERED | P1 |
| Window | PARTIAL | COVERED | COVERED | COVERED | P1 |
| Insert | PARTIAL | COVERED | COVERED | PARTIAL | P0 |
| Update | PARTIAL | COVERED | PARTIAL | COVERED | P0 |
| Delete | PARTIAL | COVERED | N/A | COVERED | P0 |
| Merge | PARTIAL | COVERED | PARTIAL | COVERED | P1 |
| Create table | PARTIAL | COVERED | N/A | N/A | P1 |
| CTAS | PARTIAL | COVERED | COVERED | PARTIAL | P1 |
| Create view | PARTIAL | COVERED | COVERED | PARTIAL | P1 |
| Schema and routine DDL | PARTIAL | COVERED | N/A | N/A | P1 |
| Control statements | PARTIAL | COVERED | N/A | N/A | P1 |
| DDL affected table | PARTIAL | COVERED | N/A | N/A | P1 |
| PostgreSQL extensions | PARTIAL | COVERED | PARTIAL | PARTIAL | P0 |

Initial PostgreSQL extension focus:

- `INSERT ... ON CONFLICT ... DO UPDATE` covers target aliases, proposed-row dependencies in expressions, assignment subqueries and action predicates, and expression-index conflict targets.
- `INSERT ... OVERRIDING SYSTEM/USER VALUE`, `INSERT ... DEFAULT VALUES`, and `ON CONFLICT ON CONSTRAINT ... WHERE ...` are covered for PostgreSQL INSERT compatibility.
- `RETURNING` on `INSERT`, `UPDATE`, `DELETE`, and `MERGE` preserves direct and aliased result-column lineage, including relation-qualified wildcards. PostgreSQL 18 row references and `RETURNING WITH` aliases preserve pre-write values separately from assignments followed through a data-modifying CTE.
- `WITH` before top-level `INSERT`, `UPDATE`, `DELETE`, and `MERGE`; data-modifying CTE `RETURNING` propagation; baseline `WITH RECURSIVE` SELECT lineage; and `MATERIALIZED` / `NOT MATERIALIZED` CTE hints
- `UPDATE ... FROM` baseline assignment lineage is covered.
- `UPDATE ONLY`, `DELETE ... USING`, and `DELETE FROM ONLY ... USING`
- `CREATE EXTENSION`, `DROP EXTENSION`, table privilege `GRANT`/`REVOKE`, and role membership `GRANT role TO user` / `REVOKE role FROM user` statements are accepted for production-script compatibility.
- `CREATE TRIGGER ... ON table`, `DROP TRIGGER ... ON table`, and table-level trigger enable/disable controls record the affected table while treating trigger bodies/functions as external routine logic.
- PostgreSQL row-level security policy lifecycle is covered for `CREATE/ALTER/DROP POLICY`; table-level `ENABLE`, `DISABLE`, `FORCE`, and `NO FORCE ROW LEVEL SECURITY` controls record the affected table.
- `UNLOGGED` tables, `PARTITION BY`, `PARTITION OF`, `INHERITS`, and `ALTER TABLE ... ATTACH/DETACH PARTITION` parent-child relationships are covered for table-level DDL lineage.
- `ALTER TABLE` column, constraint, ownership, schema, and tablespace maintenance covers add/drop/rename column, foreign-key references, check predicate column usage, and affected-table tracking.
- `CREATE TABLE ... AS` baseline, `TEMPORARY` / `UNLOGGED` CTAS, and `WITH DATA` / `WITH NO DATA` population modifiers are covered.
- `CREATE VIEW`, `CREATE TEMPORARY VIEW`, and materialized views with `WITH DATA` / `WITH NO DATA` preserve query lineage.
- PostgreSQL cast operator `::`, `ILIKE`, and double-quoted identifiers are covered for baseline SELECT lineage.
- PostgreSQL typed `DATE`, `TIME`, `TIMESTAMP`, and `INTERVAL` literals are accepted without losing surrounding expression lineage.
- PostgreSQL result limiting covers `LIMIT ALL`, `OFFSET ... ROW/ROWS`, `FETCH FIRST/NEXT ... ROW/ROWS ONLY`, and `WITH TIES`, including pagination inside derived queries.
- PostgreSQL relation coverage includes `NATURAL`, `NATURAL INNER`, and `NATURAL LEFT/RIGHT/FULL [OUTER]` joins. When both inputs expose known column names, the parser records matching keys and follows the join direction for merged columns.
- PostgreSQL `EXPLAIN` preserves lineage for queries, DML, cursor queries, prepared execution, CTAS and materialized view definitions. `GENERIC_PLAN`, `MEMORY`, and `SERIALIZE` are recognized as PostgreSQL options.
- PostgreSQL `DISTINCT ON`, `ORDER BY ... NULLS FIRST/LAST`, aggregate `FILTER`, ordered-set aggregates with `WITHIN GROUP`, analytic window frames, JSON operators, and array subscripts are covered for baseline SELECT lineage.
- PostgreSQL NULL-safe comparison with `IS [NOT] DISTINCT FROM` preserves both operands in projection lineage and predicate/join usages.
- PostgreSQL native expressions include `ARRAY[...]`, `ROW(...)`, quantified comparisons against array constructors, `AT TIME ZONE`, and `COLLATE`, with operand dependencies preserved.
- PostgreSQL SQL/JSON predicates, variadic and query-backed constructors, and path operators preserve input expressions, check columns, and filter references.
- PostgreSQL keyword function forms include `EXTRACT`, `POSITION`, `SUBSTRING ... FROM ... FOR`, `TRIM ... FROM`, and `OVERLAY ... PLACING ... FROM ... FOR` with all semantic operands preserved.
- PostgreSQL `MERGE` covers inherited relations, `BY SOURCE` update/delete actions, `BY TARGET` insert actions, explicit and default insert values, and merge predicate usages.
- PostgreSQL cursor and prepared-statement controls are accepted; `DECLARE CURSOR FOR SELECT` and `PREPARE ... AS SELECT` preserve the embedded query lineage and `EXECUTE` follows a known prepared binding through deallocation. `CREATE TABLE ... AS EXECUTE` maps the prepared query to target columns by position. `FETCH`, `MOVE`, `CLOSE`, and `DEALLOCATE PREPARE` are classified as control statements. Standard `ALTER TABLE ... ALTER COLUMN` default/nullability/type changes are tracked as table-model maintenance.
- PostgreSQL session configuration inspection/control accepts `SET search_path`, `SHOW search_path`, `SHOW ALL`, `RESET search_path`, and `RESET ALL` without producing unsupported lineage guesses.
- PostgreSQL principal configuration controls accept `ALTER ROLE ... SET/RESET` and `ALTER USER ... SET` as non-lineage control statements.

PostgreSQL MERGE binds insert values positionally. When the target list is omitted and ordered target columns are available, a shorter VALUES list uses the leading target columns. Supported qualified row-star expressions expand using proven source positions. An unknown source width keeps a symbolic wildcard. RETURNING uses only proven destination positions.

PostgreSQL `VALUES` traces scalar subqueries across rows and resolves CTE aliases and set ordering. Type and domain DDL includes range types, enum renames, named domain constraints, and deferred validation.

PostgreSQL recursive CTE dependency ordering, positional grouping, SQL/XML, SQL/JSON aggregates, pgvector, and `OLD`/`NEW` in `RETURNING` are backed by table, column and clause assertions.

PostgreSQL uses ordered source metadata to bind named CTE and derived-table outputs across a direct physical wildcard. If an alias range crosses a wildcard of unknown width, the proven prefix keeps its sources and subsequent aliases are unresolved.

Automatic mode recognizes PostgreSQL partition attachment with a partition bound or `DEFAULT`, and detachment with optional `CONCURRENTLY` or `FINALIZE`. The result retains the parent and child relations reported by explicit PostgreSQL parsing.

### OceanBase

OceanBase should be tracked by compatibility mode rather than as a single flat grammar.

| Domain | Grammar status | Table lineage | Column lineage | Column usage | Priority |
| --- | --- | --- | --- | --- | --- |
| Statement dispatch | PARTIAL | COVERED | PARTIAL | PARTIAL | P0 |
| Query core | PARTIAL | COVERED | COVERED | COVERED | P0 |
| CTE | PLANNED | PLANNED | PLANNED | PLANNED | P1 |
| Relation and aliases | PARTIAL | COVERED | COVERED | COVERED | P0 |
| Join | PARTIAL | COVERED | COVERED | COVERED | P0 |
| Set operation | PARTIAL | COVERED | COVERED | N/A | P1 |
| Expression | PARTIAL | COVERED | COVERED | PARTIAL | P0 |
| Predicate subquery | PARTIAL | COVERED | PARTIAL | COVERED | P0 |
| Aggregation | PLANNED | PLANNED | PLANNED | PLANNED | P1 |
| Window | PLANNED | PLANNED | PLANNED | PLANNED | P2 |
| Insert | PARTIAL | COVERED | COVERED | COVERED | P0 |
| Update | PARTIAL | COVERED | PARTIAL | COVERED | P0 |
| Delete | PARTIAL | COVERED | N/A | COVERED | P0 |
| Merge | PARTIAL | COVERED | PARTIAL | COVERED | P1 |
| Create table | PARTIAL | COVERED | N/A | N/A | P1 |
| CTAS | PARTIAL | COVERED | COVERED | PARTIAL | P1 |
| Create view | PARTIAL | COVERED | COVERED | PARTIAL | P1 |
| Schema and routine DDL | PLANNED | PLANNED | N/A | N/A | P1 |
| Control statements | PARTIAL | COVERED | N/A | N/A | P1 |
| DDL affected table | PARTIAL | COVERED | N/A | N/A | P1 |
| OceanBase MySQL mode extensions | PARTIAL | COVERED | COVERED | COVERED | P0 |
| OceanBase Oracle mode extensions | PARTIAL | COVERED | COVERED | COVERED | P1 |

Current OceanBase focus:

- reuse MySQL grammar domains for OceanBase MySQL mode; SELECT, `IN`, quantified, CASE/EXISTS subquery predicates, JSON expressions, JSON predicate/mutation functions including `MEMBER OF`, `JSON_TABLE`, locking reads, flashback `AS OF SNAPSHOT`, SELECT INTO OUTFILE, LOAD DATA/XML option variants, transaction/savepoint and lock-table control, dynamic SQL and routine cursor controls, system-view SELECT, table/routine/server metadata reads, table maintenance reads, tablespace control, CTE, CTE-DML, aggregate/window projections, INSERT/REPLACE with `SET`, `VALUES ROW`, target partitions, and `ON DUPLICATE KEY UPDATE`, CTAS, generated/check/invisible table DDL, `CREATE TABLE LIKE`, `RENAME TABLE`, UPDATE JOIN, DML `WHERE EXISTS`, DELETE USING, multi-table DELETE, LOAD DATA, EXPLAIN FORMAT/BASIC/PARTITIONS/OUTLINE, `CREATE OUTLINE`, `CREATE FORMAT OUTLINE`, `DROP OUTLINE`, `READ_CONSISTENCY`/`QUERY_TIMEOUT`/optimizer hints, INTERSECT DISTINCT, MINUS DISTINCT, TRUNCATE, read-only database DDL, TABLEGROUP table options, CREATE/ALTER table constraint DDL, MySQL type/table/storage/index options, `ALTER TABLE` table options, HASH/KEY/RANGE/RANGE COLUMNS/LIST COLUMNS partition DDL, LOCAL/GLOBAL index DDL, `ALTER TABLE` index lifecycle, partition exchange, and partition maintenance DDL including rebuild/optimize/analyze/repair/coalesce/reorganize/remove, trigger/event/routine lifecycle DDL, and partition/subpartition DDL are covered by OceanBase cases; Oracle-mode table clauses include `PIVOT`, `UNPIVOT`, `SAMPLE`, `MATCH_RECOGNIZE`, and partition/subpartition table extensions
- reuse Oracle grammar domains for OceanBase Oracle mode; DUAL, CREATE TABLE, global/private temporary tables, partitioned CREATE TABLE/CTAS, ALTER TABLE partition maintenance, CREATE VIEW, `FORCE VIEW`, `NO FORCE VIEW`, view `WITH READ ONLY` / `WITH CHECK OPTION` including named constraints, `COMMENT ON TABLE/COLUMN`, table maintenance DDL, `DROP TABLE ... CASCADE CONSTRAINTS PURGE`, index lifecycle DDL including local and global partitioned indexes, trigger lifecycle DDL, package DDL and anonymous block envelopes with static table-reference extraction, CTAS, INSERT from derived subquery, INSERT ALL/FIRST, DML `RETURNING INTO`, `SELECT BULK COLLECT INTO`, UPDATE/DELETE WHERE EXISTS, UPDATE expression assignments, MERGE including matched `DELETE WHERE`, hierarchical START WITH / CONNECT BY including `NOCYCLE` and `CONNECT_BY_ROOT`, legacy outer join marker `(+)`, `ROWNUM`, `ROWID`, `ORA_ROWSCN`, `LEVEL`, ORDER SIBLINGS BY, ORDER BY `NULLS FIRST/LAST`, `ROLLUP`/`CUBE`/`GROUPING SETS`, `GROUPING_ID`, INTERSECT, MINUS, TRUNCATE with `DROP/REUSE STORAGE`, locking reads including `SKIP LOCKED`, `LOCK TABLE ... IN ... MODE`, `OFFSET` / `FETCH FIRST` variants, `DECODE`/`NVL2` expressions, window projections, analytic window frames, analytic `IGNORE NULLS` / `RESPECT NULLS`, `KEEP (DENSE_RANK ... ORDER BY ...)`, ordered aggregates with `WITHIN GROUP`, `LISTAGG ON OVERFLOW`, and `PERCENTILE_CONT` analytic forms, flashback `AS OF TIMESTAMP/SCN`, `FLASHBACK TABLE` object recovery, PIVOT/UNPIVOT source table lineage, PIVOT generated column lineage, multi-column PIVOT lineage, multi-value UNPIVOT lineage, SAMPLE table clauses, DBLink table references, sequence pseudocolumns, sequence DDL, synonym object references, and database-link DDL are covered by OceanBase cases
- add OceanBase-specific tenant, resource, tablegroup, proxy configuration, cluster server/zone control, system parameter control, major/minor freeze, archive/restore control, tenant/resource/tablegroup/parameter metadata reads, recyclebin, purge, flashback table/tenant, tenant rename, and compatibility-only divergence cases
- keep public output dialect explicit enough for downstream systems to distinguish MySQL-compatible OceanBase from native MySQL

## Near-Term Priorities

The next development batches should follow this order:

| Priority | Scope | Reason |
| --- | --- | --- |
| P0 | Query core, relation scope, join predicates, insert mappings, MySQL/StarRocks/SQL Server DML, PostgreSQL basic DML, OceanBase MySQL-mode baseline | These paths protect common catalog and governance use cases. |
| P1 | CTE propagation, predicate subqueries, merge actions, CTAS/view output columns, dialect DDL anchors, OceanBase Oracle-mode baseline | These make the parser useful for production scripts and warehouse jobs. |
| P2 | Richer DDL metadata, less common dialect extensions, and advanced generated-column expansion | Important, but less likely to break basic lineage adoption. |

## Acceptance Checklist

A grammar domain is not considered done until:

- The parser grammar accepts representative syntax for the dialect.
- The visitor returns table lineage for all common source and target relations.
- Column lineage is returned where target columns exist.
- Clause-level column usages are returned for predicates and grouping/sorting clauses.
- SQL cases cover direct table, alias, CTE, derived table, and subquery variants when applicable.
- Manifest assertions document the expected result.
- `docs/supported-scenarios.md` links the capability to case ids.
- `./scripts/mvn-jdk11 -B clean install` passes.

## Open Tracking Notes

- Spark has the broadest grammar baseline and is used to validate the full domain model, including named-window semantics and physical table-layout usages.
- The lightweight dialect grammars should be expanded by domain, not by isolated SQL examples.
- MySQL, StarRocks, and SQL Server DML should stay near the front of the queue because they are common in platform metadata services.
- Hive and Flink DDL extensions should remain table-lineage focused unless they expose real data flow.
- Flink temporal joins, window TVFs, and MATCH_RECOGNIZE now have case-backed lineage semantics; remaining Flink work should focus on advanced generated-column expansion and lower-frequency SQL Client variants.
- Oracle and SQL Server merge behavior should be strengthened after DML assignment lineage stabilizes.
