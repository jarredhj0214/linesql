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
        assertTrue(result.getDiagnostics().stream().anyMatch(d -> "DIALECT_AMBIGUOUS".equals(d.getCode())));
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
