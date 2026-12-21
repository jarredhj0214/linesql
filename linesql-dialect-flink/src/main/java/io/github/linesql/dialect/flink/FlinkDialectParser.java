package io.github.linesql.dialect.flink;

import io.github.linesql.core.model.Diagnostic;
import io.github.linesql.core.model.LineageResult;
import io.github.linesql.core.model.ParseContext;
import io.github.linesql.core.model.ParseOptions;
import io.github.linesql.core.model.SqlDialect;
import io.github.linesql.core.model.ParsedSql;
import io.github.linesql.core.spi.SplitDialectParser;
import io.github.linesql.dialect.flink.antlr.FlinkLineageLexer;
import io.github.linesql.dialect.flink.antlr.FlinkParser;
import org.antlr.v4.runtime.BaseErrorListener;
import org.antlr.v4.runtime.CharStreams;
import org.antlr.v4.runtime.CommonTokenStream;
import org.antlr.v4.runtime.RecognitionException;
import org.antlr.v4.runtime.Recognizer;
import java.util.Collections;

public class FlinkDialectParser implements SplitDialectParser {

    @Override
    public SqlDialect dialect() {
        return SqlDialect.FLINK;
    }

    @Override
    public ParsedSql parseSyntax(String sql, ParseOptions options) {
        CollectingErrorListener errorListener = new CollectingErrorListener();
        FlinkLineageLexer lexer = new FlinkLineageLexer(CharStreams.fromString(sql));
        lexer.removeErrorListeners();
        lexer.addErrorListener(errorListener);

        FlinkParser parser = new FlinkParser(new CommonTokenStream(lexer));
        parser.removeErrorListeners();
        parser.addErrorListener(errorListener);

        FlinkParser.SingleStatementContext statement = parser.singleStatement();
        if (errorListener.hasErrors() || parser.getNumberOfSyntaxErrors() > 0) {
            return new ParsedSql(dialect(), sql, null,
                    Collections.singletonList(Diagnostic.error("FLINK_PARSE_ERROR", errorListener.message())));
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
        FlinkParser.SingleStatementContext statement = (FlinkParser.SingleStatementContext) parsed.getSyntaxTree();

        FlinkLineageVisitor visitor = new FlinkLineageVisitor(result);
        visitor.setContext(context);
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
            return message == null ? "Flink SQL parse failed." : message;
        }
    }
}
