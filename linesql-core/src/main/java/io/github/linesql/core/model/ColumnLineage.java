package io.github.linesql.core.model;

import java.beans.Transient;
import java.util.ArrayList;
import java.util.List;

public class ColumnLineage {
    private ColumnRef target;
    private List<ColumnRef> sources = new ArrayList<ColumnRef>();
    private String expression;
    private ColumnSourceStatus sourceStatus;

    public ColumnRef getTarget() {
        return target;
    }

    public void setTarget(ColumnRef target) {
        this.target = target;
    }

    public List<ColumnRef> getSources() {
        return sources;
    }

    public void setSources(List<ColumnRef> sources) {
        this.sources = sources;
    }

    /** Returns UNKNOWN for lineage produced without a source classification. */
    @Transient
    public ColumnSourceStatus getSourceStatus() {
        return sourceStatus == null ? ColumnSources.status(sources) : sourceStatus;
    }

    public void setSourceStatus(ColumnSourceStatus sourceStatus) {
        this.sourceStatus = sourceStatus;
    }

    public String getExpression() {
        return expression;
    }

    public void setExpression(String expression) {
        this.expression = expression;
    }
}
