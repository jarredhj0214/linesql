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
import java.util.LinkedHashSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class OceanBaseColumnSourceStatusTest {
    private final OceanBaseDialectParser parser = new OceanBaseDialectParser();

    @Test
    public void bothExplicitModesPropagateColumnSourceStatusThroughThePublicEntrypoints() {
        String sql = "WITH stage AS (SELECT 7 AS flag, code AS missing, o.amount + code AS total, o.id AS source_id "
                + "FROM app.orders o JOIN app.tags t ON o.id = t.order_id) "
                + "SELECT flag, missing, total, source_id FROM stage";
        for (String mode : Arrays.asList("mysql", "oracle")) {
            ParseOptions options = ParseOptions.builder()
                    .dialectOption(OceanBaseDialectParser.COMPATIBILITY_MODE_OPTION, mode).build();
            ParsedSql syntax = parser.parseSyntax(sql, options);
            assertTrue(mode + " " + syntax.getDiagnostics(), syntax.isSuccess());
            for (LineageResult result : Arrays.asList(parser.parse(sql, options, new ParseContext()),
                    parser.analyze(syntax, options, new ParseContext()))) {
                assertEquals(mode, SqlDialect.OCEANBASE, result.getDialect());
                assertTrue(mode, result.getDiagnostics().stream().anyMatch(diagnostic ->
                        "OCEANBASE_COMPATIBILITY_MODE_EXPLICIT".equals(diagnostic.getCode())
                                && diagnostic.getMessage().toLowerCase(java.util.Locale.ROOT).contains(mode)));
                assertTrue(mode, result.getDiagnostics().stream().anyMatch(diagnostic ->
                        "COLUMN_LINEAGE_PARTIAL".equals(diagnostic.getCode())));
                assertColumn(result, "flag", ColumnSourceStatus.SOURCE_FREE);
                assertColumn(result, "missing", ColumnSourceStatus.UNRESOLVED);
                assertColumn(result, "total", ColumnSourceStatus.PARTIAL, "amount");
                assertColumn(result, "source_id", ColumnSourceStatus.RESOLVED, "id");
            }
        }
    }

    @Test
    public void bothCompatibilityModesRespectWildcardAliasPositions() {
        String sql = "WITH stage(order_id, total) AS (SELECT * FROM app.orders) SELECT total FROM stage";
        for (String mode : Arrays.asList("mysql", "oracle")) {
            ParseOptions options = ParseOptions.builder()
                    .dialectOption(OceanBaseDialectParser.COMPATIBILITY_MODE_OPTION, mode).build();
            ParseContext context = new ParseContext();
            context.getTableColumns().put("app.orders", new LinkedHashSet<>(Arrays.asList("id", "amount")));
            ParsedSql parsed = parser.parseSyntax(sql, options);
            assertTrue(mode, parsed.isSuccess());
            assertColumn(parser.analyze(parsed, options, context), "total", ColumnSourceStatus.RESOLVED, "amount");
            assertColumn(parser.analyze(parsed, options, new ParseContext()), "total", ColumnSourceStatus.UNRESOLVED);
        }
    }

    private static void assertColumn(LineageResult result, String name, ColumnSourceStatus status, String... sources) {
        ColumnLineage column = Stream.concat(result.getColumnLineage().stream(), result.getUnresolvedColumns().stream())
                .filter(output -> name.equals(output.getTarget().getName())).findFirst()
                .orElseThrow(() -> new AssertionError("Missing output " + name + " " + result.getDiagnostics()));
        assertEquals(name, status, column.getSourceStatus());
        assertEquals(name, Arrays.asList(sources), column.getSources().stream().map(source -> {
            assertEquals(new TableRef(null, "app", "orders"), source.getTable());
            return source.getName();
        }).collect(Collectors.toList()));
    }
}
