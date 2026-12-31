package io.github.linesql.dialect.spark;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.linesql.core.LineSql;
import io.github.linesql.core.model.ColumnLineage;
import io.github.linesql.core.model.ColumnSourceStatus;
import io.github.linesql.core.model.ColumnUsage;
import io.github.linesql.core.model.ColumnUsageType;
import io.github.linesql.core.model.LineageResult;
import io.github.linesql.core.model.ParseContext;
import io.github.linesql.core.model.ParseOptions;
import io.github.linesql.core.model.ParsedSql;
import io.github.linesql.core.model.SqlDialect;
import io.github.linesql.core.model.StatementType;
import io.github.linesql.core.model.TableRef;
import org.antlr.v4.runtime.CharStreams;
import org.antlr.v4.runtime.Token;
import org.antlr.v4.runtime.misc.Interval;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class SparkDialectParserTest {
    @Test
    public void preservesProjectionsAndOrderingInsideParenthesizedQueries() {
        String query = "SELECT o.amount AS revenue, 1 AS marker FROM demo.orders o ORDER BY o.amount";
        for (String sql : Arrays.asList("(" + query + ")", "((" + query + "))")) {
            LineageResult result = LineSql.parse(sql, SqlDialect.SPARK);
            assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
            assertEquals(Arrays.asList("revenue", "marker"), result.getColumnLineage().stream()
                    .map(column -> column.getTarget().getName()).collect(Collectors.toList()));
            ColumnLineage revenue = result.getColumnLineage().get(0);
            assertEquals(ColumnSourceStatus.RESOLVED, revenue.getSourceStatus());
            assertEquals(new TableRef(null, "demo", "orders"), revenue.getSources().get(0).getTable());
            assertEquals("amount", revenue.getSources().get(0).getName());
            assertEquals(ColumnSourceStatus.SOURCE_FREE, result.getColumnLineage().get(1).getSourceStatus());
            assertTrue(result.getColumnUsages().stream().anyMatch(usage -> usage.getType() == ColumnUsageType.ORDER_BY
                    && "amount".equals(usage.getColumn().getName())));
        }
    }

    @Test
    public void bindsUnnamedParenthesizedInsertProjectionsByPosition() {
        String sql = "INSERT INTO demo.summary (gross, marker) ((SELECT o.amount + o.fee, 7 FROM demo.orders o))";
        LineageResult result = LineSql.parse(sql, SqlDialect.SPARK);
        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        List<ColumnLineage> columns = result.getColumnLineage();
        assertEquals(Arrays.asList("gross", "marker"), columns.stream()
                .map(column -> column.getTarget().getName()).collect(Collectors.toList()));
        assertEquals(Arrays.asList("amount", "fee"), columns.get(0).getSources().stream()
                .map(column -> column.getName()).collect(Collectors.toList()));
        assertEquals(new TableRef(null, "demo", "summary"), columns.get(0).getTarget().getTable());
        assertEquals(ColumnSourceStatus.SOURCE_FREE, columns.get(1).getSourceStatus());
    }

    @Test
    public void mapsOrderByAliasesToTheirProjectionSources() {
        String sql = "SELECT o.amount + o.fee AS total, 1 AS marker FROM demo.orders o "
                + "ORDER BY total + 1, marker, o.status";
        LineageResult result = LineSql.parse(sql, SqlDialect.SPARK);
        assertEquals(new HashSet<>(Arrays.asList("amount", "fee", "status")),
                result.getColumnUsages().stream().filter(usage -> usage.getType() == ColumnUsageType.ORDER_BY)
                        .map(usage -> usage.getColumn().getName()).collect(Collectors.toSet()));
        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
    }

    @Test
    public void preservesQualifiedOrderByColumnsAndPartialAliasSources() {
        String sql = "SELECT o.amount + code AS total FROM demo.orders o JOIN demo.tags t ON o.id = t.order_id "
                + "ORDER BY total, t.label";
        LineageResult result = LineSql.parse(sql, SqlDialect.SPARK);
        assertEquals(new HashSet<>(Arrays.asList("orders.amount", "tags.label")),
                result.getColumnUsages().stream().filter(usage -> usage.getType() == ColumnUsageType.ORDER_BY)
                        .map(usage -> usage.getColumn().getTable().getName() + "." + usage.getColumn().getName())
                        .collect(Collectors.toSet()));
        assertTrue(result.getDiagnostics().stream().anyMatch(d -> "COLUMN_LINEAGE_PARTIAL".equals(d.getCode())));
    }

    @Test
    public void keepsExistingSortBindingWhenOutputNamesAreNotUniqueOrKnown() {
        for (String projection : Arrays.asList("o.amount AS score, o.score AS score", "o.*, o.amount AS score")) {
            LineageResult result = LineSql.parse("SELECT " + projection + " FROM demo.orders o ORDER BY score",
                    SqlDialect.SPARK);
            assertEquals(Collections.singleton("score"), result.getColumnUsages().stream()
                    .filter(usage -> usage.getType() == ColumnUsageType.ORDER_BY)
                    .map(usage -> usage.getColumn().getName()).collect(Collectors.toSet()));
        }
    }

    @Test
    public void mapsHavingAliasToItsAggregateSources() {
        String sql = "SELECT o.category, SUM(o.amount) AS total FROM demo.orders o "
                + "GROUP BY o.category HAVING total > 5";
        LineageResult result = LineSql.parse(sql, SqlDialect.SPARK);
        assertEquals(Collections.singleton("amount"), result.getColumnUsages().stream()
                .filter(usage -> usage.getType() == ColumnUsageType.HAVING)
                .map(usage -> usage.getColumn().getName()).collect(Collectors.toSet()));
        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
    }

    @Test
    public void keepsGroupedInputAndAggregateArgumentsAheadOfHavingAliasFallback() {
        String prefix = "SELECT o.category, SUM(o.amount) AS score FROM demo.orders o GROUP BY o.category";
        for (String clause : Arrays.asList(", o.score HAVING score > 5", " HAVING SUM(o.score) > 5")) {
            LineageResult result = LineSql.parse(prefix + clause, SqlDialect.SPARK);
            assertEquals(Collections.singleton("score"), result.getColumnUsages().stream()
                    .filter(usage -> usage.getType() == ColumnUsageType.HAVING)
                    .map(usage -> usage.getColumn().getName()).collect(Collectors.toSet()));
        }
    }

    @Test
    public void resolvesSparkGroupingAliasesWhenKnownInputsLackTheName() {
        ParseContext schemas = new ParseContext();
        schemas.getTableColumns().put("demo.orders", new LinkedHashSet<>(Arrays.asList("category", "amount")));
        String sql = "SELECT o.category AS segment, SUM(o.amount) AS total FROM demo.orders o GROUP BY segment";
        LineageResult result = LineSql.parse(sql, SqlDialect.SPARK, schemas);
        assertEquals(Collections.singleton("category"), result.getColumnUsages().stream()
                .filter(usage -> usage.getType() == ColumnUsageType.GROUP_BY)
                .map(usage -> usage.getColumn().getName()).collect(Collectors.toSet()));

        schemas.getTableColumns().get("demo.orders").add("segment");
        LineageResult input = LineSql.parse(sql, SqlDialect.SPARK, schemas);
        assertEquals(Collections.singleton("segment"), input.getColumnUsages().stream()
                .filter(usage -> usage.getType() == ColumnUsageType.GROUP_BY)
                .map(usage -> usage.getColumn().getName()).collect(Collectors.toSet()));
    }

    @Test
    public void respectsSparkGroupingAliasConfigurationForKnownSchemas() {
        ParseContext schemas = new ParseContext();
        schemas.getTableColumns().put("demo.orders", new LinkedHashSet<>(Arrays.asList("category", "amount")));
        String sql = "SELECT o.category AS segment FROM demo.orders o GROUP BY segment";
        String script = "SET spark.sql.groupByAliases=false; " + sql
                + "; RESET spark.sql.groupByAliases; " + sql;
        List<LineageResult> results = LineSql.parseScript(script, SqlDialect.SPARK, schemas);
        assertEquals(Arrays.asList(Collections.emptySet(), Collections.singleton("category")), results.stream()
                .filter(result -> result.getStatementType() == StatementType.SELECT)
                .map(result -> result.getColumnUsages().stream()
                        .filter(usage -> usage.getType() == ColumnUsageType.GROUP_BY)
                        .map(usage -> usage.getColumn().getName()).collect(Collectors.toSet()))
                .collect(Collectors.toList()));
    }

    @Test
    public void tracksGroupByPositionsAsPhysicalColumnUsages() {
        String sql = "SELECT o.category, o.channel, SUM(o.amount) AS total FROM demo.orders o GROUP BY (1), 2";
        LineageResult result = LineSql.parse(sql, SqlDialect.SPARK);
        assertEquals(new HashSet<>(Arrays.asList("category", "channel")), result.getColumnUsages().stream()
                .filter(usage -> usage.getType() == ColumnUsageType.GROUP_BY)
                .map(usage -> usage.getColumn().getName()).collect(Collectors.toSet()));
        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
    }

    @Test
    public void tracesGroupingSetPositionsToInputColumns() {
        String query = "SELECT o.category, SUM(o.amount) AS total FROM demo.orders o GROUP BY ";
        for (String form : Arrays.asList("ROLLUP(1)", "CUBE(1)", "GROUPING SETS ((1), ())",
                "1 WITH ROLLUP", "1 GROUPING SETS ((1), ())")) {
            LineageResult result = LineSql.parse(query + form, SqlDialect.SPARK);
            assertEquals(form, Collections.singleton("category"), result.getColumnUsages().stream()
                    .filter(usage -> usage.getType() == ColumnUsageType.GROUP_BY)
                    .map(usage -> usage.getColumn().getName()).collect(Collectors.toSet()));
        }

        LineageResult mixed = LineSql.parse("SELECT o.category, o.channel, SUM(o.amount) AS total "
                + "FROM demo.orders o GROUP BY GROUPING SETS (ROLLUP(1, o.channel), ())", SqlDialect.SPARK);
        assertEquals(new HashSet<>(Arrays.asList("category", "channel")), mixed.getColumnUsages().stream()
                .filter(usage -> usage.getType() == ColumnUsageType.GROUP_BY)
                .map(usage -> usage.getColumn().getName()).collect(Collectors.toSet()));
    }

    @Test
    public void respectsDisabledAndInvalidGroupingSetPositions() {
        String query = "SELECT o.category, SUM(o.amount) AS total FROM demo.orders o GROUP BY ";
        List<LineageResult> script = LineSql.parseScript("SET spark.sql.groupByOrdinal=false; "
                + query + "ROLLUP(1); RESET spark.sql.groupByOrdinal; "
                + query + "ROLLUP(1); " + query + "ROLLUP(2)", SqlDialect.SPARK);
        assertEquals(Arrays.asList(0L, 1L, 0L), script.stream()
                .filter(result -> result.getStatementType() == StatementType.SELECT)
                .map(result -> result.getColumnUsages().stream()
                        .filter(usage -> usage.getType() == ColumnUsageType.GROUP_BY).count())
                .collect(Collectors.toList()));
    }

    @Test
    public void keepsInvalidAndUnprovenGroupingPositionsUnbound() {
        for (String value : Arrays.asList("0", "2", "3", "1 + 0", "+1", "2147483648")) {
            String sql = "SELECT o.category, SUM(o.amount) AS total FROM demo.orders o GROUP BY " + value;
            assertFalse(value, LineSql.parse(sql, SqlDialect.SPARK).getColumnUsages().stream()
                    .anyMatch(usage -> usage.getType() == ColumnUsageType.GROUP_BY));
        }
    }

    @Test
    public void followsExplicitSparkGroupingOrdinalConfiguration() {
        String query = "SELECT SUM(o.amount) AS total FROM demo.orders o GROUP BY 1";
        String selectable = "SELECT o.category, SUM(o.amount) AS total FROM demo.orders o GROUP BY 1";
        String script = "SET spark.sql.groupByOrdinal=false; " + selectable + "; "
                + "SET spark.sql.groupByOrdinal; " + selectable + "; "
                + "RESET spark.sql.groupByOrdinal; " + selectable + "; " + query;
        for (List<LineageResult> results : Arrays.asList(LineSql.parseScript(script, SqlDialect.SPARK),
                LineSql.parseScript(script))) {
            List<LineageResult> selects = results.stream()
                    .filter(result -> result.getStatementType() == StatementType.SELECT).collect(Collectors.toList());
            assertEquals(4, selects.size());
            assertEquals(Arrays.asList(0L, 0L, 1L, 0L), selects.stream()
                    .map(result -> result.getColumnUsages().stream()
                            .filter(usage -> usage.getType() == ColumnUsageType.GROUP_BY).count())
                    .collect(Collectors.toList()));
        }
    }

    @Test
    public void resolvesOrderingPositionsInRegularAndSetQueries() {
        LineageResult selected = LineSql.parse("SELECT o.amount + o.fee AS gross, 1 AS marker "
                + "FROM demo.orders o ORDER BY (1), 2", SqlDialect.SPARK);
        assertEquals(new HashSet<>(Arrays.asList("amount", "fee")), selected.getColumnUsages().stream()
                .filter(usage -> usage.getType() == ColumnUsageType.ORDER_BY)
                .map(usage -> usage.getColumn().getName()).collect(Collectors.toSet()));

        String sets = "SELECT o.amount AS revenue FROM demo.orders o "
                + "UNION ALL SELECT r.refund FROM demo.returns r";
        for (String source : Arrays.asList(sets, "(" + sets + ")")) {
            LineageResult result = LineSql.parse(source + " ORDER BY 1", SqlDialect.SPARK);
            assertEquals(new HashSet<>(Arrays.asList("orders.amount", "returns.refund")),
                    result.getColumnUsages().stream().filter(usage -> usage.getType() == ColumnUsageType.ORDER_BY)
                            .map(usage -> usage.getColumn().getTable().getName() + "." + usage.getColumn().getName())
                            .collect(Collectors.toSet()));
        }
    }

    @Test
    public void keepsGroupingOrdinalConfigurationIndependentOfOrdering() {
        String query = "SELECT o.category, COUNT(*) AS total FROM demo.orders o GROUP BY 1 ORDER BY 1";
        String script = "SET spark.sql.orderByOrdinal=false; " + query + "; "
                + "RESET spark.sql.orderByOrdinal; " + query;
        List<LineageResult> selects = LineSql.parseScript(script, SqlDialect.SPARK).stream()
                .filter(result -> result.getStatementType() == StatementType.SELECT).collect(Collectors.toList());
        assertEquals(2, selects.size());
        for (LineageResult select : selects) {
            assertEquals(1, select.getColumnUsages().stream()
                    .filter(usage -> usage.getType() == ColumnUsageType.GROUP_BY).count());
        }
        assertEquals(Arrays.asList(0L, 1L), selects.stream().map(select -> select.getColumnUsages().stream()
                .filter(usage -> usage.getType() == ColumnUsageType.ORDER_BY).count()).collect(Collectors.toList()));
    }

    @Test
    public void tracesLocalSortAndClusteringOrderUsages() {
        String prefix = "SELECT o.amount AS sort_key FROM demo.orders o ";
        for (String clause : Arrays.asList("SORT BY sort_key DESC", "SORT BY (1)",
                "DISTRIBUTE BY o.account_id SORT BY 1 DESC", "CLUSTER BY sort_key", "CLUSTER BY 1")) {
            LineageResult result = LineSql.parse(prefix + clause, SqlDialect.SPARK);
            assertEquals(clause, Collections.singleton("amount"), result.getColumnUsages().stream()
                    .filter(usage -> usage.getType() == ColumnUsageType.ORDER_BY)
                    .map(usage -> usage.getColumn().getName()).collect(Collectors.toSet()));
        }
        LineageResult distributed = LineSql.parse(prefix + "DISTRIBUTE BY sort_key", SqlDialect.SPARK);
        assertFalse(distributed.getColumnUsages().stream().anyMatch(usage -> usage.getType() == ColumnUsageType.ORDER_BY));
    }

    @Test
    public void respectsSparkOrdinalSettingForPartitionLocalOrdering() {
        String query = "SELECT o.amount AS sort_key FROM demo.orders o ";
        String script = "SET spark.sql.orderByOrdinal=false; " + query + "SORT BY 1; "
                + query + "CLUSTER BY (1); RESET spark.sql.orderByOrdinal; "
                + query + "SORT BY 1; " + query + "CLUSTER BY 1";
        List<LineageResult> results = LineSql.parseScript(script, SqlDialect.SPARK);
        assertEquals(Arrays.asList(0L, 0L, 1L, 1L), results.stream()
                .filter(result -> result.getStatementType() == StatementType.SELECT)
                .map(result -> result.getColumnUsages().stream().filter(usage -> usage.getType() == ColumnUsageType.ORDER_BY).count())
                .collect(Collectors.toList()));
    }

    @Test
    public void bindsOrderingPositionsThroughOrderedWildcards() {
        ParseContext context = new ParseContext();
        context.getTableColumns().put("demo.orders", new LinkedHashSet<>(Arrays.asList("id", "amount")));
        SparkDialectParser parser = new SparkDialectParser();
        List<String> queries = Arrays.asList(
                "SELECT o.* FROM demo.orders o ORDER BY 2",
                "SELECT *, id FROM demo.orders SORT BY 2",
                "SELECT o.*, o.amount FROM demo.orders o ORDER BY 3");
        for (String query : queries) {
            LineageResult result = parser.parse(query, ParseOptions.defaults(), context);
            assertEquals(query, Collections.singleton("amount"), result.getColumnUsages().stream()
                    .filter(usage -> usage.getType() == ColumnUsageType.ORDER_BY)
                    .map(usage -> usage.getColumn().getName()).collect(Collectors.toSet()));
        }
    }

    @Test
    public void bindsOrderingThroughAQualifiedJoinWildcard() {
        ParseContext context = new ParseContext();
        context.getTableColumns().put("demo.orders", new LinkedHashSet<>(Arrays.asList("id", "amount")));
        SparkDialectParser parser = new SparkDialectParser();
        for (String join : Arrays.asList("ON o.id = t.id", "USING (id)")) {
            String sql = "SELECT o.*, t.label FROM demo.orders o JOIN demo.tags t " + join + " ORDER BY 2";
            LineageResult result = parser.parse(sql, ParseOptions.defaults(), context);
            List<ColumnUsage> ordering = result.getColumnUsages().stream()
                    .filter(usage -> usage.getType() == ColumnUsageType.ORDER_BY).collect(Collectors.toList());
            assertEquals(sql, 1, ordering.size());
            assertEquals("orders", ordering.get(0).getColumn().getTable().getName());
            assertEquals("amount", ordering.get(0).getColumn().getName());
        }
    }

    @Test
    public void leavesAmbiguousJoinWildcardOffsetsUnbound() {
        ParseContext context = new ParseContext();
        context.getTableColumns().put("demo.orders", new LinkedHashSet<>(Arrays.asList("id", "amount")));
        context.getTableColumns().put("demo.tags", new LinkedHashSet<>(Arrays.asList("id", "label")));
        SparkDialectParser parser = new SparkDialectParser();
        for (String sql : Arrays.asList("SELECT * FROM demo.orders o JOIN demo.tags t USING (id) ORDER BY 2",
                "SELECT o.* FROM demo.orders o JOIN demo.tags o ON 1=1 ORDER BY 2")) {
            LineageResult result = parser.parse(sql, ParseOptions.defaults(), context);
            assertFalse(sql, result.getColumnUsages().stream().anyMatch(usage -> usage.getType() == ColumnUsageType.ORDER_BY));
        }
    }

    @Test
    public void stopsOrderingOffsetsAtTheFirstUnknownWildcard() {
        SparkDialectParser parser = new SparkDialectParser();
        ParseContext context = new ParseContext();
        context.getTableColumns().put("demo.orders", new HashSet<>(Arrays.asList("id", "amount")));
        LineageResult result = parser.parse("SELECT o.id, o.*, o.amount FROM demo.orders o ORDER BY 1, 3",
                ParseOptions.defaults(), context);
        assertEquals(Collections.singleton("id"), result.getColumnUsages().stream()
                .filter(usage -> usage.getType() == ColumnUsageType.ORDER_BY)
                .map(usage -> usage.getColumn().getName()).collect(Collectors.toSet()));
    }

    @Test
    public void keepsUnknownOrderingPositionsUnbound() {
        for (String sql : Arrays.asList("SELECT o.*, o.amount FROM demo.orders o ORDER BY 2",
                "SELECT posexplode(o.items), o.amount FROM demo.orders o ORDER BY 2",
                "SELECT o.amount FROM demo.orders o ORDER BY 0, 2, 2147483648")) {
            LineageResult result = LineSql.parse(sql, SqlDialect.SPARK);
            assertFalse(sql, result.getColumnUsages().stream().anyMatch(usage -> usage.getType() == ColumnUsageType.ORDER_BY));
        }
    }

    @Test
    public void doesNotBindInsertValuesWhenAnyRowHasTheWrongWidth() {
        String prefix = "INSERT INTO mart.events PARTITION (day='2026-01-01') (id, marker) VALUES ";
        for (String rows : Arrays.asList("(1, 'a'), (2)", "(1), (2, 'b')", "(1, 'a', 7), (2, 'b')")) {
            LineageResult result = new SparkDialectParser().parse(prefix + rows, ParseOptions.defaults(), new ParseContext());
            assertTrue(rows, result.getDiagnostics().stream()
                    .anyMatch(d -> "COLUMN_LINEAGE_INSERT_TARGET_WIDTH_MISMATCH".equals(d.getCode())));
            assertEquals(Arrays.asList("id", "marker"), result.getUnresolvedColumns().stream()
                    .map(column -> column.getTarget().getName()).collect(Collectors.toList()));
            assertTrue(result.getColumnLineage().stream().noneMatch(column -> column.getSourceStatus()
                    == ColumnSourceStatus.SOURCE_FREE));
        }
    }

    @Test
    public void bindsAllExplicitValuesColumnsWhenEveryRowHasTheExpectedWidth() {
        LineageResult result = new SparkDialectParser().parse(
                "INSERT INTO mart.events PARTITION (day='2026-01-01') (id, marker) VALUES (1, 'a'), (2, 'b')",
                ParseOptions.defaults(), new ParseContext());
        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertEquals(Arrays.asList("id", "marker"), result.getColumnLineage().stream()
                .map(column -> column.getTarget().getName()).collect(Collectors.toList()));
        assertTrue(result.getColumnLineage().stream().allMatch(column -> column.getSourceStatus()
                == ColumnSourceStatus.SOURCE_FREE));
    }

    @Test
    public void repeatedUnaliasedDirectProjectionsKeepTheSameDerivedColumnBinding() {
        String inner = "SELECT o.amount, o.amount FROM app.orders o";
        for (String sql : Arrays.asList("SELECT d.amount FROM (" + inner + ") d",
                "WITH d AS (" + inner + ") SELECT d.amount FROM d")) {
            LineageResult result = new SparkDialectParser().parse(sql, ParseOptions.defaults(), new ParseContext());
            assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
            assertEquals(1, result.getColumnLineage().size());
            ColumnLineage column = result.getColumnLineage().get(0);
            assertEquals("amount", column.getTarget().getName());
            assertEquals(ColumnSourceStatus.RESOLVED, column.getSourceStatus());
            assertEquals(new TableRef(null, "app", "orders"), column.getSources().get(0).getTable());
        }
    }

    @Test
    public void resolvesRepeatedDirectUnionOutputsThroughDerivedRelations() {
        String union = "SELECT id, amount, amount FROM app.live "
                + "UNION ALL SELECT id, net, net FROM app.archive";
        SparkDialectParser parser = new SparkDialectParser();
        ParseContext schemas = new ParseContext();
        schemas.getTableColumns().put("app.live", new LinkedHashSet<>(Arrays.asList("id", "amount")));
        schemas.getTableColumns().put("app.archive", new LinkedHashSet<>(Arrays.asList("id", "net")));
        schemas.getTableColumns().put("app.labels", new LinkedHashSet<>(Arrays.asList("id", "name")));

        for (String sql : Arrays.asList("SELECT u.amount FROM (" + union + ") u",
                "WITH u AS (" + union + ") SELECT amount FROM u LEFT JOIN app.labels d ON u.id = d.id")) {
            LineageResult result = parser.parse(sql, ParseOptions.defaults(), schemas);
            assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
            assertEquals(1, result.getColumnLineage().size());
            ColumnLineage amount = result.getColumnLineage().get(0);
            assertEquals(ColumnSourceStatus.RESOLVED, amount.getSourceStatus());
            assertEquals(Arrays.asList("app.live.amount", "app.archive.net"),
                    amount.getSources().stream().map(SparkDialectParserTest::columnName).collect(Collectors.toList()));
        }
    }

    @Test
    public void leavesDistinctOrUnprovenUnionOutputsUnresolved() {
        SparkDialectParser parser = new SparkDialectParser();
        for (String union : Arrays.asList(
                "SELECT amount, tax AS amount FROM app.live UNION ALL SELECT tax, amount FROM app.live",
                "SELECT amount, amount FROM app.live UNION ALL SELECT amount, tax FROM app.live",
                "SELECT amount, amount FROM app.live UNION ALL SELECT * FROM app.archive",
                "SELECT amount, amount FROM app.live UNION ALL SELECT amount, amount, tax FROM app.live")) {
            LineageResult result = parser.parse("SELECT u.amount FROM (" + union + ") u",
                    ParseOptions.defaults(), new ParseContext());
            assertTrue(union, result.getColumnLineage().stream()
                    .noneMatch(column -> column.getSourceStatus() == ColumnSourceStatus.RESOLVED));
        }
    }

    @Test
    public void preservesBothPositionsOfARepeatedDirectProjectionInInsertSelectStar() {
        String sql = "INSERT INTO mart.summary (first_amount, second_amount) "
                + "WITH d AS (SELECT o.amount, o.amount FROM app.orders o) SELECT * FROM d";
        LineageResult result = new SparkDialectParser().parse(sql, ParseOptions.defaults(), new ParseContext());
        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        List<ColumnLineage> columns = result.getColumnLineage();
        assertEquals(Arrays.asList("first_amount", "second_amount"), columns.stream()
                .map(column -> column.getTarget().getName()).collect(Collectors.toList()));
        assertTrue(columns.stream().allMatch(column -> column.getSourceStatus() == ColumnSourceStatus.RESOLVED
                && "amount".equals(column.getSources().get(0).getName())));
    }

    @Test
    public void distinctRepeatedDerivedLabelsRemainAmbiguous() {
        for (String projections : Arrays.asList("o.amount, o.amount AS amount", "o.amount AS amount, o.amount AS amount",
                "o.amount, o.tax AS amount", "o.item.amount, o.item.amount")) {
            String sql = "SELECT d.amount FROM (SELECT " + projections + " FROM app.orders o) d";
            LineageResult result = new SparkDialectParser().parse(sql, ParseOptions.defaults(), new ParseContext());
            assertTrue(result.getColumnLineage().stream().noneMatch(column -> column.getSourceStatus() == ColumnSourceStatus.RESOLVED));
            assertTrue(result.getColumnLineage().stream().anyMatch(column -> column.getSourceStatus() == ColumnSourceStatus.UNRESOLVED)
                    || result.getUnresolvedColumns().stream().anyMatch(column -> column.getSourceStatus() == ColumnSourceStatus.UNRESOLVED));
            assertTrue(result.getDiagnostics().stream().anyMatch(d -> "COLUMN_LINEAGE_PARTIAL".equals(d.getCode())));
        }
    }

    @Test
    public void reportsAffectedPersistentViewAndKeepsTemporaryDropScopedToTheSession() {
        LineageResult persistent = LineSql.parse("DROP VIEW IF EXISTS sales.active_orders", SqlDialect.SPARK);
        assertEquals(StatementType.DROP_VIEW, persistent.getStatementType());
        assertEquals(Collections.singletonList(new TableRef(null, "sales", "active_orders")), persistent.getOutputTables());
        assertTrue(persistent.getInputTables().isEmpty());

        List<LineageResult> script = LineSql.parseScript(
                "CREATE TEMPORARY VIEW staging AS SELECT id FROM sales.orders; DROP VIEW staging; SELECT * FROM staging",
                SqlDialect.SPARK);
        assertTrue(script.get(1).getOutputTables().isEmpty());
        assertEquals(Collections.singletonList(new TableRef(null, null, "staging")), script.get(2).getInputTables());
    }

    @Test
    public void parsesBothTemplatePlaceholderStylesWithoutChangingTheOriginalSql() {
        String sql = "SELECT ${custom_value}, {{other_value}} FROM sales.orders";
        SparkDialectParser spark = new SparkDialectParser();
        ParsedSql parsed = spark.parseSyntax(sql, ParseOptions.defaults());
        assertTrue(parsed.getDiagnostics().toString(), parsed.isSuccess());
        assertEquals(sql, parsed.getSql());
    }

    @Test
    public void keepsSparkExplainPlansOutOfSessionState() {
        LineageResult insert = LineSql.parse(
                "EXPLAIN INSERT INTO reports.orders SELECT id FROM sales.orders", SqlDialect.SPARK);
        assertEquals(StatementType.READ_METADATA, insert.getStatementType());
        assertEquals(Collections.singletonList(new TableRef(null, "sales", "orders")), insert.getInputTables());
        assertEquals(Collections.singletonList(new TableRef(null, "reports", "orders")), insert.getOutputTables());

        List<LineageResult> script = LineSql.parseScript(
                "EXPLAIN CREATE TEMPORARY VIEW staging AS SELECT id FROM sales.orders; SELECT * FROM staging",
                SqlDialect.SPARK);
        assertEquals(StatementType.READ_METADATA, script.get(0).getStatementType());
        assertEquals(Collections.singletonList(new TableRef(null, null, "staging")), script.get(1).getInputTables());
    }

    @Test
    public void foldsLexerLookaheadByUnicodeCodePointAndPreservesSourceText() {
        int supplementaryLowercase = 0x10428;
        int supplementaryUppercase = 0x10400;
        String original = "s" + new String(Character.toChars(supplementaryLowercase)) + "🙂ß";
        UpperCaseCharStream stream = new UpperCaseCharStream(CharStreams.fromString(original));

        assertEquals('S', stream.LA(1));
        assertEquals(supplementaryUppercase, stream.LA(2));
        assertEquals(0x1F642, stream.LA(3));
        assertEquals('ß', stream.LA(4));
        assertEquals(Token.EOF, stream.LA(5));
        assertEquals(original, stream.getText(Interval.of(0, 3)));
    }

    @Test
    public void parsesUnquotedRefreshPathsWithoutInventingTableLineage() {
        for (String path : Arrays.asList("app.orders", "s3a://warehouse/订单", "/events", "/", "'with spaces'")) {
            LineageResult result = LineSql.parse("REFRESH " + path, SqlDialect.SPARK);
            assertEquals(StatementType.READ_METADATA, result.getStatementType());
            assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
            assertTrue(result.getInputTables().isEmpty());
            assertTrue(result.getColumnLineage().isEmpty());
        }
        for (String sql : Arrays.asList("REFRESH", "REFRESH app orders", "REFRESH app . orders")) {
            assertFalse(LineSql.parseSyntax(sql, SqlDialect.SPARK).isSuccess());
        }
        LineageResult table = LineSql.parse("REFRESH TABLE app.orders", SqlDialect.SPARK);
        assertEquals(StatementType.READ_METADATA, table.getStatementType());
        assertEquals("orders", table.getInputTables().get(0).getName());
    }

    @Test
    public void diagnosesAnUnterminatedRefreshBeforeSelect() {
        String malformedSql = "REFRESH TABLE app.cached_events\r\n  select id FROM app.events";
        assertFalse(LineSql.parseSyntax(malformedSql, SqlDialect.SPARK).isSuccess());
        LineageResult malformed = LineSql.parse(malformedSql, SqlDialect.SPARK);
        assertEquals("SPARK_PARSE_ERROR", malformed.getDiagnostics().get(0).getCode());
        assertTrue(malformed.getDiagnostics().get(0).getMessage()
                .contains("Separate statements with a semicolon"));
        assertEquals(1, malformed.getInputTables().size());
        assertEquals("events", malformed.getInputTables().get(0).getName());

        LineageResult whitespace = LineSql.parse("REFRESH data events", SqlDialect.SPARK);
        assertEquals("SPARK_PARSE_ERROR", whitespace.getDiagnostics().get(0).getCode());
        assertFalse(whitespace.getDiagnostics().get(0).getMessage()
                .contains("Separate statements with a semicolon"));

        LineageResult quoted = LineSql.parse("REFRESH 'data events\nSELECT reports'", SqlDialect.SPARK);
        assertEquals(StatementType.READ_METADATA, quoted.getStatementType());
        assertTrue(quoted.getDiagnostics().isEmpty());

        List<LineageResult> separated = LineSql.parseScript(
                "REFRESH TABLE app.cached_events;\nSELECT id FROM app.events", SqlDialect.SPARK);
        assertEquals(2, separated.size());
        assertTrue(separated.get(0).getDiagnostics().isEmpty());
        assertTrue(separated.get(1).getDiagnostics().isEmpty());
    }

    @Test
    public void preservesDuplicateDerivedPositionsWithoutBindingAmbiguousNames() {
        String stage = "WITH stage AS (SELECT a AS value, b AS VALUE FROM app.events) ";
        for (String reference : Arrays.asList("value", "stage.VALUE")) {
            LineageResult ambiguous = LineSql.parse(stage + "SELECT " + reference + " FROM stage", SqlDialect.SPARK);
            assertTrue(ambiguous.getDiagnostics().stream()
                    .anyMatch(diagnostic -> "COLUMN_LINEAGE_PARTIAL".equals(diagnostic.getCode())));
            assertEquals(ColumnSourceStatus.UNRESOLVED, ambiguous.getColumnLineage().get(0).getSourceStatus());
            assertTrue(ambiguous.getColumnLineage().get(0).getSources().isEmpty());
        }
        LineageResult star = LineSql.parse(stage + "SELECT * FROM stage", SqlDialect.SPARK);
        assertTrue(star.getDiagnostics().isEmpty());
        assertEquals("app.events.a", columnName(star.getColumnLineage().get(0).getSources().get(0)));
        assertEquals("app.events.b", columnName(star.getColumnLineage().get(1).getSources().get(0)));

        LineageResult renamed = LineSql.parse(
                "WITH stage (first_value, second_value) AS (SELECT a AS value, b AS value FROM app.events) "
                        + "SELECT first_value, second_value FROM stage", SqlDialect.SPARK);
        assertTrue(renamed.getDiagnostics().isEmpty());
        assertEquals("app.events.a", columnName(renamed.getColumnLineage().get(0).getSources().get(0)));
        assertEquals("app.events.b", columnName(renamed.getColumnLineage().get(1).getSources().get(0)));
    }

    @Test
    public void leavesWildcardJoinOutputToTheJoinResolver() {
        LineageResult result = LineSql.parse("WITH stage AS (SELECT * FROM "
                        + "(SELECT id, a FROM app.left_events) l JOIN (SELECT id, b FROM app.right_events) r "
                        + "USING (id)) SELECT id FROM stage", SqlDialect.SPARK);
        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertEquals(ColumnSourceStatus.RESOLVED, result.getColumnLineage().get(0).getSourceStatus());
    }

    @Test
    public void retainsOnlyLeftOutputsForSemiAndAntiJoins() {
        String cte = "WITH q AS (SELECT id, amount FROM app.orders) ";
        for (String join : Arrays.asList("LEFT SEMI", "LEFT ANTI")) {
            String from = " FROM q " + join + " JOIN "
                    + "(SELECT r.id, r.note FROM app.refunds r) lookup";
            LineageResult result = LineSql.parse(cte + "SELECT id, amount" + from
                    + " ON q.id = lookup.id", SqlDialect.SPARK);
            assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
            assertEquals(Arrays.asList("id", "amount"), result.getColumnLineage().stream()
                    .map(column -> column.getTarget().getName()).collect(Collectors.toList()));
            assertEquals("app.orders.id", columnName(result.getColumnLineage().get(0).getSources().get(0)));
            assertEquals(Arrays.asList("app.orders", "app.refunds"), tableNames(result.getInputTables()));
            for (String source : Arrays.asList("app.orders.id", "app.refunds.id")) {
                assertTrue(result.getColumnUsages().stream().anyMatch(usage ->
                        "JOIN_ON".equals(usage.getType().name()) && source.equals(columnName(usage.getColumn()))));
            }

            LineageResult wildcard = LineSql.parse(cte + "SELECT *" + from + " USING (id)", SqlDialect.SPARK);
            assertEquals(Arrays.asList("id", "amount"), wildcard.getColumnLineage().stream()
                    .map(column -> column.getTarget().getName()).collect(Collectors.toList()));
            assertEquals("app.orders.id", columnName(wildcard.getColumnLineage().get(0).getSources().get(0)));

            LineageResult hidden = LineSql.parse(cte + "SELECT lookup.note" + from
                    + " ON q.id = lookup.id", SqlDialect.SPARK);
            assertEquals(ColumnSourceStatus.UNRESOLVED, hidden.getUnresolvedColumns().get(0).getSourceStatus());
        }
    }

    @Test
    public void carriesLateralViewOutputsThroughUnqualifiedStars() {
        String seed = "WITH seed AS (SELECT events AS entries FROM app.events), expanded AS (";
        String lateral = " FROM seed s LATERAL VIEW explode(s.entries) items AS item) ";
        LineageResult result = LineSql.parse(seed + "SELECT *" + lateral
                + "SELECT entries, item.label AS label FROM expanded", SqlDialect.SPARK);
        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertEquals(2, result.getColumnLineage().size());
        assertEquals("app.events.events", columnName(result.getColumnLineage().get(1).getSources().get(0)));

        LineageResult qualified = LineSql.parse(
                seed + "SELECT s.*" + lateral + "SELECT * FROM expanded", SqlDialect.SPARK);
        assertEquals(Collections.singletonList("entries"), qualified.getColumnLineage().stream()
                .map(column -> column.getTarget().getName()).collect(Collectors.toList()));
    }

    @Test
    public void preservesDistinctSourcesForRepeatedLateralViewOutputNames() {
        LineageResult result = LineSql.parse("SELECT * FROM (SELECT items, others FROM app.events) seed "
                + "LATERAL VIEW explode(seed.items) one AS item "
                + "LATERAL VIEW explode(seed.others) two AS item", SqlDialect.SPARK);
        assertEquals(Arrays.asList("items", "others", "item", "item"), result.getColumnLineage().stream()
                .map(column -> column.getTarget().getName()).collect(Collectors.toList()));
        assertEquals("app.events.items", columnName(result.getColumnLineage().get(2).getSources().get(0)));
        assertEquals("app.events.others", columnName(result.getColumnLineage().get(3).getSources().get(0)));
    }

    @Test
    public void placesLateralViewOutputsAfterBaseColumnsInPositionalInsert() {
        LineageResult result = LineSql.parse("INSERT INTO app.output (key_col, input_col, expanded_col) "
                        + "SELECT * FROM (SELECT event_id, items FROM app.events) seed "
                        + "LATERAL VIEW explode(seed.items) item_view AS item", SqlDialect.SPARK);
        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertEquals(Arrays.asList("key_col", "input_col", "expanded_col"), result.getColumnLineage().stream()
                .map(column -> column.getTarget().getName()).collect(Collectors.toList()));
        assertEquals("app.events.items", columnName(result.getColumnLineage().get(2).getSources().get(0)));
    }

    @Test
    public void expandsSparkUsingKeysFirstWithTheJoinTypesSource() {
        String left = "(SELECT event_id AS id, name FROM app.events) e ";
        String right = " JOIN (SELECT event_key AS id, score FROM app.ratings) r USING (id)";
        for (String type : Arrays.asList("INNER", "RIGHT", "FULL OUTER")) {
            LineageResult result = LineSql.parse("WITH stage AS (SELECT * FROM " + left + type + right
                    + ") SELECT * FROM stage", SqlDialect.SPARK);
            assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
            assertEquals(Arrays.asList("id", "name", "score"), result.getColumnLineage().stream()
                    .map(column -> column.getTarget().getName()).collect(Collectors.toList()));
            List<String> keySources = result.getColumnLineage().get(0).getSources().stream()
                    .map(SparkDialectParserTest::columnName).collect(Collectors.toList());
            assertEquals("INNER".equals(type) ? Collections.singletonList("app.events.event_id")
                    : "RIGHT".equals(type) ? Collections.singletonList("app.ratings.event_key")
                    : Arrays.asList("app.events.event_id", "app.ratings.event_key"), keySources);
        }

        LineageResult insert = LineSql.parse("INSERT INTO app.summary (event, title, rating) "
                + "SELECT * FROM " + left + "RIGHT" + right, SqlDialect.SPARK);
        assertEquals(Arrays.asList("event", "title", "rating"), insert.getColumnLineage().stream()
                .map(column -> column.getTarget().getName()).collect(Collectors.toList()));
        assertEquals("app.ratings.event_key", columnName(insert.getColumnLineage().get(0).getSources().get(0)));

        LineageResult literal = LineSql.parse("SELECT * FROM (SELECT 1 AS id) l "
                + "INNER JOIN (SELECT event_key AS id FROM app.ratings) r USING (ID)", SqlDialect.SPARK);
        assertEquals(1, literal.getColumnLineage().size());
        assertEquals(ColumnSourceStatus.SOURCE_FREE, literal.getColumnLineage().get(0).getSourceStatus());

        LineageResult qualified = LineSql.parse("SELECT e.*, r.* FROM " + left + "INNER" + right,
                SqlDialect.SPARK);
        assertEquals(Arrays.asList("id", "name", "id", "score"), qualified.getColumnLineage().stream()
                .map(column -> column.getTarget().getName()).collect(Collectors.toList()));
    }

    @Test
    public void tracesNaturalJoinKeysInSparkOutputOrder() {
        String inputs = "(SELECT second_id AS k2, amount, first_id AS k1 FROM app.events) l NATURAL ";
        String right = " JOIN (SELECT event_id AS k1, sequence_id AS k2, metric FROM app.ratings) r";
        for (String type : Arrays.asList("INNER", "LEFT", "RIGHT", "FULL")) {
            LineageResult result = LineSql.parse("WITH stage AS (SELECT * FROM " + inputs + type + right
                    + ") SELECT * FROM stage", SqlDialect.SPARK);
            List<String> names = result.getColumnLineage().stream().map(column -> column.getTarget().getName())
                    .collect(Collectors.toList());
            assertEquals(type, Arrays.asList("k2", "k1", "amount", "metric"), names);
            Set<String> predicate = result.getColumnUsages().stream()
                    .filter(usage -> usage.getType() == ColumnUsageType.JOIN_ON)
                    .map(usage -> columnName(usage.getColumn())).collect(Collectors.toSet());
            assertEquals(new HashSet<>(Arrays.asList("app.events.first_id", "app.events.second_id",
                    "app.ratings.event_id", "app.ratings.sequence_id")), predicate);
            List<String> keySources = result.getColumnLineage().get(0).getSources().stream()
                    .map(SparkDialectParserTest::columnName).collect(Collectors.toList());
            assertEquals(type, type.equals("RIGHT") ? Collections.singletonList("app.ratings.sequence_id")
                    : type.equals("FULL") ? Arrays.asList("app.events.second_id", "app.ratings.sequence_id")
                    : Collections.singletonList("app.events.second_id"), keySources);
        }
    }

    @Test
    public void rejectsUnsupportedSparkNaturalJoinTypes() {
        for (String type : Arrays.asList("CROSS", "LEFT SEMI", "LEFT ANTI")) {
            assertFalse(LineSql.parseSyntax("SELECT * FROM app.events NATURAL " + type + " JOIN app.ratings",
                    SqlDialect.SPARK).isSuccess());
        }
    }

    @Test
    public void findsNaturalKeysOnlyWhenBothSparkInputSchemasAreKnown() {
        String sql = "SELECT id FROM app.events NATURAL JOIN app.ratings";
        ParseContext context = new ParseContext();
        context.getTableColumns().put("app.events", new LinkedHashSet<>(Arrays.asList("id", "amount")));
        LineageResult oneSchema = LineSql.parseScript(sql, ParseOptions.builder().dialectDetectionEnabled(false)
                .dialectHints(Collections.singletonList(SqlDialect.SPARK)).build(), context).get(0);
        assertTrue(oneSchema.getColumnUsages().stream().noneMatch(usage -> usage.getType() == ColumnUsageType.JOIN_ON));

        context.getTableColumns().put("app.ratings", new LinkedHashSet<>(Arrays.asList("metric", "id")));
        LineageResult known = LineSql.parseScript(sql, ParseOptions.builder().dialectDetectionEnabled(false)
                .dialectHints(Collections.singletonList(SqlDialect.SPARK)).build(), context).get(0);
        assertEquals("app.events.id", columnName(known.getColumnLineage().get(0).getSources().get(0)));
        assertEquals(new HashSet<>(Arrays.asList("app.events.id", "app.ratings.id")),
                known.getColumnUsages().stream().filter(usage -> usage.getType() == ColumnUsageType.JOIN_ON)
                        .map(usage -> columnName(usage.getColumn())).collect(Collectors.toSet()));

        LineageResult aliasedWildcard = LineSql.parse("WITH stage (id, amount) AS (SELECT * FROM app.events) "
                + "SELECT * FROM stage NATURAL JOIN (SELECT id, metric FROM app.ratings) r", SqlDialect.SPARK);
        assertTrue(aliasedWildcard.getColumnUsages().stream()
                .noneMatch(usage -> usage.getType() == ColumnUsageType.JOIN_ON));

        LineageResult casing = LineSql.parse("SELECT * FROM (SELECT id, common FROM app.events) l "
                + "NATURAL JOIN (SELECT id AS ID, common FROM app.ratings) r", SqlDialect.SPARK);
        assertEquals(Arrays.asList("common", "id", "ID"), casing.getColumnLineage().stream()
                .map(column -> column.getTarget().getName()).collect(Collectors.toList()));
    }

    @Test
    public void bindsSparkOrderingPositionsAfterDerivedWildcards() {
        String cte = "WITH stage (revenue, charge) AS (SELECT amount, fee FROM app.events) ";
        LineageResult read = LineSql.parse(cte + "SELECT * FROM stage ORDER BY (2)", SqlDialect.SPARK);
        assertEquals(Collections.singletonList("app.events.fee"),
                read.getColumnUsages().stream().filter(usage -> usage.getType() == ColumnUsageType.ORDER_BY)
                        .map(usage -> columnName(usage.getColumn())).collect(Collectors.toList()));

        LineageResult joined = LineSql.parse("SELECT d.*, r.status FROM "
                + "(SELECT event_id AS id, amount FROM app.events) d "
                + "JOIN app.ratings r ON d.id = r.id ORDER BY 2, 3", SqlDialect.SPARK);
        assertEquals(Arrays.asList("app.events.amount", "app.ratings.status"),
                joined.getColumnUsages().stream().filter(usage -> usage.getType() == ColumnUsageType.ORDER_BY)
                        .map(usage -> columnName(usage.getColumn())).collect(Collectors.toList()));

        LineageResult duplicateNames = LineSql.parse("SELECT d.* FROM "
                + "(SELECT amount AS metric, fee AS metric FROM app.events) d ORDER BY 2", SqlDialect.SPARK);
        assertEquals(Collections.singletonList("app.events.fee"),
                duplicateNames.getColumnUsages().stream().filter(usage -> usage.getType() == ColumnUsageType.ORDER_BY)
                        .map(usage -> columnName(usage.getColumn())).collect(Collectors.toList()));
    }

    @Test
    public void avoidsSparkDerivedOrdinalBindingWhenTheWildcardWidthOrOwnerIsUnknown() {
        for (String sql : Arrays.asList(
                "SELECT d.*, r.status FROM (SELECT * FROM app.events) d JOIN app.ratings r "
                        + "ON d.id = r.id ORDER BY 2",
                "WITH stage (a, b) AS (SELECT * FROM app.events) SELECT stage.*, r.status FROM stage "
                        + "JOIN app.ratings r ON stage.a = r.id ORDER BY 3",
                "WITH stage AS (SELECT amount, fee FROM app.events) SELECT stage.* FROM stage renamed ORDER BY 2",
                "SELECT missing.* FROM (SELECT amount, fee FROM app.events) d ORDER BY 2")) {
            LineageResult result = LineSql.parse(sql, SqlDialect.SPARK);
            assertTrue(result.getColumnUsages().stream().noneMatch(usage -> usage.getType() == ColumnUsageType.ORDER_BY));
        }
    }

    @Test
    public void recognizesHiveGroupingIdWhenDerivedInputsCannotExposeIt() {
        LineageResult result = LineSql.parse("SELECT region, lpad(bin(grouping__id & 3), 2, '0') AS mask, "
                        + "COUNT(*) AS hits FROM (SELECT region FROM app.events) d "
                        + "GROUP BY region GROUPING SETS ((region), ())", SqlDialect.SPARK);
        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertEquals(ColumnSourceStatus.SOURCE_FREE, result.getColumnLineage().get(1).getSourceStatus());
        assertEquals("app.events.region", columnName(result.getColumnLineage().get(0).getSources().get(0)));
        assertTrue(result.getColumnUsages().stream().anyMatch(usage ->
                "GROUP_BY".equals(usage.getType().name()) && "region".equals(usage.getColumn().getName())));
    }

    @Test
    public void resolvesARealGroupingIdColumnBeforeTheHiveGroupingIdFallback() {
        LineageResult real = LineSql.parse("SELECT grouping__id FROM "
                        + "(SELECT event_id AS grouping__id FROM app.events) d "
                        + "GROUP BY GROUPING SETS ((grouping__id), ())", SqlDialect.SPARK);
        assertEquals("app.events.event_id", columnName(real.getColumnLineage().get(0).getSources().get(0)));

        LineageResult plain = LineSql.parse("SELECT grouping__id FROM (SELECT region FROM app.events) d",
                SqlDialect.SPARK);
        assertEquals(ColumnSourceStatus.UNRESOLVED, plain.getUnresolvedColumns().get(0).getSourceStatus());
    }

    @Test
    public void tracesNestedFieldsOfGeneratedLateralViewColumns() {
        String sql = "SELECT item.id AS id, items.item.details.label AS label, "
                + "concat(item.id, item.details.label) AS combined FROM app.events e "
                + "LATERAL VIEW explode(from_json(e.payload, "
                + "'array<struct<id:string,details:struct<label:string>>>')) items AS item";
        LineageResult result = LineSql.parse(sql, SqlDialect.SPARK);
        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertEquals(3, result.getColumnLineage().size());
        for (ColumnLineage column : result.getColumnLineage()) {
            assertEquals(ColumnSourceStatus.RESOLVED, column.getSourceStatus());
            assertTrue(column.getSources().stream()
                    .allMatch(source -> "app.events.payload".equals(columnName(source))));
        }

        LineageResult literal = LineSql.parse("SELECT item.label AS label FROM (SELECT 1) seed "
                + "LATERAL VIEW explode(array(named_struct('label', 'web'))) items AS item", SqlDialect.SPARK);
        assertTrue(literal.getDiagnostics().toString(), literal.getDiagnostics().isEmpty());
        assertEquals(ColumnSourceStatus.SOURCE_FREE, literal.getColumnLineage().get(0).getSourceStatus());
    }

    @Test
    public void leavesSharedUnqualifiedGeneratorRootsUnresolved() {
        LineageResult result = LineSql.parse("SELECT item.id AS ambiguous_id, one.item.id AS first_id, "
                        + "two.item.id AS second_id FROM app.events e "
                        + "LATERAL VIEW explode(e.items) one AS item LATERAL VIEW explode(e.others) two AS item",
                SqlDialect.SPARK);
        assertEquals(ColumnSourceStatus.UNRESOLVED, result.getUnresolvedColumns().get(0).getSourceStatus());
        assertEquals("app.events.items", columnName(result.getColumnLineage().get(0).getSources().get(0)));
        assertEquals("app.events.others", columnName(result.getColumnLineage().get(1).getSources().get(0)));
    }

    @Test
    public void tracesStructFieldsOfSubscriptExpressions() {
        String sql = "WITH stage AS (SELECT e.entries AS values_map, e.event_key AS lookup_key FROM app.events e) "
                + "SELECT values_map[values_map[lookup_key].next_key].info.label AS label, "
                + "array(named_struct('label', 'x'))[0].label AS literal FROM stage";
        LineageResult result = LineSql.parse(sql, SqlDialect.SPARK);

        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertEquals(Arrays.asList("app.events.entries", "app.events.event_key"),
                result.getColumnLineage().get(0).getSources().stream()
                        .map(SparkDialectParserTest::columnName).collect(Collectors.toList()));
        assertEquals(ColumnSourceStatus.RESOLVED, result.getColumnLineage().get(0).getSourceStatus());
        assertEquals(ColumnSourceStatus.SOURCE_FREE, result.getColumnLineage().get(1).getSourceStatus());
    }

    @Test
    public void tracesStructFieldsOfFunctionResultsInLambdaScope() {
        LineageResult result = LineSql.parse(
                "SELECT transform(e.items, item -> named_struct('key', item, 'tag', e.tag).tag) AS tags "
                        + "FROM app.events e", SqlDialect.SPARK);
        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertEquals(Arrays.asList("app.events.items", "app.events.tag"),
                result.getColumnLineage().get(0).getSources().stream()
                        .map(SparkDialectParserTest::columnName).collect(Collectors.toList()));
    }

    @Test
    public void resolvesUnqualifiedStructPathsThroughJoinsWithKnownDerivedOutputs() {
        String cte = "WITH hints AS (SELECT 1 AS marker) ";
        String projection = "SELECT named_struct('code', payload.details.code, 'label', "
                + "attrs.label) AS info FROM app.events e LEFT JOIN hints h ON e.id = h.marker";
        LineageResult result = LineSql.parse(cte + projection, SqlDialect.SPARK);
        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertEquals(Arrays.asList("app.events.payload.details.code", "app.events.attrs.label"),
                result.getColumnLineage().get(0).getSources().stream()
                        .map(SparkDialectParserTest::columnName).collect(Collectors.toList()));

        LineageResult wildcard = LineSql.parse(
                "WITH hints AS (SELECT * FROM app.hints) " + projection, SqlDialect.SPARK);
        assertTrue(wildcard.getDiagnostics().stream()
                .anyMatch(diagnostic -> "COLUMN_LINEAGE_PARTIAL".equals(diagnostic.getCode())));
    }

    @Test
    public void usesSchemaToDisambiguateUnqualifiedStructRootsInPhysicalJoins() {
        ParseContext context = new ParseContext();
        context.getTableColumns().put("app.events", new HashSet<>(Arrays.asList("id", "payload")));
        context.getTableColumns().put("app.other", Collections.singleton("id"));
        String join = " FROM app.events e JOIN app.other o ON e.id = o.id";
        String sql = "SELECT payload.code AS code" + join;

        LineageResult resolved = LineSql.parse(sql, SqlDialect.SPARK, context);
        assertTrue(resolved.getDiagnostics().toString(), resolved.getDiagnostics().isEmpty());
        assertEquals("app.events.payload.code",
                columnName(resolved.getColumnLineage().get(0).getSources().get(0)));

        context.getTableColumns().put("app.other", new HashSet<>(Arrays.asList("id", "payload")));
        LineageResult ambiguous = LineSql.parse(sql, SqlDialect.SPARK, context);
        assertEquals(ColumnSourceStatus.UNRESOLVED, ambiguous.getUnresolvedColumns().get(0).getSourceStatus());

        LineageResult missing = LineSql.parse("SELECT absent.code AS code" + join, SqlDialect.SPARK, context);
        assertEquals(ColumnSourceStatus.UNRESOLVED, missing.getUnresolvedColumns().get(0).getSourceStatus());

        LineageResult qualified = LineSql.parse("SELECT o.payload.code AS code" + join, SqlDialect.SPARK, context);
        assertEquals("app.other.payload.code",
                columnName(qualified.getColumnLineage().get(0).getSources().get(0)));
    }

    @Test
    public void deduplicatesPhysicalSourcesThroughNestedProjections() {
        String ctes = "WITH base AS (SELECT amount AS first_value, amount AS second_value FROM app.events), "
                + "repeated AS (SELECT first_value + second_value AS x, first_value - second_value AS y FROM base), "
                + "nested AS (SELECT x + y AS p, x - y AS q FROM repeated) ";
        LineageResult resolved = LineSql.parse(ctes + "SELECT p AS total FROM nested", SqlDialect.SPARK);
        assertEquals(Collections.singletonList("app.events.amount"),
                resolved.getColumnLineage().get(0).getSources().stream()
                        .map(SparkDialectParserTest::columnName).collect(Collectors.toList()));
        assertEquals(ColumnSourceStatus.RESOLVED, resolved.getColumnLineage().get(0).getSourceStatus());

        LineageResult distinct = LineSql.parse(
                "WITH base AS (SELECT amount AS lower_value, AMOUNT AS upper_value FROM app.events), "
                        + "combined AS (SELECT lower_value + upper_value AS value FROM base) "
                        + "SELECT value AS total FROM combined",
                SqlDialect.SPARK);
        assertEquals(Arrays.asList("app.events.amount", "app.events.AMOUNT"),
                distinct.getColumnLineage().get(0).getSources().stream()
                        .map(SparkDialectParserTest::columnName).collect(Collectors.toList()));

        LineageResult partial = LineSql.parse(
                ctes + "SELECT n.p + unknown_value AS total FROM nested n "
                        + "CROSS JOIN app.other CROSS JOIN app.extra",
                SqlDialect.SPARK);
        assertEquals(Collections.singletonList("app.events.amount"),
                partial.getColumnLineage().get(0).getSources().stream()
                        .map(SparkDialectParserTest::columnName).collect(Collectors.toList()));
        assertEquals(ColumnSourceStatus.PARTIAL, partial.getColumnLineage().get(0).getSourceStatus());
        assertTrue(partial.getDiagnostics().stream().anyMatch(diagnostic ->
                "COLUMN_LINEAGE_PARTIAL".equals(diagnostic.getCode())));
    }

    @Test
    public void keepsTheFirstPositionWhenARepeatedNameFollowsAnUnknownWildcard() {
        String sql = "WITH expanded AS (SELECT o.id AS k, o.*, o.amount AS k FROM app.orders o), "
                + "stage (first_key, body_id, body_amount, tail_amount) AS (SELECT * FROM expanded) "
                + "SELECT first_key, tail_amount FROM stage";
        LineageResult result = LineSql.parse(sql, SqlDialect.SPARK);
        assertEquals("app.orders.id", columnName(result.getColumnLineage().get(0).getSources().get(0)));
        assertTrue(result.getColumnLineage().get(1).getSources().isEmpty());
        assertTrue(result.getDiagnostics().stream().anyMatch(diagnostic ->
                "COLUMN_LINEAGE_PARTIAL".equals(diagnostic.getCode())
                        && diagnostic.getMessage().endsWith("include: tail_amount.")));
    }

    @Test
    public void carriesUnknownWildcardDiagnosticsAcrossSetOperations() {
        String sql = "WITH stage (order_key, total) AS (SELECT * FROM app.orders) "
                + "SELECT total FROM stage UNION ALL SELECT p.amount AS total FROM app.payments p";
        LineageResult result = LineSql.parse(sql, SqlDialect.SPARK);
        assertEquals("app.payments.amount", columnName(result.getColumnLineage().get(0).getSources().get(0)));
        assertTrue(result.getDiagnostics().stream().anyMatch(diagnostic ->
                "COLUMN_LINEAGE_PARTIAL".equals(diagnostic.getCode())
                        && diagnostic.getMessage().endsWith("include: total.")));
    }

    @Test
    public void reportsUnboundAliasesAfterUnknownWildcardWithoutShiftingTheSuffix() {
        String sql = "WITH expanded AS (SELECT o.id, 1 AS flag, o.*, o.amount FROM app.orders o), "
                + "renamed (order_key, marker, body_id, body_amount, tail_amount) AS (SELECT * FROM expanded) ";
        LineageResult wildcard = LineSql.parse(sql + "SELECT * FROM renamed", SqlDialect.SPARK);
        assertEquals(Arrays.asList("order_key", "marker", "body_id", "body_amount", "tail_amount"),
                wildcard.getColumnLineage().stream().map(column -> column.getTarget().getName())
                        .collect(Collectors.toList()));
        assertEquals("app.orders.id", columnName(wildcard.getColumnLineage().get(0).getSources().get(0)));
        for (int i = 1; i < wildcard.getColumnLineage().size(); i++) {
            assertTrue(wildcard.getColumnLineage().get(i).getSources().isEmpty());
        }
        assertTrue(wildcard.getDiagnostics().stream().anyMatch(diagnostic ->
                "COLUMN_LINEAGE_PARTIAL".equals(diagnostic.getCode())
                        && diagnostic.getMessage().endsWith("include: body_id, body_amount, tail_amount.")));

        LineageResult subset = LineSql.parse(sql + "SELECT order_key, marker FROM renamed", SqlDialect.SPARK);
        assertTrue(subset.getDiagnostics().isEmpty());
        LineageResult expression = LineSql.parse(sql + "SELECT order_key + tail_amount AS total FROM renamed",
                SqlDialect.SPARK);
        assertEquals("app.orders.id", columnName(expression.getColumnLineage().get(0).getSources().get(0)));
        assertTrue(expression.getDiagnostics().stream().anyMatch(diagnostic ->
                "COLUMN_LINEAGE_PARTIAL".equals(diagnostic.getCode())
                        && diagnostic.getMessage().contains("total")));
    }

    @Test
    public void reportsUnboundAliasesInDerivedTableWithAnUnorderedSchema() {
        ParseContext context = new ParseContext();
        context.getTableColumns().put("app.orders", new HashSet<>(Arrays.asList("order_id", "amount")));
        String sql = "SELECT s.total FROM (SELECT o.* FROM app.orders o) s (order_key, total)";
        LineageResult result = LineSql.parse(sql, SqlDialect.SPARK, context);
        assertEquals("total", result.getColumnLineage().get(0).getTarget().getName());
        assertTrue(result.getColumnLineage().get(0).getSources().isEmpty());
        assertTrue(result.getDiagnostics().stream().anyMatch(diagnostic ->
                "COLUMN_LINEAGE_PARTIAL".equals(diagnostic.getCode()) && diagnostic.getMessage().contains("total")));
    }

    @Test
    public void filtersExcludedWildcardColumnsBeforeBindingDerivedAliases() {
        ParseContext context = new ParseContext();
        context.getTableColumns().put("app.orders", new LinkedHashSet<>(Arrays.asList("id", "amount", "tax")));
        String sql = "WITH stage (total, fee) AS (SELECT o.* except (ID) FROM app.orders o) SELECT * FROM stage";
        LineageResult result = LineSql.parse(sql, SqlDialect.SPARK, context);
        assertEquals(Arrays.asList("total", "fee"), result.getColumnLineage().stream()
                .map(column -> column.getTarget().getName()).collect(Collectors.toList()));
        assertEquals(Arrays.asList("app.orders.amount", "app.orders.tax"), result.getColumnLineage().stream()
                .map(column -> columnName(column.getSources().get(0))).collect(Collectors.toList()));
    }

    @Test
    public void honorsSparkTopLevelStarExclusionsAfterDerivedScopes() {
        String sql = "WITH sanitized AS (SELECT * EXCEPT (email) FROM app.users), "
                + "wrapped AS (SELECT s.* FROM sanitized s) SELECT w.email, w.id FROM wrapped w";
        LineageResult result = LineSql.parse(sql, SqlDialect.SPARK);
        ColumnLineage email = java.util.stream.Stream.concat(result.getColumnLineage().stream(),
                result.getUnresolvedColumns().stream()).filter(c -> c.getTarget().getName().equals("email"))
                .findFirst().get();
        assertEquals(ColumnSourceStatus.UNRESOLVED, email.getSourceStatus());
        assertTrue(email.getSources().isEmpty());
        ColumnLineage id = result.getColumnLineage().stream().filter(c -> c.getTarget().getName().equals("id"))
                .findFirst().get();
        assertEquals("app.users.id", columnName(id.getSources().get(0)));
        assertTrue(result.getDiagnostics().stream().anyMatch(d -> d.getCode().equals("COLUMN_LINEAGE_PARTIAL")));

        LineageResult explicit = LineSql.parse("SELECT q.email FROM "
                + "(SELECT u.* EXCEPT (email), u.email FROM app.users u) q", SqlDialect.SPARK);
        assertEquals(ColumnSourceStatus.RESOLVED, explicit.getColumnLineage().get(0).getSourceStatus());
        assertEquals("app.users.email", columnName(explicit.getColumnLineage().get(0).getSources().get(0)));
    }

    @Test
    public void preservesNestedSparkStarExclusionsAcrossDerivedScopes() {
        String query = "WITH sanitized AS (SELECT * EXCEPT (%s) FROM app.users), "
                + "wrapped AS (SELECT * FROM sanitized) SELECT %s AS excluded_field, %s AS retained_field FROM wrapped w";
        String[][] tests = {
            {"address.zip", "w.address.zip", "w.address.city", "app.users.address.city"},
            {"address.zip", "w.address.zip", "w.`address.zip`", "app.users.address.zip"},
            {"`address.zip`", "w.`address.zip`", "w.address.zip", "app.users.address.zip"}
        };
        for (String[] test : tests) {
            LineageResult result = LineSql.parse(String.format(query, test[0], test[1], test[2]), SqlDialect.SPARK);
            ColumnLineage excluded = java.util.stream.Stream.concat(result.getColumnLineage().stream(),
                    result.getUnresolvedColumns().stream()).filter(c -> c.getTarget().getName().equals("excluded_field"))
                    .findFirst().get();
            assertEquals(ColumnSourceStatus.UNRESOLVED, excluded.getSourceStatus());
            assertTrue(excluded.getSources().isEmpty());
            ColumnLineage retained = result.getColumnLineage().stream()
                    .filter(c -> c.getTarget().getName().equals("retained_field")).findFirst().get();
            assertEquals(test[3], columnName(retained.getSources().get(0)));
        }
    }

    @Test
    public void preservesSparkStarExclusionsAcrossTemporaryViewStatements() {
        List<LineageResult> script = LineSql.parseScript(
                "CREATE TEMPORARY VIEW sanitized AS SELECT * EXCEPT (email, address.zip) FROM app.users; "
                        + "SELECT s.email, s.address.zip AS outer_zip, s.address.city AS city, "
                        + "s.`address.zip` AS literal_zip FROM sanitized s; "
                        + "CREATE OR REPLACE TEMPORARY VIEW sanitized AS SELECT email, id FROM app.users; "
                        + "SELECT email FROM sanitized;", SqlDialect.SPARK);

        assertEquals(4, script.size());
        LineageResult filtered = script.get(1);
        for (String name : Arrays.asList("email", "outer_zip")) {
            ColumnLineage removed = java.util.stream.Stream.concat(filtered.getColumnLineage().stream(),
                    filtered.getUnresolvedColumns().stream()).filter(c -> c.getTarget().getName().equals(name))
                    .findFirst().get();
            assertEquals(ColumnSourceStatus.UNRESOLVED, removed.getSourceStatus());
            assertTrue(removed.getSources().isEmpty());
        }
        assertEquals(Arrays.asList("app.users.address.city", "app.users.address.zip"),
                filtered.getColumnLineage().stream().flatMap(column -> column.getSources().stream())
                        .map(SparkDialectParserTest::columnName).collect(Collectors.toList()));
        ColumnLineage restored = script.get(3).getColumnLineage().get(0);
        assertEquals(ColumnSourceStatus.RESOLVED, restored.getSourceStatus());
        assertEquals("app.users.email", columnName(restored.getSources().get(0)));
    }

    @Test
    public void bindsWildcardToExplicitDerivedAliasesInSchemaOrder() {
        ParseContext context = new ParseContext();
        context.getTableColumns().put("app.orders", new LinkedHashSet<>(Arrays.asList("order_id", "amount")));
        for (String sql : Arrays.asList(
                "WITH stage (order_key, total) AS (SELECT * FROM app.orders) SELECT * FROM stage",
                "SELECT s.order_key, s.total FROM (SELECT o.* FROM app.orders o) s (order_key, total)")) {
            LineageResult result = LineSql.parse(sql, SqlDialect.SPARK, context);
            assertEquals(sql, Arrays.asList("order_key", "total"), result.getColumnLineage().stream()
                    .map(lineage -> lineage.getTarget().getName()).collect(Collectors.toList()));
            assertEquals(sql, Arrays.asList("app.orders.order_id", "app.orders.amount"),
                    result.getColumnLineage().stream()
                            .map(lineage -> columnName(lineage.getSources().get(0))).collect(Collectors.toList()));
        }
    }

    @Test
    public void resolvesUnqualifiedColumnsThroughRankedDerivedStarsWithSchemas() {
        String sql = "SELECT move_status, line_status, box_status FROM app.moves m "
                + "JOIN (SELECT * FROM (SELECT *, ROW_NUMBER() OVER (ORDER BY id) AS rn "
                + "FROM app.lines) ranked WHERE rn = 1) l ON m.id = l.id "
                + "LEFT JOIN (SELECT * FROM app.boxes) b ON l.id = b.id";
        ParseContext context = new ParseContext();
        context.getTableColumns().put("app.moves", new LinkedHashSet<>(Arrays.asList("id", "move_status")));
        context.getTableColumns().put("app.lines", new LinkedHashSet<>(Arrays.asList("id", "line_status")));
        context.getTableColumns().put("app.boxes", new LinkedHashSet<>(Arrays.asList("id", "box_status")));

        LineageResult result = LineSql.parse(sql, SqlDialect.SPARK, context);
        assertEquals(Arrays.asList("app.moves.move_status", "app.lines.line_status", "app.boxes.box_status"),
                result.getColumnLineage().stream()
                        .map(lineage -> columnName(lineage.getSources().get(0))).collect(Collectors.toList()));
        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
    }

    @Test
    public void resolvesUnqualifiedJoinColumnsOnlyWithCompleteUnambiguousSchemas() {
        String sql = "SELECT domain_id AS domain, app_id, strategy_id, level FROM app.application, app.strategy";
        ParseContext context = new ParseContext();
        context.setDefaultCatalog("lake");
        context.getTableColumns().put("lake.app.application", new LinkedHashSet<>(Arrays.asList("domain_id", "app_id")));

        LineageResult incomplete = LineSql.parse(sql, SqlDialect.SPARK, context);
        assertTrue(incomplete.getColumnLineage().isEmpty());

        context.getTableColumns().put("lake.app.strategy", new LinkedHashSet<>(Arrays.asList("strategy_id", "level")));
        LineageResult complete = LineSql.parse(sql, SqlDialect.SPARK, context);
        assertEquals(Arrays.asList("lake.app.application.domain_id", "lake.app.application.app_id",
                        "lake.app.strategy.strategy_id", "lake.app.strategy.level"),
                complete.getColumnLineage().stream()
                        .map(lineage -> columnName(lineage.getSources().get(0))).collect(Collectors.toList()));
        assertTrue(complete.getDiagnostics().toString(), complete.getDiagnostics().isEmpty());

        context.getTableColumns().get("lake.app.strategy").add("DOMAIN_ID");
        LineageResult ambiguous = LineSql.parse(sql, SqlDialect.SPARK, context);
        assertEquals(3, ambiguous.getColumnLineage().size());
        assertTrue(ambiguous.getDiagnostics().stream()
                .anyMatch(diagnostic -> "COLUMN_LINEAGE_PARTIAL".equals(diagnostic.getCode())));
    }

    @Test
    public void preservesDerivedSourceStatusAfterSchemaDisambiguation() {
        ParseContext context = new ParseContext();
        context.getTableColumns().put("app.metadata", new LinkedHashSet<>(Collections.singletonList("key")));
        String sql = "WITH q AS (SELECT %s AS total FROM app.payments p JOIN app.fees f ON p.id = f.id) "
                + "SELECT total FROM q CROSS JOIN app.metadata m";
        LineageResult partial = LineSql.parse(String.format(sql, "p.amount + absent"), SqlDialect.SPARK, context);
        assertEquals(ColumnSourceStatus.PARTIAL, partial.getColumnLineage().get(0).getSourceStatus());
        assertEquals("app.payments.amount", columnName(partial.getColumnLineage().get(0).getSources().get(0)));
        assertTrue(partial.getDiagnostics().stream().anyMatch(d -> "COLUMN_LINEAGE_PARTIAL".equals(d.getCode())));

        LineageResult unresolved = LineSql.parse(String.format(sql, "absent"), SqlDialect.SPARK, context);
        assertEquals(ColumnSourceStatus.UNRESOLVED, unresolved.getColumnLineage().get(0).getSourceStatus());
        assertTrue(unresolved.getColumnLineage().get(0).getSources().isEmpty());

        LineageResult literal = LineSql.parse(String.format(sql, "7"), SqlDialect.SPARK, context);
        assertEquals(ColumnSourceStatus.SOURCE_FREE, literal.getColumnLineage().get(0).getSourceStatus());
        assertTrue(literal.getDiagnostics().toString(), literal.getDiagnostics().isEmpty());
    }

    @Test
    public void namesColumnsMissingFromAnUpstreamCteProjection() {
        String ctes = "WITH base AS (SELECT id%s FROM app.events), "
                + "ranked AS (SELECT *, ROW_NUMBER() OVER (ORDER BY id) AS rn FROM base) ";
        String select = "SELECT id, channel, platform FROM ranked ORDER BY rn";
        LineageResult incomplete = LineSql.parse(String.format(ctes, "") + select, SqlDialect.SPARK);

        assertEquals(1, incomplete.getColumnLineage().size());
        assertEquals("id", incomplete.getColumnLineage().get(0).getTarget().getName());
        assertTrue(incomplete.getDiagnostics().stream().anyMatch(diagnostic ->
                "COLUMN_LINEAGE_PARTIAL".equals(diagnostic.getCode())
                        && diagnostic.getMessage().contains("channel, platform")));

        LineageResult complete = LineSql.parse(String.format(ctes, ", channel, platform") + select, SqlDialect.SPARK);
        assertEquals(3, complete.getColumnLineage().size());
        assertEquals("app.events.channel", columnName(complete.getColumnLineage().get(1).getSources().get(0)));
        assertEquals("app.events.platform", columnName(complete.getColumnLineage().get(2).getSources().get(0)));
        assertTrue(complete.getDiagnostics().toString(), complete.getDiagnostics().isEmpty());
    }

    @Test
    public void preservesSourceFreeSparkPosexplodeOutputsThroughDerivedReads() {
        for (String generator : Arrays.asList("posexplode", "posexplode_outer")) {
            LineageResult result = LineSql.parse("SELECT pos, day_offset, date_add(DATE '2026-01-01', day_offset) AS day "
                    + "FROM (SELECT " + generator + "(sequence(1, 3)) AS (pos, day_offset)) dates", SqlDialect.SPARK);

            assertTrue(result.getInputTables().isEmpty());
            assertEquals(Arrays.asList("pos", "day_offset", "day"), result.getColumnLineage().stream()
                    .map(column -> column.getTarget().getName()).collect(Collectors.toList()));
            assertTrue(result.getColumnLineage().stream()
                    .allMatch(column -> column.getSourceStatus() == ColumnSourceStatus.SOURCE_FREE));
            assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        }
    }

    @Test
    public void resolvesSparkDeleteWhereColumnsAgainstTheTargetAndSubqueries() {
        LineageResult aliased = LineSql.parse("DELETE FROM app.orders AS o WHERE o.expired = true", SqlDialect.SPARK);
        assertEquals(Collections.singletonList("WHERE:app.orders.expired"), whereUsages(aliased));
        assertEquals(Collections.singletonList("app.orders"), aliased.getOutputTables().stream()
                .map(SparkDialectParserTest::tableName).collect(Collectors.toList()));
        assertTrue(aliased.getInputTables().isEmpty());

        LineageResult unqualified = LineSql.parse("DELETE FROM app.orders WHERE expired = true", SqlDialect.SPARK);
        assertEquals(Collections.singletonList("WHERE:app.orders.expired"), whereUsages(unqualified));

        LineageResult nested = LineSql.parse("DELETE FROM app.orders o WHERE o.order_id IN "
                + "(SELECT d.id FROM app.discarded d WHERE d.expired)", SqlDialect.SPARK);
        assertEquals(new LinkedHashSet<>(Arrays.asList("WHERE:app.orders.order_id", "WHERE:app.discarded.id",
                "WHERE:app.discarded.expired")), new LinkedHashSet<>(whereUsages(nested)));
        assertEquals(Collections.singletonList("app.discarded"), nested.getInputTables().stream()
                .map(SparkDialectParserTest::tableName).collect(Collectors.toList()));
    }

    @Test
    public void attributesUnqualifiedJoinPredicateColumnsOnlyWhenTheirOwnerCanBeResolved() {
        String sql = "SELECT l.id FROM app.left_events l JOIN app.right_events r ON l.id = r.id "
                + "WHERE amount > 0 AND r.active";
        LineageResult unknown = LineSql.parse(sql, SqlDialect.SPARK);
        assertEquals(Collections.singletonList("WHERE:app.right_events.active"), whereUsages(unknown));

        ParseContext known = new ParseContext();
        known.getTableColumns().put("app.left_events", new LinkedHashSet<>(Collections.singletonList("id")));
        known.getTableColumns().put("app.right_events", new LinkedHashSet<>(Arrays.asList("id", "amount", "active")));
        LineageResult resolved = LineSql.parse(sql, SqlDialect.SPARK, known);
        assertEquals(Arrays.asList("WHERE:app.right_events.amount", "WHERE:app.right_events.active"),
                whereUsages(resolved));

        known.getTableColumns().get("app.left_events").add("amount");
        LineageResult ambiguous = LineSql.parse(sql, SqlDialect.SPARK, known);
        assertEquals(Collections.singletonList("WHERE:app.right_events.active"), whereUsages(ambiguous));
    }

    private static List<String> whereUsages(LineageResult result) {
        return result.getColumnUsages().stream()
                .filter(usage -> usage.getType() == ColumnUsageType.WHERE)
                .map(SparkDialectParserTest::columnUsageName)
                .collect(Collectors.toList());
    }

    @Test
    public void resolvesUnqualifiedColumnUsingEvidenceFromQualifiedSparkProjections() {
        LineageResult result = LineSql.parse(
                "SELECT c.domain_id AS domain_id, COALESCE(s.service_domain_id, domain_id) AS service_domain_id "
                        + "FROM app.clients c LEFT JOIN app.services s ON c.id = s.client_id", SqlDialect.SPARK);

        assertEquals(2, result.getColumnLineage().size());
        assertEquals(Arrays.asList("app.services.service_domain_id", "app.clients.domain_id"),
                result.getColumnLineage().get(1).getSources().stream()
                        .map(SparkDialectParserTest::columnName).collect(Collectors.toList()));
        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
    }

    @Test
    public void leavesUnqualifiedSparkProjectionPartialWhenBothJoinedInputsExposeTheColumn() {
        LineageResult result = LineSql.parse(
                "SELECT c.domain_id AS client_domain, s.domain_id AS service_domain, "
                        + "COALESCE(s.service_domain_id, domain_id) AS resolved_domain "
                        + "FROM app.clients c LEFT JOIN app.services s ON c.id = s.client_id", SqlDialect.SPARK);

        assertEquals(3, result.getColumnLineage().size());
        assertEquals(Collections.singletonList("app.services.service_domain_id"),
                result.getColumnLineage().get(2).getSources().stream()
                        .map(SparkDialectParserTest::columnName).collect(Collectors.toList()));
        assertTrue(result.getDiagnostics().stream()
                .anyMatch(diagnostic -> "COLUMN_LINEAGE_PARTIAL".equals(diagnostic.getCode())));
    }

    @Test
    public void doesNotReportPartialLineageWhenBothDerivedJoinInputsResolve() {
        LineageResult result = LineSql.parse("SELECT (hits - prior_hits) / NULLIF(prior_hits, 0) AS rate, hits "
                + "FROM (SELECT COUNT(DISTINCT id) AS hits FROM app.events) current_window "
                + "JOIN (SELECT COUNT(DISTINCT id) AS prior_hits FROM app.events) previous_window",
                SqlDialect.SPARK);

        assertEquals(2, result.getColumnLineage().size());
        assertEquals("rate", result.getColumnLineage().get(0).getTarget().getName());
        assertEquals(Arrays.asList("app.events.id", "app.events.id"),
                result.getColumnLineage().get(0).getSources().stream()
                        .map(SparkDialectParserTest::columnName).collect(Collectors.toList()));
        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
    }

    @Test
    public void expandsUnnamedExpressionsThroughDerivedStars() {
        assertDerivedProjectionLineage("WITH c AS (SELECT id, price * qty FROM app.orders), "
                        + "d AS (SELECT * FROM c) SELECT * FROM d", "price*qty", "id");
        assertDerivedProjectionLineage("SELECT t.* FROM (SELECT id, price * qty FROM app.orders) t",
                "price*qty", "id");
    }

    @Test
    public void mapsDerivedAliasesToUnnamedExpressionsByPosition() {
        assertDerivedProjectionLineage("WITH c AS (SELECT id, price * qty FROM app.orders), "
                        + "d(order_id, total) AS (SELECT * FROM c) SELECT order_id, total FROM d",
                "total", "order_id");
        assertDerivedProjectionLineage("WITH c(total, order_id) AS (SELECT price * qty, id FROM app.orders) "
                        + "SELECT order_id, total FROM c", "total", "order_id");
        assertDerivedProjectionLineage("SELECT t.order_id, t.total "
                        + "FROM (SELECT id, price * qty FROM app.orders) t(order_id, total)",
                "total", "order_id");
    }

    @Test
    public void resolvesQualifiedUnnamedDerivedColumnToPhysicalSources() {
        LineageResult result = LineSql.parse(
                "SELECT t.`price*qty` FROM (SELECT price * qty FROM app.orders) t", SqlDialect.SPARK);

        assertEquals(1, result.getColumnLineage().size());
        assertEquals("price*qty", result.getColumnLineage().get(0).getTarget().getName());
        assertEquals(Arrays.asList("app.orders.price", "app.orders.qty"),
                result.getColumnLineage().get(0).getSources().stream()
                        .map(SparkDialectParserTest::columnName).collect(Collectors.toList()));
        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
    }

    private static void assertDerivedProjectionLineage(String sql, String expressionName, String idName) {
        LineageResult result = LineSql.parse(sql, SqlDialect.SPARK);

        assertEquals(sql, 2, result.getColumnLineage().size());
        assertEquals(sql, idName, result.getColumnLineage().get(0).getTarget().getName());
        assertEquals(sql, Collections.singletonList("app.orders.id"),
                result.getColumnLineage().get(0).getSources().stream()
                        .map(SparkDialectParserTest::columnName).collect(Collectors.toList()));
        assertEquals(sql, expressionName, result.getColumnLineage().get(1).getTarget().getName());
        assertEquals(sql, Arrays.asList("app.orders.price", "app.orders.qty"),
                result.getColumnLineage().get(1).getSources().stream()
                        .map(SparkDialectParserTest::columnName).collect(Collectors.toList()));
        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
    }

    @Test(timeout = 30000)
    public void parsesWideNestedCtesWithSharedSourceTables() {
        int width = 768;
        int depth = 12;
        StringBuilder sql = new StringBuilder("WITH stage_0 AS (SELECT ");
        for (int column = 0; column < width; column++) {
            if (column > 0) sql.append(", ");
            sql.append("COALESCE(a.v").append(column).append(", b.v").append(column)
                    .append(", 0) AS c").append(column);
        }
        sql.append(" FROM sample.events a JOIN sample.adjustments b ON a.id = b.id)");
        for (int stage = 1; stage < depth; stage++) {
            sql.append(", stage_").append(stage).append(" AS (SELECT ");
            for (int column = 0; column < width; column++) {
                if (column > 0) sql.append(", ");
                sql.append("c").append(column).append(" + c").append((column + 1) % width)
                        .append(" AS c").append(column);
            }
            sql.append(" FROM stage_").append(stage - 1).append(")");
        }
        sql.append(" SELECT ");
        for (int column = 0; column < width; column++) {
            if (column > 0) sql.append(", ");
            sql.append("c").append(column);
        }
        sql.append(" FROM stage_").append(depth - 1);

        LineageResult result = LineSql.parse(sql.toString());
        assertEquals(2, result.getInputTables().size());
        assertEquals(width, result.getColumnLineage().size());
        assertTrue(result.getDiagnostics().isEmpty());
        // Each stage adds one adjacent source column, across both physical tables.
        for (int column = 0; column < width; column++) {
            Set<String> expected = new LinkedHashSet<>();
            for (int offset = 0; offset < depth; offset++) {
                expected.add("events.v" + ((column + offset) % width));
                expected.add("adjustments.v" + ((column + offset) % width));
            }
            Set<String> actual = result.getColumnLineage().get(column).getSources().stream()
                    .map(ref -> ref.getTable().getName() + "." + ref.getName())
                    .collect(Collectors.toCollection(LinkedHashSet::new));
            assertEquals("c" + column, expected, actual);
        }
    }

    @Test
    public void expandsKnownLiteralSessionVariablesWithoutSharingDefaultContexts() {
        List<LineageResult> results = LineSql.parseScript(sqlCase("script_execute_immediate_literal_variable"));
        assertEquals(4, results.size());
        assertEquals(StatementType.SELECT, results.get(1).getStatementType());
        assertEquals("events", results.get(1).getColumnLineage().get(0).getSources().get(0).getTable().getName());
        assertEquals(StatementType.INSERT, results.get(3).getStatementType());
        assertEquals("daily", results.get(3).getColumnLineage().get(0).getTarget().getTable().getName());
        assertEquals("sales", results.get(3).getColumnLineage().get(0).getSources().get(0).getTable().getName());
        assertDiagnostics("fresh context", singletonTextArray("DYNAMIC_SQL_NOT_EXPANDED"),
                LineSql.parse("EXECUTE IMMEDIATE command_text"));
    }

    @Test
    public void clearsStaticValuesAfterComputedAssignmentsIntoAndDrop() {
        List<LineageResult> results = LineSql.parseScript(sqlCase("script_execute_immediate_invalidated_variable"));
        assertEquals(9, results.size());
        for (int index : new int[]{2, 6, 8}) {
            assertDiagnostics("unresolved variable at statement " + index,
                    singletonTextArray("DYNAMIC_SQL_NOT_EXPANDED"), results.get(index));
            assertTrue(results.get(index).getInputTables().isEmpty());
        }
        assertEquals("active", results.get(4).getColumnLineage().get(0).getSources().get(0).getTable().getName());
    }

    @Test
    public void parsesSelectInputTable() {
        LineageResult result = LineSql.parse(sqlCase("select_basic"));

        assertEquals(SqlDialect.SPARK, result.getDialect());
        assertEquals(StatementType.SELECT, result.getStatementType());
        assertEquals(1, result.getInputTables().size());
        assertEquals("ods", result.getInputTables().get(0).getSchema());
        assertEquals("users", result.getInputTables().get(0).getName());
        assertTrue(result.getOutputTables().isEmpty());
    }

    @Test
    public void parsesInsertInputAndOutputTables() {
        LineageResult result = LineSql.parse(sqlCase("insert_overwrite"));

        assertEquals(StatementType.INSERT, result.getStatementType());
        assertEquals("ads", result.getOutputTables().get(0).getSchema());
        assertEquals("user_summary", result.getOutputTables().get(0).getName());
        assertEquals("ods", result.getInputTables().get(0).getSchema());
        assertEquals("users", result.getInputTables().get(0).getName());
    }

    @Test
    public void parsesScriptStatements() {
        List<LineageResult> results = LineSql.parseScript(sqlCase("script_semicolon"));

        assertEquals(2, results.size());
        assertEquals(StatementType.SELECT, results.get(0).getStatementType());
        assertEquals(StatementType.CREATE_TABLE_AS_SELECT, results.get(1).getStatementType());
        assertEquals("b", results.get(1).getOutputTables().get(0).getName());
    }

    @Test
    public void parsesJoinInputTables() {
        LineageResult result = LineSql.parse(sqlCase("join_basic"));

        assertEquals(StatementType.SELECT, result.getStatementType());
        assertEquals(2, result.getInputTables().size());
        assertEquals("users", result.getInputTables().get(0).getName());
        assertEquals("orders", result.getInputTables().get(1).getName());
    }

    @Test
    public void parsesCreateViewOutputTable() {
        LineageResult result = LineSql.parse(sqlCase("create_view"));

        assertEquals(StatementType.CREATE_VIEW, result.getStatementType());
        assertEquals("mart", result.getOutputTables().get(0).getSchema());
        assertEquals("v_users", result.getOutputTables().get(0).getName());
        assertEquals("users", result.getInputTables().get(0).getName());
    }

    @Test
    public void reportsParseErrorsAsDiagnostics() {
        LineageResult result = LineSql.parse(sqlCase("parse_error"));

        assertEquals(SqlDialect.SPARK, result.getDialect());
        assertEquals(1, result.getDiagnostics().size());
        assertEquals("SPARK_PARSE_ERROR", result.getDiagnostics().get(0).getCode());
    }

    @Test
    public void extractsPartialTableLineageOnParseError() {
        LineageResult result = LineSql.parse(
                "select id, name from ods.users where dt = '${yyyy-MM-dd}' and");

        assertEquals(SqlDialect.SPARK, result.getDialect());
        assertEquals(StatementType.SELECT, result.getStatementType());
        assertEquals("SPARK_PARSE_ERROR", result.getDiagnostics().get(0).getCode());
        assertEquals("ods.users", tableNames(result.getInputTables()).get(0));
    }

    @Test
    public void partialSparkTableLineageIgnoresFromInsideExpressions() {
        List<String> expressions = Arrays.asList(
                "extract(YEAR FROM e.occurred_at)",
                "trim(BOTH e.padding FROM e.label)",
                "substring(e.label FROM e.offset_value)",
                "overlay(e.label PLACING e.replacement FROM e.offset_value)",
                "e.left_value IS DISTINCT FROM e.right_value",
                "extract(YEAR FROM (SELECT MAX(ts) FROM app.audit))");
        for (String expression : expressions) {
            LineageResult result = LineSql.parse("SELECT " + expression + " FROM app.events e WHERE e.id =",
                    SqlDialect.SPARK);
            List<String> expected = expression.contains("app.audit")
                    ? Arrays.asList("app.audit", "app.events") : Collections.singletonList("app.events");
            assertEquals(expression, expected, result.getInputTables().stream()
                    .map(SparkDialectParserTest::tableName).collect(Collectors.toList()));
            assertTrue(result.getDiagnostics().stream().anyMatch(d -> "SPARK_PARSE_ERROR".equals(d.getCode())));
        }

        LineageResult commented = new SparkDialectParser().parse(
                "SELECT /* 😀 */ EXTRACT(YEAR FROM e.occurred_at) FROM app.events e WHERE e.id =",
                ParseOptions.defaults(), new ParseContext());
        assertEquals(Collections.singletonList("app.events"), commented.getInputTables().stream()
                .map(SparkDialectParserTest::tableName).collect(Collectors.toList()));
    }

    @Test
    public void partialTableLineageIgnoresSqlTextInLiteralsAndIdentifiers() {
        String sql = "SELECT '🙂 FROM app.fake_source', \"JOIN app.fake_join\", "
                + "`FROM app.fake_identifier`, 'CREATE TABLE app.fake_target' FROM app.orders "
                + "/* explanation /* nested */ JOIN app.fake_comment */ WHERE id =";
        LineageResult result = LineSql.parse(sql, SqlDialect.SPARK);
        assertEquals(StatementType.SELECT, result.getStatementType());
        assertEquals("SPARK_PARSE_ERROR", result.getDiagnostics().get(0).getCode());
        assertEquals(Collections.singletonList("app.orders"), tableNames(result.getInputTables()));
        assertTrue(result.getOutputTables().isEmpty());
    }

    @Test
    public void partialTableLineageKeepsPhysicalInputsOutsideCteScope() {
        String suffix = " WHERE id =";
        LineageResult nested = LineSql.parse("WITH stage AS (SELECT id FROM app.orders), "
                + "filtered AS (SELECT id FROM stage) SELECT id FROM filtered" + suffix, SqlDialect.SPARK);
        assertEquals("SPARK_PARSE_ERROR", nested.getDiagnostics().get(0).getCode());
        assertEquals(Collections.singletonList("app.orders"), tableNames(nested.getInputTables()));

        LineageResult physical = LineSql.parse("WITH stage AS (SELECT id FROM stage) "
                + "SELECT id FROM stage" + suffix, SqlDialect.SPARK);
        assertEquals(Collections.singletonList("stage"), tableNames(physical.getInputTables()));

        LineageResult qualified = LineSql.parse("WITH stage AS (SELECT id FROM app.orders) "
                + "SELECT app.stage.id FROM app.stage JOIN stage ON app.stage.id = stage.id" + suffix, SqlDialect.SPARK);
        assertEquals(Arrays.asList("app.orders", "app.stage"), tableNames(qualified.getInputTables()));

        LineageResult separateScope = LineSql.parse("SELECT id FROM (WITH stage AS (SELECT id FROM app.orders) "
                + "SELECT id FROM stage) q UNION ALL SELECT id FROM stage" + suffix, SqlDialect.SPARK);
        assertEquals(Arrays.asList("app.orders", "stage"), tableNames(separateScope.getInputTables()));
    }

    @Test
    public void parsesMergeIntoTable() {
        LineageResult result = LineSql.parse(sqlCase("merge_into"));

        assertEquals(StatementType.MERGE, result.getStatementType());
        assertEquals("ads", result.getOutputTables().get(0).getSchema());
        assertEquals("users", result.getOutputTables().get(0).getName());
        assertEquals("ods", result.getInputTables().get(0).getSchema());
    }

    @Test
    public void cacheExistingTableDoesNotRequireProjectedColumnLineage() {
        for (String sql : Arrays.asList("CACHE TABLE sales.orders",
                "CACHE LAZY TABLE sales.orders OPTIONS ('storageLevel' = 'MEMORY_ONLY')")) {
            LineageResult result = LineSql.parse(sql, SqlDialect.SPARK);
            assertEquals(StatementType.CACHE_TABLE, result.getStatementType());
            assertEquals(Arrays.asList("sales.orders"), tableNames(result.getOutputTables()));
            assertTrue(result.getColumnLineage().isEmpty());
            assertTrue(result.getDiagnostics().isEmpty());
        }

        LineageResult query = LineSql.parse("CACHE TABLE cached AS SELECT id FROM sales.orders",
                SqlDialect.SPARK);
        assertEquals(Arrays.asList("sales.orders"), tableNames(query.getInputTables()));
        assertEquals(1, query.getColumnLineage().size());
        assertTrue(query.getDiagnostics().isEmpty());

        LineageResult unresolved = LineSql.parse("CACHE TABLE cached AS SELECT unknown_alias.id "
                + "FROM sales.orders AS o JOIN sales.accounts AS a ON o.id = a.id", SqlDialect.SPARK);
        assertEquals(1, unresolved.getUnresolvedColumns().size());
        assertTrue(unresolved.getDiagnostics().stream()
                .anyMatch(diagnostic -> "COLUMN_LINEAGE_PARTIAL".equals(diagnostic.getCode())));
        assertFalse(unresolved.getDiagnostics().stream()
                .anyMatch(diagnostic -> "COLUMN_LINEAGE_NOT_IMPLEMENTED".equals(diagnostic.getCode())));
    }

    @Test
    public void distinguishesUnresolvableSparkProjectionsFromUnsupportedShapes() {
        LineageResult unresolved = LineSql.parse("SELECT shared FROM sales.orders o "
                + "JOIN sales.accounts a ON o.account_id = a.id", SqlDialect.SPARK);
        assertEquals(1, unresolved.getUnresolvedColumns().size());
        assertEquals(ColumnSourceStatus.UNRESOLVED, unresolved.getUnresolvedColumns().get(0).getSourceStatus());
        assertEquals(Collections.singletonList("COLUMN_LINEAGE_PARTIAL"), unresolved.getDiagnostics().stream()
                .map(diagnostic -> diagnostic.getCode()).collect(Collectors.toList()));

        LineageResult unsupported = LineSql.parse("TABLE sales.orders", SqlDialect.SPARK);
        assertEquals(Collections.singletonList("COLUMN_LINEAGE_NOT_IMPLEMENTED"), unsupported.getDiagnostics().stream()
                .map(diagnostic -> diagnostic.getCode()).collect(Collectors.toList()));
    }

    @Test
    public void retainsNamesForParenthesizedDirectColumnsAcrossDerivedRelations() {
        for (String projection : Arrays.asList("(id)", "((o.id))", "(((o.`id`)))")) {
            String sql = "SELECT stage.id FROM (SELECT DISTINCT " + projection + " FROM sales.orders o) stage "
                    + "JOIN sales.customers c ON stage.id = c.id";
            LineageResult result = LineSql.parse(sql, SqlDialect.SPARK);
            assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
            assertEquals(1, result.getColumnLineage().size());
            assertEquals("id", result.getColumnLineage().get(0).getTarget().getName());
            assertEquals("sales.orders.id", columnName(result.getColumnLineage().get(0).getSources().get(0)));
        }

        LineageResult write = LineSql.parse("WITH stage AS (SELECT DISTINCT ((o.id)) FROM sales.orders o) "
                + "INSERT INTO mart.summary (order_id) SELECT id FROM stage", SqlDialect.SPARK);
        assertEquals("mart.summary.order_id", columnName(write.getColumnLineage().get(0).getTarget()));
        assertEquals("sales.orders.id", columnName(write.getColumnLineage().get(0).getSources().get(0)));

        LineageResult computed = LineSql.parse("SELECT stage.id FROM "
                + "(SELECT (o.id + 1) FROM sales.orders o) stage", SqlDialect.SPARK);
        assertTrue(computed.getColumnLineage().isEmpty());
        assertEquals(ColumnSourceStatus.UNRESOLVED, computed.getUnresolvedColumns().get(0).getSourceStatus());
    }

    @Test
    public void parsesCacheTableAsSelect() {
        LineageResult result = LineSql.parse(sqlCase("cache_table_as_select"));

        assertEquals(SqlDialect.SPARK, result.getDialect());
        assertEquals(StatementType.CACHE_TABLE, result.getStatementType());
        assertEquals("users", result.getInputTables().get(0).getName());
        assertEquals("cached_users", result.getOutputTables().get(0).getName());
        assertTrue(result.getDiagnostics().stream().noneMatch(d -> "SPARK_PARSE_ERROR".equals(d.getCode())));
    }

    @Test
    public void propagatesTemporaryViewAcrossScript() {
        List<LineageResult> results = LineSql.parseScript(sqlCase("script_temp_view_lineage"));

        assertEquals(2, results.size());
        assertEquals(StatementType.CREATE_VIEW, results.get(0).getStatementType());
        assertEquals(StatementType.INSERT, results.get(1).getStatementType());
        assertEquals("ods.users", tableNames(results.get(1).getInputTables()).get(0));
        assertEquals("ads.user_summary", tableNames(results.get(1).getOutputTables()).get(0));
        assertEquals(2, results.get(1).getColumnLineage().size());
        assertEquals("ads.user_summary.user_id", columnName(results.get(1).getColumnLineage().get(0).getTarget()));
        assertEquals("ods.users.id", columnName(results.get(1).getColumnLineage().get(0).getSources().get(0)));
        assertEquals("ads.user_summary.user_name", columnName(results.get(1).getColumnLineage().get(1).getTarget()));
        assertEquals("ods.users.name", columnName(results.get(1).getColumnLineage().get(1).getSources().get(0)));
    }

    @Test
    public void continuesAfterBadSqlInScript() {
        List<LineageResult> results = LineSql.parseScript(sqlCase("script_bad_sql_recovery"));

        assertEquals(2, results.size());
        assertDiagnostics("script_bad_sql_recovery", singletonTextArray("SPARK_PARSE_ERROR"), results.get(0));
        assertEquals(StatementType.SELECT, results.get(1).getStatementType());
        assertEquals("ods.users", tableNames(results.get(1).getInputTables()).get(0));
    }

    @Test
    public void dropsTemporaryViewFromScriptContext() {
        List<LineageResult> results = LineSql.parseScript(sqlCase("script_drop_temp_view"));

        assertEquals(3, results.size());
        assertEquals(StatementType.CREATE_VIEW, results.get(0).getStatementType());
        assertEquals(StatementType.DROP_VIEW, results.get(1).getStatementType());
        assertEquals(StatementType.SELECT, results.get(2).getStatementType());
        assertEquals("tmp_users", tableNames(results.get(2).getInputTables()).get(0));
    }

    @Test
    public void propagatesCacheTableAcrossScript() {
        List<LineageResult> results = LineSql.parseScript(sqlCase("script_cache_table_lineage"));

        assertEquals(2, results.size());
        assertEquals(StatementType.CACHE_TABLE, results.get(0).getStatementType());
        assertEquals(StatementType.INSERT, results.get(1).getStatementType());
        assertEquals("ods.users", tableNames(results.get(1).getInputTables()).get(0));
        assertEquals("ads.cached_user_summary", tableNames(results.get(1).getOutputTables()).get(0));
        assertEquals("ads.cached_user_summary.user_id", columnName(results.get(1).getColumnLineage().get(0).getTarget()));
        assertEquals("ods.users.id", columnName(results.get(1).getColumnLineage().get(0).getSources().get(0)));
    }

    @Test
    public void representsTableStarColumnLineageWithoutMetadata() {
        LineageResult result = LineSql.parse("select * from ods.users");

        assertEquals(StatementType.SELECT, result.getStatementType());
        assertEquals(1, result.getColumnLineage().size());
        assertEquals("*.ods.users.*", result.getColumnLineage().get(0).getExpression() + "."
                + columnName(result.getColumnLineage().get(0).getSources().get(0)));
    }

    @Test
    public void expandsAliasedSubqueryStarColumnLineage() {
        LineageResult result = LineSql.parse(
                "select u.* from (select id as user_id, name from ods.users) u");

        assertEquals(2, result.getColumnLineage().size());
        assertEquals("user_id", columnName(result.getColumnLineage().get(0).getTarget()));
        assertEquals("ods.users.id", columnName(result.getColumnLineage().get(0).getSources().get(0)));
        assertEquals("name", columnName(result.getColumnLineage().get(1).getTarget()));
        assertEquals("ods.users.name", columnName(result.getColumnLineage().get(1).getSources().get(0)));
    }

    @Test
    public void expandsAQualifiedDerivedWildcardUsingAVerifiedSourceOrder() {
        String sql = "SELECT d.*, r.status FROM (SELECT * FROM app.events WHERE active = 1) d "
                + "JOIN app.labels r ON d.event_id = r.event_id";
        ParseContext context = new ParseContext();
        context.getTableColumns().put("app.events", new LinkedHashSet<>(Arrays.asList("event_id", "amount", "active")));
        LineageResult result = new SparkDialectParser().parse(sql, ParseOptions.defaults(), context);
        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertEquals(Arrays.asList("event_id", "amount", "active", "status"), result.getColumnLineage().stream()
                .map(column -> column.getTarget().getName()).collect(Collectors.toList()));
        assertEquals(new TableRef(null, "app", "events"), result.getColumnLineage().get(1).getSources().get(0).getTable());
        assertEquals("amount", result.getColumnLineage().get(1).getSources().get(0).getName());
    }

    @Test
    public void preservesQualifiedDerivedWildcardWithoutAProvenOrder() {
        String sql = "SELECT d.* FROM (SELECT * FROM app.events) d";
        ParseContext context = new ParseContext();
        context.getTableColumns().put("app.events", new HashSet<>(Arrays.asList("event_id", "amount", "active")));
        LineageResult result = new SparkDialectParser().parse(sql, ParseOptions.defaults(), context);
        assertEquals(1, result.getColumnLineage().size());
        assertEquals("*", result.getColumnLineage().get(0).getTarget().getName());
        assertEquals("*", result.getColumnLineage().get(0).getSources().get(0).getName());
    }

    @Test
    public void preservesTheUnexpandedShapeOfAnInnerWildcardWithExclusions() {
        String sql = "SELECT d.* FROM (SELECT * EXCEPT (amount) FROM app.events) d";
        ParseContext context = new ParseContext();
        context.getTableColumns().put("app.events", new LinkedHashSet<>(Arrays.asList("event_id", "amount", "active")));
        LineageResult result = new SparkDialectParser().parse(sql, ParseOptions.defaults(), context);
        assertEquals(1, result.getColumnLineage().size());
        assertEquals("*", result.getColumnLineage().get(0).getTarget().getName());
        assertEquals(ColumnSourceStatus.UNKNOWN, result.getColumnLineage().get(0).getSourceStatus());
    }

    @Test
    public void expandsCteStarColumnLineage() {
        LineageResult result = LineSql.parse(
                "with u as (select id as user_id, name from ods.users) select * from u");

        assertEquals(2, result.getColumnLineage().size());
        assertEquals("user_id", columnName(result.getColumnLineage().get(0).getTarget()));
        assertEquals("ods.users.id", columnName(result.getColumnLineage().get(0).getSources().get(0)));
        assertEquals("name", columnName(result.getColumnLineage().get(1).getTarget()));
        assertEquals("ods.users.name", columnName(result.getColumnLineage().get(1).getSources().get(0)));
    }

    @Test
    public void resolvesDerivedColumnsCaseInsensitively() {
        LineageResult result = LineSql.parse(
                "with u as (select id as User_ID from ods.users) select user_id from u");

        assertEquals(1, result.getColumnLineage().size());
        assertEquals("user_id", columnName(result.getColumnLineage().get(0).getTarget()));
        assertEquals("ods.users.id", columnName(result.getColumnLineage().get(0).getSources().get(0)));
    }

    @Test
    public void preservesKnownDerivedColumnsWhenStarAlsoCarriesUnknownTableColumns() {
        LineageResult result = LineSql.parse(
                "select user_id "
                        + "from ("
                        + "select *, upper(name) as upper_name "
                        + "from (select id as user_id, name from ods.users) u "
                        + "left join dim.regions r on u.user_id = r.user_id"
                        + ") s");

        assertTrue(result.getColumnLineage().size() >= 1);
        assertEquals("user_id", columnName(result.getColumnLineage().get(0).getTarget()));
        assertEquals("ods.users.id", columnName(result.getColumnLineage().get(0).getSources().get(0)));
    }

    @Test
    public void resolvesGeneratedColumnsCaseInsensitively() {
        LineageResult result = LineSql.parse(
                "select item from ods.orders lateral view explode(items) e as Item");

        assertEquals(1, result.getColumnLineage().size());
        assertEquals("item", columnName(result.getColumnLineage().get(0).getTarget()));
        assertEquals("ods.orders.items", columnName(result.getColumnLineage().get(0).getSources().get(0)));
    }

    @Test
    public void resolvesUnqualifiedProjectionFromUniqueDerivedRelationColumn() {
        LineageResult result = LineSql.parse(
                "select user_id, amount "
                        + "from (select id as user_id from ods.users) u "
                        + "join (select amount from dwd.orders) o on u.user_id = o.amount");

        assertEquals(2, result.getColumnLineage().size());
        assertEquals("user_id", columnName(result.getColumnLineage().get(0).getTarget()));
        assertEquals("ods.users.id", columnName(result.getColumnLineage().get(0).getSources().get(0)));
        assertEquals("amount", columnName(result.getColumnLineage().get(1).getTarget()));
        assertEquals("dwd.orders.amount", columnName(result.getColumnLineage().get(1).getSources().get(0)));
    }

    @Test
    public void resolvesUnqualifiedProjectionFromUniqueBaseTableWhenDerivedColumnsAreKnown() {
        LineageResult result = LineSql.parse(
                "select id, name "
                        + "from ods.users u "
                        + "join (select order_id from dwd.orders) o on u.id = o.order_id");

        assertEquals(2, result.getColumnLineage().size());
        assertEquals("id", columnName(result.getColumnLineage().get(0).getTarget()));
        assertEquals("ods.users.id", columnName(result.getColumnLineage().get(0).getSources().get(0)));
        assertEquals("name", columnName(result.getColumnLineage().get(1).getTarget()));
        assertEquals("ods.users.name", columnName(result.getColumnLineage().get(1).getSources().get(0)));
    }

    @Test
    public void keepsUnqualifiedProjectionUnresolvedWhenDerivedRelationMayExposeColumn() {
        LineageResult result = LineSql.parse(
                "select id "
                        + "from ods.users u "
                        + "join (select id from dwd.orders) o on u.id = o.id");

        assertTrue(result.getColumnLineage().isEmpty());
    }

    @Test
    public void keepsUnqualifiedProjectionAmbiguousAcrossDerivedRelations() {
        LineageResult result = LineSql.parse(
                "select id "
                        + "from (select id from ods.users) u "
                        + "join (select id from dwd.orders) o on u.id = o.id");

        assertTrue(result.getColumnLineage().isEmpty());
    }

    @Test
    public void resolvesUnqualifiedProjectionFromUniqueDerivedWildcardSource() {
        LineageResult result = LineSql.parse(
                "select score "
                        + "from (select * from ods.events) e "
                        + "left join (select vin as vin_r from dim.vehicles) v on e.vin = v.vin_r");

        assertEquals(1, result.getColumnLineage().size());
        assertEquals("score", columnName(result.getColumnLineage().get(0).getTarget()));
        assertEquals("ods.events.score", columnName(result.getColumnLineage().get(0).getSources().get(0)));
    }

    @Test
    public void prefersExplicitDerivedColumnsOverAdjacentWildcardSources() {
        LineageResult result = LineSql.parse(
                "select vehicle_category_code, level_1_channel_code "
                        + "from (select vehicle_category_code, appoint_code from dwd.test_drive) t_test "
                        + "left join (select * from dwd.appoint_relation) t_appoint "
                        + "on t_test.appoint_code = t_appoint.appoint_code "
                        + "left join (select channel_code, first_channel_tag_code as level_1_channel_code "
                        + "from dim.channel) t2 on t_appoint.channel_code = t2.channel_code");

        assertEquals(2, result.getColumnLineage().size());
        assertEquals("vehicle_category_code", columnName(result.getColumnLineage().get(0).getTarget()));
        assertEquals("dwd.test_drive.vehicle_category_code", columnName(result.getColumnLineage().get(0).getSources().get(0)));
        assertEquals("level_1_channel_code", columnName(result.getColumnLineage().get(1).getTarget()));
        assertEquals("dim.channel.first_channel_tag_code", columnName(result.getColumnLineage().get(1).getSources().get(0)));
    }

    @Test
    public void doesNotPreferAnExplicitDerivedColumnOverAKnownWildcardCollision() {
        String sql = "SELECT score FROM (SELECT amount AS score FROM app.sales) known "
                + "JOIN (SELECT * FROM app.other) wildcard ON 1 = 1";
        ParseContext context = new ParseContext();
        context.getTableColumns().put("app.other", new LinkedHashSet<>(Arrays.asList("id", "SCORE")));
        LineageResult ambiguous = LineSql.parse(sql, SqlDialect.SPARK, context);
        assertTrue(ambiguous.getColumnLineage().get(0).getSources().isEmpty());
        assertEquals(ColumnSourceStatus.UNRESOLVED, ambiguous.getColumnLineage().get(0).getSourceStatus());
        assertTrue(ambiguous.getDiagnostics().stream().anyMatch(d -> "COLUMN_LINEAGE_PARTIAL".equals(d.getCode())));

        context.getTableColumns().get("app.other").remove("SCORE");
        LineageResult unique = LineSql.parse(sql, SqlDialect.SPARK, context);
        assertEquals("app.sales.amount", columnName(unique.getColumnLineage().get(0).getSources().get(0)));
    }

    @Test
    public void resolvesDistinctColumnsAcrossSparkDerivedRelationsWithTheSameAlias() {
        String from = " FROM (SELECT amount AS cost FROM app.sales) q "
                + "CROSS JOIN (SELECT score FROM app.ratings) q";
        for (String select : Arrays.asList("SELECT q.cost, q.score", "SELECT q.*")) {
            LineageResult result = LineSql.parse(select + from, SqlDialect.SPARK);
            assertEquals(Arrays.asList("cost", "score"), result.getColumnLineage().stream()
                    .map(column -> column.getTarget().getName()).collect(Collectors.toList()));
            assertEquals(Arrays.asList("app.sales.amount", "app.ratings.score"), result.getColumnLineage().stream()
                    .map(column -> columnName(column.getSources().get(0))).collect(Collectors.toList()));
        }
    }

    @Test
    public void retainsSparkCteWhenALocalDerivedAliasUsesTheSameName() {
        LineageResult result = LineSql.parse("WITH q AS (SELECT score FROM app.ratings) "
                + "SELECT q.cost, q.score FROM (SELECT amount AS cost FROM app.sales) q CROSS JOIN q", SqlDialect.SPARK);
        assertEquals(Arrays.asList("app.sales.amount", "app.ratings.score"), result.getColumnLineage().stream()
                .map(column -> columnName(column.getSources().get(0))).collect(Collectors.toList()));
    }

    @Test
    public void keepsDuplicateQualifiedSparkColumnsUnresolvedUnderASharedAlias() {
        LineageResult result = LineSql.parse("SELECT q.score FROM (SELECT amount AS score FROM app.sales) q "
                + "CROSS JOIN (SELECT score FROM app.ratings) q", SqlDialect.SPARK);
        assertEquals(ColumnSourceStatus.UNRESOLVED, result.getColumnLineage().get(0).getSourceStatus());
        assertTrue(result.getColumnLineage().get(0).getSources().isEmpty());
        assertTrue(result.getDiagnostics().stream().anyMatch(d -> "COLUMN_LINEAGE_PARTIAL".equals(d.getCode())));
    }

    @Test
    public void checksWildcardCollisionInTheSameScopeAndHonorsExclusion() {
        ParseContext context = new ParseContext();
        context.getTableColumns().put("app.sales", new LinkedHashSet<>(Arrays.asList("amount", "score")));
        String sql = "SELECT s.score FROM (SELECT %s, amount AS score FROM app.sales) s";
        LineageResult ambiguous = LineSql.parse(String.format(sql, "*"), SqlDialect.SPARK, context);
        assertEquals(ColumnSourceStatus.UNRESOLVED, ambiguous.getColumnLineage().get(0).getSourceStatus());
        LineageResult excluded = LineSql.parse(String.format(sql, "* EXCEPT (score)"), SqlDialect.SPARK, context);
        assertEquals("app.sales.amount", columnName(excluded.getColumnLineage().get(0).getSources().get(0)));
    }

    @Test
    public void resolvesBacktickQualifiedDirectProjection() {
        LineageResult result = LineSql.parse(
                "select t1.`department_id`, t2.`department_name` "
                        + "from eps_ods.ods_coa_staff_df t1 "
                        + "left join eps_dim.dim_coa_departments_wide_df t2 "
                        + "on t1.department_id = t2.department_id");

        assertEquals(2, result.getColumnLineage().size());
        assertEquals("department_id", columnName(result.getColumnLineage().get(0).getTarget()));
        assertEquals("eps_ods.ods_coa_staff_df.department_id", columnName(result.getColumnLineage().get(0).getSources().get(0)));
        assertEquals("department_name", columnName(result.getColumnLineage().get(1).getTarget()));
        assertEquals("eps_dim.dim_coa_departments_wide_df.department_name", columnName(result.getColumnLineage().get(1).getSources().get(0)));
    }

    @Test
    public void keepsUnqualifiedProjectionAmbiguousAcrossDerivedWildcards() {
        LineageResult result = LineSql.parse(
                "select amount "
                        + "from (select * from ods.users) u "
                        + "join (select * from dwd.orders) o on u.id = o.user_id");

        assertTrue(result.getColumnLineage().isEmpty());
    }

    @Test
    public void bindsImplicitInsertColumnsInVerifiedTargetOrder() {
        ParseContext context = new ParseContext();
        context.getTableColumns().put("mart.sales", new LinkedHashSet<>(Arrays.asList("event_id", "net_amount", "batch")));
        LineageResult result = LineSql.parse("INSERT INTO mart.sales SELECT o.id AS input_id, o.amount + 1, 'daily' AS label "
                + "FROM app.orders o", SqlDialect.SPARK, context);

        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertEquals(Arrays.asList("mart.sales.event_id", "mart.sales.net_amount", "mart.sales.batch"),
                result.getColumnLineage().stream().map(column -> columnName(column.getTarget())).collect(Collectors.toList()));
        assertEquals("app.orders.id", columnName(result.getColumnLineage().get(0).getSources().get(0)));
        assertEquals("app.orders.amount", columnName(result.getColumnLineage().get(1).getSources().get(0)));
        assertEquals(ColumnSourceStatus.SOURCE_FREE, result.getColumnLineage().get(2).getSourceStatus());
    }

    @Test
    public void preservesTheProjectionWhenImplicitInsertWidthDisagreesWithTheTargetSchema() {
        ParseContext context = new ParseContext();
        context.getTableColumns().put("mart.sales", new LinkedHashSet<>(Arrays.asList("event_id", "net_amount")));
        LineageResult result = LineSql.parse("INSERT INTO mart.sales SELECT id AS original_id FROM app.orders",
                SqlDialect.SPARK, context);

        assertEquals("mart.sales.original_id", columnName(result.getColumnLineage().get(0).getTarget()));
        assertEquals("app.orders.id", columnName(result.getColumnLineage().get(0).getSources().get(0)));
        assertTrue(result.getDiagnostics().stream().anyMatch(d -> "COLUMN_LINEAGE_INSERT_TARGET_WIDTH_MISMATCH".equals(d.getCode())));
    }

    @Test
    public void doesNotOverrideNamedInsertColumnsOrInferOrderFromAnUnorderedSchema() {
        ParseContext context = new ParseContext();
        context.getTableColumns().put("mart.sales", new LinkedHashSet<>(Arrays.asList("event_id", "net_amount")));
        LineageResult explicit = LineSql.parse("INSERT INTO mart.sales (net_amount) SELECT amount FROM app.orders",
                SqlDialect.SPARK, context);
        assertTrue(explicit.getDiagnostics().isEmpty());
        assertEquals("mart.sales.net_amount", columnName(explicit.getColumnLineage().get(0).getTarget()));

        LineageResult byName = LineSql.parse("INSERT INTO mart.sales BY NAME SELECT amount AS net_amount, id AS event_id "
                + "FROM app.orders", SqlDialect.SPARK, context);
        assertTrue(byName.getDiagnostics().isEmpty());
        assertEquals("mart.sales.net_amount", columnName(byName.getColumnLineage().get(0).getTarget()));

        context.getTableColumns().put("mart.sales", new HashSet<>(Arrays.asList("event_id", "net_amount")));
        LineageResult unordered = LineSql.parse("INSERT INTO mart.sales SELECT id AS original_id, amount FROM app.orders",
                SqlDialect.SPARK, context);
        assertEquals("mart.sales.original_id", columnName(unordered.getColumnLineage().get(0).getTarget()));
    }

    @Test
    public void alignsSparkSetWildcardsUsingOrderedSchemas() {
        ParseContext context = new ParseContext();
        context.getTableColumns().put("app.sales", new LinkedHashSet<>(Arrays.asList("order_id", "amount")));
        context.getTableColumns().put("app.history", new LinkedHashSet<>(Arrays.asList("history_id", "history_amount")));
        for (String select : Arrays.asList("SELECT order_id, amount", "SELECT *")) {
            String sql = "WITH stage AS (" + select + " FROM app.sales UNION ALL SELECT * FROM app.history) "
                    + "SELECT order_id, amount FROM stage";
            LineageResult result = LineSql.parse(sql, SqlDialect.SPARK, context);
            assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
            assertEquals(Arrays.asList("app.sales.order_id", "app.history.history_id"), result.getColumnLineage().get(0)
                    .getSources().stream().map(SparkDialectParserTest::columnName).collect(Collectors.toList()));
            assertEquals(Arrays.asList("app.sales.amount", "app.history.history_amount"), result.getColumnLineage().get(1)
                    .getSources().stream().map(SparkDialectParserTest::columnName).collect(Collectors.toList()));
        }
    }

    @Test
    public void keepsSparkSetWildcardPartialWithUnorderedSchema() {
        ParseContext context = new ParseContext();
        context.getTableColumns().put("app.history", new java.util.HashSet<>(Arrays.asList("history_id", "history_amount")));
        LineageResult result = LineSql.parse("SELECT order_id, amount FROM app.sales UNION ALL SELECT * FROM app.history",
                SqlDialect.SPARK, context);
        assertEquals(2, result.getColumnLineage().size());
        assertEquals(ColumnSourceStatus.PARTIAL, result.getColumnLineage().get(1).getSourceStatus());
        assertEquals("app.sales.amount", columnName(result.getColumnLineage().get(1).getSources().get(0)));
    }

    @Test
    public void preservesKnownUnionColumnsWhenTheRightWildcardWidthIsUnknown() {
        LineageResult result = LineSql.parse("WITH stage AS (SELECT id, amount FROM app.current_sales "
                + "UNION ALL SELECT * FROM app.history) SELECT id, amount FROM stage", SqlDialect.SPARK);
        assertEquals(Arrays.asList("id", "amount"), result.getColumnLineage().stream()
                .map(column -> column.getTarget().getName()).collect(Collectors.toList()));
        for (ColumnLineage column : result.getColumnLineage()) {
            assertEquals(ColumnSourceStatus.PARTIAL, column.getSourceStatus());
            assertEquals(1, column.getSources().size());
            assertEquals("app.current_sales." + column.getTarget().getName(), columnName(column.getSources().get(0)));
        }
        assertTrue(result.getDiagnostics().stream().anyMatch(d -> "COLUMN_LINEAGE_PARTIAL".equals(d.getCode())));
    }

    @Test
    public void preservesUnionPrefixAndLaterBranchWithoutBindingColumnsAfterWildcard() {
        LineageResult result = LineSql.parse("SELECT id, amount, currency FROM app.current_sales "
                + "UNION ALL SELECT batch_id, *, last_field FROM app.history "
                + "UNION ALL SELECT external_id, price, unit FROM app.external_sales", SqlDialect.SPARK);
        assertEquals(3, result.getColumnLineage().size());
        assertEquals(ColumnSourceStatus.RESOLVED, result.getColumnLineage().get(0).getSourceStatus());
        assertEquals(Arrays.asList("app.current_sales.id", "app.history.batch_id", "app.external_sales.external_id"),
                result.getColumnLineage().get(0).getSources().stream()
                        .map(SparkDialectParserTest::columnName).collect(Collectors.toList()));
        assertEquals(ColumnSourceStatus.PARTIAL, result.getColumnLineage().get(2).getSourceStatus());
        assertEquals(Arrays.asList("app.current_sales.currency", "app.external_sales.unit"),
                result.getColumnLineage().get(2).getSources().stream()
                        .map(SparkDialectParserTest::columnName).collect(Collectors.toList()));
    }

    @Test
    public void bindsSetOperationOutputsToNamedSparkInsertTargets() {
        LineageResult result = LineSql.parse("INSERT INTO app.summary (event_id, total) "
                + "SELECT id, amount FROM app.current_sales "
                + "UNION ALL SELECT item_id, price FROM app.history", SqlDialect.SPARK);
        assertEquals(Arrays.asList("app.summary.event_id", "app.summary.total"), result.getColumnLineage().stream()
                .map(column -> columnName(column.getTarget())).collect(Collectors.toList()));
        assertEquals(Arrays.asList("app.current_sales.amount", "app.history.price"),
                result.getColumnLineage().get(1).getSources().stream()
                        .map(SparkDialectParserTest::columnName).collect(Collectors.toList()));
    }

    @Test
    public void preservesPartialSetOperationSourcesInSparkInsert() {
        LineageResult result = LineSql.parse("INSERT INTO app.summary (event_id, total) "
                + "SELECT id, amount FROM app.current_sales UNION ALL SELECT * FROM app.history", SqlDialect.SPARK);
        assertEquals(Arrays.asList("app.summary.event_id", "app.summary.total"), result.getColumnLineage().stream()
                .map(column -> columnName(column.getTarget())).collect(Collectors.toList()));
        assertEquals(ColumnSourceStatus.PARTIAL, result.getColumnLineage().get(1).getSourceStatus());
        assertEquals("app.current_sales.amount", columnName(result.getColumnLineage().get(1).getSources().get(0)));
    }

    @Test
    public void keepsUnknownSetOperationPositionsUnresolvedInSparkInsert() {
        LineageResult result = LineSql.parse("INSERT INTO app.summary (event_id, total) "
                + "SELECT * FROM app.current_sales UNION ALL SELECT * FROM app.history", SqlDialect.SPARK);
        assertEquals(Arrays.asList("app.summary.event_id", "app.summary.total"), result.getUnresolvedColumns().stream()
                .map(column -> columnName(column.getTarget())).collect(Collectors.toList()));
        assertEquals("app.summary.*", columnName(result.getColumnLineage().get(0).getTarget()));
        assertTrue(result.getDiagnostics().stream().anyMatch(d -> "COLUMN_LINEAGE_PARTIAL".equals(d.getCode())));
    }

    @Test
    public void preservesOnlyKnownSourcesWhenTheLeftSetWildcardWidthIsUnknown() {
        String sql = "WITH stage AS (SELECT batch, * FROM app.current_sales "
                + "UNION ALL SELECT old_batch, legacy_id, price FROM app.history) ";
        LineageResult result = LineSql.parse(sql + "SELECT batch, stage.amount FROM stage", SqlDialect.SPARK);
        ColumnLineage batch = result.getColumnLineage().get(0);
        assertEquals(ColumnSourceStatus.RESOLVED, batch.getSourceStatus());
        assertEquals(Arrays.asList("app.current_sales.batch", "app.history.old_batch"),
                batch.getSources().stream().map(SparkDialectParserTest::columnName).collect(Collectors.toList()));
        ColumnLineage amount = result.getColumnLineage().get(1);
        assertEquals(ColumnSourceStatus.PARTIAL, amount.getSourceStatus());
        assertEquals(Arrays.asList("app.current_sales.amount"),
                amount.getSources().stream().map(SparkDialectParserTest::columnName).collect(Collectors.toList()));
        assertTrue(result.getDiagnostics().stream().anyMatch(d -> "COLUMN_LINEAGE_PARTIAL".equals(d.getCode())));
    }

    @Test
    public void bindsTheRightSetColumnsWhenTheLeftWildcardSchemaIsOrdered() {
        ParseContext context = new ParseContext();
        context.getTableColumns().put("app.current_sales", new LinkedHashSet<>(Arrays.asList("id", "amount")));
        LineageResult result = LineSql.parse("SELECT stage.amount FROM (SELECT * FROM app.current_sales "
                + "UNION ALL SELECT legacy_id, price FROM app.history) stage", SqlDialect.SPARK, context);
        ColumnLineage amount = result.getColumnLineage().get(0);
        assertEquals(ColumnSourceStatus.RESOLVED, amount.getSourceStatus());
        assertEquals(Arrays.asList("app.current_sales.amount", "app.history.price"),
                amount.getSources().stream().map(SparkDialectParserTest::columnName).collect(Collectors.toList()));
    }

    @Test
    public void preservesWildcardSourcesAcrossUnionStar() {
        LineageResult result = LineSql.parse("select * from ods.users union all select * from dwd.users");

        assertEquals(1, result.getColumnLineage().size());
        assertEquals("*", columnName(result.getColumnLineage().get(0).getTarget()));
        assertEquals("ods.users.*", columnName(result.getColumnLineage().get(0).getSources().get(0)));
        assertEquals("dwd.users.*", columnName(result.getColumnLineage().get(0).getSources().get(1)));
    }

    @Test
    public void resolvesDerivedColumnsFromUnionStarWildcardSources() {
        LineageResult result = LineSql.parse(
                "select *, end_time - collect_time as durs "
                        + "from (select * from ods.x union all select * from ods.w) s");

        assertEquals(2, result.getColumnLineage().size());
        assertEquals("*", columnName(result.getColumnLineage().get(0).getTarget()));
        assertEquals("ods.x.*", columnName(result.getColumnLineage().get(0).getSources().get(0)));
        assertEquals("ods.w.*", columnName(result.getColumnLineage().get(0).getSources().get(1)));
        assertEquals("durs", columnName(result.getColumnLineage().get(1).getTarget()));
        assertEquals("ods.x.end_time", columnName(result.getColumnLineage().get(1).getSources().get(0)));
        assertEquals("ods.w.end_time", columnName(result.getColumnLineage().get(1).getSources().get(1)));
        assertEquals("ods.x.collect_time", columnName(result.getColumnLineage().get(1).getSources().get(2)));
        assertEquals("ods.w.collect_time", columnName(result.getColumnLineage().get(1).getSources().get(3)));
    }

    @Test
    public void preservesSparkScalarSubquerySourceStatus() {
        for (String alias : Arrays.asList("", " AS subtotal")) {
            String sql = "SELECT (SELECT MAX(l.amount + fee)" + alias
                    + " FROM app.lines l JOIN app.adjustments a ON l.id = a.line_id) AS combined";
            LineageResult partial = LineSql.parse(sql, SqlDialect.SPARK);
            ColumnLineage output = partial.getColumnLineage().get(0);
            assertEquals(ColumnSourceStatus.PARTIAL, output.getSourceStatus());
            assertEquals("app.lines.amount", columnName(output.getSources().get(0)));
            assertTrue(partial.getDiagnostics().stream().anyMatch(d -> d.getCode().equals("COLUMN_LINEAGE_PARTIAL")));

            ParseContext context = new ParseContext();
            context.getTableColumns().put("app.lines", new LinkedHashSet<>(Arrays.asList("id", "amount")));
            context.getTableColumns().put("app.adjustments", new LinkedHashSet<>(Arrays.asList("line_id", "fee")));
            LineageResult resolved = LineSql.parse(sql, SqlDialect.SPARK, context);
            assertEquals(ColumnSourceStatus.RESOLVED, resolved.getColumnLineage().get(0).getSourceStatus());
            assertEquals(Arrays.asList("app.lines.amount", "app.adjustments.fee"),
                    resolved.getColumnLineage().get(0).getSources().stream()
                            .map(SparkDialectParserTest::columnName).collect(Collectors.toList()));
        }

        LineageResult constant = LineSql.parse("SELECT (SELECT 7) AS scalar", SqlDialect.SPARK);
        assertEquals(ColumnSourceStatus.SOURCE_FREE, constant.getColumnLineage().get(0).getSourceStatus());
        assertTrue(constant.getDiagnostics().isEmpty());
    }

    @Test
    public void doesNotTreatCountStarAsWildcardProjection() {
        LineageResult result = LineSql.parse(
                "select dt, count(*) as cnt from ods.events group by dt");

        assertEquals(2, result.getColumnLineage().size());
        assertEquals("dt", columnName(result.getColumnLineage().get(0).getTarget()));
        assertEquals("ods.events.dt", columnName(result.getColumnLineage().get(0).getSources().get(0)));
        assertEquals("cnt", columnName(result.getColumnLineage().get(1).getTarget()));
        assertTrue(result.getColumnLineage().get(1).getSources().isEmpty());
    }

    @Test
    public void extractsSourcesFromAggregateExpressionContainingCountStar() {
        LineageResult result = LineSql.parse(
                "select cast(count(*) * (max(end_time) - min(collect_time)) / count(*) as int) as duration "
                        + "from ods.events");

        assertEquals(1, result.getColumnLineage().size());
        assertEquals("duration", columnName(result.getColumnLineage().get(0).getTarget()));
        assertEquals("ods.events.end_time", columnName(result.getColumnLineage().get(0).getSources().get(0)));
        assertEquals("ods.events.collect_time", columnName(result.getColumnLineage().get(0).getSources().get(1)));
    }

    @Test
    public void extractsScalarSubqueryOnlyProjectionLineage() {
        LineageResult result = LineSql.parse(
                "with daily_amount as (select amount from ods.orders) "
                        + "select (select max(amount) from daily_amount) as max_amount");

        assertEquals(1, result.getColumnLineage().size());
        assertEquals("max_amount", columnName(result.getColumnLineage().get(0).getTarget()));
        assertEquals("ods.orders.amount", columnName(result.getColumnLineage().get(0).getSources().get(0)));
    }

    @Test
    public void keepsOuterExpressionSourcesWhenScalarSubqueryHasPredicateColumns() {
        LineageResult result = LineSql.parse(
                "select round(cnt / (select count(*) from ods.events where ev_soc > 0), 2) as ratio "
                        + "from (select count(*) as cnt from ods.events) s");

        assertEquals(1, result.getColumnLineage().size());
        assertEquals("ratio", columnName(result.getColumnLineage().get(0).getTarget()));
        assertTrue(result.getColumnLineage().get(0).getSources().isEmpty());
    }

    @Test
    public void keepsOuterLineageWhenHavingContainsSubquery() {
        LineageResult result = LineSql.parse(
                "select vin, min(dt) as min_dt from ("
                        + "select vin, dt from ods.events union all select vin, dt from dwd.events"
                        + ") s group by vin having vin in (select vin from dim.vehicles)");

        assertEquals(3, result.getInputTables().size());
        assertEquals(2, result.getColumnLineage().size());
        assertEquals("vin", columnName(result.getColumnLineage().get(0).getTarget()));
        assertEquals("ods.events.vin", columnName(result.getColumnLineage().get(0).getSources().get(0)));
        assertEquals("dwd.events.vin", columnName(result.getColumnLineage().get(0).getSources().get(1)));
        assertEquals("min_dt", columnName(result.getColumnLineage().get(1).getTarget()));
        assertEquals("ods.events.dt", columnName(result.getColumnLineage().get(1).getSources().get(0)));
        assertEquals("dwd.events.dt", columnName(result.getColumnLineage().get(1).getSources().get(1)));
    }

    @Test
    public void resolvesUnqualifiedProjectionFromUniqueQualifiedJoinHint() {
        LineageResult result = LineSql.parse(
                "select count(case when kind_id = 6 then 1 end) as kind_cnt "
                        + "from ods.logs l join dim.kind d on l.kind_id = d.id");

        assertEquals(1, result.getColumnLineage().size());
        assertEquals("kind_cnt", columnName(result.getColumnLineage().get(0).getTarget()));
        assertEquals("ods.logs.kind_id", columnName(result.getColumnLineage().get(0).getSources().get(0)));
    }

    @Test
    public void tracesUnnamedArithmeticAndPreservesExplicitAlias() {
        LineageResult result = LineSql.parse(
                "SELECT id, price * qty, price + qty AS total FROM app.orders", SqlDialect.SPARK);

        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertEquals(3, result.getColumnLineage().size());
        assertEquals("price*qty", columnName(result.getColumnLineage().get(1).getTarget()));
        assertEquals("app.orders.price", columnName(result.getColumnLineage().get(1).getSources().get(0)));
        assertEquals("app.orders.qty", columnName(result.getColumnLineage().get(1).getSources().get(1)));
        assertEquals("total", columnName(result.getColumnLineage().get(2).getTarget()));
    }

    @Test
    public void acceptsAssignmentArgumentsInSelectHintsWithoutAddingColumnReferences() {
        LineageResult result = LineSql.parse(
                "SELECT /*+ SET_VAR(reader_enabled=true) */ id FROM app.orders", SqlDialect.SPARK);

        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertEquals(1, result.getColumnLineage().size());
        assertEquals("app.orders.id", columnName(result.getColumnLineage().get(0).getSources().get(0)));
        assertEquals(1, result.getReferencedColumns().size());
    }

    @Test
    public void keepsPartialProjectionSourcesWhenSomeExpressionColumnsAreUnresolved() {
        LineageResult result = LineSql.parse(
                "select case when l.label = d.feedback_tag or updater_email = 'ops' then 1 else 0 end as matched "
                        + "from ods.logs l join dim.feedback d on l.order_code = d.order_code");

        assertEquals(1, result.getColumnLineage().size());
        assertEquals("matched", columnName(result.getColumnLineage().get(0).getTarget()));
        assertEquals("ods.logs.label", columnName(result.getColumnLineage().get(0).getSources().get(0)));
        assertEquals("dim.feedback.feedback_tag", columnName(result.getColumnLineage().get(0).getSources().get(1)));
        assertTrue(result.getDiagnostics().stream()
                .anyMatch(diagnostic -> "COLUMN_LINEAGE_PARTIAL".equals(diagnostic.getCode())));
    }

    @Test
    public void resolvesNestedFieldFromDerivedExpressionRoot() {
        LineageResult result = LineSql.parse(
                "select values.vin, values.timestamp as ts from ("
                        + "select from_json(content, 'vin STRING, timestamp BIGINT') as values "
                        + "from ods.events) s");

        assertEquals(2, result.getColumnLineage().size());
        assertEquals("vin", columnName(result.getColumnLineage().get(0).getTarget()));
        assertEquals("ods.events.content", columnName(result.getColumnLineage().get(0).getSources().get(0)));
        assertEquals("ts", columnName(result.getColumnLineage().get(1).getTarget()));
        assertEquals("ods.events.content", columnName(result.getColumnLineage().get(1).getSources().get(0)));
    }

    @Test
    public void infersTargetColumnForUnaliasedSingleSourceExpression() {
        LineageResult result = LineSql.parse(
                "select cast(vin as string) from ods.events");

        assertEquals(1, result.getColumnLineage().size());
        assertEquals("vin", columnName(result.getColumnLineage().get(0).getTarget()));
        assertEquals("ods.events.vin", columnName(result.getColumnLineage().get(0).getSources().get(0)));
    }

    @Test
    public void usesExpressionTextForUnaliasedFunction() {
        LineageResult result = LineSql.parse(
                "select lower(name) from ods.users");

        assertEquals(1, result.getColumnLineage().size());
        assertEquals("lower(name)", columnName(result.getColumnLineage().get(0).getTarget()));
        assertEquals("ods.users.name", columnName(result.getColumnLineage().get(0).getSources().get(0)));
    }

    @Test
    public void extractsMultiAliasFunctionOutputLineage() {
        LineageResult result = LineSql.parse(
                "select parse_user(id, name) as (user_id, user_name) from ods.users");

        assertEquals(2, result.getColumnLineage().size());
        assertEquals("user_id", columnName(result.getColumnLineage().get(0).getTarget()));
        assertEquals("ods.users.id", columnName(result.getColumnLineage().get(0).getSources().get(0)));
        assertEquals("ods.users.name", columnName(result.getColumnLineage().get(0).getSources().get(1)));
        assertEquals("user_name", columnName(result.getColumnLineage().get(1).getTarget()));
        assertEquals("ods.users.id", columnName(result.getColumnLineage().get(1).getSources().get(0)));
        assertEquals("ods.users.name", columnName(result.getColumnLineage().get(1).getSources().get(1)));
    }

    @Test
    public void tracesAllSourcesOfUnaliasedArithmetic() {
        LineageResult result = LineSql.parse(
                "select end_time - start_time from ods.events");

        assertEquals(1, result.getColumnLineage().size());
        assertEquals("end_time-start_time", columnName(result.getColumnLineage().get(0).getTarget()));
        assertEquals("ods.events.end_time", columnName(result.getColumnLineage().get(0).getSources().get(0)));
        assertEquals("ods.events.start_time", columnName(result.getColumnLineage().get(0).getSources().get(1)));
    }

    @Test
    public void mapsUnaliasedAggregateExpressionToExpressionTarget() {
        LineageResult result = LineSql.parse(
                "select max(amount) from ods.orders");

        assertEquals(1, result.getColumnLineage().size());
        assertEquals("max(amount)", columnName(result.getColumnLineage().get(0).getTarget()));
        assertEquals("ods.orders.amount", columnName(result.getColumnLineage().get(0).getSources().get(0)));
    }

    @Test
    public void mapsUnaliasedConstantExpressionToExpressionTarget() {
        LineageResult result = LineSql.parse(
                "select 'aaa', 1 from ods.users");

        assertEquals(2, result.getColumnLineage().size());
        assertEquals("'aaa'", columnName(result.getColumnLineage().get(0).getTarget()));
        assertTrue(result.getColumnLineage().get(0).getSources().isEmpty());
        assertEquals("1", columnName(result.getColumnLineage().get(1).getTarget()));
        assertTrue(result.getColumnLineage().get(1).getSources().isEmpty());
    }

    @Test
    public void keepsOuterProjectionLineageWhenWhereContainsSubquery() {
        LineageResult result = LineSql.parse(
                "select vin, sig_name from ods.events "
                        + "where vin in (select vin from dim.vehicles)");

        assertEquals(2, result.getColumnLineage().size());
        assertEquals("ods.events.vin", columnName(result.getColumnLineage().get(0).getSources().get(0)));
        assertEquals("ods.events.sig_name", columnName(result.getColumnLineage().get(1).getSources().get(0)));
        assertEquals(2, result.getInputTables().size());
        assertEquals("dim.vehicles", tableNames(result.getInputTables()).get(1));
    }

    @Test
    public void resolvesFullyQualifiedColumnReferences() {
        LineageResult result = LineSql.parse(
                "select dm.dm_vom_basic.dt as dt, dm.dm_vom_basic.vin as vin from dm.dm_vom_basic");

        assertEquals(2, result.getColumnLineage().size());
        assertEquals("dm.dm_vom_basic.dt", columnName(result.getColumnLineage().get(0).getSources().get(0)));
        assertEquals("dm.dm_vom_basic.vin", columnName(result.getColumnLineage().get(1).getSources().get(0)));
    }

    @Test
    public void parsesNonLineageStatementsWithoutDiagnostics() {
        assertNonLineageStatement("use_database", StatementType.USE_SCHEMA);
        assertNonLineageStatement("set_catalog", StatementType.CONTROL);
        assertNonLineageStatement("reset_configuration", StatementType.CONTROL);
        assertNonLineageStatement("create_namespace", StatementType.CREATE_SCHEMA);
        assertNonLineageStatement("drop_namespace", StatementType.DROP_SCHEMA);
        assertNonLineageStatement("show_namespaces", StatementType.READ_METADATA);
        assertNonLineageStatement("show_catalogs", StatementType.READ_METADATA);
        assertNonLineageStatement("analyze_tables", StatementType.READ_METADATA);
        assertNonLineageStatement("create_function", StatementType.CREATE_ROUTINE);
        assertNonLineageStatement("create_udf_return_query", StatementType.CREATE_ROUTINE);
        assertNonLineageStatement("drop_function", StatementType.DROP_ROUTINE);
        assertNonLineageStatement("call_procedure", StatementType.CONTROL);
        assertNonLineageStatement("show_functions", StatementType.READ_METADATA);
        assertNonLineageStatement("describe_function", StatementType.READ_METADATA);
        assertNonLineageStatement("create_variable", StatementType.CONTROL);
        assertNonLineageStatement("declare_cursor", StatementType.CONTROL);
        assertNonLineageStatement("show_tables", StatementType.READ_METADATA);
        assertNonLineageStatement("show_views", StatementType.READ_METADATA);
        assertNonLineageStatement("show_collations", StatementType.READ_METADATA);
        assertNonLineageStatement("describe_namespace", StatementType.READ_METADATA);
        assertNonLineageStatement("comment_namespace", StatementType.CONTROL);
        assertNonLineageStatement("refresh_resource", StatementType.READ_METADATA);
        assertNonLineageStatement("clear_cache", StatementType.UNCACHE_TABLE);
        assertNonLineageStatement("add_jar_resource", StatementType.CONTROL);
    }

    @Test
    public void parsesTableMaintenanceStatementsWithoutColumnLineageDiagnostics() {
        assertTableOnlyStatementWithoutDiagnostics("refresh table mart.users", StatementType.READ_METADATA);
        assertTableOnlyStatementWithoutDiagnostics("alter table mart.users set tblproperties('k'='v')",
                StatementType.ALTER_TABLE);
        assertTableOnlyStatementWithoutDiagnostics("truncate table mart.users", StatementType.TRUNCATE_TABLE);
        assertTableOnlyStatementWithoutDiagnostics("drop table mart.users", StatementType.DROP_TABLE);
        assertTableOnlyStatementWithoutDiagnostics("alter table mart.users rename to mart.users_archive",
                StatementType.RENAME_TABLE);
    }

    @Test
    public void manifestReferencesExistingSqlFiles() throws IOException {
        JsonNode manifest = new ObjectMapper().readTree(resource("/sql/spark/manifest.json"));

        assertEquals("SPARK", manifest.get("dialect").asText());
        for (JsonNode sqlCase : manifest.get("cases")) {
            String file = sqlCase.get("file").asText();
            assertTrue("Missing SQL case file: " + file, resourceExists("/sql/spark/" + file));
        }
    }

    @Test
    public void manifestCasesMatchExpectedLineage() throws IOException {
        JsonNode manifest = new ObjectMapper().readTree(resource("/sql/spark/manifest.json"));

        for (JsonNode sqlCase : manifest.get("cases")) {
            String caseId = sqlCase.get("id").asText();
            String sql = resource("/sql/spark/" + sqlCase.get("file").asText());
            String statementType = sqlCase.get("statementType").asText();

            if ("MULTI".equals(statementType)) {
                List<LineageResult> results = LineSql.parseScript(sql);
                assertTables(caseId, sqlCase.get("inputTables"), collectInputTables(results));
                assertTables(caseId, sqlCase.get("outputTables"), collectOutputTables(results));
                if (sqlCase.has("statements")) {
                    JsonNode statements = sqlCase.get("statements");
                    assertEquals(caseId, statements.size(), results.size());
                    for (int index = 0; index < results.size(); index++) {
                        assertCaseLineage(caseId + "#" + (index + 1), statements.get(index), results.get(index));
                    }
                }
                continue;
            }

            LineageResult result = LineSql.parse(sql);
            if ("ERROR".equals(statementType)) {
                assertDiagnostics(caseId, sqlCase.get("expectedDiagnostics"), result);
                continue;
            }

            assertCaseLineage(caseId, sqlCase, result);
        }
    }

    private static void assertCaseLineage(String caseId, JsonNode expected, LineageResult result) {
        assertEquals(caseId, StatementType.valueOf(expected.get("statementType").asText()), result.getStatementType());
        assertTables(caseId, expected.get("inputTables"), tableNames(result.getInputTables()));
        assertTables(caseId, expected.get("outputTables"), tableNames(result.getOutputTables()));
        if (expected.has("columnLineage")) {
            assertColumnLineage(caseId, expected.get("columnLineage"), result);
        }
        if (expected.has("columnUsages")) {
            assertColumnUsages(caseId, expected.get("columnUsages"), result);
        }
        if (expected.has("expectedDiagnostics")) {
            assertDiagnostics(caseId, expected.get("expectedDiagnostics"), result);
        }
    }

    private static String sqlCase(String caseId) {
        String path = "/sql/spark/cases/" + caseId + ".sql";
        try {
            return resource(path);
        } catch (IOException e) {
            throw new AssertionError("Failed to read SQL case resource: " + path, e);
        }
    }

    private static String resource(String path) throws IOException {
        try (InputStream input = SparkDialectParserTest.class.getResourceAsStream(path)) {
            if (input == null) {
                throw new AssertionError("Missing test resource: " + path);
            }
            byte[] bytes = readAllBytes(input);
            return new String(bytes, StandardCharsets.UTF_8);
        }
    }

    private static byte[] readAllBytes(InputStream input) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        int read;
        while ((read = input.read(buffer)) != -1) {
            output.write(buffer, 0, read);
        }
        return output.toByteArray();
    }

    private static boolean resourceExists(String path) {
        try (InputStream input = SparkDialectParserTest.class.getResourceAsStream(path)) {
            return input != null;
        } catch (IOException e) {
            return false;
        }
    }

    private static void assertTables(String caseId, JsonNode expectedNode, List<String> actual) {
        List<String> expected = new ArrayList<>();
        expectedNode.forEach(node -> expected.add(node.asText()));
        assertEquals(caseId, expected, actual);
    }

    private static void assertDiagnostics(String caseId, JsonNode expectedNode, LineageResult result) {
        List<String> expected = new ArrayList<>();
        expectedNode.forEach(node -> expected.add(node.asText()));
        List<String> actual = result.getDiagnostics().stream()
                .map(diagnostic -> diagnostic.getCode())
                .collect(Collectors.toList());
        assertTrue(caseId + " diagnostics " + actual + " did not include " + expected, actual.containsAll(expected));
    }

    private static void assertNonLineageStatement(String caseId, StatementType statementType) {
        LineageResult result = LineSql.parse(sqlCase(caseId));
        assertEquals(caseId, statementType, result.getStatementType());
        assertTrue(caseId, result.getInputTables().isEmpty());
        assertTrue(caseId, result.getOutputTables().isEmpty());
        assertTrue(caseId, result.getColumnLineage().isEmpty());
        assertTrue(caseId, result.getDiagnostics().isEmpty());
    }

    private static void assertTableOnlyStatementWithoutDiagnostics(String sql, StatementType statementType) {
        LineageResult result = LineSql.parse(sql);
        assertEquals(sql, statementType, result.getStatementType());
        assertTrue(sql, !result.getInputTables().isEmpty() || !result.getOutputTables().isEmpty());
        assertTrue(sql, result.getColumnLineage().isEmpty());
        assertTrue(sql, result.getDiagnostics().isEmpty());
    }

    private static JsonNode singletonTextArray(String value) {
        return new ObjectMapper().createArrayNode().add(value);
    }

    private static List<String> collectInputTables(List<LineageResult> results) {
        Set<String> tables = new LinkedHashSet<>();
        results.forEach(result -> tables.addAll(tableNames(result.getInputTables())));
        return new ArrayList<>(tables);
    }

    private static List<String> collectOutputTables(List<LineageResult> results) {
        Set<String> tables = new LinkedHashSet<>();
        results.forEach(result -> tables.addAll(tableNames(result.getOutputTables())));
        return new ArrayList<>(tables);
    }

    private static List<String> tableNames(List<io.github.linesql.core.model.TableRef> tables) {
        return tables.stream()
                .map(SparkDialectParserTest::tableName)
                .collect(Collectors.toList());
    }

    private static String tableName(io.github.linesql.core.model.TableRef table) {
        List<String> parts = new ArrayList<>();
        if (table.getCatalog() != null) {
            parts.add(table.getCatalog());
        }
        if (table.getSchema() != null) {
            parts.add(table.getSchema());
        }
        parts.add(table.getName());
        return String.join(".", parts);
    }

    private static void assertColumnLineage(String caseId, JsonNode expectedNode, LineageResult result) {
        assertEquals(caseId, expectedNode.size(), result.getColumnLineage().size());
        for (int i = 0; i < expectedNode.size(); i++) {
            JsonNode expected = expectedNode.get(i);
            io.github.linesql.core.model.ColumnLineage actual = result.getColumnLineage().get(i);
            assertEquals(caseId, expected.get("target").asText(), columnName(actual.getTarget()));
            List<String> expectedSources = new ArrayList<>();
            expected.get("sources").forEach(node -> expectedSources.add(node.asText()));
            List<String> actualSources = actual.getSources().stream()
                    .map(SparkDialectParserTest::columnName)
                    .collect(Collectors.toList());
            assertEquals(caseId, expectedSources, actualSources);
        }
    }

    private static void assertColumnUsages(String caseId, JsonNode expectedNode, LineageResult result) {
        List<String> expected = new ArrayList<>();
        expectedNode.forEach(node -> expected.add(node.get("type").asText() + ":" + node.get("column").asText()));
        List<String> actual = result.getColumnUsages().stream()
                .map(SparkDialectParserTest::columnUsageName)
                .collect(Collectors.toList());
        assertEquals(caseId, expected, actual);
    }

    private static String columnUsageName(ColumnUsage usage) {
        return usage.getType().name() + ":" + columnName(usage.getColumn());
    }

    private static String columnName(io.github.linesql.core.model.ColumnRef column) {
        if (column.getTable() == null) {
            return column.getName();
        }
        return tableName(column.getTable()) + "." + column.getName();
    }
}
