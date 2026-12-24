package com.ontology.platform.automodel;

import com.ontology.platform.common.BusinessException;
import com.ontology.platform.config.PublicSandbox;
import com.ontology.platform.service.automodel.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ModelSourceTest {
    @Test void rejectsAbsentContextUntrustedTenantAndStaleRole() {
        var request = new MockHttpServletRequest();
        var db = mock(JdbcTemplate.class);
        var client = new ScopedClient("http://127.0.0.1:18891","local",false);
        var access = new ModelAccess(request, new PublicSandbox(false), db, true,client);
        assertFalse(access.enabled());
        request.setAttribute("userId", "1");
        request.setAttribute("roleCode", "system");
        request.setAttribute("tenantId", "foreign");
        assertThrows(BusinessException.class, access::require);
        request.setAttribute("tenantId", "default");
        assertThrows(BusinessException.class, access::require);
        when(db.queryForObject(anyString(),eq(Integer.class),eq("1"))).thenReturn(1);
        assertDoesNotThrow(access::require);
        assertThrows(BusinessException.class, new ModelAccess(request, new PublicSandbox(true), db,true,client)::require);
        assertThrows(BusinessException.class, new ModelAccess(request, new PublicSandbox(false), db,false,client)::require);
        request.setAttribute("roleCode","biz_user");
        assertFalse(access.enabled());
    }

    @Test void acceptsOnlyPinnedLocalMysql() {
        assertEquals("local_db", ModelSourceService.database("jdbc:mysql://127.0.0.1:24306/local_db?useSSL=false"));
        for (String url : List.of("jdbc:mysql://remote/local_db", "jdbc:mysql://localhost:99999/x",
                "jdbc:mysql://localhost@remote/db", "jdbc:postgresql://localhost/db",
                "jdbc:mysql://localhost/a/b", "jdbc:mysql://127.0.0.1/mysql")) {
            assertThrows(BusinessException.class, () -> ModelSourceService.database(url));
        }
    }
}
