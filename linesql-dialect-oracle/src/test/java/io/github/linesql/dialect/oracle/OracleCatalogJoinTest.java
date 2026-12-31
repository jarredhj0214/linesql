package io.github.linesql.dialect.oracle;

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

public class OracleCatalogJoinTest {
    @Test
    public void retainsKnownPredicateUsagesWhenOtherColumnOwnersAreUnknown() {
        String sql = "SELECT o.id FROM app.orders o "
                + "JOIN app.tags t ON o.id = t.order_id AND active = 1 "
                + "WHERE o.amount > 0 AND label_code IS NOT NULL";
        LineageResult result = parse(sql, new ParseContext());

        assertUsage(result, ColumnUsageType.JOIN_ON, "orders", "id");
        assertUsage(result, ColumnUsageType.JOIN_ON, "tags", "order_id");
        assertUsage(result, ColumnUsageType.WHERE, "orders", "amount");
        assertEquals(3, result.getColumnUsages().size());
    }

    private static final String JOIN = " FROM app.orders o JOIN app.tags t ON o.id = t.order_id";

    @Test
    public void resolvesOnlyMatchingInputAndCarriesSourcesIntoAWrite() {
        ParseContext context = schemas();
        LineageResult result = parse("SELECT CODE AS tag_code, amount AS net" + JOIN
                + " WHERE code > 0 ORDER BY amount", context);
        assertColumn(result, "tag_code", ColumnSourceStatus.RESOLVED, "tags.CODE");
        assertColumn(result, "net", ColumnSourceStatus.RESOLVED, "orders.AMOUNT");
        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertUsage(result, ColumnUsageType.WHERE, "tags", "CODE");
        assertUsage(result, ColumnUsageType.ORDER_BY, "orders", "AMOUNT");

        String cte = "WITH stage AS (SELECT code, amount" + JOIN + ") ";
        String write = "INSERT INTO app.summary (tag_code, net) ";
        LineageResult insert = parse(write + cte + "SELECT code, amount FROM stage", context);
        assertColumn(insert, "tag_code", ColumnSourceStatus.RESOLVED, "tags.CODE");
        ColumnLineage net = assertColumn(insert, "net", ColumnSourceStatus.RESOLVED, "orders.AMOUNT");
        assertEquals(new TableRef(null, "app", "summary"), net.getTarget().getTable());
    }

    @Test
    public void preservesQualifiedAndPartialSourcesWhenAnUnqualifiedNameIsAmbiguous() {
        ParseContext context = schemas();
        context.getTableColumns().get("app.orders").add("CODE");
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
    public void keepsQuotedAndUnquotedCatalogNamesDistinct() {
        ParseContext context = schemas();
        context.getTableColumns().get("app.orders").add("CODE");
        context.getTableColumns().get("app.tags").remove("CODE");
        context.getTableColumns().get("app.tags").add("Code");
        LineageResult result = parse("SELECT code AS bare_value, \"Code\" AS quoted_value" + JOIN, context);
        assertColumn(result, "bare_value", ColumnSourceStatus.RESOLVED, "orders.CODE");
        assertColumn(result, "quoted_value", ColumnSourceStatus.RESOLVED, "tags.Code");

        context.getTableColumns().get("app.orders").remove("CODE");
        LineageResult withoutBare = parse("SELECT code AS bare_value" + JOIN, context);
        assertColumn(withoutBare, "bare_value", ColumnSourceStatus.UNRESOLVED);
    }

    @Test
    public void keepsMergedUsingKeySemanticsBeforeCatalogMatching() {
        ParseContext context = schemas();
        context.getTableColumns().get("app.tags").add("ID");
        LineageResult result = parse("SELECT id AS join_id, code AS tag_code FROM app.orders o "
                + "LEFT JOIN app.tags t USING (id)", context);
        assertColumn(result, "join_id", ColumnSourceStatus.RESOLVED, "orders.id");
        assertColumn(result, "tag_code", ColumnSourceStatus.RESOLVED, "tags.CODE");
    }

    @Test
    public void resolvesMixedJoinColumnsWithOracleIdentifierSemantics() {
        ParseContext context = new ParseContext();
        context.getTableColumns().put("app.lookup_data", new HashSet<>(Arrays.asList("LOOKUP_ID", "fixed_cost")));
        String sql = "WITH q AS (SELECT p.amount + absent AS partial_cost, absent AS unknown_cost, 7 AS fixed_cost "
                + "FROM app.payments p JOIN app.fees f ON p.id = f.id) "
                + "SELECT partial_cost, unknown_cost, FIXED_COST AS fixed_cost, \"fixed_cost\" AS quoted_cost, lookup_id, missing "
                + "FROM q CROSS JOIN app.lookup_data m";
        LineageResult result = parse(sql, context);
        assertColumn(result, "partial_cost", ColumnSourceStatus.PARTIAL, "payments.amount");
        assertColumn(result, "unknown_cost", ColumnSourceStatus.UNRESOLVED);
        assertColumn(result, "fixed_cost", ColumnSourceStatus.SOURCE_FREE);
        assertColumn(result, "quoted_cost", ColumnSourceStatus.RESOLVED, "lookup_data.fixed_cost");
        assertColumn(result, "lookup_id", ColumnSourceStatus.RESOLVED, "lookup_data.LOOKUP_ID");
        assertColumn(result, "missing", ColumnSourceStatus.UNRESOLVED);

        context.getTableColumns().get("app.lookup_data").add("FIXED_COST");
        assertColumn(parse(sql, context), "fixed_cost", ColumnSourceStatus.UNRESOLVED);

        context.getTableColumns().get("app.lookup_data").add("CASE_COST");
        LineageResult quoted = parse("WITH q AS (SELECT 7 AS \"Case_Cost\" FROM dual) "
                + "SELECT \"Case_Cost\" AS quoted_value, case_cost AS bare_value FROM q CROSS JOIN app.lookup_data m", context);
        assertColumn(quoted, "quoted_value", ColumnSourceStatus.SOURCE_FREE);
        assertColumn(quoted, "bare_value", ColumnSourceStatus.RESOLVED, "lookup_data.CASE_COST");
    }

    @Test
    public void resolvesMixedJoinColumnsFromAnExplicitCteColumnList() {
        ParseContext context = new ParseContext();
        context.getTableColumns().put("app.lookup_data", new HashSet<>(Arrays.asList("QUOTED_COST", "LOOKUP_ID")));
        String sql = "WITH q (partial_cost, \"Quoted_Cost\", missing_cost) AS "
                + "(SELECT p.amount + absent, 7, absent FROM app.payments p JOIN app.fees f ON p.id = f.id) "
                + "SELECT partial_cost, \"Quoted_Cost\" AS quoted_value, quoted_cost AS bare_value, "
                + "missing_cost, lookup_id FROM q CROSS JOIN app.lookup_data";
        LineageResult result = parse(sql, context);
        assertColumn(result, "partial_cost", ColumnSourceStatus.PARTIAL, "payments.amount");
        assertColumn(result, "quoted_value", ColumnSourceStatus.SOURCE_FREE);
        assertColumn(result, "bare_value", ColumnSourceStatus.RESOLVED, "lookup_data.QUOTED_COST");
        assertColumn(result, "missing_cost", ColumnSourceStatus.UNRESOLVED);
        assertColumn(result, "lookup_id", ColumnSourceStatus.RESOLVED, "lookup_data.LOOKUP_ID");

        context.getTableColumns().get("app.lookup_data").add("Quoted_Cost");
        assertColumn(parse(sql, context), "quoted_value", ColumnSourceStatus.UNRESOLVED);
    }

    @Test
    public void resolvesUniqueColumnsAcrossDerivedOnlyJoinWithOracleNames() {
        String ctes = "WITH q AS (SELECT p.amount AS cost FROM app.payments p), "
                + "lookup_values AS (SELECT 7 AS \"Cost\" FROM dual) ";
        String select = "SELECT cost AS bare_value, \"Cost\" AS quoted_value FROM q CROSS JOIN lookup_values";
        LineageResult result = parse(ctes + select, new ParseContext());
        assertColumn(result, "bare_value", ColumnSourceStatus.RESOLVED, "payments.amount");
        assertColumn(result, "quoted_value", ColumnSourceStatus.SOURCE_FREE);
        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());

        LineageResult insert = parse("INSERT INTO app.summary (amount, marker) " + ctes + select, new ParseContext());
        ColumnLineage amount = assertColumn(insert, "amount", ColumnSourceStatus.RESOLVED, "payments.amount");
        assertEquals(new TableRef(null, "app", "summary"), amount.getTarget().getTable());
        assertColumn(insert, "marker", ColumnSourceStatus.SOURCE_FREE);
    }

    @Test
    public void keepsAmbiguousOrUnknownDerivedOnlyJoinColumnsUnresolved() {
        String sql = "SELECT cost FROM (SELECT p.amount AS cost FROM app.payments p) q CROSS JOIN ";
        for (String other : Arrays.asList("(SELECT 7 AS COST FROM dual) r", "(SELECT f.* FROM app.fees f) r")) {
            LineageResult result = parse(sql + other, new ParseContext());
            assertColumn(result, "cost", ColumnSourceStatus.UNRESOLVED);
        }
    }

    private static ParseContext schemas() {
        ParseContext context = new ParseContext();
        context.getTableColumns().put("app.orders", new HashSet<>(Arrays.asList("ID", "AMOUNT")));
        context.getTableColumns().put("app.tags", new HashSet<>(Arrays.asList("ORDER_ID", "CODE")));
        return context;
    }

    private static LineageResult parse(String sql, ParseContext context) {
        return LineSql.parse(sql, SqlDialect.ORACLE, context);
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
