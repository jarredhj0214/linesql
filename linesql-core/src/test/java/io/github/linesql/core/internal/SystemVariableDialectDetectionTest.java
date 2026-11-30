package io.github.linesql.core.internal;

import io.github.linesql.core.model.SqlDialect;
import org.junit.Test;
import static org.junit.Assert.*;

public class SystemVariableDialectDetectionTest {
    private final SimpleDialectDetector detector = new SimpleDialectDetector();

    @Test
    public void recognizesVariablesOnlyAtExpressionPositions() {
        for (String sql : new String[]{"SELECT @@run_mode", "SELECT id, @@global.sql_mode FROM ods.events", "SET @@session.sql_mode='ANSI'"}) {
            assertEquals(sql, SqlDialect.MYSQL, detector.detectCandidates(sql).get(0).getDialect());
        }
        assertEquals(SqlDialect.SPARK, detector.detectCandidates("SELECT '@@run_mode' AS s").get(0).getDialect());
        assertEquals(SqlDialect.SPARK, detector.detectCandidates("-- SELECT @@run_mode\nSELECT id FROM ods.events").get(0).getDialect());
        assertEquals(SqlDialect.POSTGRESQL, detector.detectCandidates("SELECT doc @@ to_tsquery('term') FROM app.docs").get(0).getDialect());
    }
}
