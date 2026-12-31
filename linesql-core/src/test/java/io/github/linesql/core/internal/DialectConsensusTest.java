package io.github.linesql.core.internal;

import io.github.linesql.core.model.*;
import io.github.linesql.core.spi.DialectParser;
import io.github.linesql.core.util.LineageModelUtils;
import org.junit.Test;
import java.util.*;
import static org.junit.Assert.*;

public class DialectConsensusTest {
    @Test
    public void recoversOnlyEquivalentCompleteReadLineageWithoutChoosingAnEngine() {
        LineageResult result = parser("events", "events").parseScript("select unsupported(id) as n from events").get(0);
        assertEquals(SqlDialect.UNKNOWN, result.getDialect());
        assertEquals("events", result.getInputTables().get(0).getName());
        assertEquals(1, result.getColumnLineage().size());
        assertTrue(result.getDiagnostics().stream().noneMatch(d -> d.getSeverity() == DiagnosticSeverity.ERROR));
        assertEquals("DIALECT_AMBIGUOUS_SHARED_LINEAGE", result.getDiagnostics().get(0).getCode());
    }

    @Test
    public void conflictingLineageRetainsOnlyAgreedOutputFields() {
        LineageResult result = parser("events", "other_events").parseScript("select unsupported(id) as n from events").get(0);
        assertTrue(result.getColumnLineage().isEmpty());
        assertTrue(result.getInputTables().isEmpty());
        assertTrue(result.getReferencedColumns().isEmpty());
        assertEquals("n", result.getOutputColumns().get(0).getName());
        assertTrue(result.getDiagnostics().stream().anyMatch(d -> "DIALECT_AMBIGUOUS".equals(d.getCode())));
        assertEquals("SPARK_PARSE_ERROR", result.getDiagnostics().get(0).getCode());
    }

    @Test
    public void identicalEdgesWithIncompleteExtractionCannotBecomeACompleteConsensus() {
        DialectParser delegate = dialect(SqlDialect.POSTGRESQL, "events");
        DialectParser partial = new DialectParser() {
            public SqlDialect dialect() { return SqlDialect.POSTGRESQL; }
            public LineageResult parse(String sql, ParseOptions options, ParseContext context) {
                LineageResult result = delegate.parse(sql, options, context);
                result.getDiagnostics().add(Diagnostic.warning("COLUMN_LINEAGE_PARTIAL", "not all fields were resolved"));
                return result;
            }
        };
        DefaultSqlLineageParser parser = new DefaultSqlLineageParser(Arrays.asList(
                dialect(SqlDialect.SPARK, null), dialect(SqlDialect.MYSQL, "events"), partial),
                new SimpleDialectDetector(), Collections::singletonList);
        LineageResult result = parser.parseScript("select unsupported(id) as n from events").get(0);
        assertTrue(result.getColumnLineage().isEmpty());
        assertFalse(result.getReferencedColumns().isEmpty());
        assertEquals(SqlDialect.UNKNOWN, result.getDialect());
        assertEquals("events", result.getInputTables().get(0).getName());
        assertEquals("DIALECT_AMBIGUOUS", result.getDiagnostics().get(0).getCode());
        assertEquals(DiagnosticSeverity.ERROR, result.getDiagnostics().get(0).getSeverity());
        assertTrue(result.getDiagnostics().stream().noneMatch(d -> "SPARK_PARSE_ERROR".equals(d.getCode())));
    }

    @Test
    public void retainsAgreedReadUsagesWhileConflictingLineageRemainsAnError() {
        LineageResult result = recover("select unsupported(id) as n from events where active order by n",
                readDialectWithUsage(SqlDialect.MYSQL, "id"), readDialectWithUsage(SqlDialect.POSTGRESQL, "alternate_id"));

        assertUnresolved(result);
        assertEquals(SqlDialect.UNKNOWN, result.getDialect());
        assertEquals(1, result.getColumnUsages().size());
        ColumnUsage shared = result.getColumnUsages().get(0);
        assertEquals(ColumnUsageType.WHERE, shared.getType());
        assertEquals("active", shared.getColumn().getName());
        assertEquals("events", shared.getColumn().getTable().getName());
    }

    @Test
    public void conflictingCtasMappingsRemainAnErrorWhenTableNamesAgree() {
        LineageResult result = recover("CREATE TABLE summary (total) AS SELECT amount FROM events",
                writeDialect(SqlDialect.STARROCKS, StatementType.CREATE_TABLE_AS_SELECT, "amount", null),
                writeDialect(SqlDialect.POSTGRESQL, StatementType.CREATE_TABLE_AS_SELECT, "discount", null));
        assertUnresolved(result);
    }

    @Test
    public void contradictoryUpdatePredicatesRemainAnErrorWhenAssignmentsAgree() {
        LineageResult result = recover("UPDATE summary SET total = amount FROM events WHERE active",
                writeDialect(SqlDialect.STARROCKS, StatementType.UPDATE, "amount", "active"),
                writeDialect(SqlDialect.POSTGRESQL, StatementType.UPDATE, "amount", "inactive"));
        assertUnresolved(result);
    }

    @Test
    public void missingCtasEdgesRetainSharedTableLineageWithAPartialWarning() {
        LineageResult result = recover("CREATE TABLE summary (total) AS SELECT amount FROM events",
                writeDialect(SqlDialect.STARROCKS, StatementType.CREATE_TABLE_AS_SELECT, "amount", null),
                writeDialect(SqlDialect.POSTGRESQL, StatementType.CREATE_TABLE_AS_SELECT, null, null));
        assertEquals(SqlDialect.UNKNOWN, result.getDialect());
        assertEquals(StatementType.CREATE_TABLE_AS_SELECT, result.getStatementType());
        assertEquals("summary", result.getOutputTables().get(0).getName());
        assertTrue(result.getColumnLineage().isEmpty());
        assertTrue(result.getDiagnostics().stream().anyMatch(d -> "COLUMN_LINEAGE_PARTIAL".equals(d.getCode())));
        assertTrue(result.getDiagnostics().stream().noneMatch(d -> d.getSeverity() == DiagnosticSeverity.ERROR));
    }

    private LineageResult recover(String sql, DialectParser first, DialectParser second) {
        DefaultSqlLineageParser parser = new DefaultSqlLineageParser(
                Arrays.asList(dialect(SqlDialect.SPARK, null), first, second),
                new SimpleDialectDetector(), Collections::singletonList);
        return parser.parseScript(sql).get(0);
    }

    private static void assertUnresolved(LineageResult result) {
        assertTrue(result.getDiagnostics().stream().anyMatch(d -> "DIALECT_AMBIGUOUS".equals(d.getCode())
                && d.getSeverity() == DiagnosticSeverity.ERROR));
        assertTrue(result.getColumnLineage().isEmpty());
    }

    private DialectParser readDialectWithUsage(SqlDialect dialect, String projection) {
        DialectParser delegate = dialect(dialect, "events");
        return new DialectParser() {
            @Override
            public SqlDialect dialect() {
                return dialect;
            }

            @Override
            public LineageResult parse(String sql, ParseOptions options, ParseContext context) {
                LineageResult result = delegate.parse(sql, options, context);
                TableRef source = result.getInputTables().get(0);
                ColumnRef projectionRef = new ColumnRef(source, projection);
                result.setColumnLineage(Collections.singletonList(LineageModelUtils.columnLineage(
                        result.getOutputColumns().get(0), Collections.singletonList(projectionRef), null)));
                result.setColumnUsages(Arrays.asList(
                        new ColumnUsage(ColumnUsageType.WHERE, new ColumnRef(source, "active")),
                        new ColumnUsage(ColumnUsageType.WHERE, new ColumnRef(source, "*")),
                        new ColumnUsage(ColumnUsageType.WHERE, new ColumnRef(new TableRef(null, null, "outside"), "id")),
                        new ColumnUsage(ColumnUsageType.ORDER_BY, projectionRef)));
                return result;
            }
        };
    }

    private DialectParser writeDialect(SqlDialect dialect, StatementType type, String sourceName, String predicate) {
        return new DialectParser() {
            @Override
            public SqlDialect dialect() {
                return dialect;
            }

            @Override
            public LineageResult parse(String sql, ParseOptions options, ParseContext context) {
                TableRef source = new TableRef(null, null, "events");
                TableRef target = new TableRef(null, null, "summary");
                LineageResult result = new LineageResult();
                result.setDialect(dialect);
                result.setStatementType(type);
                result.setInputTables(Collections.singletonList(source));
                result.setOutputTables(Collections.singletonList(target));
                if (sourceName != null) {
                    result.setColumnLineage(Collections.singletonList(LineageModelUtils.columnLineage(target,
                            "total", Collections.singletonList(new ColumnRef(source, sourceName)), "amount")));
                }
                if (predicate != null) {
                    result.setColumnUsages(Collections.singletonList(
                            new ColumnUsage(ColumnUsageType.WHERE, new ColumnRef(source, predicate))));
                }
                return result;
            }
        };
    }

    private DefaultSqlLineageParser parser(String first, String second) {
        return new DefaultSqlLineageParser(Arrays.asList(
                dialect(SqlDialect.SPARK, null), dialect(SqlDialect.MYSQL, first), dialect(SqlDialect.POSTGRESQL, second)),
                new SimpleDialectDetector(), Collections::singletonList);
    }

    private DialectParser dialect(SqlDialect dialect, String table) {
        return new DialectParser() {
            public SqlDialect dialect() { return dialect; }
            public LineageResult parse(String sql, ParseOptions options, ParseContext context) {
                if (table == null) return LineageResult.error(dialect, "SPARK_PARSE_ERROR", "unsupported shape");
                LineageResult result = new LineageResult(); result.setDialect(dialect); result.setStatementType(StatementType.SELECT);
                TableRef source = new TableRef(null, null, table);
                ColumnRef field = new ColumnRef(source, "id"); ColumnRef output = new ColumnRef(null, "n");
                result.setInputTables(Collections.singletonList(source));
                result.setReferencedColumns(Collections.singletonList(field)); result.setOutputColumns(Collections.singletonList(output));
                result.setColumnLineage(Collections.singletonList(LineageModelUtils.columnLineage(output, Collections.singletonList(field), "unsupported(id)")));
                return result;
            }
        };
    }
}
