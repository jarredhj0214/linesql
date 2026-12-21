package io.github.linesql.dialect.postgresql;

import io.github.linesql.core.model.Diagnostic;
import io.github.linesql.core.model.LineageResult;
import io.github.linesql.core.model.ParseContext;
import io.github.linesql.core.model.ParseOptions;
import io.github.linesql.core.model.PreparedSql;
import io.github.linesql.core.model.SqlDialect;
import io.github.linesql.core.model.StatementType;
import io.github.linesql.core.model.ParsedSql;
import io.github.linesql.core.spi.SplitDialectParser;
import io.github.linesql.core.util.LineageModelUtils;
import io.github.linesql.dialect.postgresql.antlr.PostgreSqlLineageLexer;
import io.github.linesql.dialect.postgresql.antlr.PostgreSqlParser;
import org.antlr.v4.runtime.BaseErrorListener;
import org.antlr.v4.runtime.CharStream;
import org.antlr.v4.runtime.CharStreams;
import org.antlr.v4.runtime.CommonTokenStream;
import org.antlr.v4.runtime.RecognitionException;
import org.antlr.v4.runtime.Recognizer;
import org.antlr.v4.runtime.misc.Interval;

import java.util.Collections;
import java.util.Locale;
import java.util.Map;

public class PostgreSqlDialectParser implements SplitDialectParser {
    @Override
    public SqlDialect dialect() {
        return SqlDialect.POSTGRESQL;
    }

    @Override
    public ParsedSql parseSyntax(String sql, ParseOptions options) {
        CollectingErrorListener errorListener = new CollectingErrorListener();
        CharStream source = CharStreams.fromString(sql);
        PostgreSqlParser.SingleStatementContext statement = parseTree(source, errorListener);
        if (errorListener.hasErrors()) {
            return new ParsedSql(dialect(), sql, null,
                    Collections.singletonList(Diagnostic.error("POSTGRESQL_PARSE_ERROR", errorListener.message())));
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
        PostgreSqlParser.SingleStatementContext statement = (PostgreSqlParser.SingleStatementContext) parsed.getSyntaxTree();
        CharStream source = statement.getStart().getInputStream();

        PostgreSqlParser.QueryContext preparedQuery = context == null
                ? null : preparedTableQuery(statement.statement(), context);
        PostgreSqlLineageVisitor visitor = new PostgreSqlLineageVisitor(result, preparedQuery, context);
        visitor.visit(statement);
        visitor.finalizeResult();
        if (context != null) {
            applyPreparedStatementLineage(statement.statement(), source, options, context, result);
        }
        return result;
    }

    private static PostgreSqlParser.SingleStatementContext parseTree(CharStream source,
                                                                      CollectingErrorListener errorListener) {
        PostgreSqlLineageLexer lexer = new PostgreSqlLineageLexer(source);
        lexer.removeErrorListeners();
        lexer.addErrorListener(errorListener);

        PostgreSqlParser parser = new PostgreSqlParser(new CommonTokenStream(lexer));
        parser.removeErrorListeners();
        parser.addErrorListener(errorListener);

        return parser.singleStatement();
    }

    private static PostgreSqlParser.QueryContext preparedTableQuery(PostgreSqlParser.StatementContext statement,
                                                                    ParseContext context) {
        PostgreSqlParser.CreateTableAsStatementContext create = null;
        if (statement instanceof PostgreSqlParser.CreateTableStmtContext) {
            create = ((PostgreSqlParser.CreateTableStmtContext) statement)
                    .createTableStatement().createTableAsStatement();
        } else if (statement instanceof PostgreSqlParser.ExplainStmtContext) {
            create = ((PostgreSqlParser.ExplainStmtContext) statement)
                    .explainStatement().explainedStatement().createTableAsStatement();
        }
        if (create == null || create.executePreparedStatement() == null) {
            return null;
        }
        String name = preparedName(create.executePreparedStatement().identifier());
        PreparedSql prepared = context.getPreparedStatements(SqlDialect.POSTGRESQL).get(name);
        if (prepared == null) {
            return null;
        }
        CollectingErrorListener listener = new CollectingErrorListener();
        PostgreSqlParser.StatementContext body = parseTree(CharStreams.fromString(prepared.getSql()), listener)
                .statement();
        if (listener.hasErrors() || !(body instanceof PostgreSqlParser.StatementDefaultContext)) {
            return null;
        }
        return ((PostgreSqlParser.StatementDefaultContext) body).query();
    }

    private void applyPreparedStatementLineage(PostgreSqlParser.StatementContext statement, CharStream source,
                                               ParseOptions options, ParseContext context, LineageResult result) {
        if (statement instanceof PostgreSqlParser.RoutineControlStmtContext) {
            PostgreSqlParser.RoutineControlStatementContext control =
                    ((PostgreSqlParser.RoutineControlStmtContext) statement).routineControlStatement();
            Map<String, PreparedSql> statements = context.getPreparedStatements(SqlDialect.POSTGRESQL);
            if (control.preparedStatement != null) {
                String name = preparedName(control.identifier());
                String sql = source.getText(Interval.of(control.preparedStatement.getStart().getStartIndex(),
                        control.preparedStatement.getStop().getStopIndex()));
                statements.putIfAbsent(name, new PreparedSql(sql, null, null));
            } else if (control.DEALLOCATE() != null) {
                if (control.ALL() != null) {
                    statements.clear();
                } else {
                    statements.remove(preparedName(control.identifier()));
                }
            } else if (control.executePreparedStatement() != null) {
                copyPreparedExecution(control.executePreparedStatement(), options, context, result, false);
            }
        } else if (statement instanceof PostgreSqlParser.ExplainStmtContext) {
            PostgreSqlParser.ExplainedStatementContext explained = ((PostgreSqlParser.ExplainStmtContext) statement)
                    .explainStatement().explainedStatement();
            if (explained.executePreparedStatement() != null) {
                copyPreparedExecution(explained.executePreparedStatement(), options, context, result, true);
            }
        } else if (statement instanceof PostgreSqlParser.DiscardStmtContext) {
            PostgreSqlParser.DiscardStatementContext discard =
                    ((PostgreSqlParser.DiscardStmtContext) statement).discardStatement();
            if (discard.ALL() != null) {
                context.getPreparedStatements(SqlDialect.POSTGRESQL).clear();
            }
            if (discard.ALL() != null || discard.TEMP() != null || discard.TEMPORARY() != null) {
                context.getSessionTemporaryRelations(SqlDialect.POSTGRESQL).clear();
            }
        }
    }

    private void copyPreparedExecution(PostgreSqlParser.ExecutePreparedStatementContext execute, ParseOptions options,
                                       ParseContext context, LineageResult result, boolean explain) {
        PreparedSql prepared = context.getPreparedStatements(SqlDialect.POSTGRESQL).get(preparedName(execute.identifier()));
        if (prepared == null) {
            return;
        }
        LineageResult lineage = parse(prepared.getSql(), options, context);
        LineageModelUtils.copySuccessfulLineage(result, lineage);
        if (explain && lineage.getStatementType() != StatementType.UNKNOWN) {
            result.setStatementType(lineage.getStatementType());
        }
    }

    private static String preparedName(PostgreSqlParser.IdentifierContext identifier) {
        String name = identifier.getText();
        if (name.startsWith("\"")) {
            return name.substring(1, name.length() - 1).replace("\"\"", "\"");
        }
        return name.toLowerCase(Locale.ROOT);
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
            return message == null ? "PostgreSQL SQL parse failed." : message;
        }
    }
}
