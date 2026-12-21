package io.github.linesql.core.util;

import io.github.linesql.core.internal.SimpleDialectDetector;
import io.github.linesql.core.model.DialectCandidate;
import io.github.linesql.core.model.SqlDialect;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Position-preserving SQL comment handling. It never reconstructs lost newlines. */
public final class SqlTextNormalizer {
    private static final SimpleDialectDetector DETECTOR = new SimpleDialectDetector();
    private static final Pattern DOLLAR_TAG = Pattern.compile("\\$(?:[A-Za-z_][A-Za-z0-9_]*)?\\$");

    private SqlTextNormalizer() {
    }

    public static String normalize(String sql) {
        return mask(sql, detect(sql), true);
    }

    public static String normalize(String sql, SqlDialect dialect) {
        return mask(sql, dialect, true);
    }

    public static boolean hasSqlTokens(String sql) {
        return !mask(sql, detect(sql), false).trim().isEmpty();
    }

    public static boolean hasSparkOnlyDashComment(String sql) {
        String mysql = normalize(sql, SqlDialect.MYSQL);
        String spark = normalize(sql, SqlDialect.SPARK);
        for (int i = 0; i + 1 < mysql.length(); i++) {
            if (mysql.charAt(i) == '-' && mysql.charAt(i + 1) == '-'
                    && spark.charAt(i) == ' ' && spark.charAt(i + 1) == ' ') {
                return true;
            }
        }
        return false;
    }

    public static boolean hasSemanticComments(String sql) {
        SqlDialect dialect = detect(sql);
        return !mask(sql, dialect, true, true).equals(mask(sql, dialect, false, false));
    }

    private static SqlDialect detect(String sql) {
        if (sql == null || sql.trim().isEmpty()) return SqlDialect.UNKNOWN;
        List<DialectCandidate> candidates = DETECTOR.detectCandidates(sql);
        return candidates.isEmpty() ? SqlDialect.UNKNOWN : candidates.get(0).getDialect();
    }

    /** Masks a leading byte order mark without shifting parser offsets. */
    public static String maskLeadingBom(String sql) {
        if (sql != null && sql.startsWith("\uFEFF")) {
            return " " + sql.substring(1);
        }
        return sql;
    }

    private static String mask(String sql, SqlDialect dialect, boolean preserveHints) {
        return mask(sql, dialect, preserveHints, true);
    }

    private static String mask(String sql, SqlDialect dialect, boolean preserveHints, boolean preserveExecutable) {
        if (sql == null) return "";
        StringBuilder out = new StringBuilder(maskLeadingBom(sql));
        boolean mysql = dialect == SqlDialect.MYSQL || dialect == SqlDialect.OCEANBASE;
        boolean hashComments = mysql || dialect == SqlDialect.STARROCKS;
        boolean nested = dialect == SqlDialect.SPARK || dialect == SqlDialect.HIVE
                || dialect == SqlDialect.POSTGRESQL || dialect == SqlDialect.SQLSERVER || dialect == SqlDialect.UNKNOWN;
        char quote = 0;
        boolean backslash = false;
        for (int i = 0; i < sql.length(); i++) {
            char c = sql.charAt(i);
            char next = i + 1 < sql.length() ? sql.charAt(i + 1) : 0;
            if (quote != 0) {
                if (backslash && c == '\\' && i + 1 < sql.length()) {
                    i++;
                } else if (c == quote) {
                    if (next == quote) i++;
                    else quote = 0;
                }
                continue;
            }
            if ((dialect == SqlDialect.ORACLE || dialect == SqlDialect.OCEANBASE || dialect == SqlDialect.UNKNOWN)
                    && (c == 'q' || c == 'Q' || c == 'n' || c == 'N')) {
                int end = OracleQuotedLiterals.endOfLiteral(sql, i);
                if (end >= 0) { i = end - 1; continue; }
            }
            if ((dialect == SqlDialect.POSTGRESQL || dialect == SqlDialect.UNKNOWN) && c == '$'
                    && (i == 0 || !Character.isJavaIdentifierPart(sql.charAt(i - 1)))) {
                Matcher tag = DOLLAR_TAG.matcher(sql).region(i, sql.length());
                if (tag.lookingAt()) {
                    int end = sql.indexOf(tag.group(), tag.end());
                    if (end < 0) break;
                    i = end + tag.group().length() - 1;
                    continue;
                }
            }
            if (c == '\'' || c == '"' || c == '`' || (c == '[' && dialect == SqlDialect.SQLSERVER)) {
                quote = c == '[' ? ']' : c;
                backslash = c != '`' && c != '[' && dialect != SqlDialect.ORACLE && dialect != SqlDialect.SQLSERVER
                        && (dialect != SqlDialect.POSTGRESQL || (i > 0 && (sql.charAt(i - 1) == 'e' || sql.charAt(i - 1) == 'E')));
                continue;
            }
            boolean line = c == '-' && next == '-' && (!mysql || i + 2 >= sql.length()
                    || Character.isWhitespace(sql.charAt(i + 2)) || Character.isISOControl(sql.charAt(i + 2)));
            if (line || (hashComments && c == '#')) {
                int end = i + (line ? 2 : 1);
                while (end < sql.length() && sql.charAt(end) != '\n' && sql.charAt(end) != '\r') end++;
                blank(out, i, end);
                i = end - 1;
            } else if (c == '/' && next == '*') {
                int depth = 1, end = i + 2;
                while (end + 1 < sql.length()) {
                    if (sql.charAt(end) == '*' && sql.charAt(end + 1) == '/') {
                        end += 2;
                        if (--depth == 0) break;
                    } else if (nested && sql.charAt(end) == '/' && sql.charAt(end + 1) == '*') {
                        depth++; end += 2;
                    } else end++;
                }
                // Leave malformed comments for the grammar to diagnose.
                if (depth != 0) break;
                boolean executable = i + 2 < sql.length() && sql.charAt(i + 2) == '!';
                boolean hint = i + 2 < sql.length() && sql.charAt(i + 2) == '+';
                if ((!executable || !preserveExecutable) && (!hint || !preserveHints)) blank(out, i, end);
                i = end - 1;
            }
        }
        return out.toString();
    }

    private static void blank(StringBuilder text, int from, int to) {
        for (int i = from; i < to; i++) {
            if (text.charAt(i) != '\n' && text.charAt(i) != '\r') text.setCharAt(i, ' ');
        }
    }
}
