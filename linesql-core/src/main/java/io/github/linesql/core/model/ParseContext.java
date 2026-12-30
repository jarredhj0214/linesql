package io.github.linesql.core.model;

import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

public class ParseContext {
    private String defaultCatalog;
    private String defaultSchema;
    private final Map<String, Set<String>> tableColumns = new LinkedHashMap<>();
    private Map<String, LineageResult> temporaryRelations = new LinkedHashMap<String, LineageResult>();
    private final Map<SqlDialect, Map<String, LineageResult>> sessionTemporaryRelations =
            new EnumMap<>(SqlDialect.class);
    private final Map<SqlDialect, Map<String, PreparedSql>> preparedStatements =
            new EnumMap<>(SqlDialect.class);
    private final Map<SqlDialect, Map<String, String>> sessionStringVariables = new EnumMap<>(SqlDialect.class);

    private final Map<SqlDialect, Map<String, String>> catalogDefaultSchemas = new EnumMap<>(SqlDialect.class);

    private final Map<String, TableRef> mySqlOpenHandlers = new LinkedHashMap<>();

    /** MySQL handler bindings for this session. A null value marks a handler closed in the script. */
    public Map<String, TableRef> getMySqlOpenHandlers() {
        return mySqlOpenHandlers;
    }

    public String getDefaultCatalog() {
        return defaultCatalog;
    }

    public void setDefaultCatalog(String defaultCatalog) {
        this.defaultCatalog = defaultCatalog;
    }

    public String getDefaultSchema() {
        return defaultSchema;
    }

    public void setDefaultSchema(String defaultSchema) {
        this.defaultSchema = defaultSchema;
    }

    /**
     * Complete column names keyed by lowercase table name, including the catalog and
     * schema when set or present in the SQL. Omit tables whose schema is unknown.
     */
    public Map<String, Set<String>> getTableColumns() {
        return tableColumns;
    }

    public Map<String, LineageResult> getTemporaryRelations() {
        return temporaryRelations;
    }

    public void setTemporaryRelations(Map<String, LineageResult> temporaryRelations) {
        this.temporaryRelations = temporaryRelations;
        sessionTemporaryRelations.clear();
    }

    /** Temporary definitions isolated from persistent metadata supplied by the caller. */
    public Map<String, LineageResult> getSessionTemporaryRelations(SqlDialect dialect) {
        return sessionTemporaryRelations.computeIfAbsent(dialect, ignored -> new LinkedHashMap<>());
    }

    public Map<String, PreparedSql> getPreparedStatements(SqlDialect dialect) {
        return preparedStatements.computeIfAbsent(dialect, ignored -> new LinkedHashMap<>());
    }

    /** Session string values tracked by the dialect parser. A null value represents an unresolved value. */
    public Map<String, String> getSessionStringVariables(SqlDialect dialect) {
        return sessionStringVariables.computeIfAbsent(dialect, ignored -> new LinkedHashMap<>());
    }
    /** Catalog defaults declared in the current SQL session. A null value represents an unspecified default. */
    public Map<String, String> getCatalogDefaultSchemas(SqlDialect dialect) {
        return catalogDefaultSchemas.computeIfAbsent(dialect, ignored -> new LinkedHashMap<>());
    }

}
