package com.ontology.platform.service.automodel;

import com.ontology.platform.common.BusinessException;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class SnapshotValidationTest {
    private final String full = """
        {"objects":[{"code":"Site","name":"点位","term":"","source":"","description":"","parent":"物理对象",
          "status":"已发布","attributes":[]}],"relations":[],"rules":[],"terms":[],"dtypes":[],"enums":[]}
        """;

    @Test
    void acceptsCompleteSnapshotOnly() {
        assertThat(SnapshotValidator.read(full)).containsKeys("objects","rules","relations","terms","dtypes","enums");
        reject("{}");
        reject(full.replace("点位","a".repeat(129)));
        reject(full.replace("物理对象","a".repeat(129)));
        reject(full + " {}");
        reject(full.replace("\"rules\":[],",""));
        reject(full.replace("\"rules\":[]","\"rules\":[null]"));
        reject(full.replace("\"terms\":[]","\"terms\":[{}]"));
        reject(full.replace("\"attributes\":[]","\"attributes\":[{\"name\":\"点位编码\"}]"));
        reject(full.replace("\"enums\":[]","\"enums\":[{\"name\":\"状态\",\"description\":\"\",\"items\":[1]}]"));
        reject(full.replace("\"objects\":","\"objects\":[],\"objects\":"));
        reject(full.replace("\"relations\":[]","\"relations\":[{\"subjectType\":\"Missing\"}]"));
        reject("{\"objects\":[],\"relations\":[],\"rules\":[],\"terms\":[],\"dtypes\":[],\"enums\":[]}");
    }

    private void reject(String json) {
        assertThatThrownBy(() -> SnapshotValidator.read(json)).isInstanceOf(BusinessException.class);
    }
}
