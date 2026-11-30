package io.github.linesql.core.util;

import io.github.linesql.core.model.SqlDialect;
import org.junit.Test;
import static org.junit.Assert.*;

public class SqlTextNormalizerTest {
    @Test
    public void removesOrdinaryCommentsWithoutChangingTokenOffsetsOrNewlines() {
        String sql = "-- header;\r\nSELECT/* outer /* nested */ note */id FROM ods.events -- tail\r";
        String prepared = SqlTextNormalizer.normalize(sql, SqlDialect.SPARK);
        assertEquals(sql.length(), prepared.length());
        assertEquals(sql.indexOf("SELECT"), prepared.indexOf("SELECT"));
        assertEquals(sql.indexOf("id FROM"), prepared.indexOf("id FROM"));
        for (int i = 0; i < sql.length(); i++) if (sql.charAt(i) == '\r' || sql.charAt(i) == '\n') assertEquals(sql.charAt(i), prepared.charAt(i));
        assertFalse(prepared.contains("header")); assertFalse(prepared.contains("tail"));
    }

    @Test
    public void preservesDialectLiteralsIdentifiersHintsAndExecutableComments() {
        String[] sqls = {"SELECT '-- x; /*y*/' AS s, `a``--b` FROM t", "SELECT /*+ BROADCAST(t) */ 1", "/*!40101 SET NAMES utf8 */"};
        for (String sql : sqls) assertEquals(sql, SqlTextNormalizer.normalize(sql, SqlDialect.MYSQL));
        String pg = "SELECT $tag$--not a comment\n/* literal */$tag$, E'it\\'s -- text'";
        assertEquals(pg, SqlTextNormalizer.normalize(pg, SqlDialect.POSTGRESQL));
        String oracle = "SELECT q'[-- text /* quote */]' FROM dual";
        assertEquals(oracle, SqlTextNormalizer.normalize(oracle, SqlDialect.ORACLE));
        String tsql = "SELECT [a--b]]c], 'it''s -- text' FROM dbo.t";
        assertEquals(tsql, SqlTextNormalizer.normalize(tsql, SqlDialect.SQLSERVER));
    }

    @Test
    public void ignoresOnlyCommentsAndNeverReconstructsLostNewlines() {
        assertFalse(SqlTextNormalizer.hasSqlTokens("-- header SELECT * FROM t;"));
        assertFalse(SqlTextNormalizer.hasSqlTokens("/* note */ /*+ hint */"));
        assertTrue(SqlTextNormalizer.hasSqlTokens("-- header\nSELECT * FROM t"));
        assertTrue(SqlTextNormalizer.hasSqlTokens("/*! SELECT id FROM t */"));
        assertEquals("/* unfinished", SqlTextNormalizer.normalize("/* unfinished"));
        assertEquals("SELECT 1--2", SqlTextNormalizer.normalize("SELECT 1--2", SqlDialect.MYSQL));
    }
}
