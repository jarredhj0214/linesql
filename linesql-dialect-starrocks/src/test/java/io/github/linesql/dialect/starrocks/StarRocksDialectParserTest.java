package io.github.linesql.dialect.starrocks;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.linesql.core.LineSql;
import io.github.linesql.core.internal.SimpleDialectDetector;
import io.github.linesql.core.model.ColumnLineage;
import io.github.linesql.core.model.ColumnSourceStatus;
import io.github.linesql.core.model.ColumnUsage;
import io.github.linesql.core.model.ColumnUsageType;
import io.github.linesql.core.model.DiagnosticSeverity;
import io.github.linesql.core.model.LineageResult;
import io.github.linesql.core.model.ParseContext;
import io.github.linesql.core.model.ParseOptions;
import io.github.linesql.core.model.SqlDialect;
import io.github.linesql.core.model.StatementType;
import io.github.linesql.dialect.starrocks.antlr.StarRocksLineageLexer;
import io.github.linesql.dialect.starrocks.antlr.StarRocksParser;
import org.antlr.v4.runtime.CharStreams;
import org.antlr.v4.runtime.CommonTokenStream;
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
import java.util.stream.Collectors;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class StarRocksDialectParserTest {

    @Test
    public void resolvesWrappedOrderingAndGroupingPositions() {
        for (String position : Arrays.asList("(1)", "((1))", "+(1)", "-(-1)")) {
            LineageResult result = LineSql.parse("SELECT team AS label, SUM(amount) FROM app.events GROUP BY "
                    + position + " ORDER BY " + position, SqlDialect.STARROCKS);
            for (ColumnUsageType type : Arrays.asList(ColumnUsageType.GROUP_BY, ColumnUsageType.ORDER_BY)) {
                assertEquals(position + " " + type, Arrays.asList("team"), result.getColumnUsages().stream()
                        .filter(usage -> usage.getType() == type).map(usage -> usage.getColumn().getName())
                        .collect(Collectors.toList()));
            }
        }
    }

    @Test
    public void distinguishesSetOrderingPositionsFromConstantExpressions() {
        String query = "SELECT amount FROM app.events UNION ALL SELECT total FROM app.archive ORDER BY ";
        LineageResult wrapped = LineSql.parse(query + "(+1)", SqlDialect.STARROCKS);
        assertEquals(new HashSet<>(Arrays.asList("amount", "total")), wrapped.getColumnUsages().stream()
                .filter(usage -> usage.getType() == ColumnUsageType.ORDER_BY)
                .map(usage -> usage.getColumn().getName()).collect(Collectors.toSet()));
        for (String constant : Arrays.asList("(1+0)", "(1.0)", "(-1)", "(2)")) {
            LineageResult result = LineSql.parse(query + constant, SqlDialect.STARROCKS);
            assertFalse(constant, result.getColumnUsages().stream().anyMatch(usage -> usage.getType() == ColumnUsageType.ORDER_BY));
        }
    }

    @Test
    public void usesKnownInputNamesBeforeStarRocksGroupingAliases() {
        ParseContext schemas = new ParseContext();
        schemas.getTableColumns().put("sales.orders", new LinkedHashSet<>(Arrays.asList("status", "amount")));
        String sql = "SELECT SUM(o.amount) AS status FROM sales.orders o "
                + "GROUP BY status HAVING status > 0 ORDER BY status";
        LineageResult result = LineSql.parse(sql, SqlDialect.STARROCKS, schemas);
        assertEquals(Arrays.asList("GROUP_BY:sales.orders.status", "HAVING:sales.orders.status",
                        "ORDER_BY:sales.orders.amount"),
                result.getColumnUsages().stream().map(StarRocksDialectParserTest::columnUsageName)
                        .collect(Collectors.toList()));
    }

    @Test
    public void respectsSessionAndStatementStarRocksGroupingAliasSettings() {
        ParseContext schemas = new ParseContext();
        schemas.getTableColumns().put("sales.orders", new LinkedHashSet<>(Arrays.asList("status", "amount")));
        String plain = "SELECT o.amount AS status FROM sales.orders o GROUP BY status";
        String hinted = "SELECT /*+ SET_VAR(enable_groupby_use_output_alias=true) */ "
                + "o.amount AS status FROM sales.orders o GROUP BY status";
        String aggregate = "SELECT SUM(o.amount) AS status FROM sales.orders o GROUP BY status";
        String script = plain + "; SET @@session.enable_groupby_use_output_alias = true; "
                + plain + "; " + aggregate + "; " + hinted.replace("alias=true", "alias='false'") + "; " + plain
                + "; SET enable_groupby_use_output_alias = false; " + plain + "; " + hinted + "; " + plain + ";";
        assertEquals(Arrays.asList("status", "amount", "status", "status", "amount", "status", "amount", "status"),
                LineSql.parseScript(script, SqlDialect.STARROCKS, schemas).stream()
                        .filter(result -> result.getStatementType() == StatementType.SELECT)
                        .flatMap(result -> result.getColumnUsages().stream())
                        .filter(usage -> usage.getType() == ColumnUsageType.GROUP_BY)
                        .map(usage -> usage.getColumn().getName()).collect(Collectors.toList()));
    }

    @Test
    public void resolvesWhereAgainstInputsAndOrderByAgainstOutputAliases() {
        for (String sql : Arrays.asList(
                "SELECT o.amount AS status FROM sales.orders o WHERE status > 0 ORDER BY status",
                "WITH stage AS (SELECT o.amount, o.status FROM sales.orders o) "
                        + "SELECT stage.amount AS status FROM stage WHERE status > 0 ORDER BY status")) {
            LineageResult result = LineSql.parse(sql, SqlDialect.STARROCKS);
            List<String> usages = result.getColumnUsages().stream()
                    .map(StarRocksDialectParserTest::columnUsageName).collect(Collectors.toList());
            assertTrue(sql + " " + usages, usages.contains("WHERE:sales.orders.status"));
            assertTrue(sql + " " + usages, usages.contains("ORDER_BY:sales.orders.amount"));
            assertFalse(sql + " " + usages, usages.contains("WHERE:sales.orders.amount"));
        }
    }

    @Test
    public void preservesSourcesInAParenthesizedCommaJoin() {
        String sql = "SELECT a.id, b.net_amount, c.customer_name FROM (sales.orders a, sales.amounts b) "
                + "JOIN sales.customers c ON a.customer_id = c.id WHERE b.currency = 'USD'";
        LineageResult result = LineSql.parse(sql, SqlDialect.STARROCKS);
        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertEquals(list("sales.orders", "sales.amounts", "sales.customers"), tableNames(result.getInputTables()));
        assertColumnLineage(list("id <- sales.orders.id", "net_amount <- sales.amounts.net_amount",
                "customer_name <- sales.customers.customer_name"), result);
        assertEquals(list("JOIN_ON:sales.orders.customer_id", "JOIN_ON:sales.customers.id", "WHERE:sales.amounts.currency"),
                result.getColumnUsages().stream().map(StarRocksDialectParserTest::columnUsageName).collect(Collectors.toList()));
    }

    @Test
    public void expandsParenthesizedCommaJoinWildcardsInRelationOrder() {
        ParseContext schemas = new ParseContext();
        schemas.getTableColumns().put("sales.orders", new LinkedHashSet<>(list("id", "customer_id")));
        schemas.getTableColumns().put("sales.amounts", new LinkedHashSet<>(list("net_amount", "currency")));
        LineageResult result = LineSql.parse("SELECT * EXCLUDE (customer_id) FROM (sales.orders a, sales.amounts b) "
                + "ORDER BY 2", SqlDialect.STARROCKS, schemas);
        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertColumnLineage(list("id <- sales.orders.id", "net_amount <- sales.amounts.net_amount",
                "currency <- sales.amounts.currency"), result);
        assertEquals(list("ORDER_BY:sales.amounts.net_amount"), result.getColumnUsages().stream()
                .map(StarRocksDialectParserTest::columnUsageName).collect(Collectors.toList()));
    }

    @Test
    public void resolvesJoinPredicatesAgainstInputsInsteadOfOutputAliases() {
        ParseContext context = new ParseContext();
        context.getTableColumns().put("sales.orders", new LinkedHashSet<>(Arrays.asList("ref", "amount")));
        context.getTableColumns().put("sales.tags", Collections.singleton("order_ref"));
        String sql = "SELECT o.amount AS ref FROM sales.orders o JOIN sales.tags t ON ref = t.order_ref";
        LineageResult result = LineSql.parse(sql, SqlDialect.STARROCKS, context);
        List<String> usages = result.getColumnUsages().stream().filter(usage -> usage.getType() == ColumnUsageType.JOIN_ON)
                .map(StarRocksDialectParserTest::columnUsageName).collect(Collectors.toList());
        assertEquals(list("JOIN_ON:sales.orders.ref", "JOIN_ON:sales.tags.order_ref"), usages);
    }

    @Test
    public void retainsUnnamedAggregatesAndConstantsInStandaloneSelects() {
        LineageResult result = new StarRocksDialectParser().parse(
                "SELECT COUNT(*), SUM(o.amount), 7 FROM sales.orders o",
                ParseOptions.defaults(), new ParseContext());
        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        List<ColumnLineage> columns = result.getColumnLineage();
        assertEquals(3, columns.size());
        assertEquals("COUNT(*)", columns.get(0).getTarget().getName());
        assertEquals(ColumnSourceStatus.SOURCE_FREE, columns.get(0).getSourceStatus());
        assertEquals("SUM(o.amount)", columns.get(1).getTarget().getName());
        assertEquals(ColumnSourceStatus.RESOLVED, columns.get(1).getSourceStatus());
        assertEquals("amount", columns.get(1).getSources().get(0).getName());
        assertEquals("7", columns.get(2).getTarget().getName());
        assertEquals(ColumnSourceStatus.SOURCE_FREE, columns.get(2).getSourceStatus());
    }

    @Test
    public void keepsAnUnnamedAggregateWithAnUnknownColumnUnresolved() {
        LineageResult result = new StarRocksDialectParser().parse(
                "SELECT SUM(unknown_amount) FROM sales.orders o JOIN sales.payments p ON o.id=p.order_id",
                ParseOptions.defaults(), new ParseContext());
        assertEquals(1, result.getUnresolvedColumns().size());
        assertEquals("SUM(unknown_amount)", result.getUnresolvedColumns().get(0).getTarget().getName());
        assertEquals(ColumnSourceStatus.UNRESOLVED, result.getUnresolvedColumns().get(0).getSourceStatus());
        assertTrue(result.getDiagnostics().stream()
                .anyMatch(diagnostic -> "COLUMN_LINEAGE_PARTIAL".equals(diagnostic.getCode())));
    }

    @Test
    public void resolvesStringProjectionAliasesThroughCtesAndWrites() {
        String sql = "INSERT INTO app.report (billing_total, marker) "
                + "WITH pricing AS (SELECT amount + fee AS \"Order Total\", 1 'customer\\'s flag' FROM app.orders) "
                + "SELECT `Order Total`, `customer's flag` FROM pricing";
        LineageResult result = LineSql.parse(sql, SqlDialect.STARROCKS);
        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertEquals(Arrays.asList("billing_total", "marker"), result.getColumnLineage().stream()
                .map(column -> column.getTarget().getName()).collect(Collectors.toList()));
        assertEquals(Arrays.asList("app.orders.amount", "app.orders.fee"), result.getColumnLineage().get(0)
                .getSources().stream().map(StarRocksDialectParserTest::columnName).collect(Collectors.toList()));
        assertEquals(ColumnSourceStatus.SOURCE_FREE, result.getColumnLineage().get(1).getSourceStatus());
    }

    @Test
    public void tracesUnquotedLocationUsedAsAColumnName() {
        String sql = "WITH stage AS (SELECT LEFT(o.location, 3) AS prefix, o.location FROM app.orders o) "
                + "SELECT GROUP_CONCAT(prefix ORDER BY location SEPARATOR '|') AS labels FROM stage";
        LineageResult result = LineSql.parse(sql, SqlDialect.STARROCKS);
        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertEquals(Collections.singletonList("app.orders.location"), result.getColumnLineage().get(0)
                .getSources().stream().map(StarRocksDialectParserTest::columnName).distinct().collect(Collectors.toList()));
        assertEquals(Collections.singletonList("app.orders.location"), result.getColumnUsages().stream()
                .filter(usage -> "ORDER_BY".equals(usage.getType().name())).map(usage -> columnName(usage.getColumn()))
                .collect(Collectors.toList()));
    }

    @Test
    public void retainsConstantAndComputedPositionsInCteAndDerivedAliases() {
        for (String sql : Arrays.asList(
                "WITH stage (flag, total, order_key) AS "
                        + "(SELECT 7, o.amount + o.tax, o.id FROM app.orders o) SELECT * FROM stage",
                "SELECT q.* FROM (SELECT 7, o.amount + o.tax, o.id FROM app.orders o) "
                        + "q (flag, total, order_key)")) {
            LineageResult result = LineSql.parse(sql, SqlDialect.STARROCKS);
            assertColumnLineage(list("flag <- ", "total <- app.orders.amount, app.orders.tax",
                    "order_key <- app.orders.id"), result);
            assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        }
    }

    @Test
    public void retainsUnnamedSetPositionsWhenTheOtherDerivedBranchExpandsAWildcard() {
        String sql = "WITH recent AS (SELECT id, group_id FROM app.recent), "
                + "stage AS (SELECT a.*, b.raw_value AS value FROM recent a LEFT JOIN app.history b ON a.id = b.id "
                + "UNION ALL SELECT id, %s, archived_value FROM app.archive) SELECT id, group_id, value FROM stage";
        LineageResult computed = LineSql.parse(String.format(sql, "IF(group_id > 0, priority, 0)"), SqlDialect.STARROCKS);
        assertColumnLineage(list("id <- app.recent.id, app.archive.id",
                "group_id <- app.recent.group_id, app.archive.group_id, app.archive.priority",
                "value <- app.history.raw_value, app.archive.archived_value"), computed);
        assertTrue(computed.getDiagnostics().toString(), computed.getDiagnostics().isEmpty());

        LineageResult literal = LineSql.parse(String.format(sql, "0"), SqlDialect.STARROCKS);
        assertColumnLineage(list("id <- app.recent.id, app.archive.id", "group_id <- app.recent.group_id",
                "value <- app.history.raw_value, app.archive.archived_value"), literal);
        assertTrue(literal.getDiagnostics().toString(), literal.getDiagnostics().isEmpty());
    }

    @Test
    public void keepsAmbiguousDerivedNamesUnresolvedInJoinsAndSetOperations() {
        ParseContext context = new ParseContext();
        context.getTableColumns().put("app.orders", new LinkedHashSet<>(Arrays.asList("id", "amount", "status")));
        context.getTableColumns().put("app.tags", new LinkedHashSet<>(Arrays.asList("id", "status")));
        String paired = "WITH paired AS (SELECT * FROM app.orders o JOIN app.tags t ON o.id = t.id) ";
        LineageResult joined = LineSql.parse(paired + "SELECT status AS ambiguous, t.status AS resolved "
                + "FROM paired p JOIN app.tags t ON p.amount = t.id", SqlDialect.STARROCKS, context);
        assertColumnLineage(list("ambiguous <- ", "resolved <- app.tags.status"), joined);
        assertTrue(joined.getDiagnostics().stream().anyMatch(diagnostic ->
                "COLUMN_LINEAGE_PARTIAL".equals(diagnostic.getCode())
                        && diagnostic.getMessage().endsWith("include: ambiguous.")));

        LineageResult set = LineSql.parse(paired + "SELECT status FROM paired "
                + "UNION ALL SELECT t.status FROM app.tags t", SqlDialect.STARROCKS, context);
        assertColumnLineage(list("status <- app.tags.status"), set);
        assertTrue(set.getDiagnostics().stream().anyMatch(diagnostic ->
                "COLUMN_LINEAGE_PARTIAL".equals(diagnostic.getCode())
                        && diagnostic.getMessage().endsWith("include: status.")));
    }

    @Test
    public void resolvesStarRocksMixedJoinColumnsUsingKnownInputSchemas() {
        ParseContext context = new ParseContext();
        context.getTableColumns().put("app.lookup_data", new LinkedHashSet<>(Collections.singletonList("lookup_id")));
        String sql = "WITH q AS (SELECT p.amount + absent AS partial_cost, absent AS unknown_cost, 7 AS fixed_cost "
                + "FROM app.payments p JOIN app.fees f ON p.id = f.id) "
                + "SELECT partial_cost, unknown_cost, fixed_cost, lookup_id, missing FROM q CROSS JOIN app.lookup_data m";
        LineageResult result = LineSql.parse(sql, SqlDialect.STARROCKS, context);
        assertColumnLineage(list("partial_cost <- app.payments.amount", "unknown_cost <- ", "fixed_cost <- ",
                "lookup_id <- app.lookup_data.lookup_id", "missing <- "), result);
        assertEquals(Arrays.asList(ColumnSourceStatus.PARTIAL, ColumnSourceStatus.UNRESOLVED,
                        ColumnSourceStatus.SOURCE_FREE, ColumnSourceStatus.RESOLVED, ColumnSourceStatus.UNRESOLVED),
                result.getColumnLineage().stream().map(column -> column.getSourceStatus()).collect(Collectors.toList()));

        context.getTableColumns().get("app.lookup_data").add("FIXED_COST");
        LineageResult ambiguous = LineSql.parse(sql, SqlDialect.STARROCKS, context);
        assertEquals(ColumnSourceStatus.UNRESOLVED, ambiguous.getColumnLineage().get(2).getSourceStatus());
        assertTrue(ambiguous.getColumnLineage().get(2).getSources().isEmpty());
    }

    @Test
    public void bindsUsingWildcardInJoinOrderAndKeepsNonKeyDuplicates() {
        ParseContext context = new ParseContext();
        context.getTableColumns().put("app.orders", new LinkedHashSet<>(Arrays.asList("status", "id", "amount")));
        context.getTableColumns().put("app.tags", new LinkedHashSet<>(Arrays.asList("status", "id")));
        for (String join : Arrays.asList("LEFT", "RIGHT", "FULL OUTER")) {
            String sql = "WITH q (join_id, order_status, amount, tag_status) AS "
                    + "(SELECT * FROM app.orders o " + join + " JOIN app.tags t USING (id)) "
                    + "SELECT * FROM q ORDER BY 4";
            String key = "LEFT".equals(join) ? "app.orders.id" : "RIGHT".equals(join)
                    ? "app.tags.id" : "app.orders.id, app.tags.id";
            LineageResult result = LineSql.parse(sql, SqlDialect.STARROCKS, context);
            assertColumnLineage(list("join_id <- " + key, "order_status <- app.orders.status",
                    "amount <- app.orders.amount", "tag_status <- app.tags.status"), result);
            assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
            assertTrue(result.getColumnUsages().stream().anyMatch(usage ->
                    "ORDER_BY".equals(usage.getType().name())
                            && "app.tags.status".equals(columnName(usage.getColumn()))));
        }
    }

    @Test
    public void retainsStarRocksUsingKeysBeforeAnUnknownWildcardSuffix() {
        String sql = "WITH q (tenant_key, order_key, payload) AS "
                + "(SELECT * FROM app.orders o FULL OUTER JOIN app.tags t USING (tenant_id, id)) "
                + "SELECT tenant_key, order_key, payload FROM q";
        LineageResult result = LineSql.parse(sql, SqlDialect.STARROCKS);
        assertColumnLineage(list("tenant_key <- app.orders.tenant_id, app.tags.tenant_id",
                "order_key <- app.orders.id, app.tags.id", "payload <- "), result);
        assertEquals(Arrays.asList(ColumnSourceStatus.RESOLVED, ColumnSourceStatus.RESOLVED, ColumnSourceStatus.UNRESOLVED),
                result.getColumnLineage().stream().map(ColumnLineage::getSourceStatus).collect(Collectors.toList()));
        assertTrue(result.getDiagnostics().stream().anyMatch(d -> "COLUMN_LINEAGE_PARTIAL".equals(d.getCode())));

        LineageResult excluded = LineSql.parse("WITH q (order_key, payload) AS "
                + "(SELECT * EXCLUDE (tenant_id) FROM app.orders o JOIN app.tags t USING (tenant_id, id)) "
                + "SELECT order_key FROM q", SqlDialect.STARROCKS);
        assertColumnLineage(list("order_key <- app.orders.id"), excluded);

        ParseContext incomplete = new ParseContext();
        incomplete.getTableColumns().put("app.tags", Collections.singleton("payload"));
        LineageResult invalidKey = LineSql.parse(sql, SqlDialect.STARROCKS, incomplete);
        assertTrue(invalidKey.getColumnLineage().stream().allMatch(column -> column.getSources().isEmpty()));
    }

    @Test
    public void mapsChainedUsingWildcardPositionsBeforeApplyingExclusions() {
        ParseContext context = new ParseContext();
        context.getTableColumns().put("app.orders",
                new LinkedHashSet<>(Arrays.asList("status", "id", "region_id", "obsolete")));
        context.getTableColumns().put("app.tags", new LinkedHashSet<>(Arrays.asList("status", "id", "obsolete")));
        context.getTableColumns().put("app.regions",
                new LinkedHashSet<>(Arrays.asList("status", "region_id", "obsolete")));

        String template = "WITH q (region_key, order_key, order_status, tag_status, region_status) AS "
                + "(SELECT * EXCLUDE (obsolete) FROM app.orders o FULL OUTER JOIN app.tags t USING (id) "
                + "%s JOIN app.regions r USING (region_id)) SELECT * FROM q ORDER BY 5";
        for (String join : list("LEFT", "RIGHT")) {
            LineageResult result = LineSql.parse(String.format(template, join), SqlDialect.STARROCKS, context);
            String regionKey = "LEFT".equals(join) ? "app.orders.region_id" : "app.regions.region_id";
            assertColumnLineage(list("region_key <- " + regionKey, "order_key <- app.orders.id, app.tags.id",
                    "order_status <- app.orders.status", "tag_status <- app.tags.status",
                    "region_status <- app.regions.status"), result);
            assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
            assertTrue(result.getColumnUsages().stream().anyMatch(usage ->
                    "ORDER_BY".equals(usage.getType().name())
                            && "app.regions.status".equals(columnName(usage.getColumn()))));
        }

        context.getTableColumns().remove("app.regions");
        LineageResult unknown = LineSql.parse(String.format(template, "LEFT"), SqlDialect.STARROCKS, context);
        assertTrue(unknown.getDiagnostics().stream().anyMatch(d -> "COLUMN_LINEAGE_PARTIAL".equals(d.getCode())));
    }

    @Test
    public void retainsTopLevelSetPositionsWhenADerivedWildcardExpands() {
        LineageResult result = LineSql.parse("WITH recent AS (SELECT id, group_id FROM app.recent) "
                + "SELECT a.*, b.raw_value AS value FROM recent a LEFT JOIN app.history b ON a.id = b.id "
                + "UNION ALL SELECT id, IF(group_id > 0, priority, 0), archived_value FROM app.archive",
                SqlDialect.STARROCKS);
        assertColumnLineage(list("id <- app.recent.id, app.archive.id",
                "group_id <- app.recent.group_id, app.archive.group_id, app.archive.priority",
                "value <- app.history.raw_value, app.archive.archived_value"), result);
        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
    }

    @Test
    public void keepsOnlyKnownSetPrefixBeforeAnUnknownPlainWildcard() {
        LineageResult result = LineSql.parse("SELECT a.id, a.*, a.tax FROM app.orders a "
                + "UNION ALL SELECT id, amount, cost, tax FROM app.refunds", SqlDialect.STARROCKS);
        assertColumnLineage(list("id <- app.orders.id, app.refunds.id",
                "* <- app.orders.*, app.orders.tax, app.refunds.amount, app.refunds.cost, app.refunds.tax"), result);
        assertTrue(result.getDiagnostics().stream().anyMatch(d -> "COLUMN_LINEAGE_PARTIAL".equals(d.getCode())));
    }

    @Test
    public void resolvesSetOrderByOrdinalsAfterKnownWildcardExpansion() {
        LineageResult result = LineSql.parse("WITH visible AS (SELECT id, amount FROM app.orders) "
                + "SELECT v.* FROM visible v UNION ALL SELECT id, credit FROM app.refunds ORDER BY 2", SqlDialect.STARROCKS);
        assertEquals(Arrays.asList("app.orders.amount", "app.refunds.credit"), result.getColumnUsages().stream()
                .filter(usage -> "ORDER_BY".equals(usage.getType().name())).map(usage -> columnName(usage.getColumn()))
                .collect(Collectors.toList()));
    }

    @Test
    public void keepsSetOrderByOrdinalsWithinTheProvenPrefix() {
        LineageResult result = LineSql.parse("SELECT a.id, a.*, a.tax FROM app.orders a "
                + "UNION ALL SELECT id, amount, cost, tax FROM app.refunds ORDER BY 1, 3", SqlDialect.STARROCKS);
        assertEquals(Arrays.asList("app.orders.id", "app.refunds.id"), result.getColumnUsages().stream()
                .filter(usage -> "ORDER_BY".equals(usage.getType().name())).map(usage -> columnName(usage.getColumn()))
                .collect(Collectors.toList()));
    }

    @Test
    public void doesNotZipSetPositionsAfterAnUnknownExcludeWildcard() {
        String sql = "SELECT o.id, o.* EXCLUDE (id), o.tax FROM app.orders o "
                + "UNION ALL SELECT r.id, r.amount, r.cost, r.tax FROM app.tags r";
        LineageResult query = LineSql.parse(sql, SqlDialect.STARROCKS);
        assertColumnLineage(list("id <- app.orders.id, app.tags.id",
                "* <- app.orders.*, app.orders.tax, app.tags.amount, app.tags.cost, app.tags.tax"), query);
        LineageResult write = LineSql.parse("INSERT INTO app.summary (first_id, line_amount, line_cost, fee) " + sql,
                SqlDialect.STARROCKS);
        assertColumnLineage(list("app.summary.first_id <- app.orders.id, app.tags.id", "app.summary.line_amount <- ",
                "app.summary.line_cost <- ", "app.summary.fee <- ",
                "app.summary.* <- app.orders.*, app.orders.tax, app.tags.amount, app.tags.cost, app.tags.tax"), write);
        assertTrue(write.getDiagnostics().stream().anyMatch(diagnostic ->
                "COLUMN_LINEAGE_PARTIAL".equals(diagnostic.getCode())
                        && diagnostic.getMessage().contains("line_amount, line_cost, fee")));
    }

    @Test
    public void doesNotBindWriteColumnsBeyondAnUnknownExcludeWildcard() {
        String sql = "INSERT INTO app.summary (first_id, left_value, right_value, tail_fee) "
                + "SELECT o.id, o.* EXCLUDE (id), o.tax FROM app.orders o";
        LineageResult unknown = LineSql.parse(sql, SqlDialect.STARROCKS);
        assertColumnLineage(list("app.summary.first_id <- app.orders.id", "app.summary.left_value <- ",
                "app.summary.right_value <- ", "app.summary.tail_fee <- ", "app.summary.* <- app.orders.*, app.orders.tax"),
                unknown);
        assertTrue(unknown.getDiagnostics().stream().anyMatch(diagnostic ->
                "COLUMN_LINEAGE_PARTIAL".equals(diagnostic.getCode())
                        && diagnostic.getMessage().contains("left_value, right_value, tail_fee")));

        String viaCte = "INSERT INTO app.summary (first_id, left_value, right_value, tail_fee) "
                + "WITH stage AS (SELECT o.id, o.* EXCLUDE (id), o.tax FROM app.orders o) SELECT * FROM stage";
        assertColumnLineage(list("app.summary.first_id <- app.orders.id", "app.summary.left_value <- ",
                "app.summary.right_value <- ", "app.summary.tail_fee <- ", "app.summary.* <- app.orders.*, app.orders.tax"),
                LineSql.parse(viaCte, SqlDialect.STARROCKS));

        ParseContext context = new ParseContext();
        context.getTableColumns().put("app.orders", new LinkedHashSet<>(Arrays.asList("id", "amount", "tax")));
        LineageResult known = LineSql.parse(sql, SqlDialect.STARROCKS, context);
        assertColumnLineage(list("app.summary.first_id <- app.orders.id",
                "app.summary.left_value <- app.orders.amount", "app.summary.right_value <- app.orders.tax",
                "app.summary.tail_fee <- app.orders.tax"), known);
    }

    @Test
    public void expandsExcludeWithKnownSchemaAndMarksUnknownWildcard() {
        ParseContext context = new ParseContext();
        context.getTableColumns().put("app.orders", new LinkedHashSet<>(Arrays.asList("id", "amount", "tax")));
        for (String wildcard : Arrays.asList("*", "o.*")) {
            String sql = "SELECT " + wildcard + " EXCLUDE (ID) FROM app.orders o";
            LineageResult result = LineSql.parse(sql, SqlDialect.STARROCKS, context);
            assertColumnLineage(list("amount <- app.orders.amount", "tax <- app.orders.tax"), result);
            assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
            LineageResult unknown = LineSql.parse(sql, SqlDialect.STARROCKS);
            assertColumnLineage(list("* <- app.orders.*"), unknown);
            assertTrue(unknown.getDiagnostics().stream().anyMatch(diagnostic ->
                    "COLUMN_LINEAGE_PARTIAL".equals(diagnostic.getCode())));
            LineageResult derived = LineSql.parse("SELECT q.* FROM (" + sql + ") q (net, fee)",
                    SqlDialect.STARROCKS, context);
            assertColumnLineage(list("net <- app.orders.amount", "fee <- app.orders.tax"), derived);
        }

        context.getTableColumns().put("app.tags", new LinkedHashSet<>(Arrays.asList("id", "tag")));
        LineageResult usingExcluded = LineSql.parse("SELECT * EXCLUDE (id) FROM app.orders o "
                + "JOIN app.tags t USING (id)", SqlDialect.STARROCKS, context);
        assertColumnLineage(list("amount <- app.orders.amount", "tax <- app.orders.tax",
                "tag <- app.tags.tag"), usingExcluded);
    }

    @Test
    public void excludesWildcardColumnsWithExceptBeforeBindingSetAndWritePositions() {
        ParseContext context = new ParseContext();
        context.getTableColumns().put("app.orders", new LinkedHashSet<>(Arrays.asList("id", "amount", "tax")));
        String sql = "INSERT INTO app.report (net, charge) SELECT o.* EXCEPT (id) FROM app.orders o "
                + "EXCEPT SELECT amount, tax FROM app.refunds";
        LineageResult result = LineSql.parse(sql, SqlDialect.STARROCKS, context);
        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertColumnLineage(list("app.report.net <- app.orders.amount, app.refunds.amount",
                "app.report.charge <- app.orders.tax, app.refunds.tax"), result);

        LineageResult unknown = LineSql.parse("SELECT * EXCEPT (id) FROM app.orders", SqlDialect.STARROCKS);
        assertColumnLineage(list("* <- app.orders.*"), unknown);
        assertTrue(unknown.getDiagnostics().stream().anyMatch(diagnostic ->
                "COLUMN_LINEAGE_PARTIAL".equals(diagnostic.getCode())));
    }

    @Test
    public void carriesOrderedDuplicateWildcardColumnsThroughCteAndDerivedTable() {
        ParseContext context = new ParseContext();
        context.getTableColumns().put("app.orders", new LinkedHashSet<>(Arrays.asList("id", "status")));
        context.getTableColumns().put("app.tags", new LinkedHashSet<>(Arrays.asList("id", "status")));
        for (String projection : Arrays.asList("*", "o.*, t.*")) {
            String input = "WITH paired AS (SELECT " + projection
                    + " FROM app.orders o JOIN app.tags t ON o.id = t.id) ";
            LineageResult result = LineSql.parse(input + "SELECT q.* FROM (SELECT * FROM paired) "
                    + "q (left_id, left_status, right_id, right_status) ORDER BY 4", SqlDialect.STARROCKS, context);
            assertColumnLineage(list("left_id <- app.orders.id", "left_status <- app.orders.status",
                    "right_id <- app.tags.id", "right_status <- app.tags.status"), result);
            assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
            assertTrue(result.getColumnUsages().stream().anyMatch(usage ->
                    "ORDER_BY".equals(usage.getType().name()) && "app.tags.status".equals(columnName(usage.getColumn()))));

            LineageResult ambiguous = LineSql.parse(input + "SELECT paired.status AS unclear FROM paired",
                    SqlDialect.STARROCKS, context);
            assertColumnLineage(list("unclear <- "), ambiguous);
            assertTrue(ambiguous.getDiagnostics().stream().anyMatch(diagnostic ->
                    "COLUMN_LINEAGE_PARTIAL".equals(diagnostic.getCode()) && diagnostic.getMessage().contains("unclear")));
        }
    }

    @Test
    public void reportsNamedOutputsAfterUnknownStarWithoutShiftingKnownSources() {
        String sql = "WITH stage (order_key, flag, body_id, body_amount, tail_amount) AS "
                + "(SELECT o.id, 7, o.*, o.amount FROM app.orders o) ";
        LineageResult result = LineSql.parse(sql + "SELECT * FROM stage", SqlDialect.STARROCKS);
        assertColumnLineage(list("order_key <- app.orders.id", "flag <- ", "body_id <- ", "body_amount <- ",
                "tail_amount <- "), result);
        assertTrue(result.getDiagnostics().stream().anyMatch(diagnostic ->
                "COLUMN_LINEAGE_PARTIAL".equals(diagnostic.getCode())
                        && diagnostic.getMessage().endsWith("include: body_id, body_amount, tail_amount.")));
        assertTrue(LineSql.parse(sql + "SELECT order_key, flag FROM stage", SqlDialect.STARROCKS)
                .getDiagnostics().isEmpty());
    }

    @Test
    public void resolvesBareColumnsFromCompletePhysicalJoinSchemas() {
        ParseContext context = physicalJoinContext();
        LineageResult result = LineSql.parse("SELECT CODE AS tag_code, amount AS net_amount FROM app.orders o "
                + "JOIN app.tags t ON o.id = t.order_id WHERE code > 0 ORDER BY amount",
                SqlDialect.STARROCKS, context);

        assertColumnLineage(list("tag_code <- app.tags.code", "net_amount <- app.orders.amount"), result);
        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertTrue(result.getColumnUsages().stream().anyMatch(usage ->
                "WHERE".equals(usage.getType().name()) && "app.tags.code".equals(columnName(usage.getColumn()))));
        assertTrue(result.getColumnUsages().stream().anyMatch(usage ->
                "ORDER_BY".equals(usage.getType().name()) && "app.orders.amount".equals(columnName(usage.getColumn()))));

        String insert = "INSERT INTO app.summary (tag_code, net_amount) "
                + "WITH stage AS (SELECT code, amount FROM app.orders o JOIN app.tags t ON o.id = t.order_id) "
                + "SELECT code, amount FROM stage";
        assertColumnLineage(list("app.summary.tag_code <- app.tags.code", "app.summary.net_amount <- app.orders.amount"),
                LineSql.parse(insert, SqlDialect.STARROCKS, context));
    }

    @Test
    public void keepsKnownEdgesWhenAnUnqualifiedJoinColumnIsAmbiguous() {
        ParseContext context = physicalJoinContext();
        context.getTableColumns().get("app.orders").add("code");
        LineageResult result = LineSql.parse("SELECT code AS unclear, o.amount + code AS partial_total, "
                + "t.code AS qualified_code, absent AS absent_value FROM app.orders o JOIN app.tags t ON o.id = t.order_id",
                SqlDialect.STARROCKS, context);
        assertColumnLineage(list("partial_total <- app.orders.amount", "qualified_code <- app.tags.code"), result);
        assertEquals(ColumnSourceStatus.PARTIAL, result.getColumnLineage().get(0).getSourceStatus());
        assertEquals(list("unclear", "absent_value"), result.getUnresolvedColumns().stream()
                .map(column -> column.getTarget().getName()).collect(Collectors.toList()));
        assertTrue(result.getDiagnostics().stream().anyMatch(diagnostic ->
                "COLUMN_LINEAGE_PARTIAL".equals(diagnostic.getCode())
                        && diagnostic.getMessage().contains("unclear") && diagnostic.getMessage().contains("partial_total")));
    }

    @Test
    public void doesNotInferOwnershipFromIncompleteSchemasOrCollapseSelfJoinAliases() {
        ParseContext context = physicalJoinContext();
        context.getTableColumns().remove("app.tags");
        LineageResult result = LineSql.parse("SELECT amount AS unclear, o.amount AS qualified_amount "
                + "FROM app.orders o JOIN app.tags t ON o.id = t.order_id", SqlDialect.STARROCKS, context);
        assertColumnLineage(list("qualified_amount <- app.orders.amount"), result);
        assertEquals(list("unclear"), result.getUnresolvedColumns().stream()
                .map(column -> column.getTarget().getName()).collect(Collectors.toList()));

        context.getTableColumns().put("app.tags", Collections.emptySet());
        LineageResult emptySchema = LineSql.parse("SELECT amount AS unclear FROM app.orders o "
                + "JOIN app.tags t ON o.id = t.order_id", SqlDialect.STARROCKS, context);
        assertEquals(list("unclear"), emptySchema.getUnresolvedColumns().stream()
                .map(column -> column.getTarget().getName()).collect(Collectors.toList()));

        String selfJoin = "SELECT id AS unclear, other.id AS qualified_id FROM app.orders o "
                + "JOIN app.orders other ON o.id = other.id";
        for (ParseContext schemas : Arrays.asList(context, new ParseContext())) {
            LineageResult self = LineSql.parse(selfJoin, SqlDialect.STARROCKS, schemas);
            assertColumnLineage(list("qualified_id <- app.orders.id"), self);
            assertEquals(list("unclear"), self.getUnresolvedColumns().stream()
                    .map(column -> column.getTarget().getName()).collect(Collectors.toList()));
            assertTrue(self.getUnresolvedColumns().stream()
                    .allMatch(column -> column.getSourceStatus() == ColumnSourceStatus.UNRESOLVED));
        }
    }

    @Test
    public void preservesResolvedStarRocksPredicateUsagesWhenOtherColumnsAreUnknown() {
        String sql = "SELECT o.id FROM app.orders o JOIN app.tags t ON o.id = t.order_id AND active "
                + "WHERE o.amount > 0 AND code IS NOT NULL";
        LineageResult unknown = LineSql.parse(sql, SqlDialect.STARROCKS);
        assertEquals(list("JOIN_ON:app.orders.id", "JOIN_ON:app.tags.order_id", "WHERE:app.orders.amount"),
                unknown.getColumnUsages().stream().map(usage -> usage.getType() + ":" + columnName(usage.getColumn()))
                        .collect(Collectors.toList()));

        ParseContext schemas = physicalJoinContext();
        schemas.getTableColumns().get("app.tags").add("active");
        LineageResult resolved = LineSql.parse(sql, SqlDialect.STARROCKS, schemas);
        assertEquals(list("JOIN_ON:app.orders.id", "JOIN_ON:app.tags.order_id", "JOIN_ON:app.tags.active",
                        "WHERE:app.orders.amount", "WHERE:app.tags.code"),
                resolved.getColumnUsages().stream().map(usage -> usage.getType() + ":" + columnName(usage.getColumn()))
                        .collect(Collectors.toList()));
    }

    @Test
    public void doesNotExposeColumnsFromTheHiddenSideOfSemiAndAntiJoins() {
        for (String join : list("LEFT SEMI JOIN", "LEFT ANTI JOIN")) {
            LineageResult result = LineSql.parse("SELECT code AS hidden, o.amount AS visible_amount FROM app.orders o "
                    + join + " app.tags t ON o.id = t.order_id", SqlDialect.STARROCKS, physicalJoinContext());
            assertColumnLineage(list("visible_amount <- app.orders.amount"), result);
            assertEquals(list("hidden"), result.getUnresolvedColumns().stream()
                    .map(column -> column.getTarget().getName()).collect(Collectors.toList()));
        }
    }

    @Test
    public void resolvesLeftSemiAndAntiOutputsInTheirOwnStarRocksScope() {
        for (String join : list("LEFT SEMI JOIN", "LEFT ANTI JOIN")) {
            ParseContext context = physicalJoinContext();
            context.getTableColumns().get("app.tags").add("amount");
            String from = " FROM app.orders o " + join + " app.tags t ON o.id = t.order_id";
            LineageResult projected = LineSql.parse("SELECT amount, t.code AS hidden" + from,
                    SqlDialect.STARROCKS, context);
            assertEquals(list("app.orders", "app.tags"), projected.getInputTables().stream()
                    .map(StarRocksDialectParserTest::tableName).collect(Collectors.toList()));
            assertColumnLineage(list("amount <- app.orders.amount"), projected);
            assertEquals(list("hidden"), projected.getUnresolvedColumns().stream()
                    .map(column -> column.getTarget().getName()).collect(Collectors.toList()));
            assertEquals(list("JOIN_ON:app.orders.id", "JOIN_ON:app.tags.order_id"), projected.getColumnUsages()
                    .stream().map(usage -> usage.getType() + ":" + columnName(usage.getColumn()))
                    .collect(Collectors.toList()));

            String derived = "WITH stage AS (SELECT id, amount FROM app.orders), "
                    + "filtered AS (SELECT * FROM stage s " + join + " app.tags t ON s.id = t.order_id) "
                    + "SELECT id, amount FROM filtered";
            LineageResult wildcard = LineSql.parse(derived, SqlDialect.STARROCKS, context);
            assertColumnLineage(list("id <- app.orders.id", "amount <- app.orders.amount"), wildcard);

            context.getTableColumns().get("app.tags").add("id");
            LineageResult using = LineSql.parse("SELECT id, amount FROM app.orders o " + join
                    + " app.tags t USING (id)", SqlDialect.STARROCKS, context);
            assertColumnLineage(list("id <- app.orders.id", "amount <- app.orders.amount"), using);
            assertEquals(list("JOIN_ON:app.orders.id", "JOIN_ON:app.tags.id"), using.getColumnUsages()
                    .stream().map(usage -> usage.getType() + ":" + columnName(usage.getColumn()))
                    .collect(Collectors.toList()));
        }
    }

    @Test
    public void resolvesRightSemiAndAntiOutputsInTheirOwnStarRocksScope() {
        for (String join : list("RIGHT SEMI JOIN", "RIGHT ANTI JOIN")) {
            ParseContext context = physicalJoinContext();
            context.getTableColumns().get("app.orders").add("code");
            String from = " FROM app.orders o " + join + " app.tags t ON o.id = t.order_id";
            LineageResult projected = LineSql.parse("SELECT code, o.amount AS hidden, amount AS missing" + from,
                    SqlDialect.STARROCKS, context);
            assertEquals(list("app.orders", "app.tags"), projected.getInputTables().stream()
                    .map(StarRocksDialectParserTest::tableName).collect(Collectors.toList()));
            assertColumnLineage(list("code <- app.tags.code"), projected);
            assertEquals(list("hidden", "missing"), projected.getUnresolvedColumns().stream()
                    .map(column -> column.getTarget().getName()).collect(Collectors.toList()));
            assertEquals(list("JOIN_ON:app.orders.id", "JOIN_ON:app.tags.order_id"), projected.getColumnUsages()
                    .stream().map(usage -> usage.getType() + ":" + columnName(usage.getColumn()))
                    .collect(Collectors.toList()));

            String derived = "WITH tag_stage AS (SELECT order_id, code FROM app.tags), "
                    + "filtered AS (SELECT * FROM app.orders o " + join + " tag_stage t ON o.id = t.order_id) "
                    + "SELECT order_id, code FROM filtered";
            LineageResult wildcard = LineSql.parse(derived, SqlDialect.STARROCKS, context);
            assertColumnLineage(list("order_id <- app.tags.order_id", "code <- app.tags.code"), wildcard);

            context.getTableColumns().get("app.tags").add("id");
            LineageResult using = LineSql.parse("SELECT id, code FROM app.orders o " + join
                    + " app.tags t USING (id)", SqlDialect.STARROCKS, context);
            assertColumnLineage(list("id <- app.tags.id", "code <- app.tags.code"), using);
            assertEquals(list("JOIN_ON:app.orders.id", "JOIN_ON:app.tags.id"), using.getColumnUsages()
                    .stream().map(usage -> usage.getType() + ":" + columnName(usage.getColumn()))
                    .collect(Collectors.toList()));

            LineageResult preceding = LineSql.parse("SELECT g.group_id, t.code FROM app.regions g, app.orders o "
                    + join + " app.tags t ON o.id = t.order_id", SqlDialect.STARROCKS, context);
            assertColumnLineage(list("group_id <- app.regions.group_id", "code <- app.tags.code"), preceding);
        }
    }

    private static ParseContext physicalJoinContext() {
        ParseContext context = new ParseContext();
        context.getTableColumns().put("app.orders", new HashSet<>(Arrays.asList("id", "amount")));
        context.getTableColumns().put("app.tags", new HashSet<>(Arrays.asList("order_id", "code")));
        return context;
    }

    private final StarRocksDialectParser parser = new StarRocksDialectParser();

    @Test
    public void exportModesPreserveSelectedColumnOrderAndMetadataScopes() {
        for (String mode : list("SYNC", "ASYNC")) {
            LineageResult exported = parser.parse(
                    "EXPORT TABLE sales.orders PARTITION (p1) (amount,id) TO 's3://bucket/export/' "
                            + "WITH " + mode + " MODE PROPERTIES ('column_separator'=',') WITH BROKER broker1",
                    ParseOptions.defaults(), new ParseContext());
            assertTrue(exported.getDiagnostics().toString(), exported.getDiagnostics().isEmpty());
            assertEquals(list("sales.orders"), tableNames(exported.getInputTables()));
            assertTrue(exported.getOutputTables().isEmpty());
            assertColumnLineage(list("amount <- sales.orders.amount", "id <- sales.orders.id"), exported);
        }

        List<LineageResult> results = LineSql.parseScript(
                "SHOW EXPORT IN sales WHERE queryid='id' ORDER BY state LIMIT 1;"
                        + "CANCEL EXPORT IN sales WHERE queryid='id';",
                SqlDialect.STARROCKS);
        assertEquals(2, results.size());
        for (LineageResult result : results) {
            assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
            assertTrue(result.getInputTables().isEmpty());
            assertTrue(result.getColumnLineage().isEmpty());
            assertTrue(result.getColumnUsages().stream().map(StarRocksDialectParserTest::columnUsageName)
                    .anyMatch("READ_METADATA:queryid"::equals));
        }
    }

    @Test
    public void insertTargetListUsesExpandedProjectionPositions() {
        LineageResult result = parser.parse(
                "INSERT INTO ads.result (order_id, price, flag, fee_total) WITH LABEL insert_batch "
                        + "SELECT q.* EXCLUDE (fee), 7, q.fee * 2 "
                        + "FROM (SELECT id, fee, amount FROM sales.orders) q",
                ParseOptions.defaults(), new ParseContext());

        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertEquals(list("sales.orders"), tableNames(result.getInputTables()));
        assertEquals(list("ads.result"), tableNames(result.getOutputTables()));
        assertColumnLineage(list("ads.result.order_id <- sales.orders.id",
                "ads.result.price <- sales.orders.amount", "ads.result.flag <- ",
                "ads.result.fee_total <- sales.orders.fee"), result);
    }

    @Test
    public void recordsBothSidesOfConditionalInsertComparison() {
        LineageResult result = parser.parse(
                "INSERT INTO ads.current_orders (id, price, ver) PROPERTIES ('merge_condition'='ver') "
                        + "SELECT id, amount, received_version FROM sales.orders",
                ParseOptions.defaults(), new ParseContext());

        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertColumnLineage(list("ads.current_orders.id <- sales.orders.id",
                "ads.current_orders.price <- sales.orders.amount",
                "ads.current_orders.ver <- sales.orders.received_version"), result);
        assertEquals(list("MERGE_WHEN:ads.current_orders.ver", "MERGE_WHEN:sales.orders.received_version"),
                result.getColumnUsages().stream()
                        .map(StarRocksDialectParserTest::columnUsageName).collect(Collectors.toList()));
    }

    @Test
    public void insertLabelsCanFollowByNameOrPrecedeAValuesColumnList() {
        LineageResult byName = parser.parse(
                "INSERT INTO ads.result BY NAME WITH LABEL insert_batch "
                        + "SELECT amount AS price, id AS order_id FROM sales.orders",
                ParseOptions.defaults(), new ParseContext());
        assertTrue(byName.getDiagnostics().toString(), byName.getDiagnostics().isEmpty());
        assertColumnLineage(list("ads.result.price <- sales.orders.amount",
                "ads.result.order_id <- sales.orders.id"), byName);

        LineageResult values = parser.parse(
                "INSERT INTO ads.result WITH LABEL defaults_batch (order_id, price) VALUES (1, DEFAULT)",
                ParseOptions.defaults(), new ParseContext());
        assertTrue(values.getDiagnostics().toString(), values.getDiagnostics().isEmpty());
        assertEquals(list("ads.result"), tableNames(values.getOutputTables()));
        assertTrue(values.getInputTables().isEmpty());
        assertTrue(values.getColumnLineage().isEmpty());
    }

    @Test
    public void ctasAndViewColumnsMapWildcardOutputsByExpandedPosition() {
        String query = "SELECT q.*, 7, q.amount * 2 FROM (SELECT id, amount FROM sales.orders) q";
        List<LineageResult> results = LineSql.parseScript(
                "CREATE TABLE ads.t (order_id, price, flag, total) AS " + query + ";"
                        + "CREATE VIEW ads.v (order_id, price, flag, total) AS " + query + ";"
                        + "ALTER VIEW ads.v (new_id, new_price, flag, total) AS " + query + ";"
                        + "SELECT * FROM ads.v;",
                SqlDialect.STARROCKS);
        assertEquals(4, results.size());
        for (LineageResult result : results) {
            assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        }
        assertColumnLineage(list("ads.t.order_id <- sales.orders.id", "ads.t.price <- sales.orders.amount",
                "ads.t.flag <- ", "ads.t.total <- sales.orders.amount"), results.get(0));
        assertColumnLineage(list("ads.v.order_id <- sales.orders.id", "ads.v.price <- sales.orders.amount",
                "ads.v.flag <- ", "ads.v.total <- sales.orders.amount"), results.get(1));
        assertColumnLineage(list("new_id <- sales.orders.id", "new_price <- sales.orders.amount",
                "flag <- ", "total <- sales.orders.amount"), results.get(3));
    }

    @Test
    public void cteUpdateAndDeleteResolveSourceAndTargetDependencies() {
        List<LineageResult> results = LineSql.parseScript(
                "WITH src AS (SELECT order_id AS id, amount AS price FROM sales.incoming) "
                        + "UPDATE sales.current_orders SET price=src.price FROM src "
                        + "WHERE current_orders.id=src.id;"
                        + "WITH src AS (SELECT order_id AS id FROM sales.incoming) "
                        + "DELETE FROM sales.current_orders USING src WHERE current_orders.id=src.id;",
                SqlDialect.STARROCKS);

        assertEquals(2, results.size());
        for (LineageResult result : results) {
            assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
            assertEquals(list("sales.incoming", "sales.current_orders"), tableNames(result.getInputTables()));
            assertEquals(list("sales.current_orders"), tableNames(result.getOutputTables()));
            assertEquals(list("WHERE:sales.current_orders.id", "WHERE:sales.incoming.order_id"),
                    result.getColumnUsages().stream()
                            .map(StarRocksDialectParserTest::columnUsageName).collect(Collectors.toList()));
        }
        assertColumnLineage(list("sales.current_orders.price <- sales.incoming.amount"), results.get(0));
        assertTrue(results.get(1).getColumnLineage().isEmpty());
    }

    @Test
    public void keepsStarRocksSetWildcardSourcesPartialUntilOffsetsAreKnown() {
        String sql = "WITH rolled AS (SELECT * FROM ods.users "
                + "UNION ALL SELECT amount, old_total FROM ods.history) SELECT r.amount FROM rolled r";
        LineageResult unknown = LineSql.parse(sql, SqlDialect.STARROCKS);
        assertColumnLineage(list("amount <- ods.users.amount"), unknown);
        assertEquals(ColumnSourceStatus.PARTIAL, unknown.getColumnLineage().get(0).getSourceStatus());
        assertTrue(unknown.getDiagnostics().stream().anyMatch(d -> d.getCode().equals("COLUMN_LINEAGE_PARTIAL")));

        ParseContext context = new ParseContext();
        context.getTableColumns().put("ods.users", new LinkedHashSet<>(list("user_id", "amount")));
        LineageResult known = parser.parse(sql, ParseOptions.defaults(), context);
        assertColumnLineage(list("amount <- ods.users.amount, ods.history.old_total"), known);
        assertEquals(ColumnSourceStatus.RESOLVED, known.getColumnLineage().get(0).getSourceStatus());
    }

    @Test
    public void preservesStarExclusionsThroughCtesAndDerivedTablesWithoutSchemas() {
        String[] queries = {
            "WITH sanitized AS (SELECT * EXCLUDE (email) FROM ods.users) "
                    + "SELECT s.email, s.id FROM sanitized s",
            "WITH sanitized AS (SELECT u.* EXCEPT (email) FROM ods.users u), "
                    + "wrapped AS (SELECT * FROM sanitized) SELECT email, id FROM wrapped",
            "SELECT s.email, s.id FROM (SELECT * EXCLUDE (email) FROM ods.users) s"
        };
        for (String sql : queries) {
            LineageResult result = LineSql.parse(sql, SqlDialect.STARROCKS);
            assertColumnLineage(list("email <- ", "id <- ods.users.id"), result);
            assertEquals(ColumnSourceStatus.UNRESOLVED, result.getColumnLineage().get(0).getSourceStatus());
            assertTrue(result.getDiagnostics().stream().anyMatch(d -> d.getCode().equals("COLUMN_LINEAGE_PARTIAL")));
        }

        LineageResult explicit = LineSql.parse("WITH sanitized AS (SELECT * EXCLUDE (email), email FROM ods.users) "
                + "SELECT email, id FROM sanitized", SqlDialect.STARROCKS);
        assertColumnLineage(list("email <- ods.users.email", "id <- ods.users.id"), explicit);
    }

    @Test
    public void resolvesUnqualifiedUpdateAndDeletePredicatesAgainstTheJointScope() {
        String condition = " WHERE archived = true AND current_orders.id = incoming.order_id";
        String update = "UPDATE sales.current_orders SET amount = incoming.price FROM sales.incoming" + condition;
        String delete = "DELETE FROM sales.current_orders USING sales.incoming" + condition;
        for (String statement : list(update, delete)) {
            ParseContext context = new ParseContext();
            context.getTableColumns().put("sales.current_orders", new LinkedHashSet<>(list("id", "amount")));
            context.getTableColumns().put("sales.incoming", new LinkedHashSet<>(list("order_id", "price", "archived")));
            LineageResult unique = parser.parse(statement, ParseOptions.defaults(), context);
            assertEquals(list("WHERE:sales.incoming.archived", "WHERE:sales.current_orders.id",
                    "WHERE:sales.incoming.order_id"), unique.getColumnUsages().stream()
                    .map(StarRocksDialectParserTest::columnUsageName).collect(Collectors.toList()));

            context.getTableColumns().get("sales.current_orders").add("archived");
            LineageResult ambiguous = parser.parse(statement, ParseOptions.defaults(), context);
            assertEquals(list("WHERE:sales.current_orders.id", "WHERE:sales.incoming.order_id"),
                    ambiguous.getColumnUsages().stream()
                            .map(StarRocksDialectParserTest::columnUsageName).collect(Collectors.toList()));

            context.getTableColumns().remove("sales.current_orders");
            LineageResult unknown = parser.parse(statement, ParseOptions.defaults(), context);
            assertEquals(list("WHERE:sales.current_orders.id", "WHERE:sales.incoming.order_id"),
                    unknown.getColumnUsages().stream()
                            .map(StarRocksDialectParserTest::columnUsageName).collect(Collectors.toList()));
        }
    }

    @Test
    public void resolvesUnqualifiedDeletePredicatesAgainstKnownCteOutputs() {
        ParseContext context = new ParseContext();
        context.getTableColumns().put("sales.current_orders", new LinkedHashSet<>(list("id", "amount")));
        String statement = "WITH incoming AS (SELECT order_id, archived AS removed FROM sales.incoming) "
                + "DELETE FROM sales.current_orders USING incoming WHERE removed = true "
                + "AND current_orders.id = incoming.order_id";
        LineageResult result = parser.parse(statement, ParseOptions.defaults(), context);
        assertEquals(list("WHERE:sales.incoming.archived", "WHERE:sales.current_orders.id",
                "WHERE:sales.incoming.order_id"), result.getColumnUsages().stream()
                .map(StarRocksDialectParserTest::columnUsageName).collect(Collectors.toList()));
    }

    @Test
    public void distinguishesUpdateAssignmentSourcesInAJoinedScope() {
        ParseContext context = new ParseContext();
        context.getTableColumns().put("sales.current_orders", new LinkedHashSet<>(list("id", "amount")));
        context.getTableColumns().put("sales.incoming", new LinkedHashSet<>(list("order_id", "price", "fee")));
        String input = " FROM sales.incoming WHERE current_orders.id = incoming.order_id";
        String update = "UPDATE sales.current_orders SET amount = incoming.price + fee" + input;
        LineageResult unique = parser.parse(update, ParseOptions.defaults(), context);
        assertColumnLineage(list("sales.current_orders.amount <- sales.incoming.price, sales.incoming.fee"), unique);
        assertEquals(ColumnSourceStatus.RESOLVED, unique.getColumnLineage().get(0).getSourceStatus());

        context.getTableColumns().get("sales.current_orders").add("fee");
        LineageResult ambiguous = parser.parse(update, ParseOptions.defaults(), context);
        assertColumnLineage(list("sales.current_orders.amount <- sales.incoming.price"), ambiguous);
        assertEquals(ColumnSourceStatus.PARTIAL, ambiguous.getColumnLineage().get(0).getSourceStatus());
        assertTrue(ambiguous.getDiagnostics().stream().anyMatch(d -> d.getCode().equals("COLUMN_LINEAGE_PARTIAL")));

        context.getTableColumns().remove("sales.current_orders");
        LineageResult unknown = parser.parse("UPDATE sales.current_orders SET amount = fee" + input,
                ParseOptions.defaults(), context);
        assertEquals(ColumnSourceStatus.UNRESOLVED, unknown.getColumnLineage().get(0).getSourceStatus());
        assertTrue(unknown.getColumnLineage().get(0).getSources().isEmpty());

        LineageResult constant = parser.parse("UPDATE sales.current_orders SET amount = 0" + input,
                ParseOptions.defaults(), context);
        assertEquals(ColumnSourceStatus.SOURCE_FREE, constant.getColumnLineage().get(0).getSourceStatus());
    }

    @Test
    public void preservesSourcesAndUncertaintyAcrossStarRocksScalarSubqueries() {
        for (String alias : list("", " AS subtotal")) {
            String sql = "SELECT (SELECT MAX(l.amount + fee)" + alias
                    + " FROM app.lines l JOIN app.adjustments a ON l.id = a.line_id) AS combined";
            LineageResult partial = LineSql.parse(sql, SqlDialect.STARROCKS);
            assertColumnLineage(list("combined <- app.lines.amount"), partial);
            assertEquals(ColumnSourceStatus.PARTIAL, partial.getColumnLineage().get(0).getSourceStatus());
            assertTrue(partial.getDiagnostics().stream().anyMatch(d -> d.getCode().equals("COLUMN_LINEAGE_PARTIAL")));

            ParseContext context = new ParseContext();
            context.getTableColumns().put("app.lines", new LinkedHashSet<>(list("id", "amount")));
            context.getTableColumns().put("app.adjustments", new LinkedHashSet<>(list("line_id", "fee")));
            LineageResult resolved = parser.parse(sql, ParseOptions.defaults(), context);
            assertColumnLineage(list("combined <- app.lines.amount, app.adjustments.fee"), resolved);
            assertEquals(ColumnSourceStatus.RESOLVED, resolved.getColumnLineage().get(0).getSourceStatus());
        }

        LineageResult constant = LineSql.parse("SELECT (SELECT 7) AS scalar", SqlDialect.STARROCKS);
        assertEquals(ColumnSourceStatus.SOURCE_FREE, constant.getColumnLineage().get(0).getSourceStatus());
        assertTrue(constant.getDiagnostics().isEmpty());
    }

    @Test
    public void scriptKeepsKnownRelationsAfterCreateIfNotExists() {
        List<LineageResult> results = LineSql.parseScript(
                "CREATE TABLE sales.t (id INT, price INT) DUPLICATE KEY(id);"
                        + "CREATE TABLE IF NOT EXISTS sales.t (other INT);"
                        + "CREATE TABLE IF NOT EXISTS sales.t AS SELECT other FROM sales.orders;"
                        + "SELECT * FROM sales.t;"
                        + "CREATE VIEW sales.v (price COMMENT 'column comment') COMMENT 'view comment' "
                        + "SECURITY NONE AS SELECT price FROM sales.t;"
                        + "CREATE VIEW IF NOT EXISTS sales.v AS SELECT other FROM sales.orders;"
                        + "SELECT * FROM sales.v;"
                        + "CREATE OR REPLACE VIEW sales.v AS SELECT other FROM sales.orders;"
                        + "SELECT * FROM sales.v;",
                SqlDialect.STARROCKS);

        assertEquals(9, results.size());
        for (LineageResult result : results) {
            assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        }
        assertColumnLineage(list("id <- sales.t.id", "price <- sales.t.price"), results.get(3));
        assertColumnLineage(list("price <- sales.t.price"), results.get(6));
        assertColumnLineage(list("other <- sales.orders.other"), results.get(8));
    }

    @Test
    public void createTableLikeCopiesShapeAndGeneratedDefinitionsOntoTheNewPhysicalTable() {
        List<LineageResult> results = LineSql.parseScript(
                "CREATE TABLE sales.template (id INT, amount INT, doubled BIGINT AS (amount * 2)) DUPLICATE KEY(id);"
                        + "CREATE TABLE sales.clone LIKE sales.template;"
                        + "SELECT * FROM sales.clone;"
                        + "CREATE TABLE sales.stage AS SELECT id, amount FROM sales.orders;"
                        + "CREATE TABLE sales.empty_clone LIKE sales.stage;"
                        + "SELECT * FROM sales.empty_clone;",
                SqlDialect.STARROCKS);

        assertEquals(6, results.size());
        for (LineageResult result : results) {
            assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        }
        assertEquals(list("sales.template"), tableNames(results.get(1).getInputTables()));
        assertColumnLineage(list("id <- sales.clone.id", "amount <- sales.clone.amount",
                "doubled <- sales.clone.amount"), results.get(2));
        assertEquals(list("sales.empty_clone"), tableNames(results.get(5).getInputTables()));
        assertColumnLineage(list("id <- sales.empty_clone.id", "amount <- sales.empty_clone.amount"), results.get(5));
    }

    @Test
    public void scriptPreservesGeneratedExpressionSourcesAfterCreateAndAlter() {
        List<LineageResult> results = LineSql.parseScript(
                "CREATE TABLE sales.generated (id INT, amount INT, doubled BIGINT NULL AS (amount * 2)) "
                        + "DUPLICATE KEY(id);"
                        + "ALTER TABLE sales.generated ADD COLUMN tripled BIGINT NULL AS (amount * 3);"
                        + "SELECT id,doubled,tripled FROM sales.generated ORDER BY 2,3;",
                SqlDialect.STARROCKS);

        assertEquals(3, results.size());
        for (LineageResult result : results) {
            assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        }
        assertColumnLineage(list("id <- sales.generated.id", "doubled <- sales.generated.amount",
                "tripled <- sales.generated.amount"), results.get(2));
        assertEquals(list("ORDER_BY:sales.generated.amount"), results.get(2).getColumnUsages().stream()
                .map(StarRocksDialectParserTest::columnUsageName).collect(Collectors.toList()));
    }

    @Test
    public void scriptTracksBatchAddsAndModifiedPositionsForWildcardLineage() {
        List<LineageResult> results = LineSql.parseScript(
                "CREATE TABLE sales.t AS SELECT id, price FROM sales.orders;"
                        + "ALTER TABLE sales.t ADD COLUMN (tax INT DEFAULT '4', fee INT DEFAULT '5');"
                        + "ALTER TABLE sales.t ADD COLUMN IF NOT EXISTS price INT;"
                        + "ALTER TABLE sales.t MODIFY COLUMN price INT AFTER fee;"
                        + "SELECT * FROM sales.t ORDER BY 2,4;",
                SqlDialect.STARROCKS);

        assertEquals(5, results.size());
        for (LineageResult result : results) {
            assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        }
        assertColumnLineage(list("id <- sales.orders.id", "tax <- sales.t.tax", "fee <- sales.t.fee",
                "price <- sales.orders.price"), results.get(4));
        assertEquals(list("ORDER_BY:sales.t.tax", "ORDER_BY:sales.orders.price"),
                results.get(4).getColumnUsages().stream()
                        .map(StarRocksDialectParserTest::columnUsageName).collect(Collectors.toList()));
    }

    @Test
    public void scriptTracksAddedColumnPositionForLaterWildcardSorting() {
        List<LineageResult> results = LineSql.parseScript(
                "CREATE TABLE sales.t (id BIGINT, tax BIGINT) DUPLICATE KEY(id);"
                        + "ALTER TABLE sales.t ADD COLUMN fee BIGINT DEFAULT '8' AFTER id;"
                        + "SELECT * FROM sales.t ORDER BY 2;",
                SqlDialect.STARROCKS);

        assertEquals(3, results.size());
        assertTrue(results.get(2).getDiagnostics().toString(), results.get(2).getDiagnostics().isEmpty());
        assertColumnLineage(list("id <- sales.t.id", "fee <- sales.t.fee", "tax <- sales.t.tax"), results.get(2));
        assertEquals(list("ORDER_BY:sales.t.fee"), results.get(2).getColumnUsages().stream()
                .map(StarRocksDialectParserTest::columnUsageName).collect(Collectors.toList()));
    }

    @Test
    public void nestedFieldChangesKeepTheOwningPhysicalColumn() {
        for (String change : list("ADD FIELD c2.[*].v2 STRING AFTER v1",
                "ADD FIELD c2.[*].v2 MAP<VARCHAR, INT> FIRST",
                "DROP FIELD c2.[*].v1")) {
            LineageResult result = parser.parse(
                    "ALTER TABLE iceberg.sales.orders MODIFY COLUMN fx " + change,
                    ParseOptions.defaults(), new ParseContext());

            assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
            assertEquals(list("iceberg.sales.orders"), tableNames(result.getOutputTables()));
            assertEquals(list("TABLE_MODEL:iceberg.sales.orders.fx"), result.getColumnUsages().stream()
                    .map(StarRocksDialectParserTest::columnUsageName).collect(Collectors.toList()));
        }
    }

    @Test
    public void icebergPartitionSpecEvolutionTracksTransformSourceColumns() {
        List<String> clauses = list("ADD PARTITION COLUMN day(ts), bucket(id, 4)",
                "DROP PARTITION COLUMN day(ts)", "REPLACE PARTITION COLUMN day(ts) WITH bucket(id, 4)");
        List<List<String>> expected = java.util.Arrays.asList(
                list("TABLE_MODEL:iceberg.sales.orders.ts", "TABLE_MODEL:iceberg.sales.orders.id"),
                list("TABLE_MODEL:iceberg.sales.orders.ts"),
                list("TABLE_MODEL:iceberg.sales.orders.ts", "TABLE_MODEL:iceberg.sales.orders.id"));
        for (int i = 0; i < clauses.size(); i++) {
            LineageResult result = parser.parse("ALTER TABLE iceberg.sales.orders " + clauses.get(i),
                    ParseOptions.defaults(), new ParseContext());

            assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
            assertEquals(StatementType.ALTER_TABLE, result.getStatementType());
            assertEquals(list("iceberg.sales.orders"), tableNames(result.getOutputTables()));
            assertEquals(expected.get(i), result.getColumnUsages().stream()
                    .map(StarRocksDialectParserTest::columnUsageName).collect(Collectors.toList()));
        }
    }

    @Test
    public void capturesIcebergTableProcedurePredicateColumns() {
        String rewrite = "ALTER TABLE iceberg.sales.orders EXECUTE rewrite_data_files("
                + "\"min_file_size_bytes\" = 134217728) WHERE partition_day >= DATE '2026-01-01' "
                + "AND region IN ('east', 'west')";
        LineageResult selected = parser.parse(rewrite, ParseOptions.defaults(), new ParseContext());
        assertTrue(selected.getDiagnostics().toString(), selected.getDiagnostics().isEmpty());
        assertEquals(StatementType.ALTER_TABLE, selected.getStatementType());
        assertEquals(list("iceberg.sales.orders"), tableNames(selected.getOutputTables()));
        assertEquals(list("WHERE:iceberg.sales.orders.partition_day", "WHERE:iceberg.sales.orders.region"),
                selected.getColumnUsages().stream().map(StarRocksDialectParserTest::columnUsageName)
                        .collect(Collectors.toList()));

        LineageResult whole = parser.parse("ALTER TABLE iceberg.sales.orders EXECUTE rewrite_data_files()",
                ParseOptions.defaults(), new ParseContext());
        assertTrue(whole.getDiagnostics().toString(), whole.getDiagnostics().isEmpty());
        assertEquals(list("iceberg.sales.orders"), tableNames(whole.getOutputTables()));
        assertTrue(whole.getColumnUsages().isEmpty());
    }

    @Test
    public void subsequentStatementsUseRenamedAndRemainingColumns() {
        List<LineageResult> results = LineSql.parseScript(
                "CREATE TABLE sales.t (id BIGINT, fee BIGINT, tax BIGINT) DUPLICATE KEY(id);"
                        + "ALTER TABLE sales.t RENAME COLUMN fee TO charge;"
                        + "ALTER TABLE sales.t DROP COLUMN tax;"
                        + "SELECT * FROM sales.t ORDER BY 2;",
                SqlDialect.STARROCKS);

        assertEquals(4, results.size());
        for (LineageResult result : results) {
            assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        }
        assertColumnLineage(list("id <- sales.t.id", "charge <- sales.t.charge"), results.get(3));
        assertEquals(list("ORDER_BY:sales.t.charge"), results.get(3).getColumnUsages().stream()
                .map(StarRocksDialectParserTest::columnUsageName).collect(Collectors.toList()));
    }

    @Test
    public void columnRenameRetainsCtasUpstreamColumn() {
        List<LineageResult> results = LineSql.parseScript(
                "CREATE TABLE sales.t AS SELECT fee FROM sales.orders;"
                        + "ALTER TABLE sales.t RENAME COLUMN fee TO charge;"
                        + "SELECT * FROM sales.t;",
                SqlDialect.STARROCKS);

        assertEquals(3, results.size());
        assertColumnLineage(list("charge <- sales.orders.fee"), results.get(2));
    }

    @Test
    public void scriptExchangesSchemasWhenTablesAreSwapped() {
        List<LineageResult> results = LineSql.parseScript(
                "CREATE TABLE sales.a (id BIGINT, fee BIGINT) DUPLICATE KEY(id);"
                        + "CREATE TABLE sales.b (id BIGINT, tax BIGINT) DUPLICATE KEY(id);"
                        + "ALTER TABLE sales.a SWAP WITH b;"
                        + "SELECT * FROM sales.a ORDER BY 2;"
                        + "SELECT * FROM sales.b ORDER BY 2;",
                SqlDialect.STARROCKS);

        assertEquals(5, results.size());
        assertColumnLineage(list("id <- sales.a.id", "tax <- sales.a.tax"), results.get(3));
        assertColumnLineage(list("id <- sales.b.id", "fee <- sales.b.fee"), results.get(4));
        assertEquals(list("ORDER_BY:sales.a.tax"), results.get(3).getColumnUsages().stream()
                .map(StarRocksDialectParserTest::columnUsageName).collect(Collectors.toList()));
        assertEquals(list("ORDER_BY:sales.b.fee"), results.get(4).getColumnUsages().stream()
                .map(StarRocksDialectParserTest::columnUsageName).collect(Collectors.toList()));
    }

    @Test
    public void scriptRebindsRenamedTableSchemasAndForgetsDroppedTables() {
        List<LineageResult> results = LineSql.parseScript(
                "CREATE TABLE sales.t (id BIGINT, fee BIGINT) DUPLICATE KEY(id);"
                        + "ALTER TABLE sales.t RENAME renamed;"
                        + "SELECT * FROM sales.renamed ORDER BY 2;"
                        + "DROP TABLE sales.renamed;"
                        + "SELECT * FROM sales.renamed;",
                SqlDialect.STARROCKS);

        assertEquals(5, results.size());
        for (LineageResult result : results) {
            assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        }
        assertColumnLineage(list("id <- sales.renamed.id", "fee <- sales.renamed.fee"), results.get(2));
        assertEquals(list("ORDER_BY:sales.renamed.fee"), results.get(2).getColumnUsages().stream()
                .map(StarRocksDialectParserTest::columnUsageName).collect(Collectors.toList()));
        assertColumnLineage(list("* <- sales.renamed.*"), results.get(4));
    }

    @Test
    public void scriptPreservesCtasUpstreamSourcesWhenRenamingTheTarget() {
        List<LineageResult> results = LineSql.parseScript(
                "CREATE TABLE sales.stage AS SELECT id, amount FROM sales.orders WHERE paid = 1;"
                        + "ALTER TABLE sales.stage RENAME published;"
                        + "SELECT * FROM sales.published;",
                SqlDialect.STARROCKS);

        assertEquals(3, results.size());
        assertTrue(results.get(2).getDiagnostics().toString(), results.get(2).getDiagnostics().isEmpty());
        assertColumnLineage(list("id <- sales.orders.id", "amount <- sales.orders.amount"), results.get(2));
    }

    @Test
    public void tracksViewDefinitionChangesAcrossAStarRocksScript() {
        List<LineageResult> results = LineSql.parseScript(
                "CREATE VIEW sales.v AS SELECT id AS key_id FROM sales.orders;"
                        + "ALTER VIEW sales.v SET SECURITY INVOKER;"
                        + "SELECT key_id FROM sales.v;"
                        + "ALTER VIEW sales.v MODIFY DIALECT STARROCKS SELECT order_id AS key_id FROM sales.events;"
                        + "SELECT key_id FROM sales.v;"
                        + "DROP VIEW sales.v;"
                        + "SELECT key_id FROM sales.v;",
                SqlDialect.STARROCKS);

        assertEquals(7, results.size());
        for (LineageResult result : results) {
            assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        }
        assertColumnLineage(list("key_id <- sales.orders.id"), results.get(2));
        assertColumnLineage(list("key_id <- sales.events.order_id"), results.get(4));
        assertColumnLineage(list("key_id <- sales.v.key_id"), results.get(6));
    }

    @Test
    public void viewOptionsTrackTheChangedViewAndKeepDialectRewriteLineage() {
        for (String options : list("SET SECURITY INVOKER", "SET SECURITY NONE",
                "SET PROPERTIES ('comment'='test')")) {
            LineageResult result = parser.parse(
                    "ALTER VIEW sales.order_view " + options, ParseOptions.defaults(), new ParseContext());

            assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
            assertEquals(StatementType.ALTER_VIEW, result.getStatementType());
            assertTrue(result.getInputTables().isEmpty());
            assertEquals(list("sales.order_view"), tableNames(result.getOutputTables()));
            assertTrue(result.getColumnLineage().isEmpty());
        }
        for (String command : list("ALTER VIEW sales.order_view ADD DIALECT STARROCKS",
                "ALTER VIEW sales.order_view MODIFY DIALECT STARROCKS",
                "CREATE VIEW sales.order_view SECURITY INVOKER PROPERTIES ('comment'='test') AS")) {
            LineageResult result = parser.parse(command + " SELECT id AS order_id FROM sales.orders",
                    ParseOptions.defaults(), new ParseContext());

            assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
            assertEquals(list("sales.orders"), tableNames(result.getInputTables()));
            assertEquals(list("sales.order_view"), tableNames(result.getOutputTables()));
            assertColumnLineage(list("sales.order_view.order_id <- sales.orders.id"), result);
        }
    }

    @Test
    public void warnsAboutFilesSchemaOutsideTheReadPathAndKeepsUnloadDependencies() {
        LineageResult desc = parser.parse(
                "DESC FILES('path'='s3://bucket/orders.csv', 'format'='csv', 'schema'='id INT')",
                ParseOptions.defaults(), new ParseContext());
        LineageResult unload = parser.parse(
                "INSERT INTO FILES('path'='s3://bucket/out/', 'format'='parquet', 'schema'='id INT') "
                        + "SELECT id FROM sales.orders",
                ParseOptions.defaults(), new ParseContext());

        assertEquals(StatementType.READ_METADATA, desc.getStatementType());
        assertEquals(StatementType.INSERT, unload.getStatementType());
        for (LineageResult result : java.util.Arrays.asList(desc, unload)) {
            assertEquals(1, result.getDiagnostics().size());
            assertEquals("STARROCKS_FILES_SCHEMA_UNSUPPORTED", result.getDiagnostics().get(0).getCode());
            assertEquals(DiagnosticSeverity.WARNING,
                    result.getDiagnostics().get(0).getSeverity());
        }
        assertEquals(list("sales.orders"), tableNames(unload.getInputTables()));
        assertColumnLineage(list("id <- sales.orders.id"), unload);
    }

    @Test
    public void filesListingUsesFixedMetadataSchemaInsteadOfTheDataSchema() {
        LineageResult result = parser.parse(
                "SELECT * FROM FILES('path'='s3://bucket/orders', 'schema'='amount BIGINT', "
                        + "'list_files_only'=true) ORDER BY 2",
                ParseOptions.defaults(), new ParseContext());

        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertTrue(result.getInputTables().isEmpty());
        assertColumnLineage(list("PATH <- $files1.PATH", "SIZE <- $files1.SIZE",
                "IS_DIR <- $files1.IS_DIR", "MODIFICATION_TIME <- $files1.MODIFICATION_TIME"), result);
        assertEquals(list("ORDER_BY:$files1.SIZE"), result.getColumnUsages().stream()
                .map(StarRocksDialectParserTest::columnUsageName).collect(Collectors.toList()));
    }

    @Test
    public void filesSchemaExpandsNestedTypesAndResolvesSortPositions() {
        LineageResult result = parser.parse(
                "SELECT * FROM FILES('path'='s3://bucket/orders', 'format'='parquet', "
                        + "'schema'='id BIGINT, `net fee` DECIMAL(10,2), attrs MAP<VARCHAR, ARRAY<INT>>') ORDER BY 2",
                ParseOptions.defaults(), new ParseContext());

        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertTrue(result.getInputTables().isEmpty());
        assertColumnLineage(list("id <- $files1.id", "net fee <- $files1.net fee", "attrs <- $files1.attrs"), result);
        assertEquals(list("ORDER_BY:$files1.net fee"), result.getColumnUsages().stream()
                .map(StarRocksDialectParserTest::columnUsageName).collect(Collectors.toList()));
    }

    @Test
    public void filesPathColumnsFollowTheExplicitFileSchema() {
        LineageResult result = parser.parse(
                "SELECT * FROM FILES('path'='s3://bucket/dt=20261218/region=cn/file.csv', 'format'='csv', "
                        + "'schema'='id BIGINT, amount BIGINT', 'columns_from_path'='dt,region') ORDER BY 4",
                ParseOptions.defaults(), new ParseContext());

        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertColumnLineage(list("id <- $files1.id", "amount <- $files1.amount",
                "dt <- $files1.dt", "region <- $files1.region"), result);
        assertEquals(list("ORDER_BY:$files1.region"), result.getColumnUsages().stream()
                .map(StarRocksDialectParserTest::columnUsageName).collect(Collectors.toList()));
    }

    @Test
    public void filesSchemaFallsBackToSymbolicColumnsWhenTheOutputShapeIsUncertain() {
        for (String properties : list("'schema'='id BIGINT, broken', 'format'='csv'",
                "'schema'='id BIGINT', 'columns_from_path'='id', 'format'='parquet'")) {
            LineageResult result = parser.parse(
                    "SELECT * FROM FILES('path'='s3://bucket/orders', " + properties + ") ORDER BY 1",
                    ParseOptions.defaults(), new ParseContext());

            assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
            assertColumnLineage(list("* <- $files1.*"), result);
            assertTrue(result.getColumnUsages().isEmpty());
        }
    }

    @Test
    public void resolvesFilesFieldsWithoutAnExplicitAliasColumnList() {
        LineageResult result = parser.parse(
                "SELECT f.id, f.amount FROM FILES('path' = 's3://bucket/orders.csv', 'format' = 'csv') f "
                        + "WHERE f.amount > 0",
                ParseOptions.defaults(), new ParseContext());

        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertTrue(result.getInputTables().isEmpty());
        assertColumnLineage(list("id <- $files1.id", "amount <- $files1.amount"), result);
        assertEquals(list("WHERE:$files1.amount"), result.getColumnUsages().stream()
                .map(StarRocksDialectParserTest::columnUsageName).collect(Collectors.toList()));
    }

    @Test
    public void brokerLoadOptionsKeepFileColumnsAndFilterLineage() {
        LineageResult result = parser.parse(
                "LOAD LABEL sales.import_orders (DATA INFILE ('s3://bucket/orders.csv') INTO TABLE sales.orders "
                        + "PARTITIONS ('p1') FORMAT AS CSV (skip_header=1 trim_space=true enclose='|') "
                        + "(id, raw_amount) SET (amount = CAST(raw_amount AS BIGINT)) WHERE id > 0) WITH BROKER",
                ParseOptions.defaults(), new ParseContext());

        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertTrue(result.getInputTables().isEmpty());
        assertEquals(StatementType.LOAD_DATA, result.getStatementType());
        assertEquals(list("sales.orders"), tableNames(result.getOutputTables()));
        assertColumnLineage(list("sales.orders.id <- $load1.id", "sales.orders.raw_amount <- $load1.raw_amount",
                "sales.orders.amount <- $load1.raw_amount"), result);
        assertEquals(list("WHERE:$load1.id"), result.getColumnUsages().stream()
                .map(StarRocksDialectParserTest::columnUsageName).collect(Collectors.toList()));
    }

    @Test
    public void expandsOnlyDeclaredUnnestColumnsForSortPositions() {
        LineageResult result = parser.parse(
                "SELECT u.* FROM sales.orders o, TABLE(UNNEST(o.skus,o.quantities)) AS u(sku,qty) ORDER BY 2",
                ParseOptions.defaults(), new ParseContext());

        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertColumnLineage(list("sku <- sales.orders.skus", "qty <- sales.orders.quantities"), result);
        assertEquals(list("ORDER_BY:sales.orders.quantities"), result.getColumnUsages().stream()
                .map(StarRocksDialectParserTest::columnUsageName).collect(Collectors.toList()));
    }

    @Test
    public void preservesDuplicateDefaultUnnestNamesInOutputPositions() {
        String from = " FROM sales.orders o, TABLE(UNNEST(o.skus, o.quantities)) AS u";
        LineageResult ordered = LineSql.parse("SELECT u.*" + from + " ORDER BY 2", SqlDialect.STARROCKS);
        assertColumnLineage(list("unnest <- sales.orders.skus", "unnest <- sales.orders.quantities"), ordered);
        assertEquals(list("ORDER_BY:sales.orders.quantities"), ordered.getColumnUsages().stream()
                .map(StarRocksDialectParserTest::columnUsageName).collect(Collectors.toList()));

        LineageResult renamed = LineSql.parse("WITH expanded(sku, qty) AS (SELECT u.*" + from
                + ") SELECT sku, qty FROM expanded", SqlDialect.STARROCKS);
        assertColumnLineage(list("sku <- sales.orders.skus", "qty <- sales.orders.quantities"), renamed);

        LineageResult ambiguous = LineSql.parse("SELECT u.unnest" + from, SqlDialect.STARROCKS);
        List<ColumnLineage> outputs = new ArrayList<>(ambiguous.getColumnLineage());
        outputs.addAll(ambiguous.getUnresolvedColumns());
        assertEquals(1, outputs.size());
        assertEquals(ColumnSourceStatus.UNRESOLVED, outputs.get(0).getSourceStatus());
        assertTrue(outputs.get(0).getSources().isEmpty());
    }

    @Test
    public void constantUnnestDoesNotCreateExternalColumnDependencies() {
        LineageResult result = parser.parse(
                "SELECT u.* FROM TABLE(UNNEST([1,2], [3,4])) AS u(x,y) ORDER BY ALL",
                ParseOptions.defaults(), new ParseContext());

        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertTrue(result.getInputTables().isEmpty());
        assertColumnLineage(list("x <- ", "y <- "), result);
        assertTrue(result.getColumnUsages().isEmpty());
    }

    @Test
    public void resolvesUniqueUnqualifiedSourcesAcrossDerivedInputs() {
        LineageResult constant = parser.parse(
                "WITH seed AS (SELECT 'web' AS label, ['a', 'b'] AS tags), expanded AS ("
                        + "SELECT label, COUNT(*) OVER (PARTITION BY tag) AS hits FROM seed "
                        + "CROSS JOIN UNNEST(tags) AS u(tag)) SELECT label, hits FROM expanded",
                ParseOptions.defaults(), new ParseContext());
        assertTrue(constant.getDiagnostics().toString(), constant.getDiagnostics().isEmpty());
        assertTrue(constant.getInputTables().isEmpty());
        assertTrue(constant.getColumnLineage().stream()
                .allMatch(column -> column.getSourceStatus() == ColumnSourceStatus.SOURCE_FREE));
        assertColumnLineage(list("label <- ", "hits <- "), constant);

        LineageResult physical = parser.parse("SELECT order_id, score "
                        + "FROM (SELECT id AS order_id FROM sales.orders) o "
                        + "CROSS JOIN (SELECT score FROM sales.ratings) r",
                ParseOptions.defaults(), new ParseContext());
        assertTrue(physical.getDiagnostics().toString(), physical.getDiagnostics().isEmpty());
        assertColumnLineage(list("order_id <- sales.orders.id", "score <- sales.ratings.score"), physical);
    }

    @Test
    public void preservesAmbiguityAcrossDerivedOutputsWithDuplicatesOrWildcards() {
        for (String right : list("SELECT id AS key_col FROM sales.ratings", "SELECT * FROM sales.ratings")) {
            LineageResult result = parser.parse("SELECT key_col "
                            + "FROM (SELECT id AS key_col FROM sales.orders) o CROSS JOIN (" + right + ") r",
                    ParseOptions.defaults(), new ParseContext());
            assertTrue(result.getDiagnostics().stream()
                    .anyMatch(diagnostic -> "COLUMN_LINEAGE_PARTIAL".equals(diagnostic.getCode())));
        }
    }

    @Test
    public void treatsTypeAsANonReservedColumnIdentifier() {
        LineageResult result = parser.parse("SELECT type, "
                        + "COUNT(DISTINCT IF(label LIKE 'web%', order_id, NULL)) AS matched_count "
                        + "FROM sales.orders WHERE type = 'web' AND status IN ('ready', 'complete') GROUP BY type",
                ParseOptions.defaults(), new ParseContext());

        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertEquals(list("sales.orders"), tableNames(result.getInputTables()));
        assertColumnLineage(list("type <- sales.orders.type",
                "matched_count <- sales.orders.label, sales.orders.order_id"), result);
        assertTrue(result.getColumnUsages().stream().map(StarRocksDialectParserTest::columnUsageName)
                .anyMatch("WHERE:sales.orders.type"::equals));
    }

    @Test
    public void preservesSourceFreeUnnestColumnsFromDerivedArrays() {
        LineageResult result = parser.parse(
                "WITH expanded AS (SELECT u.unnest AS item FROM (SELECT [1, 2] AS items) d "
                        + "CROSS JOIN LATERAL UNNEST(d.items) AS u) SELECT item FROM expanded",
                ParseOptions.defaults(), new ParseContext());
        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertTrue(result.getInputTables().isEmpty());
        assertColumnLineage(list("item <- "), result);
        assertEquals(ColumnSourceStatus.SOURCE_FREE, result.getColumnLineage().get(0).getSourceStatus());

        LineageResult unresolved = parser.parse(
                "SELECT u.unnest AS item FROM (SELECT [1, 2] AS items) d "
                        + "CROSS JOIN LATERAL UNNEST(d.missing_items) AS u",
                ParseOptions.defaults(), new ParseContext());
        assertTrue(unresolved.getDiagnostics().stream()
                .anyMatch(diagnostic -> "COLUMN_LINEAGE_PARTIAL".equals(diagnostic.getCode())));
        assertEquals(ColumnSourceStatus.UNRESOLVED, unresolved.getUnresolvedColumns().get(0).getSourceStatus());
    }

    @Test
    public void resolvesQualifiedFunctionArgumentsWithoutInventingTables() {
        LineageResult result = parser.parse(
                "SELECT util.normalize(o.note) AS label, u.token FROM sales.orders o, "
                        + "LATERAL util.tokenize(o.note, o.locale) AS u(token)",
                ParseOptions.defaults(), new ParseContext());

        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertEquals(list("sales.orders"), tableNames(result.getInputTables()));
        assertColumnLineage(list("label <- sales.orders.note", "token <- sales.orders.note, sales.orders.locale"),
                result);
    }

    @Test
    public void parsesSystemVariablesWithoutCreatingPhysicalColumnDependencies() {
        LineageResult result = parser.parse(
                "SELECT id, @@session.query_timeout AS timeout, @@global.time_zone AS tz FROM sales.orders "
                        + "WHERE amount > @@query_timeout",
                ParseOptions.defaults(), new ParseContext());
        LineageResult set = parser.parse("SET @@session.query_timeout = 60",
                ParseOptions.defaults(), new ParseContext());

        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertColumnLineage(list("id <- sales.orders.id", "timeout <- ", "tz <- "), result);
        assertEquals(list("WHERE:sales.orders.amount"), result.getColumnUsages().stream()
                .map(StarRocksDialectParserTest::columnUsageName).collect(Collectors.toList()));
        assertTrue(set.getDiagnostics().toString(), set.getDiagnostics().isEmpty());
        assertEquals(StatementType.CONTROL, set.getStatementType());
    }

    @Test
    public void distinguishesBareSessionValuesFromQualifiedColumns() {
        LineageResult result = parser.parse(
                "SELECT CURRENT_DATE AS today, LOCALTIMESTAMP AS local_ts, CURRENT_USER AS owner, "
                        + "o.current_date AS source_day, o.`current_timestamp` AS source_ts "
                        + "FROM sales.orders o WHERE o.created_at < CURRENT_TIMESTAMP",
                ParseOptions.defaults(), new ParseContext());

        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertColumnLineage(list("today <- ", "local_ts <- ", "owner <- ",
                "source_day <- sales.orders.current_date", "source_ts <- sales.orders.current_timestamp"), result);
        assertEquals(list("WHERE:sales.orders.created_at"), result.getColumnUsages().stream()
                .map(StarRocksDialectParserTest::columnUsageName).collect(Collectors.toList()));
    }

    @Test
    public void extractsDatetimeFunctionLineageWithoutTreatingUnitsAsColumns() {
        LineageResult result = parser.parse(
                "SELECT EXTRACT(YEAR FROM o.created_at) AS yr, "
                        + "TIMESTAMPADD(DAY, o.lead_time, o.created_at) AS due, "
                        + "TIMESTAMPDIFF(SECOND, o.created_at, o.closed_at) AS elapsed "
                        + "FROM sales.orders o WHERE EXTRACT(MONTH FROM o.created_at) = 12",
                ParseOptions.defaults(), new ParseContext());

        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertColumnLineage(list("yr <- sales.orders.created_at",
                "due <- sales.orders.lead_time, sales.orders.created_at",
                "elapsed <- sales.orders.created_at, sales.orders.closed_at"), result);
        assertEquals(list("WHERE:sales.orders.created_at"), result.getColumnUsages().stream()
                .map(StarRocksDialectParserTest::columnUsageName).collect(Collectors.toList()));
    }

    @Test
    public void resolvesPivotValueAliasesAndCountStarFromThePivotKey() {
        LineageResult result = parser.parse(
                "SELECT first_c, first_s, `2_c` FROM sales.orders "
                        + "PIVOT (COUNT(*) AS c, SUM(amount) AS s FOR status IN (1 AS first, 2))",
                ParseOptions.defaults(), new ParseContext());

        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertEquals(list("sales.orders"), tableNames(result.getInputTables()));
        assertColumnLineage(list("first_c <- sales.orders.status", "first_s <- sales.orders.amount",
                "2_c <- sales.orders.status"), result);
    }

    @Test
    public void pivotHidesConsumedInputColumnsWhileKeepingGroupingAndMeasureLineage() {
        String pivot = " FROM sales.orders o PIVOT (SUM(amount) FOR status IN (1 AS paid))";
        String[] queries = {
            "SELECT order_id, paid, o.amount, status" + pivot,
            "WITH p AS (SELECT *" + pivot + ") SELECT order_id, paid, amount, status FROM p"
        };
        for (String sql : queries) {
            LineageResult result = LineSql.parse(sql, SqlDialect.STARROCKS);
            List<ColumnLineage> outputs = new ArrayList<>(result.getColumnLineage());
            outputs.addAll(result.getUnresolvedColumns());
            assertEquals(list("amount", "status"), outputs.stream()
                    .filter(output -> output.getSourceStatus() == ColumnSourceStatus.UNRESOLVED)
                    .map(output -> output.getTarget().getName()).collect(Collectors.toList()));
            assertEquals(list("sales.orders.order_id", "sales.orders.amount"), outputs.stream()
                    .filter(output -> output.getSourceStatus() == ColumnSourceStatus.RESOLVED)
                    .flatMap(output -> output.getSources().stream())
                    .map(StarRocksDialectParserTest::columnName).collect(Collectors.toList()));
            assertTrue(result.getDiagnostics().stream().anyMatch(diagnostic ->
                    "COLUMN_LINEAGE_PARTIAL".equals(diagnostic.getCode())));
        }
    }

    @Test
    public void pivotWildcardBindsGroupingColumnsBeforeGeneratedMeasures() {
        String sql = "WITH p(id, total) AS (SELECT * FROM sales.orders "
                + "PIVOT (SUM(amount) FOR status IN (1 AS paid))) SELECT id, total FROM p";
        LineageResult unknown = LineSql.parse(sql, SqlDialect.STARROCKS);
        List<ColumnLineage> outputs = new ArrayList<>(unknown.getColumnLineage());
        outputs.addAll(unknown.getUnresolvedColumns());
        assertEquals(2, outputs.size());
        assertTrue(outputs.stream().allMatch(column -> column.getSourceStatus() == ColumnSourceStatus.UNRESOLVED));

        ParseContext schemas = new ParseContext();
        schemas.getTableColumns().put("sales.orders", new LinkedHashSet<>(
                list("order_id", "status", "amount")));
        LineageResult resolved = LineSql.parse(sql, SqlDialect.STARROCKS, schemas);
        assertColumnLineage(list("id <- sales.orders.order_id", "total <- sales.orders.amount"), resolved);

        String pivot = "SELECT * FROM sales.orders PIVOT (SUM(amount) FOR status IN (1 AS paid))";
        LineageResult ordered = LineSql.parse(pivot + " ORDER BY 1,2", SqlDialect.STARROCKS, schemas);
        assertEquals(list("ORDER_BY:sales.orders.order_id", "ORDER_BY:sales.orders.amount"),
                ordered.getColumnUsages().stream().filter(usage -> usage.getType() == ColumnUsageType.ORDER_BY)
                        .map(StarRocksDialectParserTest::columnUsageName).collect(Collectors.toList()));
        LineageResult unresolvedOrder = LineSql.parse(pivot + " ORDER BY 2", SqlDialect.STARROCKS);
        assertTrue(unresolvedOrder.getColumnUsages().stream()
                .noneMatch(usage -> usage.getType() == ColumnUsageType.ORDER_BY));

        LineageResult written = LineSql.parse("INSERT INTO reports.paid_orders (id, total) " + pivot,
                SqlDialect.STARROCKS, schemas);
        assertColumnLineage(list("reports.paid_orders.id <- sales.orders.order_id",
                "reports.paid_orders.total <- sales.orders.amount"), written);
    }

    @Test
    public void starRocksGenerateSeriesTracksConstantsAndBounds() {
        LineageResult constant = LineSql.parse(
                "SELECT s.generate_series FROM TABLE(generate_series(1, 4)) s", SqlDialect.STARROCKS);
        assertColumnLineage(list("generate_series <- "), constant);
        assertEquals(ColumnSourceStatus.SOURCE_FREE, constant.getColumnLineage().get(0).getSourceStatus());

        LineageResult bounded = LineSql.parse(
                "SELECT s.n FROM sales.intervals r, LATERAL "
                        + "generate_series(r.range_begin, r.range_end, r.range_step) s(n)", SqlDialect.STARROCKS);
        assertColumnLineage(list("n <- sales.intervals.range_begin, sales.intervals.range_end, sales.intervals.range_step"), bounded);
        assertEquals(ColumnSourceStatus.RESOLVED, bounded.getColumnLineage().get(0).getSourceStatus());
    }

    @Test
    public void starRocksJsonEachUsesDocumentedOutputNamesAndPositions() {
        String from = " FROM sales.orders o, LATERAL json_each(o.payload) j";
        LineageResult qualified = LineSql.parse("SELECT j.`key`, j.`value`" + from, SqlDialect.STARROCKS);
        assertColumnLineage(list("key <- sales.orders.payload", "value <- sales.orders.payload"), qualified);

        LineageResult wildcard = LineSql.parse(
                "WITH expanded(k, v) AS (SELECT j.*" + from + ") SELECT k, v FROM expanded", SqlDialect.STARROCKS);
        assertColumnLineage(list("k <- sales.orders.payload", "v <- sales.orders.payload"), wildcard);

        LineageResult explicit = LineSql.parse(
                "SELECT j.label, j.item FROM sales.orders o, LATERAL json_each(o.payload) j(label, item)",
                SqlDialect.STARROCKS);
        assertColumnLineage(list("label <- sales.orders.payload", "item <- sales.orders.payload"), explicit);
        LineageResult constant = LineSql.parse(
                "SELECT j.`value` FROM sales.orders o, LATERAL json_each(json_object('item', 1)) j",
                SqlDialect.STARROCKS);
        assertEquals(ColumnSourceStatus.SOURCE_FREE, constant.getColumnLineage().get(0).getSourceStatus());
    }

    @Test
    public void starRocksPivotAfterJoinUsesTheJoinedInput() {
        String projection = "SELECT o.id, p.discount, paid FROM sales.orders o ";
        String pivot = " PIVOT (SUM(o.amount) FOR status IN (1 AS paid))";
        ParseContext context = new ParseContext();
        context.getTableColumns().put("sales.orders", new LinkedHashSet<>(list("id", "amount", "status")));
        context.getTableColumns().put("sales.promos", new LinkedHashSet<>(list("order_id", "discount")));
        for (String source : list("JOIN sales.promos p ON o.id = p.order_id", ", sales.promos p")) {
            LineageResult result = LineSql.parse(projection + source + pivot, SqlDialect.STARROCKS, context);
            assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
            assertEquals(list("sales.orders", "sales.promos"), tableNames(result.getInputTables()));
            assertColumnLineage(list("id <- sales.orders.id", "discount <- sales.promos.discount",
                    "paid <- sales.orders.amount"), result);
            assertTrue(result.getColumnUsages().stream().map(StarRocksDialectParserTest::columnUsageName)
                    .anyMatch(usage -> usage.equals("GROUP_BY:sales.orders.status")));
        }
    }

    @Test
    public void starRocksPivotReusesTheKnownCteInputShape() {
        String sql = "WITH input_rows AS (SELECT status, id, amount FROM sales.orders), "
                + "pivoted (order_id, total) AS "
                + "(SELECT * FROM input_rows PIVOT (SUM(amount) FOR status IN (1 AS paid))) "
                + "SELECT order_id, total FROM pivoted";
        LineageResult result = LineSql.parse(sql, SqlDialect.STARROCKS);
        assertColumnLineage(list("order_id <- sales.orders.id", "total <- sales.orders.amount"), result);

        String qualified = "WITH input_rows AS (SELECT status, id, amount FROM sales.orders) "
                + "SELECT s.* FROM input_rows s PIVOT (SUM(s.amount) FOR status IN (1 AS paid))";
        LineageResult grouping = LineSql.parse(qualified, SqlDialect.STARROCKS);
        assertColumnLineage(list("id <- sales.orders.id"), grouping);
    }

    @Test
    public void bindsJoinedStarRocksPivotWildcardInGroupingThenMeasureOrder() {
        String sql = "SELECT * FROM sales.orders o JOIN sales.promos p USING (id) "
                + "PIVOT (SUM(o.amount) FOR status IN (1 AS paid))";
        ParseContext context = new ParseContext();
        context.getTableColumns().put("sales.orders", new LinkedHashSet<>(list("status", "amount", "id")));
        context.getTableColumns().put("sales.promos", new LinkedHashSet<>(list("id", "discount")));
        LineageResult cte = LineSql.parse("WITH pivoted (order_id, promo, sales_amount) AS (" + sql + ") "
                + "SELECT order_id, promo, sales_amount FROM pivoted", SqlDialect.STARROCKS, context);
        assertColumnLineage(list("order_id <- sales.orders.id", "promo <- sales.promos.discount",
                "sales_amount <- sales.orders.amount"), cte);
        LineageResult inserted = LineSql.parse("INSERT INTO reports.paid (order_id, promo, sales_amount) "
                + sql, SqlDialect.STARROCKS, context);
        assertColumnLineage(list("reports.paid.order_id <- sales.orders.id", "reports.paid.promo <- sales.promos.discount",
                "reports.paid.sales_amount <- sales.orders.amount"), inserted);

        context.getTableColumns().remove("sales.promos");
        LineageResult withoutWidth = LineSql.parse("WITH pivoted (order_id, promo, sales_amount) AS (" + sql + ") "
                + "SELECT sales_amount FROM pivoted", SqlDialect.STARROCKS, context);
        assertTrue(withoutWidth.getColumnLineage().stream().noneMatch(column ->
                "sales_amount".equals(column.getTarget().getName()) && !column.getSources().isEmpty()));
    }

    @Test
    public void starRocksPivotWildcardRetainsOrderForAnOnJoin() {
        ParseContext context = new ParseContext();
        context.getTableColumns().put("sales.orders", new LinkedHashSet<>(list("status", "amount", "id")));
        context.getTableColumns().put("sales.promos", new LinkedHashSet<>(list("order_id", "discount")));
        String sql = "WITH pivoted (order_id, promo_order, promo, sales_amount) AS ("
                + "SELECT * FROM sales.orders o JOIN sales.promos p ON o.id = p.order_id "
                + "PIVOT (SUM(o.amount) FOR status IN (1 AS paid))) "
                + "SELECT order_id, promo_order, promo, sales_amount FROM pivoted";
        LineageResult result = LineSql.parse(sql, SqlDialect.STARROCKS, context);
        assertColumnLineage(list("order_id <- sales.orders.id", "promo_order <- sales.promos.order_id",
                "promo <- sales.promos.discount", "sales_amount <- sales.orders.amount"), result);
    }

    @Test
    public void resolvesEngineGeneratedPivotNamesForSimpleUnaliasedAggregates() {
        LineageResult result = parser.parse(
                "SELECT `first_count(*)`, `first_sum(sales.o.amount)`, `first_avg(DISTINCT sales.o.amount)` "
                        + "FROM sales.orders o PIVOT (COUNT(*), SUM(o.amount), AVG(DISTINCT amount) "
                        + "FOR status IN (1 AS first))",
                ParseOptions.defaults(), new ParseContext());

        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertColumnLineage(list("first_count(*) <- sales.orders.status", "first_sum(sales.o.amount) <- sales.orders.amount",
                "first_avg(DISTINCT sales.o.amount) <- sales.orders.amount"), result);
    }

    @Test
    public void skewHintPreservesProjectionAndJoinPredicateLineage() {
        LineageResult result = parser.parse(
                "SELECT o.amount, p.discount FROM sales.orders o JOIN [skew|o.id(1,-2)] sales.promos p "
                        + "ON o.id=p.order_id WHERE p.enabled=TRUE",
                ParseOptions.defaults(), new ParseContext());

        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertEquals(list("sales.orders", "sales.promos"), tableNames(result.getInputTables()));
        assertColumnLineage(list("amount <- sales.orders.amount", "discount <- sales.promos.discount"), result);
        assertEquals(list("JOIN_ON:sales.orders.id", "JOIN_ON:sales.promos.order_id", "WHERE:sales.promos.enabled"),
                result.getColumnUsages().stream().map(StarRocksDialectParserTest::columnUsageName)
                        .collect(Collectors.toList()));
    }

    @Test
    public void crossWithoutJoinKeepsBothSources() {
        LineageResult result = parser.parse(
                "SELECT o.id, p.discount FROM sales.orders o CROSS sales.promos p",
                ParseOptions.defaults(), new ParseContext());

        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertEquals(list("sales.orders", "sales.promos"), tableNames(result.getInputTables()));
        assertColumnLineage(list("id <- sales.orders.id", "discount <- sales.promos.discount"), result);
    }

    @Test
    public void explainsDmlWithoutDroppingThePlannedDependencies() {
        LineageResult update = parser.parse(
                "EXPLAIN UPDATE sales.current_orders SET amount = amount + fee WHERE id = 1",
                ParseOptions.defaults(), new ParseContext());
        LineageResult delete = parser.parse(
                "EXPLAIN DELETE FROM sales.current_orders WHERE id = 1",
                ParseOptions.defaults(), new ParseContext());

        for (LineageResult result : java.util.Arrays.asList(update, delete)) {
            assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
            assertEquals(StatementType.READ_METADATA, result.getStatementType());
            assertEquals(list("sales.current_orders"), tableNames(result.getInputTables()));
            assertEquals(list("sales.current_orders"), tableNames(result.getOutputTables()));
            assertEquals(list("WHERE:sales.current_orders.id"), result.getColumnUsages().stream()
                    .map(StarRocksDialectParserTest::columnUsageName).collect(Collectors.toList()));
        }
        assertColumnLineage(list("sales.current_orders.amount <- sales.current_orders.amount, sales.current_orders.fee"),
                update);
    }

    @Test
    public void explainsSchedulerAndDescribeQueryWithoutHidingDescribeTable() {
        for (String command : list("EXPLAIN SCHEDULER", "DESCRIBE", "DESC")) {
            LineageResult result = parser.parse(command + " SELECT id FROM sales.orders",
                    ParseOptions.defaults(), new ParseContext());

            assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
            assertEquals(StatementType.READ_METADATA, result.getStatementType());
            assertColumnLineage(list("id <- sales.orders.id"), result);
        }
        LineageResult table = parser.parse("DESC sales.orders", ParseOptions.defaults(), new ParseContext());
        assertTrue(table.getDiagnostics().toString(), table.getDiagnostics().isEmpty());
        assertEquals(list("sales.orders"), tableNames(table.getInputTables()));
    }

    @Test
    public void resolvesGroupByOrdinalsAndKeepsGroupingSetConstantsLiteral() {
        LineageResult grouped = parser.parse(
                "SELECT id, amount + fee AS total, COUNT(*) AS n FROM sales.orders GROUP BY 1,2 ORDER BY 2",
                ParseOptions.defaults(), new ParseContext());
        LineageResult rollup = parser.parse(
                "SELECT COUNT(*) AS n FROM sales.orders GROUP BY ROLLUP(1)",
                ParseOptions.defaults(), new ParseContext());

        assertTrue(grouped.getDiagnostics().toString(), grouped.getDiagnostics().isEmpty());
        assertEquals(list("GROUP_BY:sales.orders.id", "GROUP_BY:sales.orders.amount",
                "GROUP_BY:sales.orders.fee", "ORDER_BY:sales.orders.amount", "ORDER_BY:sales.orders.fee"),
                grouped.getColumnUsages().stream().map(StarRocksDialectParserTest::columnUsageName)
                        .collect(Collectors.toList()));
        assertTrue(rollup.getDiagnostics().toString(), rollup.getDiagnostics().isEmpty());
        assertTrue(rollup.getColumnUsages().isEmpty());
    }

    @Test
    public void autoDetectsStarRocksBlackholeAndAssertRowsWithoutMatchingStrings() {
        assertEquals(SqlDialect.STARROCKS,
                LineSql.parse("INSERT INTO BLACKHOLE() SELECT id FROM sales.orders").getDialect());
        assertEquals(SqlDialect.STARROCKS,
                LineSql.parse("SELECT q.id FROM ASSERT_ROWS (SELECT id FROM sales.orders) q").getDialect());
        assertTrue(new SimpleDialectDetector()
                .detect("SELECT 'FROM ASSERT_ROWS (SELECT id)'").stream()
                .noneMatch(dialect -> dialect == SqlDialect.STARROCKS));
    }

    @Test
    public void preservesLineageThroughAssertRowsAndNativeReadSuffixes() {
        LineageResult result = parser.parse(
                "SELECT q.id FROM ASSERT_ROWS (SELECT o.id FROM sales.orders o "
                        + "[_META_, _META_] BEFORE '2000-01-01 00:00:00' WHERE o.status = 'PAID') AS q",
                ParseOptions.defaults(), new ParseContext());

        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertEquals(list("sales.orders"), tableNames(result.getInputTables()));
        assertColumnLineage(list("id <- sales.orders.id"), result);
        assertEquals(list("WHERE:sales.orders.status"), result.getColumnUsages().stream()
                .map(StarRocksDialectParserTest::columnUsageName).collect(Collectors.toList()));
    }

    @Test
    public void namedPartitionSelectionKeepsPhysicalReadAndWriteLineage() {
        for (String partition : list("PARTITIONS ('p0', 'p1')", "PARTITIONS p0,p1",
                "PARTITION 'p0'", "TEMPORARY PARTITIONS (p0,p1)")) {
            LineageResult result = parser.parse(
                    "INSERT INTO ads.orders (id) SELECT o.order_id FROM sales.orders "
                            + partition + " AS o WHERE o.status = 'PAID'",
                    ParseOptions.defaults(), new ParseContext());

            assertTrue(partition + ": " + result.getDiagnostics(), result.getDiagnostics().isEmpty());
            assertEquals(list("sales.orders"), tableNames(result.getInputTables()));
            assertEquals(list("ads.orders"), tableNames(result.getOutputTables()));
            assertColumnLineage(list("ads.orders.id <- sales.orders.order_id"), result);
            assertEquals(list("WHERE:sales.orders.status"), result.getColumnUsages().stream()
                    .map(StarRocksDialectParserTest::columnUsageName).collect(Collectors.toList()));
        }
    }

    @Test
    public void blackholeInsertKeepsReadLineageWithoutInventingATargetTable() {
        LineageResult result = parser.parse(
                "INSERT INTO BLACKHOLE() SELECT o.id, o.amount + o.fee AS total "
                        + "FROM sales.orders o WHERE o.status = 'PAID'",
                ParseOptions.defaults(), new ParseContext());

        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertEquals(StatementType.INSERT, result.getStatementType());
        assertEquals(list("sales.orders"), tableNames(result.getInputTables()));
        assertTrue(result.getOutputTables().isEmpty());
        assertColumnLineage(list("id <- sales.orders.id", "total <- sales.orders.amount, sales.orders.fee"), result);
        assertEquals(list("WHERE:sales.orders.status"), result.getColumnUsages().stream()
                .map(StarRocksDialectParserTest::columnUsageName).collect(Collectors.toList()));
    }

    @Test
    public void expandsInlineValuesWithDefaultAndExplicitColumnNames() {
        LineageResult defaults = parser.parse(
                "SELECT v.* FROM (VALUES (1, 'a'), (2, 'b')) v",
                ParseOptions.defaults(), new ParseContext());
        LineageResult aliased = parser.parse(
                "SELECT v.id, v.label FROM (VALUES (1, 'a'), (2, 'b')) AS v(id, label) ORDER BY ALL",
                ParseOptions.defaults(), new ParseContext());

        assertTrue(defaults.getDiagnostics().toString(), defaults.getDiagnostics().isEmpty());
        assertTrue(defaults.getInputTables().isEmpty());
        assertColumnLineage(list("column_0 <- ", "column_1 <- "), defaults);
        assertTrue(aliased.getDiagnostics().toString(), aliased.getDiagnostics().isEmpty());
        assertTrue(aliased.getInputTables().isEmpty());
        assertColumnLineage(list("id <- ", "label <- "), aliased);
        assertTrue(aliased.getColumnUsages().isEmpty());
    }

    @Test
    public void inlineValuesJoinKeepsOnlyPhysicalSources() {
        LineageResult result = parser.parse(
                "SELECT o.id, tags.label FROM sales.orders o "
                        + "JOIN (VALUES (1, 'paid'), (2, 'refunded')) tags(code, label) ON o.status = tags.code",
                ParseOptions.defaults(), new ParseContext());

        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertEquals(list("sales.orders"), tableNames(result.getInputTables()));
        assertColumnLineage(list("id <- sales.orders.id", "label <- "), result);
        assertEquals(list("JOIN_ON:sales.orders.status"), result.getColumnUsages().stream()
                .map(StarRocksDialectParserTest::columnUsageName).collect(Collectors.toList()));
    }

    @Test
    public void resolvesNormalizedUnnestOutputsByPosition() {
        LineageResult result = parser.parse(
                "SELECT u.sku, u.qty FROM sales.orders o, "
                        + "TABLE(UNNEST(o.skus, o.quantities)) AS u(sku, qty)",
                ParseOptions.defaults(), new ParseContext());

        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertEquals(list("sales.orders"), tableNames(result.getInputTables()));
        assertColumnLineage(list("sku <- sales.orders.skus", "qty <- sales.orders.quantities"), result);
    }

    @Test
    public void ignoresNormalizedFunctionArgumentNamesInLineage() {
        LineageResult result = parser.parse(
                "SELECT u.token FROM sales.orders o, "
                        + "TABLE(util.tokenize(input => o.note, separator = ',')) AS u(token)",
                ParseOptions.defaults(), new ParseContext());

        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertColumnLineage(list("token <- sales.orders.note"), result);
    }

    @Test
    public void parsesNativeScanModifiersWithoutInventingSourceColumns() {
        for (String modifier : list("TABLET (101, 102)", "TABLETS 101, 102", "REPLICA (201, 202)",
                "SAMPLE", "SAMPLE('percent' = '10')", "PARTITION (p1) TABLET (101) SAMPLE")) {
            LineageResult result = parser.parse(
                    "SELECT o.id FROM sales.orders " + modifier + " AS o WHERE o.status = 'PAID'",
                    ParseOptions.defaults(), new ParseContext());

            assertTrue(modifier + ": " + result.getDiagnostics(), result.getDiagnostics().isEmpty());
            assertEquals(list("sales.orders"), tableNames(result.getInputTables()));
            assertColumnLineage(list("id <- sales.orders.id"), result);
            assertEquals(list("WHERE:sales.orders.status"), result.getColumnUsages().stream()
                    .map(StarRocksDialectParserTest::columnUsageName).collect(Collectors.toList()));
        }
    }

    @Test
    public void resolvesSortPositionsAfterExpandingDerivedStarsAndExclusions() {
        LineageResult result = parser.parse(
                "SELECT q.* EXCLUDE (fee), q.fee * 2 AS adjusted "
                        + "FROM (SELECT id, fee, amount FROM sales.orders) q ORDER BY 2, 3 DESC",
                ParseOptions.defaults(), new ParseContext());

        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertEquals(list("ORDER_BY:sales.orders.amount", "ORDER_BY:sales.orders.fee"),
                result.getColumnUsages().stream().map(StarRocksDialectParserTest::columnUsageName)
                        .collect(Collectors.toList()));
    }

    @Test
    public void resolvesOrderPositionsThroughKnownPhysicalWildcardsWithoutExpandingThePublicProjection() {
        ParseContext schemas = new ParseContext();
        schemas.getTableColumns().put("sales.orders", new LinkedHashSet<>(list("id", "amount")));
        LineageResult result = LineSql.parse("SELECT * FROM sales.orders ORDER BY 2", SqlDialect.STARROCKS, schemas);
        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertColumnLineage(list("* <- sales.orders.*"), result);
        assertEquals(list("ORDER_BY:sales.orders.amount"), result.getColumnUsages().stream()
                .map(StarRocksDialectParserTest::columnUsageName).collect(Collectors.toList()));
    }

    @Test
    public void resolvesQualifiedWildcardPositionsOnlyWhenTheirWidthIsKnown() {
        ParseContext schemas = new ParseContext();
        schemas.getTableColumns().put("sales.orders", new LinkedHashSet<>(list("id", "amount")));
        String join = " FROM sales.orders a JOIN sales.tags b ON a.id = b.id ORDER BY 2, 3";
        LineageResult known = LineSql.parse("SELECT a.*, b.discount" + join, SqlDialect.STARROCKS, schemas);
        assertEquals(list("ORDER_BY:sales.orders.amount", "ORDER_BY:sales.tags.discount"), known.getColumnUsages().stream()
                .filter(usage -> usage.getType() == ColumnUsageType.ORDER_BY)
                .map(StarRocksDialectParserTest::columnUsageName).collect(Collectors.toList()));

        LineageResult unknown = LineSql.parse("SELECT b.*, a.amount" + join, SqlDialect.STARROCKS, schemas);
        assertTrue(unknown.getColumnUsages().stream().noneMatch(usage -> usage.getType() == ColumnUsageType.ORDER_BY));
    }

    @Test
    public void doesNotGuessSortPositionsAfterAnUnknownWidthStar() {
        LineageResult result = parser.parse(
                "SELECT id, o.*, o.fee * 2 AS adjusted FROM sales.orders o ORDER BY 1, 3",
                ParseOptions.defaults(), new ParseContext());

        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertEquals(list("ORDER_BY:sales.orders.id"),
                result.getColumnUsages().stream().map(StarRocksDialectParserTest::columnUsageName)
                        .collect(Collectors.toList()));
    }

    @Test
    public void doesNotBindAnAmbiguousOrderByAliasToTheFirstProjection() {
        String query = "SELECT o.amount AS sort_key, o.fee AS sort_key "
                + "FROM sales.orders o ORDER BY sort_key, o.id";
        LineageResult strict = parser.parse(query, ParseOptions.defaults(), new ParseContext());
        assertEquals(list("ORDER_BY:sales.orders.id"), strict.getColumnUsages().stream()
                .map(StarRocksDialectParserTest::columnUsageName).collect(Collectors.toList()));
        assertColumnLineage(list("sort_key <- sales.orders.amount", "sort_key <- sales.orders.fee"), strict);
        assertEquals(list("COLUMN_LINEAGE_ORDER_BY_UNRESOLVED"), strict.getDiagnostics().stream()
                .map(diagnostic -> diagnostic.getCode()).collect(Collectors.toList()));

        List<LineageResult> script = LineSql.parseScript("SET enable_strict_order_by = false; " + query
                        + "; SET enable_strict_order_by = DEFAULT; " + query,
                SqlDialect.STARROCKS, new ParseContext());
        String hint = "SELECT /*+ SET_VAR(enable_strict_order_by=false) */";
        LineageResult hinted = LineSql.parse(query.replace("SELECT", hint));
        assertEquals(SqlDialect.STARROCKS, hinted.getDialect());
        for (LineageResult legacy : Arrays.asList(script.get(1), hinted)) {
            assertEquals(list("ORDER_BY:sales.orders.amount", "ORDER_BY:sales.orders.id"), legacy.getColumnUsages().stream()
                    .map(StarRocksDialectParserTest::columnUsageName).collect(Collectors.toList()));
            assertTrue(legacy.getDiagnostics().toString(), legacy.getDiagnostics().isEmpty());
        }
        assertEquals(list("ORDER_BY:sales.orders.id"), script.get(3).getColumnUsages().stream()
                .map(StarRocksDialectParserTest::columnUsageName).collect(Collectors.toList()));
    }

    @Test
    public void ignoresOrderSettingsInCommentsAndOtherHintValues() {
        String projection = " o.amount AS sort_key, o.fee AS sort_key FROM sales.orders o ORDER BY sort_key";
        for (String prefix : list("SELECT -- /*+ SET_VAR(enable_strict_order_by=false) */\n",
                "SELECT /*+ SET_VAR(other_option='enable_strict_order_by=false,') */")) {
            LineageResult result = LineSql.parse(prefix + projection, SqlDialect.STARROCKS);
            assertTrue(prefix, result.getColumnUsages().isEmpty());
            assertEquals(list("COLUMN_LINEAGE_ORDER_BY_UNRESOLVED"), result.getDiagnostics().stream()
                    .map(diagnostic -> diagnostic.getCode()).collect(Collectors.toList()));
        }
    }

    @Test
    public void deduplicatesRepeatedOrderByAliasesForTheSameExpression() {
        LineageResult result = parser.parse("SELECT o.amount AS sort_key, o.amount AS sort_key "
                        + "FROM sales.orders o ORDER BY sort_key", ParseOptions.defaults(), new ParseContext());
        assertEquals(list("ORDER_BY:sales.orders.amount"), result.getColumnUsages().stream()
                .map(StarRocksDialectParserTest::columnUsageName).collect(Collectors.toList()));
    }

    @Test
    public void resolvesOrderByOrdinalFromTheSelectedExpression() {
        LineageResult result = parser.parse(
                "SELECT 1 AS marker, o.amount + o.fee AS total, o.id FROM sales.orders o ORDER BY 2 DESC, 1",
                ParseOptions.defaults(), new ParseContext());

        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertEquals(list("ORDER_BY:sales.orders.amount", "ORDER_BY:sales.orders.fee"),
                result.getColumnUsages().stream().map(StarRocksDialectParserTest::columnUsageName)
                        .collect(Collectors.toList()));
    }

    @Test
    public void orderByAllRespectsExcludedColumnsInDerivedProjection() {
        LineageResult result = parser.parse(
                "SELECT q.* EXCLUDE (fee) FROM (SELECT id, amount, fee FROM sales.orders) q ORDER BY ALL",
                ParseOptions.defaults(), new ParseContext());

        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertColumnLineage(list("id <- sales.orders.id", "amount <- sales.orders.amount"), result);
        assertEquals(list("ORDER_BY:sales.orders.id", "ORDER_BY:sales.orders.amount"),
                result.getColumnUsages().stream().map(StarRocksDialectParserTest::columnUsageName)
                        .collect(Collectors.toList()));
    }

    @Test
    public void orderByAllTracksProjectionSourcesAndSkipsConstants() {
        LineageResult result = parser.parse(
                "SELECT o.id AS order_id, o.amount + o.fee AS total, 1 AS marker "
                        + "FROM sales.orders o ORDER BY ALL DESC NULLS LAST LIMIT 10",
                ParseOptions.defaults(), new ParseContext());

        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertColumnLineage(list("order_id <- sales.orders.id",
                "total <- sales.orders.amount, sales.orders.fee", "marker <- "), result);
        assertEquals(list("ORDER_BY:sales.orders.id", "ORDER_BY:sales.orders.amount",
                "ORDER_BY:sales.orders.fee"), result.getColumnUsages().stream()
                .map(StarRocksDialectParserTest::columnUsageName)
                .collect(Collectors.toList()));
    }

    @Test
    public void extractsSetOrderByAllLineageEvenWhenStarRocks414RejectsExecution() {
        LineageResult result = parser.parse(
                "SELECT id FROM sales.orders UNION ALL SELECT id FROM sales.archived_orders ORDER BY ALL",
                ParseOptions.defaults(), new ParseContext());

        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertColumnLineage(list("id <- sales.orders.id, sales.archived_orders.id"), result);
        assertEquals(list("ORDER_BY:sales.orders.id", "ORDER_BY:sales.archived_orders.id"),
                result.getColumnUsages().stream().map(StarRocksDialectParserTest::columnUsageName)
                        .collect(Collectors.toList()));
    }

    @Test
    public void orderByAllKeepsWildcardSourcesInTheDocumentedAsofJoin() {
        LineageResult result = parser.parse(
                "SELECT * FROM holdings h ASOF LEFT JOIN prices p "
                        + "ON h.ticker = p.ticker AND h.`when` >= p.`when` ORDER BY ALL",
                ParseOptions.defaults(), new ParseContext());

        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertEquals(list("holdings", "prices"), tableNames(result.getInputTables()));
        List<String> usages = result.getColumnUsages().stream()
                .map(StarRocksDialectParserTest::columnUsageName).collect(Collectors.toList());
        assertTrue(usages.toString(), usages.containsAll(list("JOIN_ON:holdings.ticker",
                "JOIN_ON:prices.ticker", "JOIN_ON:holdings.when", "JOIN_ON:prices.when",
                "ORDER_BY:holdings.*", "ORDER_BY:prices.*")));
    }

    @Test
    public void temporalReadsKeepPhysicalTableAndColumnLineage() {
        for (String period : list("FOR VERSION AS OF 12345", "VERSION AS OF 'release-tag'",
                "TIMESTAMP AS OF now()", "FOR SYSTEM_TIME AS OF '2025-01-01'",
                "FOR SYSTEM_TIME BETWEEN '2025-01-01' AND '2025-02-01'",
                "FOR SYSTEM_TIME FROM '2025-01-01' TO '2025-02-01'", "FOR SYSTEM_TIME ALL")) {
            LineageResult result = parser.parse(
                    "INSERT INTO ads.order_ids (order_id) "
                            + "SELECT o.id FROM iceberg.sales.orders " + period + " AS o WHERE o.status = 'PAID' ORDER BY ALL",
                    ParseOptions.defaults(), new ParseContext());

            assertTrue(period + ": " + result.getDiagnostics(), result.getDiagnostics().isEmpty());
            assertEquals(StatementType.INSERT, result.getStatementType());
            assertEquals(list("iceberg.sales.orders"), tableNames(result.getInputTables()));
            assertEquals(list("ads.order_ids"), tableNames(result.getOutputTables()));
            assertColumnLineage(list("ads.order_ids.order_id <- iceberg.sales.orders.id"), result);
            assertEquals(list("WHERE:iceberg.sales.orders.status", "ORDER_BY:iceberg.sales.orders.id"),
                    result.getColumnUsages().stream()
                    .map(StarRocksDialectParserTest::columnUsageName)
                    .collect(Collectors.toList()));
        }
    }

    @Test
    public void parsesDocumentedCastFormsWithoutTreatingTypesAsColumns() {
        LineageResult result = parser.parse(
                "SELECT (amount + fee)::DECIMAL(10,2)::STRING AS total, "
                        + "CONVERT(tags, ARRAY<VARCHAR>)[1] AS first_tag "
                        + "FROM sales.orders WHERE amount::BIGINT > 0",
                ParseOptions.defaults(),
                new ParseContext());

        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertColumnLineage(list(
                "total <- sales.orders.amount, sales.orders.fee",
                "first_tag <- sales.orders.tags"
        ), result);
        assertEquals(list("WHERE:sales.orders.amount"), result.getColumnUsages().stream()
                .map(StarRocksDialectParserTest::columnUsageName)
                .collect(Collectors.toList()));
    }

    @Test
    public void treatsDualAsAConstantQueryWithoutHidingQualifiedTables() {
        LineageResult constant = parser.parse("SELECT 1::BIGINT AS id FROM DUAL",
                ParseOptions.defaults(), new ParseContext());
        LineageResult table = parser.parse("SELECT id FROM sales.dual",
                ParseOptions.defaults(), new ParseContext());

        assertTrue(constant.getDiagnostics().toString(), constant.getDiagnostics().isEmpty());
        assertTrue(constant.getInputTables().isEmpty());
        assertColumnLineage(list("id <- "), constant);
        assertTrue(table.getDiagnostics().toString(), table.getDiagnostics().isEmpty());
        assertColumnLineage(list("id <- sales.dual.id"), table);
    }

    @Test
    public void parsesJsonPathsAlongsideLambdaAndTypedMapExpressions() {
        LineageResult result = parser.parse(
                "SELECT payload -> 'outer' -> 'sku' AS sku, "
                        + "o.payload -> 'region' AS region, "
                        + "ARRAY_MAP(item -> item -> 'sku', o.items) AS skus, "
                        + "ARRAY_MAP(item -> 'fixed', o.items) AS labels, "
                        + "MAP<VARCHAR, BIGINT>{o.code: o.amount}[o.code] AS amount "
                        + "FROM sales.orders o WHERE o.payload -> 'paid' IS NOT NULL",
                ParseOptions.defaults(),
                new ParseContext());

        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertColumnLineage(list(
                "sku <- sales.orders.payload",
                "region <- sales.orders.payload",
                "skus <- sales.orders.items",
                "labels <- sales.orders.items",
                "amount <- sales.orders.code, sales.orders.amount"
        ), result);
        assertEquals(list("WHERE:sales.orders.payload"), result.getColumnUsages().stream()
                .map(StarRocksDialectParserTest::columnUsageName)
                .collect(Collectors.toList()));
    }

    @Test
    public void parsesTypedArraysAndKeepsElementLineage() {
        LineageResult result = parser.parse(
                "SELECT ARRAY<BIGINT>[o.amount, o.fee] AS amounts, "
                        + "ARRAY<ARRAY<INT>>[ARRAY<INT>[]] AS empty_arrays, o.array AS array_col "
                        + "FROM sales.orders o",
                ParseOptions.defaults(),
                new ParseContext());

        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertColumnLineage(list(
                "amounts <- sales.orders.amount, sales.orders.fee",
                "empty_arrays <- ",
                "array_col <- sales.orders.array"
        ), result);
    }

    @Test
    public void parsesCompilerStylePackedArrayAggregation() {
        LineageResult result = parser.parse(
                "SELECT NULLIF(ARRAY_MAP(r -> r[1], "
                        + "ARRAY_FILTER(r -> IFNULL(r[2], FALSE), "
                        + "ARRAY_AGG(ROW(o.amount, o.paid) ORDER BY o.event_id))), []) AS paid_amounts "
                        + "FROM sales.orders o",
                ParseOptions.defaults(),
                new ParseContext());

        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertColumnLineage(list(
                "paid_amounts <- sales.orders.amount, sales.orders.paid, sales.orders.event_id"
        ), result);
        assertEquals(list("ORDER_BY:sales.orders.event_id"),
                result.getColumnUsages().stream()
                        .map(StarRocksDialectParserTest::columnUsageName)
                        .collect(Collectors.toList()));
    }

    @Test
    public void excludesLambdaStructFieldsButKeepsQualifiedOuterColumns() {
        LineageResult result = parser.parse(
                "SELECT ARRAY_MAP(item -> item.detail.price + o.fee, o.items) AS prices, "
                        + "o.items[o.idx].detail.price AS first_price FROM sales.orders o",
                ParseOptions.defaults(),
                new ParseContext());

        assertTrue(result.getDiagnostics().toString(), result.getDiagnostics().isEmpty());
        assertColumnLineage(list(
                "prices <- sales.orders.fee, sales.orders.items",
                "first_price <- sales.orders.items, sales.orders.idx"
        ), result);
    }

    @Test
    public void intersectBindsMoreTightlyThanUnionAndMinus() {
        String sql = "SELECT a FROM t1 UNION SELECT b FROM t2 INTERSECT SELECT c FROM t3 MINUS SELECT d FROM t4";
        StarRocksLineageLexer lexer = new StarRocksLineageLexer(CharStreams.fromString(sql));
        StarRocksParser grammar = new StarRocksParser(new CommonTokenStream(lexer));
        StarRocksParser.SetOperationContext minus = (StarRocksParser.SetOperationContext) grammar.query().queryTerm();
        StarRocksParser.SetOperationContext union = (StarRocksParser.SetOperationContext) minus.left;
        StarRocksParser.SetOperationContext intersect = (StarRocksParser.SetOperationContext) union.right;

        assertEquals(0, grammar.getNumberOfSyntaxErrors());
        assertTrue(minus.MINUS_KW() != null);
        assertTrue(union.UNION() != null);
        assertTrue(intersect.INTERSECT() != null);
    }

    @Test
    public void manifestReferencesExistingSqlFiles() throws IOException {
        JsonNode manifest = new ObjectMapper().readTree(resource("/sql/starrocks/manifest.json"));

        assertEquals("STARROCKS", manifest.get("dialect").asText());
        for (JsonNode sqlCase : manifest.get("cases")) {
            String file = sqlCase.get("file").asText();
            assertTrue("Missing SQL case file: " + file, resourceExists("/sql/starrocks/" + file));
        }
    }

    @Test
    public void manifestCasesMatchExpectedLineage() throws IOException {
        JsonNode manifest = new ObjectMapper().readTree(resource("/sql/starrocks/manifest.json"));

        for (JsonNode sqlCase : manifest.get("cases")) {
            String caseId = sqlCase.get("id").asText();
            String sql = resource("/sql/starrocks/" + sqlCase.get("file").asText());
            ParseContext context = new ParseContext();
            context.setDefaultCatalog(sqlCase.path("defaultCatalog").asText(null));
            context.setDefaultSchema(sqlCase.path("defaultSchema").asText(null));
            JsonNode statements = sqlCase.get("statements");
            if (statements == null) {
                assertCaseLineage(caseId, sqlCase, parser.parse(sql, ParseOptions.defaults(), context));
            } else {
                List<LineageResult> results = LineSql.parseScript(sql, SqlDialect.STARROCKS, context);
                assertEquals(caseId, statements.size(), results.size());
                for (int index = 0; index < results.size(); index++) {
                    assertCaseLineage(caseId + "#" + (index + 1), statements.get(index), results.get(index));
                }
            }
        }
    }

    private static void assertCaseLineage(String caseId, JsonNode expected, LineageResult result) {
        assertEquals(caseId, SqlDialect.STARROCKS, result.getDialect());
        assertEquals(caseId, StatementType.valueOf(expected.get("statementType").asText()), result.getStatementType());
        assertTables(caseId, expected.get("inputTables"), tableNames(result.getInputTables()));
        assertTables(caseId, expected.get("outputTables"), tableNames(result.getOutputTables()));
        assertColumnLineage(caseId, expected.get("columnLineage"), result);
        if (expected.has("columnUsages")) {
            assertColumnUsages(caseId, expected.get("columnUsages"), result);
        }
    }

    @Test
    public void autoDetectsStarRocksDuplicateKeySyntax() throws IOException {
        LineageResult result = LineSql.parse(sqlCase("create_table_duplicate_key"));

        assertEquals(SqlDialect.STARROCKS, result.getDialect());
    }

    @Test
    public void representsTableStarColumnLineageWithoutMetadata() {
        LineageResult result = parser.parse(
                "SELECT * FROM ods.users",
                ParseOptions.defaults(),
                new ParseContext());

        assertColumnLineage(list(
                "* <- ods.users.*"
        ), result);
    }

    @Test
    public void expandsAliasedSubqueryStarColumnLineage() {
        LineageResult result = parser.parse(
                "SELECT q.* FROM (SELECT id AS user_id, name FROM ods.users) q",
                ParseOptions.defaults(),
                new ParseContext());

        assertColumnLineage(list(
                "user_id <- ods.users.id",
                "name <- ods.users.name"
        ), result);
    }

    @Test
    public void resolvesQualifiedColumnsFromDerivedSelectStar() {
        LineageResult result = parser.parse(
                "INSERT INTO ads.users(user_id, name) SELECT q.id, q.name FROM (SELECT * FROM ods.users) q",
                ParseOptions.defaults(),
                new ParseContext());

        assertColumnLineage(list(
                "ads.users.user_id <- ods.users.id",
                "ads.users.name <- ods.users.name"
        ), result);
    }

    @Test
    public void resolvesStructFieldDereferenceFromSingleInputTable() {
        LineageResult result = parser.parse(
                "SELECT data_json.publish_time AS publish_time FROM ods.events",
                ParseOptions.defaults(),
                new ParseContext());

        assertColumnLineage(list(
                "publish_time <- ods.events.data_json.publish_time"
        ), result);
    }

    @Test
    public void infersUnaliasedSingleSourceExpressionTarget() {
        LineageResult result = parser.parse(
                "SELECT ifnull(workshop_code, 'N/A') FROM ods.orders",
                ParseOptions.defaults(),
                new ParseContext());

        assertColumnLineage(list(
                "workshop_code <- ods.orders.workshop_code"
        ), result);
    }

    @Test
    public void expandsWildcardFromPriorCreateTableSchemaInSharedContext() {
        ParseContext context = new ParseContext();
        parser.parse(
                "CREATE TABLE ods.users (id bigint, name varchar(64)) DUPLICATE KEY(id)",
                ParseOptions.defaults(),
                context);
        LineageResult result = parser.parse(
                "INSERT INTO ads.users SELECT * FROM ods.users",
                ParseOptions.defaults(),
                context);

        assertColumnLineage(list(
                "ads.users.id <- ods.users.id",
                "ads.users.name <- ods.users.name"
        ), result);
    }

    @Test
    public void propagatesCreateViewLineageInSharedContext() {
        ParseContext context = new ParseContext();
        parser.parse(
                "CREATE VIEW dwd.active_users AS SELECT id AS user_id, name FROM ods.users WHERE status = 1",
                ParseOptions.defaults(),
                context);
        LineageResult result = parser.parse(
                "SELECT v.* FROM dwd.active_users v",
                ParseOptions.defaults(),
                context);

        assertColumnLineage(list(
                "user_id <- ods.users.id",
                "name <- ods.users.name"
        ), result);
    }

    @Test
    public void parseScriptExpandsWildcardFromPriorCreateTableSchema() {
        List<LineageResult> results = LineSql.parseScript(
                "CREATE TABLE ods.users (id bigint, name varchar(64)) DUPLICATE KEY(id);"
                        + "INSERT INTO ads.users SELECT * FROM ods.users;",
                SqlDialect.STARROCKS);

        assertEquals(2, results.size());
        assertColumnLineage(list(
                "ads.users.id <- ods.users.id",
                "ads.users.name <- ods.users.name"
        ), results.get(1));
    }

    @Test
    public void parseScriptPropagatesPriorCtasLineage() {
        List<LineageResult> results = LineSql.parseScript(
                "CREATE TABLE dwd.active_users AS SELECT id AS user_id, name FROM ods.users WHERE status = 1;"
                        + "SELECT t.* FROM dwd.active_users t;",
                SqlDialect.STARROCKS);

        assertEquals(2, results.size());
        assertColumnLineage(list(
                "user_id <- ods.users.id",
                "name <- ods.users.name"
        ), results.get(1));
    }

    @Test
    public void parseScriptExpandsKnownQualifiedStarExclude() {
        List<LineageResult> results = LineSql.parseScript(
                "CREATE TABLE ods.users (id bigint, name varchar(64), email varchar(128)) DUPLICATE KEY(id);"
                        + "SELECT u.* EXCLUDE (email) FROM ods.users u;",
                SqlDialect.STARROCKS);

        assertEquals(2, results.size());
        assertColumnLineage(list(
                "id <- ods.users.id",
                "name <- ods.users.name"
        ), results.get(1));
    }

    @Test
    public void parseScriptResolvesKnownTableAliasColumnList() {
        List<LineageResult> results = LineSql.parseScript(
                "CREATE TABLE ods.users (id bigint, name varchar(64)) DUPLICATE KEY(id);"
                        + "SELECT u.user_id, u.user_name FROM ods.users AS u(user_id, user_name);",
                SqlDialect.STARROCKS);

        assertEquals(2, results.size());
        assertColumnLineage(list(
                "user_id <- ods.users.id",
                "user_name <- ods.users.name"
        ), results.get(1));
    }

    @Test
    public void appliesDefaultNamespaceFromParseContext() {
        ParseContext context = new ParseContext();
        context.setDefaultCatalog("iceberg");
        context.setDefaultSchema("ods");

        LineageResult result = parser.parse(
                "SELECT user_id FROM users",
                ParseOptions.defaults(),
                context);

        assertEquals(list("iceberg.ods.users"), tableNames(result.getInputTables()));
        assertColumnLineage(list(
                "user_id <- iceberg.ods.users.user_id"
        ), result);
    }

    private static String sqlCase(String caseId) throws IOException {
        return resource("/sql/starrocks/cases/" + caseId + ".sql");
    }

    private static String resource(String path) throws IOException {
        try (InputStream input = StarRocksDialectParserTest.class.getResourceAsStream(path)) {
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
        try (InputStream input = StarRocksDialectParserTest.class.getResourceAsStream(path)) {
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

    private static void assertColumnLineage(String caseId, JsonNode expectedNode, LineageResult result) {
        assertEquals(caseId, expectedNode.size(), result.getColumnLineage().size());
        for (int i = 0; i < expectedNode.size(); i++) {
            JsonNode expected = expectedNode.get(i);
            io.github.linesql.core.model.ColumnLineage actual = result.getColumnLineage().get(i);
            assertEquals(caseId, expected.get("target").asText(), columnName(actual.getTarget()));
            List<String> expectedSources = new ArrayList<>();
            expected.get("sources").forEach(node -> expectedSources.add(node.asText()));
            List<String> actualSources = actual.getSources().stream()
                    .map(StarRocksDialectParserTest::columnName)
                    .collect(Collectors.toList());
            assertEquals(caseId, expectedSources, actualSources);
        }
    }

    private static void assertColumnLineage(List<String> expected, LineageResult result) {
        List<String> actual = result.getColumnLineage().stream()
                .map(lineage -> columnName(lineage.getTarget()) + " <- " + lineage.getSources().stream()
                        .map(StarRocksDialectParserTest::columnName)
                        .collect(Collectors.joining(", ")))
                .collect(Collectors.toList());
        assertEquals(expected, actual);
    }

    private static void assertColumnUsages(String caseId, JsonNode expectedNode, LineageResult result) {
        List<String> expected = new ArrayList<>();
        expectedNode.forEach(node -> expected.add(node.get("type").asText() + ":" + node.get("column").asText()));
        List<String> actual = result.getColumnUsages().stream()
                .map(StarRocksDialectParserTest::columnUsageName)
                .collect(Collectors.toList());
        assertEquals(caseId, expected, actual);
    }

    private static String columnUsageName(ColumnUsage usage) {
        return usage.getType().name() + ":" + columnName(usage.getColumn());
    }

    private static List<String> tableNames(List<io.github.linesql.core.model.TableRef> tables) {
        return tables.stream()
                .map(StarRocksDialectParserTest::tableName)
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

    private static String columnName(io.github.linesql.core.model.ColumnRef column) {
        if (column.getTable() == null) {
            return column.getName();
        }
        return tableName(column.getTable()) + "." + column.getName();
    }

    private static List<String> list(String... values) {
        List<String> result = new ArrayList<>();
        Collections.addAll(result, values);
        return result;
    }
}
