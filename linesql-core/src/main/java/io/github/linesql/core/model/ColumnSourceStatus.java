package io.github.linesql.core.model;

/** Completeness of the static source-column analysis for one output. */
public enum ColumnSourceStatus {
    /** This output's sources have not been classified. */
    UNKNOWN,
    /** All source column references were resolved. */
    RESOLVED,
    /** The expression has no source columns, for example a literal. */
    SOURCE_FREE,
    /** The expression has unresolved references and no resolved source columns. */
    UNRESOLVED,
    /** Some source columns were resolved, but at least one reference remains unresolved. */
    PARTIAL
}
