package io.github.linesql.core.util;

import io.github.linesql.core.model.ColumnLineage;
import io.github.linesql.core.model.ColumnRef;
import io.github.linesql.core.model.ColumnSources;
import io.github.linesql.core.model.ColumnUsage;
import io.github.linesql.core.model.ColumnUsageType;
import io.github.linesql.core.model.DiagnosticSeverity;
import io.github.linesql.core.model.LineageResult;
import io.github.linesql.core.model.StatementType;
import io.github.linesql.core.model.TableRef;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.function.Function;

public final class LineageModelUtils {
    private LineageModelUtils() {
    }

    public static boolean hasIncompleteColumnSources(LineageResult result) {
        return !result.getUnresolvedColumns().isEmpty() || result.getColumnLineage().stream()
                .anyMatch(column -> ColumnSources.isIncomplete(column.getSources()));
    }

    public static void copySuccessfulLineage(LineageResult target, LineageResult source) {
        if (source.getStatementType() == StatementType.UNKNOWN || source.getDiagnostics().stream()
                .anyMatch(diagnostic -> diagnostic.getSeverity() == DiagnosticSeverity.ERROR)) {
            return;
        }
        target.setInputTables(source.getInputTables());
        target.setOutputTables(source.getOutputTables());
        target.setColumnLineage(source.getColumnLineage());
        target.setUnresolvedColumns(source.getUnresolvedColumns());
        target.setColumnUsages(source.getColumnUsages());
        target.setReferencedColumns(source.getReferencedColumns());
        target.setOutputColumns(source.getOutputColumns());
    }

    public static ColumnLineage columnLineage(TableRef targetTable,
                                              String targetColumn,
                                              List<ColumnRef> sources,
                                              String expression) {
        return columnLineage(new ColumnRef(targetTable, targetColumn), sources, expression);
    }

    public static ColumnLineage columnLineage(ColumnRef target,
                                              List<ColumnRef> sources,
                                              String expression) {
        ColumnLineage lineage = new ColumnLineage();
        lineage.setTarget(target);
        lineage.setSources(sources);
        lineage.setExpression(expression);
        return lineage;
    }

    public static List<ColumnLineage> retargetColumnLineage(List<ColumnLineage> lineage,
                                                            TableRef targetTable,
                                                            List<String> targetColumns) {
        List<ColumnLineage> retargeted = new ArrayList<ColumnLineage>();
        for (int i = 0; i < lineage.size(); i++) {
            ColumnLineage original = lineage.get(i);
            String name = i < targetColumns.size() ? targetColumns.get(i) : original.getTarget().getName();
            retargeted.add(columnLineage(targetTable, name, original.getSources(), original.getExpression()));
        }
        return retargeted;
    }

    /**
     * Assigns declared output names by position. Only a complete, ordered physical schema
     * can establish how many positions a wildcard contributes.
     */
    public static Map<String, List<ColumnRef>> bindDerivedColumnAliases(
            List<ColumnLineage> projections, List<String> aliases, Function<TableRef, Set<String>> tableColumns) {
        Map<String, List<ColumnRef>> columns = new LinkedHashMap<>();
        int position = 0;
        for (ColumnLineage projection : projections) {
            String name = projection.getTarget().getName();
            String expression = projection.getExpression();
            boolean wildcard = "*".equals(name)
                    && (expression == null || "*".equals(expression) || expression.endsWith(".*"));
            if (!wildcard) {
                columns.put(position < aliases.size() ? aliases.get(position) : name, projection.getSources());
                position++;
                continue;
            }
            Set<String> schema = orderedWildcardColumns(projection, tableColumns);
            if (schema.isEmpty()) {
                break;
            }
            TableRef table = projection.getSources().get(0).getTable();
            for (String field : schema) {
                String alias = position < aliases.size() ? aliases.get(position) : field;
                columns.put(alias, ColumnSources.complete(Collections.singletonList(new ColumnRef(table, field))));
                position++;
            }
        }
        for (; position < aliases.size(); position++) {
            columns.put(aliases.get(position), ColumnSources.incomplete(Collections.emptyList()));
        }
        return columns;
    }

    private static Set<String> orderedWildcardColumns(
            ColumnLineage projection, Function<TableRef, Set<String>> tableColumns) {
        List<ColumnRef> sources = projection.getSources();
        if (sources.size() != 1 || ColumnSources.isIncomplete(sources)) {
            return Collections.emptySet();
        }
        ColumnRef source = sources.get(0);
        if (!"*".equals(source.getName()) || source.getTable() == null) {
            return Collections.emptySet();
        }
        Set<String> schema = tableColumns.apply(source.getTable());
        return schema instanceof LinkedHashSet ? schema : Collections.emptySet();
    }

    public static List<ColumnLineage> mergeSetColumnLineage(LineageResult left, LineageResult right) {
        int size = Math.min(left.getColumnLineage().size(), right.getColumnLineage().size());
        List<ColumnLineage> merged = new ArrayList<ColumnLineage>();
        for (int i = 0; i < size; i++) {
            ColumnLineage leftColumn = left.getColumnLineage().get(i);
            ColumnLineage rightColumn = right.getColumnLineage().get(i);
            merged.add(columnLineage(
                    leftColumn.getTarget(),
                    mergeColumnRefs(leftColumn.getSources(), rightColumn.getSources()),
                    leftColumn.getExpression()));
        }
        return merged;
    }

    public static List<ColumnRef> mergeColumnRefs(List<ColumnRef> left, List<ColumnRef> right) {
        Map<String, ColumnRef> refs = new LinkedHashMap<String, ColumnRef>();
        for (ColumnRef ref : left) {
            refs.put(columnIdentity(ref), ref);
        }
        for (ColumnRef ref : right) {
            refs.put(columnIdentity(ref), ref);
        }
        return ColumnSources.combined(left, right, new ArrayList<>(refs.values()));
    }

    public static boolean registerRecursiveColumnSources(
            Map<String, Map<String, List<ColumnRef>>> relations,
            String name,
            List<ColumnLineage> anchor,
            List<String> aliases,
            Supplier<List<ColumnLineage>> evaluateStep) {
        if (anchor.isEmpty() || aliases.size() > anchor.size() || hasWildcardOutput(anchor)) {
            return false;
        }
        Map<String, List<ColumnRef>> columns = new LinkedHashMap<>();
        for (int index = 0; index < anchor.size(); index++) {
            ColumnLineage column = anchor.get(index);
            String columnName = index < aliases.size() ? aliases.get(index) : column.getTarget().getName();
            if (columns.containsKey(columnName)) {
                return false;
            }
            columns.put(columnName, mergeColumnRefs(Collections.emptyList(), column.getSources()));
        }
        Map<String, List<ColumnRef>> previous = relations.put(name, columns);
        boolean resolved = false;
        try {
            resolved = expandRecursiveColumnSources(columns, evaluateStep);
            return resolved;
        } finally {
            if (!resolved) {
                if (previous == null) {
                    relations.remove(name);
                } else {
                    relations.put(name, previous);
                }
            }
        }
    }

    private static boolean expandRecursiveColumnSources(Map<String, List<ColumnRef>> columns,
                                                       Supplier<List<ColumnLineage>> evaluateStep) {
        // Every source reaches all dependent columns in at most the number of columns passes.
        for (int pass = 0; pass < columns.size(); pass++) {
            List<ColumnLineage> step = evaluateStep.get();
            if (step.size() != columns.size() || hasWildcardOutput(step)) {
                return false;
            }
            int position = 0;
            boolean expanded = false;
            for (Map.Entry<String, List<ColumnRef>> column : columns.entrySet()) {
                List<ColumnRef> prior = column.getValue();
                List<ColumnRef> merged = mergeColumnRefs(prior, step.get(position++).getSources());
                expanded |= merged.size() > prior.size();
                column.setValue(merged);
            }
            if (!expanded) {
                break;
            }
        }
        return true;
    }

    private static boolean hasWildcardOutput(List<ColumnLineage> columns) {
        return columns.stream().anyMatch(column -> "*".equals(column.getTarget().getName()));
    }

    public static void addSetOrderByUsage(LineageResult result, String outputName) {
        addSetOrderByUsage(result, outputName, false);
    }

    public static void addSetOrderByUsage(LineageResult result, String outputName, boolean caseSensitive) {
        for (ColumnLineage lineage : result.getColumnLineage()) {
            ColumnRef target = lineage.getTarget();
            if (target != null && (caseSensitive ? outputName.equals(target.getName())
                    : outputName.equalsIgnoreCase(target.getName()))) {
                addColumnUsages(result, ColumnUsageType.ORDER_BY, lineage.getSources());
            }
        }
    }

    public static void addColumnUsages(LineageResult result, ColumnUsageType type, List<ColumnRef> columns) {
        Map<String, ColumnUsage> usages = columnUsageMap(result);
        for (ColumnRef column : columns) {
            ColumnUsage usage = new ColumnUsage(type, column);
            usages.put(columnUsageIdentity(usage), usage);
        }
        result.setColumnUsages(new ArrayList<ColumnUsage>(usages.values()));
    }

    public static void mergeColumnUsages(LineageResult target, LineageResult source) {
        target.setReferencedColumns(mergeReferencedColumns(target.getReferencedColumns(), source.getReferencedColumns()));
        Map<String, ColumnUsage> usages = columnUsageMap(target);
        for (ColumnUsage usage : source.getColumnUsages()) {
            usages.put(columnUsageIdentity(usage), usage);
        }
        target.setColumnUsages(new ArrayList<ColumnUsage>(usages.values()));
    }

    /** Preserve SQL references even when a projection cannot be represented as lineage. */
    public static <T> void recordProjectionReferences(LineageResult result, List<T> candidates,
                                                      List<String> outputNames,
                                                      Function<T, List<ColumnRef>> resolve,
                                                      Function<T, String> rawName) {
        List<ColumnRef> references = new ArrayList<>(result.getReferencedColumns());
        for (ColumnLineage lineage : result.getColumnLineage()) references.addAll(lineage.getSources());
        for (ColumnUsage usage : result.getColumnUsages()) references.add(usage.getColumn());
        for (T source : candidates) {
            List<ColumnRef> resolved = resolve.apply(source);
            if (resolved == null || resolved.isEmpty()) {
                references.add(new ColumnRef(null, rawName.apply(source)));
            } else {
                references.addAll(resolved);
            }
        }
        result.setReferencedColumns(mergeReferencedColumns(Collections.emptyList(), references));
        List<ColumnRef> outputs = new ArrayList<>();
        if (outputNames.isEmpty()) {
            for (ColumnLineage lineage : result.getColumnLineage()) outputs.add(lineage.getTarget());
        } else {
            // Projection aliases are not necessarily physical target column names
            // (INSERT INTO t(a) SELECT source AS b). Only lineage establishes that mapping.
            for (String name : outputNames) outputs.add(new ColumnRef(null, name));
        }
        result.setOutputColumns(outputs);
    }

    private static List<ColumnRef> mergeReferencedColumns(List<ColumnRef> first, List<ColumnRef> second) {
        Map<String, ColumnRef> columns = new LinkedHashMap<>();
        for (List<ColumnRef> group : java.util.Arrays.asList(first, second)) for (ColumnRef column : group) {
            TableRef table = column.getTable();
            String key = table == null ? "null;" : exactPart(table.getCatalog()) + exactPart(table.getSchema()) + exactPart(table.getName());
            columns.putIfAbsent(key + exactPart(column.getName()), column);
        }
        return new ArrayList<>(columns.values());
    }

    private static String exactPart(String value) {
        return value == null ? "-1:" : value.length() + ":" + value;
    }

    public static String columnUsageKey(ColumnUsage usage) {
        return usage.getType().name() + ":" + columnKey(usage.getColumn());
    }

    public static String columnKey(ColumnRef ref) {
        TableRef table = ref.getTable();
        String tableKey = table == null ? ""
                : (table.getCatalog() == null ? "" : table.getCatalog()) + "."
                + (table.getSchema() == null ? "" : table.getSchema()) + "."
                + table.getName();
        return (tableKey + "." + ref.getName()).toLowerCase(Locale.ROOT);
    }

    private static String columnUsageIdentity(ColumnUsage usage) {
        return usage.getType().name() + ":" + columnIdentity(usage.getColumn());
    }

    private static String columnIdentity(ColumnRef ref) {
        TableRef table = ref.getTable();
        String tableIdentity = table == null ? "" : identifierIdentity(table.getCatalog())
                + identifierIdentity(table.getSchema()) + identifierIdentity(table.getName());
        return tableIdentity + identifierIdentity(ref.getName());
    }

    private static String identifierIdentity(String identifier) {
        if (identifier == null) {
            return "-1:";
        }
        String normalized = identifier.toLowerCase(Locale.ROOT);
        // Length prefixes keep quoted dots within their original identifier component.
        return normalized.length() + ":" + normalized;
    }

    public static TableRef tableRefFromParts(List<String> parts) {
        if (parts.size() >= 3) {
            return new TableRef(parts.get(parts.size() - 3), parts.get(parts.size() - 2), parts.get(parts.size() - 1));
        }
        if (parts.size() == 2) {
            return new TableRef(null, parts.get(0), parts.get(1));
        }
        return new TableRef(null, null, parts.get(0));
    }

    private static Map<String, ColumnUsage> columnUsageMap(LineageResult result) {
        Map<String, ColumnUsage> usages = new LinkedHashMap<String, ColumnUsage>();
        for (ColumnUsage usage : result.getColumnUsages()) {
            usages.put(columnUsageIdentity(usage), usage);
        }
        return usages;
    }
}
