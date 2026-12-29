package io.github.linesql.core.model;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.Test;

import java.util.Collections;

import static org.junit.Assert.assertEquals;

public class ColumnSourceStatusJsonTest {
    @Test
    public void keepsSourceStatesWhenSerializedAndReadsLegacyResultsAsUnknown() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        ColumnLineage partial = new ColumnLineage();
        partial.setTarget(new ColumnRef(null, "total"));
        partial.setSources(ColumnSources.incomplete(Collections.singletonList(
                new ColumnRef(new TableRef(null, "app", "orders"), "amount"))));
        ColumnLineage missing = new ColumnLineage();
        missing.setTarget(new ColumnRef(null, "missing"));
        missing.setSources(ColumnSources.incomplete(Collections.emptyList()));
        LineageResult original = new LineageResult();
        original.setColumnLineage(Collections.singletonList(partial));
        original.setUnresolvedColumns(Collections.singletonList(missing));

        LineageResult decoded = mapper.readValue(mapper.writeValueAsString(original), LineageResult.class);
        assertEquals(ColumnSourceStatus.PARTIAL, decoded.getColumnLineage().get(0).getSourceStatus());
        assertEquals(ColumnSourceStatus.UNRESOLVED, decoded.getUnresolvedColumns().get(0).getSourceStatus());

        ColumnLineage legacy = mapper.readValue("{\"target\":{\"name\":\"flag\"},\"sources\":[]}", ColumnLineage.class);
        assertEquals(ColumnSourceStatus.UNKNOWN, legacy.getSourceStatus());
    }
}
