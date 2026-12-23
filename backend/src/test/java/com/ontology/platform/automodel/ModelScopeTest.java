package com.ontology.platform.automodel;

import com.ontology.platform.common.BusinessException;
import com.ontology.platform.service.automodel.*;
import java.util.*;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ModelScopeTest {
    private Map<String,Object> table(String name,int count) {
        return Map.of("name",name,"tableId",name,"label",name,"columns",
            IntStream.range(0,count).mapToObj(n->Map.of("name","col"+n,"data_type","int","description","")).toList());
    }

    @Test void changingSelectionChangesActualInputAndCount() {
        var tables = List.of(table("device",19), table("station",35), table("project",8));
        var first = ModelScopeService.select(tables,List.of("device","station"));
        var second = ModelScopeService.select(tables,List.of("device","project"));
        assertEquals(54,ModelScopeService.count(first));
        assertEquals(27,ModelScopeService.count(second));
        assertFalse(ModelScopeService.payload(second).toString().contains("station"));
        assertFalse(ModelScopeService.payload(first).toString().contains("project"));
        for(var bad : List.of(List.of("unknown"),List.of("station","station"), List.<String>of()))
            assertThrows(BusinessException.class,()->ModelScopeService.select(tables,bad));
    }

    @Test void refusesUnselectedEndpointsAndUnknownFields() {
        var chosen=List.of(table("device",2));
        var objects=List.of(Map.of("table","device","candidateId","o1","name","设备","code","Equipment","evidence","device"));
        Map<String,Object> candidates=new HashMap<>();
        candidates.put("objects",objects);
        candidates.put("attributes",List.of(Map.of("ownerId","o1","candidateId","a1","table","device","column","col0")));
        candidates.put("relations",List.of());
        assertThrows(BusinessException.class,()->ModelScopeService.checkReferences(chosen,candidates));
        candidates.put("attributes",List.of(Map.of("ownerId","o1","candidateId","a1","table","device","column","col0",
                "attrKey","col0","name","编号","baseType","Integer","evidence","device.col0")));
        ModelScopeService.checkReferences(chosen,candidates);
        candidates.put("relations",List.of(Map.of("candidateId","r1","table","device","targetTable","station")));
        assertThrows(BusinessException.class,()->ModelScopeService.checkReferences(chosen,candidates));
        candidates.put("relations",List.of());
        candidates.put("attributes",List.of(Map.of("ownerId","o1","candidateId","a1","table","device","column","other")));
        assertThrows(BusinessException.class,()->ModelScopeService.checkReferences(chosen,candidates));
    }
}
