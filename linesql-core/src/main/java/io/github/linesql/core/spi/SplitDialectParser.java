package io.github.linesql.core.spi;

import io.github.linesql.core.model.LineageResult;
import io.github.linesql.core.model.ParseContext;
import io.github.linesql.core.model.ParseOptions;
import io.github.linesql.core.model.ParsedSql;

/** A dialect that exposes the syntax and lineage stages separately. */
public interface SplitDialectParser extends DialectParser {
    ParsedSql parseSyntax(String sql, ParseOptions options);

    LineageResult analyze(ParsedSql parsed, ParseOptions options, ParseContext context);

    @Override
    default LineageResult parse(String sql, ParseOptions options, ParseContext context) {
        return analyze(parseSyntax(sql, options), options, context);
    }
}
