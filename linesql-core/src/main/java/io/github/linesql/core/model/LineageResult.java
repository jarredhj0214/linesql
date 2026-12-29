package io.github.linesql.core.model;

import java.beans.Transient;
import java.util.ArrayList;
import java.util.List;

public class LineageResult {
    private String version = "0.1";
    private SqlDialect dialect = SqlDialect.UNKNOWN;
    private double dialectConfidence;
    private String dialectDetectionReason;
    private StatementType statementType = StatementType.UNKNOWN;
    private List<TableRef> inputTables = new ArrayList<TableRef>();
    private List<TableRef> outputTables = new ArrayList<TableRef>();
    private List<ColumnLineage> columnLineage = new ArrayList<ColumnLineage>();
    private List<ColumnLineage> unresolvedColumns = new ArrayList<ColumnLineage>();
    private List<ColumnUsage> columnUsages = new ArrayList<ColumnUsage>();
    private List<ColumnRef> referencedColumns = new ArrayList<ColumnRef>();
    private List<ColumnRef> outputColumns = new ArrayList<ColumnRef>();
    private List<Diagnostic> diagnostics = new ArrayList<Diagnostic>();

    public static LineageResult error(SqlDialect dialect, String code, String message) {
        LineageResult result = new LineageResult();
        result.setDialect(dialect);
        result.getDiagnostics().add(Diagnostic.error(code, message));
        return result;
    }

    /** SQL field references, independent of whether a complete lineage edge is known. */
    public List<ColumnRef> getReferencedColumns() {
        return referencedColumns;
    }

    public void setReferencedColumns(List<ColumnRef> referencedColumns) {
        this.referencedColumns = referencedColumns;
    }

    /** Declared projection names; expressions and wildcards remain explicit if not expanded. */
    public List<ColumnRef> getOutputColumns() {
        return outputColumns;
    }

    public void setOutputColumns(List<ColumnRef> outputColumns) {
        this.outputColumns = outputColumns;
    }

    public String getVersion() {
        return version;
    }

    public void setVersion(String version) {
        this.version = version;
    }

    public SqlDialect getDialect() {
        return dialect;
    }

    public void setDialect(SqlDialect dialect) {
        this.dialect = dialect;
    }

    public double getDialectConfidence() {
        return dialectConfidence;
    }

    public void setDialectConfidence(double dialectConfidence) {
        this.dialectConfidence = dialectConfidence;
    }

    public String getDialectDetectionReason() {
        return dialectDetectionReason;
    }

    public void setDialectDetectionReason(String dialectDetectionReason) {
        this.dialectDetectionReason = dialectDetectionReason;
    }

    public StatementType getStatementType() {
        return statementType;
    }

    public void setStatementType(StatementType statementType) {
        this.statementType = statementType;
    }

    public List<TableRef> getInputTables() {
        return inputTables;
    }

    public void setInputTables(List<TableRef> inputTables) {
        this.inputTables = inputTables;
    }

    public List<TableRef> getOutputTables() {
        return outputTables;
    }

    public void setOutputTables(List<TableRef> outputTables) {
        this.outputTables = outputTables;
    }

    public List<ColumnLineage> getColumnLineage() {
        return columnLineage;
    }

    public void setColumnLineage(List<ColumnLineage> columnLineage) {
        this.columnLineage = columnLineage;
    }

    /** Projection outputs without source edges that are omitted from the legacy columnLineage list. */
    @Transient
    public List<ColumnLineage> getUnresolvedColumns() {
        return unresolvedColumns;
    }

    public void setUnresolvedColumns(List<ColumnLineage> unresolvedColumns) {
        this.unresolvedColumns = unresolvedColumns;
    }

    public List<ColumnUsage> getColumnUsages() {
        return columnUsages;
    }

    public void setColumnUsages(List<ColumnUsage> columnUsages) {
        this.columnUsages = columnUsages;
    }

    public List<Diagnostic> getDiagnostics() {
        return diagnostics;
    }

    public void setDiagnostics(List<Diagnostic> diagnostics) {
        this.diagnostics = diagnostics;
    }
}
