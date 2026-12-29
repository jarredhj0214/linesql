package io.github.linesql.core.model;

import java.util.ArrayList;
import java.util.List;

/** Carries source resolution through intermediate projections without adding placeholder column references. */
public final class ColumnSources {
    private ColumnSources() {
    }

    public static List<ColumnRef> complete(List<ColumnRef> sources) {
        return sources instanceof ClassifiedSources ? sources : new ClassifiedSources(sources, false);
    }

    public static List<ColumnRef> incomplete(List<ColumnRef> knownSources) {
        return isIncomplete(knownSources) ? knownSources : new ClassifiedSources(knownSources, true);
    }

    public static boolean isIncomplete(List<ColumnRef> sources) {
        return sources instanceof ClassifiedSources && ((ClassifiedSources) sources).incomplete;
    }

    public static List<ColumnRef> combined(List<ColumnRef> left, List<ColumnRef> right, List<ColumnRef> sources) {
        if (isIncomplete(left) || isIncomplete(right)) {
            return incomplete(sources);
        }
        return left instanceof ClassifiedSources && right instanceof ClassifiedSources ? complete(sources) : sources;
    }

    public static ColumnSourceStatus status(List<ColumnRef> sources) {
        if (isIncomplete(sources)) {
            return sources.stream().anyMatch(source -> !"*".equals(source.getName()))
                    ? ColumnSourceStatus.PARTIAL : ColumnSourceStatus.UNRESOLVED;
        }
        if (!(sources instanceof ClassifiedSources)) {
            return ColumnSourceStatus.UNKNOWN;
        }
        if (sources.isEmpty()) {
            return ColumnSourceStatus.SOURCE_FREE;
        }
        return sources.stream().anyMatch(source -> "*".equals(source.getName()))
                ? ColumnSourceStatus.UNKNOWN : ColumnSourceStatus.RESOLVED;
    }

    private static final class ClassifiedSources extends ArrayList<ColumnRef> {
        private final boolean incomplete;

        ClassifiedSources(List<ColumnRef> sources, boolean incomplete) {
            super(sources);
            this.incomplete = incomplete;
        }
    }
}
