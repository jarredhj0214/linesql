package io.github.linesql.core.model;

import org.antlr.v4.runtime.ParserRuleContext;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** The syntax of one SQL statement, independent of catalogs and session state. */
public class ParsedSql {
    private final SqlDialect dialect;
    private final String sql;
    private final ParserRuleContext syntaxTree;
    private final List<Diagnostic> diagnostics;

    public ParsedSql(SqlDialect dialect, String sql, ParserRuleContext syntaxTree, List<Diagnostic> diagnostics) {
        this.dialect = dialect;
        this.sql = sql;
        this.syntaxTree = syntaxTree;
        this.diagnostics = Collections.unmodifiableList(new ArrayList<>(diagnostics));
    }

    public SqlDialect getDialect() {
        return dialect;
    }

    public String getSql() {
        return sql;
    }

    /** Returns the dialect-specific ANTLR tree, or null when parsing failed. Treat the tree as read-only. */
    public ParserRuleContext getSyntaxTree() {
        return syntaxTree;
    }

    public List<Diagnostic> getDiagnostics() {
        return diagnostics;
    }

    public boolean isSuccess() {
        return syntaxTree != null;
    }
}
