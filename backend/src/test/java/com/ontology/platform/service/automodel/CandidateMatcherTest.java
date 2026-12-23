package com.ontology.platform.service.automodel;

import com.ontology.platform.common.JsonUtil;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Map;
import static org.assertj.core.api.Assertions.assertThat;

class CandidateMatcherTest {
    private final CandidateMatcher matcher = new CandidateMatcher();

    @Test
    void comparesAliasesNamesKeysAndTypesLocallyWithoutSelectingAnyTarget() {
        var input = JsonUtil.parseMap("""
          {"objects":[{"candidateId":"obj","table":"machines","name":"机器","code":"Machine","aliases":["终端"]}],
          "attributes":[{"ownerId":"obj","name":"设备编码","attrKey":"machineId","baseType":"Integer"}],"relations":[]}
          """);
        var original = JsonUtil.toJson(input);
        var snapshot = JsonUtil.parseMap("""
          {"objects":[{"code":"Device","name":"设备","parent":"物理对象","term":"设备",
          "attributes":[{"attrKey":"code","name":"设备编码","baseType":"String"}]},
          {"code":"Machine","name":"机器","parent":"Device","attributes":[]},
          {"code":"Other","name":"无关","attributes":[]}],
          "terms":[{"name":"设备","synonyms":"终端、装置","relatedObject":"Device"}]}
          """);
        var enriched = JsonUtil.listOfMaps(matcher.match(input, snapshot).get("objects")).get(0);
        var matches = JsonUtil.listOfMaps(enriched.get("matches"));
        assertThat(matches).extracting(m -> m.get("code")).containsExactlyInAnyOrder("Device", "Machine");
        var device = matches.stream().filter(m -> m.get("code").equals("Device")).findFirst().orElseThrow();
        assertThat(device.get("reasons").toString()).contains("终端", "设备编码");
        assertThat(device.get("differences").toString()).contains("Integer", "String");
        assertThat(enriched).doesNotContainKeys("action", "targetCode");
        assertThat(JsonUtil.toJson(input)).isEqualTo(original);
    }

    @Test
    void revisionIgnoresObjectKeyOrderButIncludesNestedMetadata() {
        assertThat(matcher.revision(Map.of("a", 1, "b", List.of("a"))))
            .isEqualTo(matcher.revision(JsonUtil.parseMap("{\"b\":[\"a\"],\"a\":1}")))
            .isNotEqualTo(matcher.revision(Map.of("a", 1, "b", List.of("b"))));
    }
}
