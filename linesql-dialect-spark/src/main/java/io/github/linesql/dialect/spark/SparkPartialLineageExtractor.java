package io.github.linesql.dialect.spark;

import io.github.linesql.core.model.LineageResult;
import io.github.linesql.core.model.SqlDialect;
import io.github.linesql.core.model.StatementType;
import io.github.linesql.core.model.TableRef;
import io.github.linesql.core.util.SqlTextNormalizer;
import io.github.linesql.dialect.spark.antlr.SqlBaseLexer;
import io.github.linesql.dialect.spark.antlr.SqlBaseParser;
import org.antlr.v4.runtime.CharStreams;
import org.antlr.v4.runtime.ParserRuleContext;
import org.antlr.v4.runtime.Token;
import org.antlr.v4.runtime.tree.ParseTree;
import org.antlr.v4.runtime.tree.TerminalNode;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class SparkPartialLineageExtractor {
    private static final Pattern TARGET_PATTERN = Pattern.compile(
            "(?is)\\b(?:insert\\s+(?:overwrite|into)(?:\\s+table)?|create\\s+(?:or\\s+replace\\s+)?(?:global\\s+)?(?:temporary\\s+)?(?:view|table)|alter\\s+table|drop\\s+table|truncate\\s+table)\\s+(`[^`]+`|[a-zA-Z_][\\w$]*(?:\\s*\\.\\s*(?:`[^`]+`|[a-zA-Z_][\\w$]*))*)");
    private static final Pattern SOURCE_PATTERN = Pattern.compile(
            "(?is)\\b(?:from|join)\\s+(`[^`]+`|[a-zA-Z_][\\w$]*(?:\\s*\\.\\s*(?:`[^`]+`|[a-zA-Z_][\\w$]*))*)");
    private static final Set<String> NON_TABLE_RELATIONS = new LinkedHashSet<>(Arrays.asList(
            "select", "values", "table", "range", "explode", "posexplode", "unnest", "json_table"));

    private SparkPartialLineageExtractor() {
    }

    static void extract(String sql, LineageResult result, RecoveryContext recovery) {
        String normalized = SqlTextNormalizer.normalize(sql, SqlDialect.SPARK);
        BitSet relationKeywords = relationKeywordPositions(normalized);
        result.setStatementType(detectStatementType(normalized));
        result.setInputTables(new ArrayList<>(extractTables(sql, normalized, SOURCE_PATTERN, relationKeywords, recovery)));
        result.setOutputTables(new ArrayList<>(extractTables(
                sql, normalized, TARGET_PATTERN, relationKeywords, RecoveryContext.EMPTY)));
    }

    static RecoveryContext recoveryContext(SqlBaseParser.SingleStatementContext statement) {
        List<CteScope> scopes = new ArrayList<>();
        BitSet expressionFromKeywords = new BitSet();
        Deque<ParseTree> pending = new ArrayDeque<>();
        pending.push(statement);
        while (!pending.isEmpty()) {
            ParseTree next = pending.pop();
            if (next instanceof SqlBaseParser.CtesContext) {
                addCteScopes((SqlBaseParser.CtesContext) next, scopes);
            } else if (next instanceof SqlBaseParser.PrimaryExpressionContext
                    || next instanceof SqlBaseParser.PredicateContext) {
                TerminalNode keyword = ((ParserRuleContext) next).getToken(SqlBaseParser.FROM, 0);
                if (keyword != null && keyword.getSymbol().getTokenIndex() >= 0) {
                    expressionFromKeywords.set(keyword.getSymbol().getStartIndex());
                }
            }
            for (int i = next.getChildCount() - 1; i >= 0; i--) {
                ParseTree child = next.getChild(i);
                if (child.getChildCount() > 0) {
                    pending.push(child);
                }
            }
        }
        return new RecoveryContext(scopes, expressionFromKeywords);
    }

    private static void addCteScopes(SqlBaseParser.CtesContext ctes, List<CteScope> scopes) {
        Token end = ctes.getParent().getStop();
        if (end == null) {
            return;
        }
        for (SqlBaseParser.NamedQueryContext query : ctes.namedQuery()) {
            if (query.name == null || query.name.getStart().getTokenIndex() < 0 || query.RIGHT_PAREN() == null
                    || query.RIGHT_PAREN().getSymbol().getTokenIndex() < 0) {
                continue;
            }
            Token opening = query.LEFT_PAREN() == null ? null : query.LEFT_PAREN().getSymbol();
            if (opening == null || opening.getTokenIndex() < 0) {
                continue;
            }
            int start = ctes.RECURSIVE() == null ? query.RIGHT_PAREN().getSymbol().getStopIndex() + 1
                    : opening.getStopIndex() + 1;
            TableRef name = tableRef(query.name.getText());
            if (name != null && start <= end.getStopIndex()) {
                scopes.add(new CteScope(name.getName(), start, end.getStopIndex()));
            }
        }
    }

    private static StatementType detectStatementType(String sql) {
        String lower = sql.trim().toLowerCase(Locale.ROOT);
        if (lower.startsWith("explain")) {
            return StatementType.READ_METADATA;
        }
        if (lower.startsWith("insert")) {
            return StatementType.INSERT;
        }
        if (lower.startsWith("create")) {
            if (lower.matches("(?s)^create\\s+.*\\bview\\b.*")) {
                return StatementType.CREATE_VIEW;
            }
            return StatementType.CREATE_TABLE_AS_SELECT;
        }
        if (lower.startsWith("alter table")) {
            return StatementType.ALTER_TABLE;
        }
        if (lower.startsWith("drop table")) {
            return StatementType.DROP_TABLE;
        }
        if (lower.startsWith("truncate table")) {
            return StatementType.TRUNCATE_TABLE;
        }
        if (lower.startsWith("merge")) {
            return StatementType.MERGE;
        }
        if (lower.startsWith("update")) {
            return StatementType.UPDATE;
        }
        if (lower.startsWith("delete")) {
            return StatementType.DELETE;
        }
        if (lower.startsWith("select") || lower.startsWith("with")) {
            return StatementType.SELECT;
        }
        return StatementType.UNKNOWN;
    }

    private static Set<TableRef> extractTables(String original, String sql, Pattern pattern,
                                               BitSet relationKeywords, RecoveryContext recovery) {
        Set<TableRef> tables = new LinkedHashSet<>();
        Matcher matcher = pattern.matcher(sql);
        int charOffset = 0;
        int codePointOffset = 0;
        while (matcher.find()) {
            if (!relationKeywords.get(matcher.start())) {
                continue;
            }
            // Comment masking preserves UTF-16 offsets, but can change the number of code points.
            codePointOffset += original.codePointCount(charOffset, matcher.start());
            charOffset = matcher.start();
            if (recovery.expressionFromKeywords.get(codePointOffset)) {
                continue;
            }
            String raw = matcher.group(1);
            if (raw == null || raw.trim().isEmpty()) {
                continue;
            }
            TableRef table = tableRef(raw);
            if (table != null && !isCteReference(table, codePointOffset, recovery.cteScopes)
                    && !NON_TABLE_RELATIONS.contains(table.getName().toLowerCase(Locale.ROOT))) {
                tables.add(table);
            }
        }
        return tables;
    }

    private static boolean isCteReference(TableRef table, int offset, List<CteScope> cteScopes) {
        if (table.getCatalog() != null || table.getSchema() != null) {
            return false;
        }
        for (CteScope scope : cteScopes) {
            if (offset >= scope.start && offset <= scope.end && scope.name.equalsIgnoreCase(table.getName())) {
                return true;
            }
        }
        return false;
    }

    private static TableRef tableRef(String raw) {
        List<String> parts = splitIdentifier(raw);
        if (parts.isEmpty()) {
            return null;
        }
        if (parts.size() >= 3) {
            return new TableRef(parts.get(parts.size() - 3), parts.get(parts.size() - 2), parts.get(parts.size() - 1));
        }
        if (parts.size() == 2) {
            return new TableRef(null, parts.get(0), parts.get(1));
        }
        return new TableRef(null, null, parts.get(0));
    }

    private static List<String> splitIdentifier(String raw) {
        List<String> parts = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '`') {
                quoted = !quoted;
            } else if (c == '.' && !quoted) {
                addPart(parts, current);
            } else if (!Character.isWhitespace(c)) {
                current.append(c);
            }
        }
        addPart(parts, current);
        return parts;
    }

    private static void addPart(List<String> parts, StringBuilder current) {
        String value = current.toString().trim();
        current.setLength(0);
        if (!value.isEmpty()) {
            parts.add(value);
        }
    }

    private static BitSet relationKeywordPositions(String sql) {
        SqlBaseLexer lexer = new SqlBaseLexer(new UpperCaseCharStream(CharStreams.fromString(sql)));
        lexer.removeErrorListeners();

        BitSet keywords = new BitSet();
        boolean hint = false;
        int charOffset = 0;
        int codePointOffset = 0;
        for (Token token = lexer.nextToken(); token.getType() != Token.EOF; token = lexer.nextToken()) {
            int type = token.getType();
            if (type == SqlBaseLexer.HENT_START || type == SqlBaseLexer.HENT_END) {
                hint = type == SqlBaseLexer.HENT_START;
                continue;
            }
            if (!hint && (type == SqlBaseLexer.FROM || type == SqlBaseLexer.JOIN
                    || type == SqlBaseLexer.INSERT || type == SqlBaseLexer.CREATE || type == SqlBaseLexer.ALTER
                    || type == SqlBaseLexer.DROP || type == SqlBaseLexer.TRUNCATE)) {
                charOffset = sql.offsetByCodePoints(charOffset, token.getStartIndex() - codePointOffset);
                codePointOffset = token.getStartIndex();
                keywords.set(charOffset);
            }
        }
        return keywords;
    }

    static final class RecoveryContext {
        static final RecoveryContext EMPTY = new RecoveryContext(Collections.emptyList(), new BitSet());

        private final List<CteScope> cteScopes;
        private final BitSet expressionFromKeywords;

        private RecoveryContext(List<CteScope> cteScopes, BitSet expressionFromKeywords) {
            this.cteScopes = cteScopes;
            this.expressionFromKeywords = expressionFromKeywords;
        }
    }

    private static final class CteScope {
        private final String name;
        private final int start;
        private final int end;

        private CteScope(String name, int start, int end) {
            this.name = name;
            this.start = start;
            this.end = end;
        }
    }
}
