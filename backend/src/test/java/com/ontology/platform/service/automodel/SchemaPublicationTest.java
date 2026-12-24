package com.ontology.platform.service.automodel;

import com.ontology.platform.client.FusekiClient;
import com.ontology.platform.common.BusinessException;
import com.ontology.platform.service.GraphService;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Map;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class SchemaPublicationTest {
    private final FusekiClient client = mock(FusekiClient.class);
    private final GraphService graph = new GraphService(client, null, null);
    private final Map<String,Object> snapshot = Map.of("objects",List.of(Map.of("code","Meter","name","电表")));

    @Test
    void singleUpdateReplacesBothGraphsAndMissingReadbackFailsClosed() {
        when(client.query(anyString())).thenReturn(List.of());
        assertThatThrownBy(() -> graph.publishSchema("V1.5",snapshot)).isInstanceOf(BusinessException.class);
        verify(client,times(1)).update(assertArg(sql -> assertThat(sql).contains(
            "CLEAR SILENT GRAPH <urn:ontology:schema>", "CLEAR SILENT GRAPH <urn:ontology:schema_vV1.5>",
            "INSERT DATA", "urn:ontology:class:Meter", "电表")));
        verify(client).query(contains("urn:ontology:schema_vV1.5"));
    }

    @Test
    void bootstrapNeverOverwritesExistingSchemaOrArchive() {
        when(client.query(startsWith("SELECT"))).thenReturn(schema("电表"));
        when(client.query(startsWith("ASK"))).thenReturn(List.of(Map.of("boolean","true")));
        graph.initializeSchema("V1",snapshot,snapshot);
        verify(client,never()).update(anyString());
    }

    private List<Map<String,String>> schema(String label) {
        var props = Map.of("http://www.w3.org/1999/02/22-rdf-syntax-ns#type","http://www.w3.org/2002/07/owl#Class",
            "http://www.w3.org/2000/01/rdf-schema#label",label,"urn:ontology:meta#code","Meter",
            "urn:ontology:meta#parent","","urn:ontology:meta#source","","urn:ontology:meta#status","","urn:ontology:meta#description","");
        return props.entrySet().stream().map(e -> Map.of("g",GraphService.SCHEMA_GRAPH,"s","urn:ontology:class:Meter",
            "p",e.getKey(),"o",e.getValue(),"iri",String.valueOf(e.getKey().endsWith("#type")))).toList();
    }

    @Test void staleLiveGraphIsRepairedWithoutRewritingTheArchive() {
        when(client.query(startsWith("SELECT"))).thenReturn(schema("旧名称")).thenReturn(schema("电表"));
        when(client.query(startsWith("ASK"))).thenReturn(List.of(Map.of("boolean","true")));
        graph.initializeSchema("V1",snapshot,snapshot);
        verify(client).update(assertArg(sql -> assertThat(sql).contains("电表").doesNotContain("schema_v")));
    }
}
