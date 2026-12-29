package io.github.linesql.core.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.Test;

import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

public class ColumnSourceStatusJsonTest {
    @Test
    public void preservesLegacyDefaultJsonAndRoundTripsSourceStatesWhenExplicitlyEnabled() throws Exception {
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

        JsonNode legacyJson = mapper.valueToTree(original);
        assertFalse(legacyJson.has("unresolvedColumns"));
        assertFalse(legacyJson.path("columnLineage").get(0).has("sourceStatus"));

        ObjectMapper extended = new ObjectMapper()
                .addMixIn(LineageResult.class, SourceStatusResult.class)
                .addMixIn(ColumnLineage.class, SourceStatusColumn.class);
        LineageResult decoded = extended.readValue(extended.writeValueAsString(original), LineageResult.class);
        assertEquals(ColumnSourceStatus.PARTIAL, decoded.getColumnLineage().get(0).getSourceStatus());
        assertEquals(ColumnSourceStatus.UNRESOLVED, decoded.getUnresolvedColumns().get(0).getSourceStatus());

        ColumnLineage legacy = mapper.readValue("{\"target\":{\"name\":\"flag\"},\"sources\":[]}", ColumnLineage.class);
        assertEquals(ColumnSourceStatus.UNKNOWN, legacy.getSourceStatus());
    }

    private abstract static class SourceStatusResult {
        @JsonIgnore(false)
        @JsonProperty("unresolvedColumns")
        abstract List<ColumnLineage> getUnresolvedColumns();
    }

    private abstract static class SourceStatusColumn {
        @JsonIgnore(false)
        @JsonProperty("sourceStatus")
        abstract ColumnSourceStatus getSourceStatus();
    }
}
