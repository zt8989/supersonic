package com.tencent.supersonic.common.e2e;

import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.io.IOException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** X-E2E-Scenario 请求头 → 上下文透传 + 请求结束兜底清理 */
class E2eScenarioFilterTest {

    private final E2eScenarioFilter filter = new E2eScenarioFilter();

    @AfterEach
    void cleanUp() {
        E2eScenarioContext.clear();
    }

    @Test
    void propagatesHeaderIntoChainContextAndCleansUpAfterwards()
            throws IOException, jakarta.servlet.ServletException {
        MockHttpServletRequest request =
                new MockHttpServletRequest("POST", "/api/chat/query/parse");
        request.addHeader(E2eScenarioContext.HEADER, "  ut-case-02  ");
        String[] seen = new String[1];
        MockFilterChain chain = new MockFilterChain() {
            @Override
            public void doFilter(ServletRequest req, ServletResponse res)
                    throws IOException, jakarta.servlet.ServletException {
                seen[0] = E2eScenarioContext.get();
            }
        };

        filter.doFilter(request, new MockHttpServletResponse(), chain);

        assertEquals("ut-case-02", seen[0]);
        assertNull(E2eScenarioContext.get(), "请求结束后场景上下文必须清理");
    }

    @Test
    void noHeaderLeavesContextEmpty() throws IOException, jakarta.servlet.ServletException {
        MockHttpServletRequest request =
                new MockHttpServletRequest("POST", "/api/chat/query/parse");
        String[] seen = new String[] {"sentinel"};
        MockFilterChain chain = new MockFilterChain() {
            @Override
            public void doFilter(ServletRequest req, ServletResponse res)
                    throws IOException, jakarta.servlet.ServletException {
                seen[0] = E2eScenarioContext.get();
            }
        };

        filter.doFilter(request, new MockHttpServletResponse(), chain);

        assertNull(seen[0]);
        assertNull(E2eScenarioContext.get());
    }
}
