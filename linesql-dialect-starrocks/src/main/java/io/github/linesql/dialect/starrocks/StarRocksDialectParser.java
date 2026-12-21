package io.github.linesql.dialect.starrocks;

import io.github.linesql.core.model.Diagnostic;
import io.github.linesql.core.model.LineageResult;
import io.github.linesql.core.model.ParseContext;
import io.github.linesql.core.model.ParseOptions;
import io.github.linesql.core.model.PreparedSql;
import io.github.linesql.core.model.SqlDialect;
import io.github.linesql.core.model.StatementType;
import io.github.linesql.core.model.ParsedSql;
import io.github.linesql.core.spi.SplitDialectParser;
import io.github.linesql.core.util.MySqlPreparedSql;
import io.github.linesql.dialect.starrocks.antlr.StarRocksLineageLexer;
import io.github.linesql.dialect.starrocks.antlr.StarRocksParser;
import org.antlr.v4.runtime.BaseErrorListener;
import org.antlr.v4.runtime.CharStream;
import org.antlr.v4.runtime.CharStreams;
import org.antlr.v4.runtime.CommonTokenStream;
import org.antlr.v4.runtime.RecognitionException;
import org.antlr.v4.runtime.Recognizer;
import org.antlr.v4.runtime.misc.Interval;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

public class StarRocksDialectParser implements SplitDialectParser {

    @Override
    public SqlDialect dialect() {
        return SqlDialect.STARROCKS;
    }

    @Override
    public ParsedSql parseSyntax(String sql, ParseOptions options) {
        CollectingErrorListener errorListener = new CollectingErrorListener();
        CharStream source = CharStreams.fromString(sql);
        StarRocksParser parser = parser(source, errorListener);
        StarRocksParser.SingleStatementContext statement = parser.singleStatement();
        if (errorListener.hasErrors() || parser.getNumberOfSyntaxErrors() > 0) {
            return new ParsedSql(dialect(), sql, null,
                    Collections.singletonList(Diagnostic.error("STARROCKS_PARSE_ERROR", errorListener.message())));
        }
        return new ParsedSql(dialect(), sql, statement, Collections.emptyList());
    }

    private LineageResult parse(String sql, ParseContext context, boolean expandPreparedSql) {
        ParseOptions options = ParseOptions.defaults();
        return analyze(parseSyntax(sql, options), options, context, expandPreparedSql);
    }

    @Override
    public LineageResult analyze(ParsedSql parsed, ParseOptions options, ParseContext context) {
        return analyze(parsed, options, context, true);
    }

    private LineageResult analyze(ParsedSql parsed, ParseOptions options, ParseContext context,
                                  boolean expandPreparedSql) {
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
        StarRocksParser.SingleStatementContext statement = (StarRocksParser.SingleStatementContext) parsed.getSyntaxTree();
        CharStream source = statement.getStart().getInputStream();

        StarRocksLineageVisitor visitor = new StarRocksLineageVisitor(result);
        visitor.setContext(context);
        visitor.visit(statement);
        visitor.finalizeResult();
        if (expandPreparedSql && statement.statement() instanceof StarRocksParser.PreparedStmtContext) {
            applyPreparedStatement(((StarRocksParser.PreparedStmtContext) statement.statement()).preparedStatement(),
                    source, context, result);
        }
        return result;
    }

    static List<String> filesSchemaNames(String schema) {
        CollectingErrorListener errors = new CollectingErrorListener();
        StarRocksParser parser = parser(CharStreams.fromString(schema), errors);
        StarRocksParser.FilesSchemaContext parsed = parser.filesSchema();
        if (errors.hasErrors() || parser.getNumberOfSyntaxErrors() > 0) {
            return Collections.emptyList();
        }
        return parsed.filesSchemaColumn().stream()
                .map(column -> column.identifier().getText())
                .collect(Collectors.toList());
    }

    private static StarRocksParser parser(CharStream source, CollectingErrorListener errorListener) {
        StarRocksLineageLexer lexer = new StarRocksLineageLexer(source);
        lexer.removeErrorListeners();
        lexer.addErrorListener(errorListener);

        StarRocksParser parser = new StarRocksParser(new CommonTokenStream(lexer));
        parser.removeErrorListeners();
        parser.addErrorListener(errorListener);
        return parser;
    }

    private void applyPreparedStatement(StarRocksParser.PreparedStatementContext statement, CharStream source,
                                        ParseContext context, LineageResult result) {
        String name = statement.identifier().getText();
        if (statement.FROM() != null) {
            registerPreparedQuery(statement, source, context, result, name);
        } else if (context != null) {
            Map<String, PreparedSql> bindings = context.getPreparedStatements(SqlDialect.STARROCKS);
            if (statement.EXECUTE() == null) {
                bindings.remove(name);
                return;
            }
            PreparedSql query = bindings.get(name);
            if (query != null) {
                ParseContext snapshot = MySqlPreparedSql.snapshot(context);
                snapshot.setDefaultCatalog(query.getCatalog());
                snapshot.setDefaultSchema(query.getSchema());
                MySqlPreparedSql.recordLineage(result, parse(query.getSql(), snapshot, false));
            }
        }
    }

    private void registerPreparedQuery(StarRocksParser.PreparedStatementContext statement, CharStream source,
                                       ParseContext context, LineageResult result, String name) {
        String sql;
        if (statement.query() != null) {
            if (context == null) {
                return;
            }
            StarRocksParser.QueryContext query = statement.query();
            sql = source.getText(Interval.of(query.getStart().getStartIndex(), query.getStop().getStopIndex()));
        } else {
            sql = MySqlPreparedSql.decodeLiteral(statement.string().getText());
            if (sql == null) {
                return;
            }
            LineageResult prepared = parse(sql, MySqlPreparedSql.snapshot(context), false);
            if (prepared.getStatementType() != StatementType.SELECT) {
                return;
            }
            MySqlPreparedSql.recordLineage(result, prepared);
        }
        if (context != null) {
            context.getPreparedStatements(SqlDialect.STARROCKS).put(name,
                    new PreparedSql(sql, context.getDefaultCatalog(), context.getDefaultSchema()));
        }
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
            return message == null ? "StarRocks SQL parse failed." : message;
        }
    }
}
