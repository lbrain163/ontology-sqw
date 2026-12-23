package com.ontology.platform.service.automodel;

import com.ontology.platform.common.BusinessException;
import com.ontology.platform.common.JsonUtil;
import org.junit.jupiter.api.Test;
import java.util.Map;
import static org.assertj.core.api.Assertions.*;

class ChangeValidatorTest {
    private final Map<String,Object> base = JsonUtil.parseMap("""
        {"objects":[{"code":"Device","name":"设备","attributes":[
            {"attrKey":"code","name":"设备编码","baseType":"String","sortOrder":4}]},
            {"code":"Site","name":"点位","attributes":[]}],
         "relations":[{"relationKey":"mount","name":"挂载","reverseName":"被挂载","subjectType":"Site","objectType":"Device"}]}
        """);
    private final Map<String,Object> job = JsonUtil.parseMap("""
        {"state":"ready","scope":{"tables":[{"name":"machine","columns":[{"name":"kw"},{"name":"site_no"}]},
        {"name":"station","columns":[{"name":"no"}]}]},
        "candidates":{"objects":[{"candidateId":"o","name":"设备","table":"machine","code":"Machine","evidence":"machine"},
            {"candidateId":"s","name":"站点","table":"station","code":"Station","evidence":"station"}],
        "attributes":[{"candidateId":"a","ownerId":"o","table":"machine","column":"kw","attrKey":"kw","name":"容量","baseType":"Decimal","evidence":"machine.kw"}],
        "relations":[{"candidateId":"r","subjectId":"o","objectId":"s","name":"挂靠","table":"machine","column":"site_no","relationKey":"belongs","cardinality":"N:1","evidence":"station.no",
         "targetTable":"station","targetColumn":"no"}]}}
        """);
    private final String changes = """
        {"objects":[{"candidateId":"o","action":"reuse","targetCode":"Device"}],
        "attributes":[{"candidateId":"a","ownerId":"o","name":"额定容量","attrKey":"ratedCapacity","baseType":"Decimal"}],
        "relations":[]}
        """;
    private final String withRelation = changes.replace("\"Device\"}", "\"Device\"},{\"candidateId\":\"s\",\"action\":\"reuse\",\"targetCode\":\"Site\"}")
        .replace("\"relations\":[]", """
        "relations":[{"candidateId":"r","subjectId":"o","objectId":"s","name":"挂靠","relationKey":"link","cardinality":"N:1","reason":""}]
        """);
    private final ChangeValidator validator = new ChangeValidator();

    @Test
    void onlyAppendsTheSelectedAttributeAndPreservesOriginalDefinition() {
        String before = JsonUtil.toJson(base);
        var plan = validator.validate(job, JsonUtil.parseMap(changes), base);
        assertThat(plan.objects()).isEmpty();
        assertThat(plan.relations()).isEmpty();
        assertThat(plan.attributes()).singleElement().satisfies(a -> assertThat(a)
            .containsEntry("attrKey", "ratedCapacity").containsEntry("sortOrder", 5).containsEntry("owner", "Device"));
        assertThat(JsonUtil.toJson(base)).isEqualTo(before);
    }

    @Test
    void rejectsEmptyUnselectedForgedDuplicatedOrConflictingAttributes() {
        invalid(changes.replaceAll("\"attributes\":\\[.*?]", "\"attributes\":[]"));
        invalid(changes.replace("ratedCapacity", "CODE"));
        invalid(changes.replace("额定容量", "设备编码"));
        invalid(changes.replace("\"a\"", "\"other\""));
        invalid(changes.replace("\"ownerId\":\"o\"", "\"ownerId\":\"s\""));
        invalid(changes.replace("\"Decimal\"", "\"JSON\""));
        invalid(changes.replace("\"Decimal\"", "\"Decimal\",\"requiredFlag\":\"是\""));
        invalid(changes.replace("\"Device\"", "\"missing\""));
        invalid(changes.replace("\"reuse\"", "\"update\""));
        job.put("scope", Map.of("tables", java.util.List.of()));
        invalid(changes);
    }

    @Test
    void checksBothEndpointsAndRequiresRenamingAndConfirmationForReversePair() {
        invalid(withRelation);
        invalid(withRelation.replace("\"objectId\":\"s\"", "\"objectId\":\"o\""));
        invalid(withRelation.replace(",{\"candidateId\":\"s\",\"action\":\"reuse\",\"targetCode\":\"Site\"}", ""));
        String confirmed = withRelation.replace("\"reason\":\"\"", "\"reason\":\"设备负责向点位供能\"");
        invalid(confirmed);
        invalid(confirmed.replace("挂靠", "被挂载"));
        invalid(confirmed.replace("挂靠", "供能").replace("link", "mount"));
        var plan = validator.validate(job, JsonUtil.parseMap(confirmed.replace("挂靠", "供能")), base);
        assertThat(plan.relations()).singleElement().satisfies(r -> assertThat(r)
            .containsEntry("subjectType","Device").containsEntry("objectType","Site"));
    }

    @Test
    void allowsNewObjectOnlyWithDistinctNameAndIdentifier() {
        var create = changes.replace("\"reuse\",\"targetCode\":\"Device\"", "\"create\",\"code\":\"Meter\",\"name\":\"电表\"");
        invalid(create.replace("Meter","device"));
        invalid(create.replace("电表","设备"));
        assertThat(validator.validate(job, JsonUtil.parseMap(create), base).objects()).hasSize(1);
    }

    private void invalid(String json) {
        assertThatThrownBy(() -> validator.validate(job, JsonUtil.parseMap(json), base)).isInstanceOf(BusinessException.class);
    }

    @Test void onlyOneReuseTargetPerCandidateAndNoRepeatedTargets() {
        invalid(withRelation.replace("Site", "Device").replace("挂靠","新联系").replace("\"reason\":\"\"", "\"reason\":\"说明\""));
        invalid(changes.replace("\"Device\"}", "\"Device\"},{\"candidateId\":\"s\",\"action\":\"reuse\",\"targetCode\":\"Device\"}"));
    }
}
