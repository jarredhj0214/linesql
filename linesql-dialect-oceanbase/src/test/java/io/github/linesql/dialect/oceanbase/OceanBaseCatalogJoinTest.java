package io.github.linesql.dialect.oceanbase;

import io.github.linesql.core.model.ColumnLineage;
import io.github.linesql.core.model.ColumnSourceStatus;
import io.github.linesql.core.model.LineageResult;
import io.github.linesql.core.model.ParseContext;
import io.github.linesql.core.model.ParseOptions;
import io.github.linesql.core.model.ParsedSql;
import io.github.linesql.core.model.SqlDialect;
import io.github.linesql.core.model.TableRef;
import org.junit.Test;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.stream.Stream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class OceanBaseCatalogJoinTest {
    private final OceanBaseDialectParser parser = new OceanBaseDialectParser();

    @Test
    public void keepsCatalogOwnershipRulesInBothCompatibilityModesAndEntrypoints() {
        String sql = "WITH selected_rows AS (SELECT code AS observed FROM app.orders o "
                + "JOIN app.tags t ON o.id = t.order_id) SELECT observed FROM selected_rows";
        for (String mode : Arrays.asList("mysql", "oracle")) {
            ParseOptions options = ParseOptions.builder()
                    .dialectOption(OceanBaseDialectParser.COMPATIBILITY_MODE_OPTION, mode).build();
            ParsedSql syntax = parser.parseSyntax(sql, options);
            assertTrue(mode + " " + syntax.getDiagnostics(), syntax.isSuccess());

            String code = catalogName(mode, "code");
            ParseContext context = new ParseContext();
            context.getTableColumns().put("app.orders", new HashSet<>(Arrays.asList(
                    catalogName(mode, "id"), catalogName(mode, "amount"))));
            context.getTableColumns().put("app.tags", new HashSet<>(Arrays.asList(
                    catalogName(mode, "order_id"), code)));
            assertBothEntrypoints(sql, mode, options, syntax, context, ColumnSourceStatus.RESOLVED, code);

            context.getTableColumns().get("app.orders").add(code);
            assertBothEntrypoints(sql, mode, options, syntax, context, ColumnSourceStatus.UNRESOLVED, code);

            context.getTableColumns().remove("app.orders");
            assertBothEntrypoints(sql, mode, options, syntax, context, ColumnSourceStatus.UNRESOLVED, code);
        }
    }

    private void assertBothEntrypoints(String sql, String mode, ParseOptions options, ParsedSql syntax,
                                       ParseContext context, ColumnSourceStatus status, String code) {
        for (LineageResult result : Arrays.asList(parser.parse(sql, options, context), parser.analyze(syntax, options, context))) {
            assertEquals(mode, SqlDialect.OCEANBASE, result.getDialect());
            assertTrue(mode, result.getDiagnostics().stream().anyMatch(diagnostic ->
                    "OCEANBASE_COMPATIBILITY_MODE_EXPLICIT".equals(diagnostic.getCode())
                            && diagnostic.getMessage().toLowerCase(Locale.ROOT).contains(mode)));
            ColumnLineage observed = Stream.concat(result.getColumnLineage().stream(), result.getUnresolvedColumns().stream())
                    .filter(column -> "observed".equals(column.getTarget().getName())).findFirst()
                    .orElseThrow(() -> new AssertionError(mode + " " + result.getDiagnostics()));
            assertEquals(mode, status, observed.getSourceStatus());
            if (status == ColumnSourceStatus.RESOLVED) {
                assertEquals(1, observed.getSources().size());
                assertEquals(new TableRef(null, "app", "tags"), observed.getSources().get(0).getTable());
                assertEquals(code, observed.getSources().get(0).getName());
            } else {
                assertTrue(observed.getSources().isEmpty());
                assertTrue(result.getDiagnostics().stream()
                        .anyMatch(diagnostic -> "COLUMN_LINEAGE_PARTIAL".equals(diagnostic.getCode())));
            }
        }
    }

    private static String catalogName(String mode, String name) {
        return "oracle".equals(mode) ? name.toUpperCase(Locale.ROOT) : name;
    }
}
