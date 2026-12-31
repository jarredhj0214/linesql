package io.github.linesql.dialect.mysql;

import io.github.linesql.core.LineSql;
import io.github.linesql.core.model.ColumnLineage;
import io.github.linesql.core.model.ColumnSourceStatus;
import io.github.linesql.core.model.ColumnUsageType;
import io.github.linesql.core.model.LineageResult;
import io.github.linesql.core.model.ParseContext;
import io.github.linesql.core.model.SqlDialect;
import io.github.linesql.core.model.TableRef;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class MySqlCatalogJoinTest {
    private static final String JOIN = " FROM app.orders o JOIN app.tags t ON o.id = t.order_id";

    @Test
    public void resolvesOnlyMatchingInputAndCarriesSourcesIntoAWrite() {
        ParseContext context = schemas();
        LineageResult result = parse("SELECT CODE AS tag_code, amount AS net" + JOIN
                + " WHERE code > 0 ORDER BY amount", context);
        assertColumn(result, "tag_code", ColumnSourceStatus.RESOLVED, "tags.code");
        assertColumn(result, "net", ColumnSourceStatus.RESOLVED, "orders.amount");
        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertUsage(result, ColumnUsageType.WHERE, "tags", "code");
        assertUsage(result, ColumnUsageType.ORDER_BY, "orders", "amount");

        String cte = "WITH stage AS (SELECT code, amount" + JOIN + ") ";
        String write = "INSERT INTO app.summary (tag_code, net) ";
        LineageResult insert = parse(write + cte + "SELECT code, amount FROM stage", context);
        assertColumn(insert, "tag_code", ColumnSourceStatus.RESOLVED, "tags.code");
        ColumnLineage net = assertColumn(insert, "net", ColumnSourceStatus.RESOLVED, "orders.amount");
        assertEquals(new TableRef(null, "app", "summary"), net.getTarget().getTable());
    }

    @Test
    public void preservesQualifiedAndPartialSourcesWhenAnUnqualifiedNameIsAmbiguous() {
        ParseContext context = schemas();
        context.getTableColumns().get("app.orders").add("code");
        LineageResult result = parse("SELECT code AS unclear, o.amount + code AS partial_total, "
                + "t.code AS qualified_code, absent AS absent_value" + JOIN, context);

        assertColumn(result, "unclear", ColumnSourceStatus.UNRESOLVED);
        assertColumn(result, "absent_value", ColumnSourceStatus.UNRESOLVED);
        assertColumn(result, "partial_total", ColumnSourceStatus.PARTIAL, "orders.amount");
        assertColumn(result, "qualified_code", ColumnSourceStatus.RESOLVED, "tags.code");
        assertTrue(result.getDiagnostics().stream().anyMatch(diagnostic ->
                "COLUMN_LINEAGE_PARTIAL".equals(diagnostic.getCode())
                        && diagnostic.getMessage().contains("unclear") && diagnostic.getMessage().contains("partial_total")));
    }

    @Test
    public void keepsUnknownSchemasAndSelfJoinAliasesFromProvingOwnership() {
        ParseContext unknown = schemas();
        unknown.getTableColumns().remove("app.tags");
        ParseContext empty = schemas();
        empty.getTableColumns().put("app.tags", Collections.emptySet());
        for (ParseContext context : Arrays.asList(unknown, empty, new ParseContext())) {
            LineageResult result = parse("SELECT amount AS unclear, o.amount AS qualified_amount" + JOIN, context);
            assertColumn(result, "unclear", ColumnSourceStatus.UNRESOLVED);
            assertColumn(result, "qualified_amount", ColumnSourceStatus.RESOLVED, "orders.amount");
        }

        LineageResult self = parse("SELECT id AS unclear, b.id AS qualified_id FROM app.orders a "
                + "JOIN app.orders b ON a.id = b.id", schemas());
        assertColumn(self, "unclear", ColumnSourceStatus.UNRESOLVED);
        assertColumn(self, "qualified_id", ColumnSourceStatus.RESOLVED, "orders.id");
    }

    @Test
    public void resolvesMixedJoinNamesWithoutDiscardingDerivedSourceStatus() {
        ParseContext context = new ParseContext();
        context.getTableColumns().put("app.lookup_data", new HashSet<>(Collections.singletonList("lookup_id")));
        String sql = "WITH q AS (SELECT p.amount + absent AS partial_cost, absent AS unknown_cost, 7 AS fixed_cost "
                + "FROM app.payments p JOIN app.fees f ON p.id = f.id) "
                + "SELECT partial_cost, unknown_cost, fixed_cost, lookup_id, missing FROM q CROSS JOIN app.lookup_data m";
        LineageResult result = parse(sql, context);
        assertColumn(result, "partial_cost", ColumnSourceStatus.PARTIAL, "payments.amount");
        assertColumn(result, "unknown_cost", ColumnSourceStatus.UNRESOLVED);
        assertColumn(result, "fixed_cost", ColumnSourceStatus.SOURCE_FREE);
        assertColumn(result, "lookup_id", ColumnSourceStatus.RESOLVED, "lookup_data.lookup_id");
        assertColumn(result, "missing", ColumnSourceStatus.UNRESOLVED);

        context.getTableColumns().get("app.lookup_data").add("FIXED_COST");
        assertColumn(parse(sql, context), "fixed_cost", ColumnSourceStatus.UNRESOLVED);
    }

    @Test
    public void resolvesUniqueUnqualifiedColumnsAcrossKnownDerivedRelations() {
        String sql = "WITH orders AS (SELECT id, amount, 7 AS batch FROM app.orders), "
                + "fees AS (SELECT id, fee FROM app.fees) "
                + "SELECT SUM(AMOUNT) AS paid, SUM(fee) AS fee_total, batch, id "
                + "FROM orders o JOIN fees f ON o.id=f.id GROUP BY batch, id";
        LineageResult result = parse(sql, new ParseContext());
        assertColumn(result, "paid", ColumnSourceStatus.RESOLVED, "orders.amount");
        assertColumn(result, "fee_total", ColumnSourceStatus.RESOLVED, "fees.fee");
        assertColumn(result, "batch", ColumnSourceStatus.SOURCE_FREE);
        assertColumn(result, "id", ColumnSourceStatus.UNRESOLVED);
    }

    @Test
    public void keepsDerivedJoinOwnershipUnresolvedWhenAWildcardCanExposeTheSameName() {
        String sql = "WITH orders AS (SELECT id, amount FROM app.orders), "
                + "fees AS (SELECT * FROM app.fees) SELECT amount AS unresolved_amount, o.amount AS owned_amount "
                + "FROM orders o JOIN fees f ON o.id=f.id";
        LineageResult result = parse(sql, new ParseContext());
        assertColumn(result, "unresolved_amount", ColumnSourceStatus.UNRESOLVED);
        assertColumn(result, "owned_amount", ColumnSourceStatus.RESOLVED, "orders.amount");
    }

    @Test
    public void keepsUsingKeysAheadOfOrdinaryNameMatching() {
        ParseContext context = schemas();
        context.getTableColumns().get("app.tags").add("id");
        LineageResult result = parse("SELECT id AS join_id, code AS tag_code FROM app.orders o "
                + "LEFT JOIN app.tags t USING (id)", context);
        assertColumn(result, "join_id", ColumnSourceStatus.RESOLVED, "orders.id");
        assertColumn(result, "tag_code", ColumnSourceStatus.RESOLVED, "tags.code");
    }

    private static ParseContext schemas() {
        ParseContext context = new ParseContext();
        context.getTableColumns().put("app.orders", new HashSet<>(Arrays.asList("id", "amount")));
        context.getTableColumns().put("app.tags", new HashSet<>(Arrays.asList("order_id", "code")));
        return context;
    }

    private static LineageResult parse(String sql, ParseContext context) {
        return LineSql.parse(sql, SqlDialect.MYSQL, context);
    }

    private static ColumnLineage assertColumn(LineageResult result, String name, ColumnSourceStatus status,
                                              String... sources) {
        List<ColumnLineage> matches = Stream.concat(result.getColumnLineage().stream(),
                        result.getUnresolvedColumns().stream())
                .filter(column -> name.equals(column.getTarget().getName())).collect(Collectors.toList());
        assertEquals(name + " " + result.getDiagnostics(), 1, matches.size());
        ColumnLineage column = matches.get(0);
        assertEquals(name, status, column.getSourceStatus());
        assertEquals(name, Arrays.asList(sources), column.getSources().stream()
                .map(source -> source.getTable().getName() + "." + source.getName()).collect(Collectors.toList()));
        return column;
    }

    private static void assertUsage(LineageResult result, ColumnUsageType usageType, String table, String column) {
        assertTrue(usageType + " " + table + "." + column, result.getColumnUsages().stream().anyMatch(usage ->
                usage.getType() == usageType
                        && new TableRef(null, "app", table).equals(usage.getColumn().getTable())
                        && column.equals(usage.getColumn().getName())));
    }
}
