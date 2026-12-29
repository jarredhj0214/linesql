package io.github.linesql.dialect.oracle;

import io.github.linesql.core.model.Diagnostic;
import io.github.linesql.core.model.LineageResult;
import io.github.linesql.core.model.ParseContext;
import io.github.linesql.core.model.ParseOptions;
import io.github.linesql.core.model.SqlDialect;
import io.github.linesql.core.model.ParsedSql;
import io.github.linesql.core.spi.SplitDialectParser;
import io.github.linesql.dialect.oracle.antlr.OracleLineageLexer;
import io.github.linesql.dialect.oracle.antlr.OracleParser;
import org.antlr.v4.runtime.BaseErrorListener;
import org.antlr.v4.runtime.CharStreams;
import org.antlr.v4.runtime.CommonTokenStream;
import org.antlr.v4.runtime.RecognitionException;
import org.antlr.v4.runtime.Recognizer;
import java.util.Collections;

public class OracleDialectParser implements SplitDialectParser {

    @Override
    public SqlDialect dialect() {
        return SqlDialect.ORACLE;
    }

    @Override
    public ParsedSql parseSyntax(String sql, ParseOptions options) {
        CollectingErrorListener errorListener = new CollectingErrorListener();
        OracleLineageLexer lexer = new OracleLineageLexer(CharStreams.fromString(sql));
        lexer.removeErrorListeners();
        lexer.addErrorListener(errorListener);

        OracleParser parser = new OracleParser(new CommonTokenStream(lexer));
        parser.removeErrorListeners();
        parser.addErrorListener(errorListener);

        OracleParser.SingleStatementContext statement = parser.singleStatement();
        if (errorListener.hasErrors() || parser.getNumberOfSyntaxErrors() > 0) {
            return new ParsedSql(dialect(), sql, null,
                    Collections.singletonList(Diagnostic.error("ORACLE_PARSE_ERROR", errorListener.message())));
        }
        return new ParsedSql(dialect(), sql, statement, Collections.emptyList());
    }

    @Override
    public LineageResult analyze(ParsedSql parsed, ParseOptions options, ParseContext context) {
        if (parsed.getDialect() != dialect()) {
            throw new IllegalArgumentException("Parsed statement belongs to " + parsed.getDialect());
        }
        LineageResult result = new LineageResult();
        result.setDialect(dialect());
        result.setDialectConfidence(1.0d);
        if (!parsed.isSuccess()) {
            result.getDiagnostics().addAll(parsed.getDiagnostics());
            return result;
        }
        OracleParser.SingleStatementContext statement = (OracleParser.SingleStatementContext) parsed.getSyntaxTree();

        OracleLineageVisitor visitor = new OracleLineageVisitor(result, context);
        visitor.visit(statement);
        visitor.finalizeResult();
        return result;
    }

    private static class CollectingErrorListener extends BaseErrorListener {
        private String message;

        @Override
        public void syntaxError(Recognizer<?, ?> recognizer,
                                Object offendingSymbol,
                                int line,
                                int charPositionInLine,
                                String msg,
                                RecognitionException e) {
            if (message == null) {
                message = "line " + line + ":" + charPositionInLine + " " + msg;
            }
        }

        boolean hasErrors() {
            return message != null;
        }

        String message() {
            return message == null ? "Oracle SQL parse failed." : message;
        }
    }
}
