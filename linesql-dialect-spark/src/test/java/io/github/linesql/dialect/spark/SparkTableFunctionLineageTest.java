package io.github.linesql.dialect.spark;

import io.github.linesql.core.LineSql;
import io.github.linesql.core.model.*;
import org.junit.Test;

import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.stream.Collectors;
import static org.junit.Assert.*;

public class SparkTableFunctionLineageTest {
    @Test
    public void expandsPivotStarThroughAnOrderedCte() {
        String sql = "WITH source_rows AS (SELECT account_id, bucket, amount, event_id FROM sales.orders), "
                + "matrix AS (SELECT * FROM source_rows PIVOT "
                + "(SUM(amount) AS total, COUNT(event_id) AS events FOR bucket IN ('a', 'b' AS last))) "
                + "SELECT * FROM matrix";
        LineageResult result = LineSql.parse(sql, SqlDialect.SPARK);
        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertPivotColumns(result, Arrays.asList("account_id", "a_total", "a_events", "last_total", "last_events"),
                Arrays.asList("account_id", "amount", "event_id", "amount", "event_id"));
    }

    @Test
    public void bindsNumericSingleAggregatePivotOutputsByInsertPosition() {
        String sql = "INSERT INTO sales.monthly (user_key, previous_total, current_total) SELECT * "
                + "FROM (SELECT account_id, bucket, amount FROM sales.orders) x "
                + "PIVOT (SUM(amount) AS total FOR bucket IN (1, 2 AS last))";
        LineageResult result = LineSql.parse(sql, SqlDialect.SPARK);
        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertPivotColumns(result, Arrays.asList("user_key", "previous_total", "current_total"),
                Arrays.asList("account_id", "amount", "amount"));
    }

    @Test
    public void usesVerifiedPhysicalOrderAndPreservesIncompletePivotSources() {
        ParseContext context = new ParseContext();
        context.getTableColumns().put("sales.orders",
                new LinkedHashSet<>(Arrays.asList("bucket", "account_id", "amount", "event_id")));
        String sql = "SELECT * FROM sales.orders PIVOT (SUM(amount) FOR bucket IN ('a'))";
        LineageResult known = new SparkDialectParser().parse(sql, ParseOptions.defaults(), context);
        assertPivotColumns(known, Arrays.asList("account_id", "event_id", "a"),
                Arrays.asList("account_id", "event_id", "amount"));
        assertTrue(known.getColumnUsages().stream().anyMatch(usage -> usage.getType() == ColumnUsageType.GROUP_BY
                && "bucket".equals(usage.getColumn().getName())));

        LineageResult unresolved = LineSql.parse("SELECT a FROM (SELECT o.account_id, o.bucket, unknown AS amount "
                + "FROM sales.orders o JOIN sales.payments p ON o.account_id = p.account_id) stage "
                + "PIVOT (SUM(amount) FOR bucket IN ('a'))", SqlDialect.SPARK);
        assertEquals(1, unresolved.getColumnLineage().size());
        assertEquals(ColumnSourceStatus.UNRESOLVED, unresolved.getColumnLineage().get(0).getSourceStatus());
        assertTrue(unresolved.getDiagnostics().stream()
                .anyMatch(diagnostic -> "COLUMN_LINEAGE_PARTIAL".equals(diagnostic.getCode())));
    }

    @Test
    public void preservesRealPivotLabelsAndKeepsUnknownLayoutsUnresolved() {
        String source = " FROM (SELECT account_id, bucket, amount FROM sales.orders) x "
                + "PIVOT (SUM(amount) AS total FOR bucket IN ('a', 'b'))";
        LineageResult result = LineSql.parse("SELECT a, a_total, bucket" + source, SqlDialect.SPARK);
        assertPivotColumns(result, Arrays.asList("a"), Arrays.asList("amount"));
        assertEquals(Arrays.asList("a_total", "bucket"), result.getUnresolvedColumns().stream()
                .map(column -> column.getTarget().getName()).collect(Collectors.toList()));
        LineageResult unknown = LineSql.parse("SELECT *" + source.replace("account_id, bucket, amount", "*"),
                SqlDialect.SPARK);
        assertTrue(unknown.getColumnLineage().isEmpty());
        assertTrue(unknown.getDiagnostics().stream()
                .anyMatch(diagnostic -> "COLUMN_LINEAGE_NOT_IMPLEMENTED".equals(diagnostic.getCode())));
    }

    private void assertPivotColumns(LineageResult result, List<String> outputs, List<String> sources) {
        assertEquals(outputs, result.getColumnLineage().stream()
                .map(column -> column.getTarget().getName()).collect(Collectors.toList()));
        assertEquals(sources, result.getColumnLineage().stream()
                .map(column -> column.getSources().get(0).getName()).collect(Collectors.toList()));
        assertTrue(result.getColumnLineage().stream().allMatch(column -> column.getSources().size() == 1
                && new TableRef(null, "sales", "orders").equals(column.getSources().get(0).getTable())));
    }

    @Test
    public void resolvesInlineTransformedStructFieldsAndCapturedColumns() {
        String sql = "WITH shaped AS (SELECT o.id, INLINE(TRANSFORM(o.items, x -> NAMED_STRUCT("
                + "'amount', x.amount + o.tax, 'state', 'ok', 'tag', o.tag))), o.batch FROM sales.orders o) "
                + "SELECT id, amount, state, tag, batch FROM shaped";
        LineageResult result = LineSql.parse(sql, SqlDialect.SPARK);
        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        List<ColumnLineage> columns = result.getColumnLineage();
        assertEquals(Arrays.asList("id", "amount", "state", "tag", "batch"), columns.stream()
                .map(column -> column.getTarget().getName()).collect(Collectors.toList()));
        assertEquals(Arrays.asList("items", "tax"), columns.get(1).getSources().stream()
                .map(ColumnRef::getName).collect(Collectors.toList()));
        assertEquals(ColumnSourceStatus.SOURCE_FREE, columns.get(2).getSourceStatus());
        assertEquals("tag", columns.get(3).getSources().get(0).getName());
        assertEquals("batch", columns.get(4).getSources().get(0).getName());
    }

    @Test
    public void usesOnlyTheReferencedFieldFromAKnownInlineStructArray() {
        String sql = "WITH staged AS (SELECT INLINE(TRANSFORM(ARRAY("
                + "NAMED_STRUCT('amount', o.net, 'tag', o.label), "
                + "NAMED_STRUCT('amount', o.gross, 'tag', o.description)), "
                + "entry -> NAMED_STRUCT('paid', entry.amount + o.tax, 'label', entry.tag))) "
                + "FROM sales.orders o) SELECT paid, label FROM staged";
        LineageResult result = LineSql.parse(sql, SqlDialect.SPARK);
        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        List<ColumnLineage> columns = result.getColumnLineage();
        assertEquals(Arrays.asList("net", "gross", "tax"), columns.get(0).getSources().stream()
                .map(ColumnRef::getName).collect(Collectors.toList()));
        assertEquals(Arrays.asList("label", "description"), columns.get(1).getSources().stream()
                .map(ColumnRef::getName).collect(Collectors.toList()));
    }

    @Test
    public void keepsInlineTransformSourcesThroughDeclaredOutputPositions() {
        String sql = "INSERT INTO mart.summary (net_value, marker) SELECT "
                + "INLINE(TRANSFORM(o.items, x -> NAMED_STRUCT('amount', x.amount, 'state', 'ok'))) "
                + "AS (derived_amount, derived_marker) FROM sales.orders o";
        LineageResult result = LineSql.parse(sql, SqlDialect.SPARK);
        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        List<ColumnLineage> columns = result.getColumnLineage();
        assertEquals(Arrays.asList("net_value", "marker"), columns.stream()
                .map(column -> column.getTarget().getName()).collect(Collectors.toList()));
        assertEquals("items", columns.get(0).getSources().get(0).getName());
        assertEquals(ColumnSourceStatus.SOURCE_FREE, columns.get(1).getSourceStatus());
    }

    @Test
    public void preservesScalarPositionsBeforeAndAfterInlineInAnInsert() {
        String sql = "INSERT INTO mart.summary (order_id, net_value, marker, batch_key) SELECT o.id, "
                + "INLINE(TRANSFORM(o.items, x -> NAMED_STRUCT('amount', x.amount, 'state', 'ok'))) "
                + "AS (derived_amount, derived_marker), o.batch + 1 FROM sales.orders o";
        LineageResult result = LineSql.parse(sql, SqlDialect.SPARK);
        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        List<ColumnLineage> columns = result.getColumnLineage();
        assertEquals(Arrays.asList("order_id", "net_value", "marker", "batch_key"), columns.stream()
                .map(column -> column.getTarget().getName()).collect(Collectors.toList()));
        assertEquals("id", columns.get(0).getSources().get(0).getName());
        assertEquals("items", columns.get(1).getSources().get(0).getName());
        assertEquals(ColumnSourceStatus.SOURCE_FREE, columns.get(2).getSourceStatus());
        assertEquals("batch", columns.get(3).getSources().get(0).getName());

        ParseContext context = new ParseContext();
        context.getTableColumns().put("mart.summary",
                new LinkedHashSet<>(Arrays.asList("order_id", "net_value", "marker", "batch_key")));
        String implicitSql = sql.replace(" (order_id, net_value, marker, batch_key)", "");
        LineageResult implicit = new SparkDialectParser().parse(implicitSql, ParseOptions.defaults(), context);
        assertEquals(Arrays.asList("order_id", "net_value", "marker", "batch_key"), implicit.getColumnLineage().stream()
                .map(column -> column.getTarget().getName()).collect(Collectors.toList()));
        assertTrue(implicit.getDiagnostics().toString(), implicit.getDiagnostics().isEmpty());

        LineageResult mismatch = LineSql.parse(sql.replace(", batch_key)", ")"), SqlDialect.SPARK);
        assertTrue(mismatch.getDiagnostics().stream().anyMatch(
                diagnostic -> "COLUMN_LINEAGE_INSERT_TARGET_WIDTH_MISMATCH".equals(diagnostic.getCode())));
        assertEquals(Arrays.asList("order_id", "net_value", "marker"), mismatch.getUnresolvedColumns().stream()
                .map(column -> column.getTarget().getName()).collect(Collectors.toList()));
    }

    @Test
    public void treatsAColumnNamedInlineAsAnOrdinaryWriteProjection() {
        ParseContext context = new ParseContext();
        context.getTableColumns().put("mart.summary", new LinkedHashSet<>(Arrays.asList("written_column")));
        LineageResult result = new SparkDialectParser().parse("INSERT INTO mart.summary SELECT inline FROM sales.orders",
                ParseOptions.defaults(), context);
        assertPivotColumns(result, Arrays.asList("written_column"), Arrays.asList("inline"));
        assertTrue(result.getDiagnostics().isEmpty());
    }

    @Test
    public void preservesConstantLateralViewOutputColumns() {
        for (String selected : new String[]{"group_name", "item.group_name"}) {
            LineageResult result = LineSql.parse("SELECT " + selected + " LATERAL VIEW explode(split('A,B', ',')) item AS group_name", SqlDialect.SPARK);
            assertTrue(result.getDiagnostics().isEmpty());
            assertTrue(result.getInputTables().isEmpty());
            assertEquals(1, result.getColumnLineage().size());
            assertEquals("group_name", result.getColumnLineage().get(0).getTarget().getName());
            assertTrue(result.getColumnLineage().get(0).getSources().isEmpty());
        }
    }

    @Test
    public void resolvesDistinctColumnsUnderASharedDerivedAndGeneratorQualifier() {
        String sql = "SELECT q.join_value, q.label FROM app.events e "
                + "CROSS JOIN (SELECT o.amount AS join_value FROM app.orders o) q "
                + "LATERAL VIEW json_tuple(e.payload, 'label') q AS label";
        LineageResult result = LineSql.parse(sql, SqlDialect.SPARK);
        assertTrue(result.getDiagnostics().isEmpty());
        assertEquals(2, result.getColumnLineage().size());
        ColumnRef joinSource = result.getColumnLineage().get(0).getSources().get(0);
        assertEquals("orders", joinSource.getTable().getName());
        assertEquals("amount", joinSource.getName());
        ColumnRef generatedSource = result.getColumnLineage().get(1).getSources().get(0);
        assertEquals("events", generatedSource.getTable().getName());
        assertEquals("payload", generatedSource.getName());
    }

    @Test
    public void resolvesDefaultLateralViewColumnsThroughCtesAndWrites() {
        String sql = "WITH expanded AS (SELECT generated.col AS amount FROM sales.orders o "
                + "LATERAL VIEW EXPLODE(ARRAY(o.total, 0)) generated) "
                + "INSERT INTO mart.summary (net_amount) SELECT * FROM expanded";
        LineageResult result = LineSql.parse(sql, SqlDialect.SPARK);
        assertTrue(result.getDiagnostics().isEmpty());
        assertEquals(1, result.getColumnLineage().size());
        ColumnLineage amount = result.getColumnLineage().get(0);
        assertEquals("net_amount", amount.getTarget().getName());
        assertEquals(ColumnSourceStatus.RESOLVED, amount.getSourceStatus());
        assertEquals(1, amount.getSources().size());
        assertEquals(new TableRef(null, "sales", "orders"), amount.getSources().get(0).getTable());
        assertEquals("total", amount.getSources().get(0).getName());
    }

    @Test
    public void keepsDefaultGeneratorOutputOrderAndSourceStatus() {
        LineageResult map = LineSql.parse("SELECT g.pos, g.key, g.value FROM sales.orders o "
                + "LATERAL VIEW POSEXPLODE(MAP('one', o.total)) g", SqlDialect.SPARK);
        assertTrue(map.getDiagnostics().isEmpty());
        assertEquals(3, map.getColumnLineage().size());
        for (int i = 0; i < 3; i++) {
            assertEquals(Arrays.asList("pos", "key", "value").get(i),
                    map.getColumnLineage().get(i).getTarget().getName());
        }
        assertEquals("total", map.getColumnLineage().get(2).getSources().get(0).getName());

        LineageResult stack = LineSql.parse("SELECT g.col0, g.col1 FROM sales.orders o "
                + "LATERAL VIEW STACK(2, o.total, 1, 0, 2) g", SqlDialect.SPARK);
        assertTrue(stack.getDiagnostics().isEmpty());
        assertEquals(2, stack.getColumnLineage().size());
        assertEquals("total", stack.getColumnLineage().get(0).getSources().get(0).getName());
        assertEquals(ColumnSourceStatus.SOURCE_FREE, stack.getColumnLineage().get(1).getSourceStatus());

        LineageResult unknown = LineSql.parse("SELECT g.col FROM sales.orders o "
                + "LATERAL VIEW EXPLODE(o.unknown_kind) g", SqlDialect.SPARK);
        assertTrue(unknown.getColumnLineage().isEmpty());
        assertEquals(ColumnSourceStatus.UNRESOLVED, unknown.getUnresolvedColumns().get(0).getSourceStatus());
    }

    @Test
    public void expandsCollectedStructFieldsThroughLateralViewAndInsert() {
        String sql = "WITH grouped AS (SELECT COLLECT_LIST(STRUCT(o.id AS item, p.total AS amount, "
                + "'web' AS channel)) AS entries FROM sales.orders o "
                + "JOIN sales.payments p ON o.id=p.order_id GROUP BY o.account_id), "
                + "forwarded AS (SELECT g.entries AS records FROM grouped g CROSS JOIN (SELECT 1 AS ok) q), "
                + "expanded AS (SELECT entry.* FROM forwarded f LATERAL VIEW EXPLODE(f.records) x AS entry) "
                + "INSERT INTO mart.summary (item_id, paid_amount, source_channel) SELECT * FROM expanded";
        LineageResult result = LineSql.parse(sql, SqlDialect.SPARK);

        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertEquals(StatementType.INSERT, result.getStatementType());
        assertEquals(Arrays.asList(new TableRef(null, "sales", "orders"), new TableRef(null, "sales", "payments")),
                result.getInputTables());
        assertEquals(3, result.getColumnLineage().size());
        ColumnLineage item = result.getColumnLineage().get(0);
        assertEquals("item_id", item.getTarget().getName());
        assertEquals(1, item.getSources().size());
        assertEquals(new TableRef(null, "sales", "orders"), item.getSources().get(0).getTable());
        assertEquals("id", item.getSources().get(0).getName());
        ColumnLineage amount = result.getColumnLineage().get(1);
        assertEquals("paid_amount", amount.getTarget().getName());
        assertEquals(1, amount.getSources().size());
        assertEquals(new TableRef(null, "sales", "payments"), amount.getSources().get(0).getTable());
        assertEquals("total", amount.getSources().get(0).getName());
        ColumnLineage channel = result.getColumnLineage().get(2);
        assertEquals("source_channel", channel.getTarget().getName());
        assertEquals(ColumnSourceStatus.SOURCE_FREE, channel.getSourceStatus());
    }

    @Test
    public void preservesIncompleteFieldsWhenExpandingACollectedStruct() {
        String sql = "WITH grouped AS (SELECT COLLECT_LIST(STRUCT(o.id AS known_id, unresolved AS missing)) AS entries "
                + "FROM sales.orders o JOIN sales.payments p ON o.id=p.order_id) "
                + "SELECT entry.* FROM grouped g LATERAL VIEW EXPLODE(g.entries) x AS entry";
        LineageResult result = LineSql.parse(sql, SqlDialect.SPARK);
        assertTrue(result.getDiagnostics().stream().anyMatch(d -> "COLUMN_LINEAGE_PARTIAL".equals(d.getCode())));
        assertEquals(2, result.getColumnLineage().size());
        assertEquals(ColumnSourceStatus.RESOLVED, result.getColumnLineage().get(0).getSourceStatus());
        assertEquals(ColumnSourceStatus.UNRESOLVED, result.getColumnLineage().get(1).getSourceStatus());
    }

    @Test
    public void doesNotExpandAnAmbiguousGeneratedStructName() {
        String sql = "WITH grouped AS (SELECT COLLECT_LIST(STRUCT(o.id AS known_id)) AS entries, "
                + "STRUCT(1 AS other) AS entry FROM sales.orders o) "
                + "SELECT entry.* FROM grouped g LATERAL VIEW EXPLODE(g.entries) x AS entry";
        LineageResult result = LineSql.parse(sql, SqlDialect.SPARK);
        assertTrue(result.getColumnLineage().isEmpty());
        assertTrue(result.getDiagnostics().stream().anyMatch(d -> "COLUMN_LINEAGE_NOT_IMPLEMENTED".equals(d.getCode())));
    }

    @Test
    public void keepsInlineStructFieldsAndTheirDependenciesInOutputOrder() {
        String collection = "ARRAY(NAMED_STRUCT('item', o.id, 'amount', o.total, 'category', 'retail'), "
                + "NAMED_STRUCT('item', o.id, 'amount', o.discount, 'category', 'retail'))";
        for (String function : Arrays.asList("INLINE", "INLINE_OUTER")) {
            String sql = "WITH expanded AS (SELECT g.item, g.amount, g.category FROM sales.orders o "
                    + "LATERAL VIEW " + function + "(" + collection + ") g) SELECT * FROM expanded";
            LineageResult result = LineSql.parse(sql, SqlDialect.SPARK);
            assertTrue(result.getDiagnostics().isEmpty());
            assertEquals(3, result.getColumnLineage().size());
            ColumnLineage item = result.getColumnLineage().get(0);
            assertEquals("item", item.getTarget().getName());
            assertEquals(1, item.getSources().size());
            assertEquals("id", item.getSources().get(0).getName());
            ColumnLineage amount = result.getColumnLineage().get(1);
            assertEquals("amount", amount.getTarget().getName());
            assertEquals(2, amount.getSources().size());
            assertEquals("total", amount.getSources().get(0).getName());
            assertEquals("discount", amount.getSources().get(1).getName());
            ColumnLineage category = result.getColumnLineage().get(2);
            assertEquals("category", category.getTarget().getName());
            assertEquals(ColumnSourceStatus.SOURCE_FREE, category.getSourceStatus());
        }

        LineageResult aliased = LineSql.parse("SELECT g.net FROM sales.orders o LATERAL VIEW INLINE("
                + collection + ") g AS item_key, net, segment", SqlDialect.SPARK);
        assertTrue(aliased.getDiagnostics().isEmpty());
        assertEquals(2, aliased.getColumnLineage().get(0).getSources().size());
        assertEquals("total", aliased.getColumnLineage().get(0).getSources().get(0).getName());
        assertEquals("discount", aliased.getColumnLineage().get(0).getSources().get(1).getName());

        LineageResult unknown = LineSql.parse("SELECT g.item FROM sales.orders o "
                + "LATERAL VIEW INLINE(o.details) g", SqlDialect.SPARK);
        assertTrue(unknown.getColumnLineage().isEmpty());
        assertEquals(ColumnSourceStatus.UNRESOLVED, unknown.getUnresolvedColumns().get(0).getSourceStatus());
    }

    @Test
    public void leavesDuplicateQualifiedColumnsAcrossDerivedAndGeneratedInputsUnresolved() {
        String sql = "SELECT q.label, e.id FROM app.events e "
                + "CROSS JOIN (SELECT o.amount AS label FROM app.orders o) q "
                + "LATERAL VIEW json_tuple(e.payload, 'label') q AS label";
        LineageResult result = LineSql.parse(sql, SqlDialect.SPARK);
        assertEquals(1, result.getColumnLineage().size());
        assertEquals(1, result.getUnresolvedColumns().size());
        assertEquals("label", result.getUnresolvedColumns().get(0).getTarget().getName());
        assertEquals(ColumnSourceStatus.UNRESOLVED, result.getUnresolvedColumns().get(0).getSourceStatus());
    }

    @Test
    public void usesDeclaredOutputSchemaForConstantTableFunctions() {
        for (String selected : new String[]{"x", "t.x", "*"}) {
            LineageResult result = LineSql.parse("SELECT " + selected + " FROM TABLE(generate_series(1, 10)) AS t(x)", SqlDialect.SPARK);
            assertTrue(result.getDiagnostics().isEmpty());
            assertTrue(result.getInputTables().isEmpty());
            assertEquals(1, result.getColumnLineage().size());
            assertEquals("x", result.getColumnLineage().get(0).getTarget().getName());
            assertTrue(result.getColumnLineage().get(0).getSources().isEmpty());
        }
    }

    @Test
    public void retainsPhysicalDependenciesAndDoesNotInventMissingSources() {
        LineageResult result = LineSql.parse("SELECT item.name FROM ods.events e LATERAL VIEW explode(e.names) item AS name", SqlDialect.SPARK);
        assertTrue(result.getDiagnostics().isEmpty());
        assertEquals("events", result.getColumnLineage().get(0).getSources().get(0).getTable().getName());
        assertEquals("names", result.getColumnLineage().get(0).getSources().get(0).getName());
        LineageResult unresolved = LineSql.parse("SELECT name LATERAL VIEW explode(missing_column) item AS name", SqlDialect.SPARK);
        assertTrue(unresolved.getColumnLineage().isEmpty());
        assertFalse(unresolved.getDiagnostics().isEmpty());
    }
}
