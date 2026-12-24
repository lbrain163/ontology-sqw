package com.ontology.platform.client;

import com.ontology.platform.config.AppProperties;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class TikaClientTest {
    @Test
    void plainTextWithoutCharsetPreservesChineseKnowledge() {
        AppProperties properties = mock(AppProperties.class);
        when(properties.getTikaUrl()).thenReturn("http://tika:9998");
        TikaClient client = new TikaClient(properties);
        RestTemplate rest = (RestTemplate) ReflectionTestUtils.getField(client, "restTemplate");
        MockRestServiceServer server = MockRestServiceServer.bindTo(rest).build();
        String text = "储能柜过温告警关联工单 WO2290，待处理。";
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        server.expect(requestTo("http://tika:9998/tika")).andRespond(withSuccess(bytes, MediaType.TEXT_PLAIN));
        assertEquals(text, client.parse(bytes, "储能柜.txt"));
        server.verify();
    }
}
