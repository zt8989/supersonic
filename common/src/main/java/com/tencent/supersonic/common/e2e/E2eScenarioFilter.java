package com.tencent.supersonic.common.e2e;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * 把 e2e 场景请求头（{@link E2eScenarioContext#HEADER}）读入线程上下文，请求结束兜底清理。 无该头时零开销直通；live/record/replay
 * 三种模式都安装（record 同样需要场景 key 归档金样）。
 */
@Slf4j
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class E2eScenarioFilter extends OncePerRequestFilter {

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {
        String scenario = StringUtils.trimToNull(request.getHeader(E2eScenarioContext.HEADER));
        if (scenario != null) {
            log.debug("e2e scenario header captured: {}", scenario);
        }
        E2eScenarioContext.set(scenario);
        try {
            filterChain.doFilter(request, response);
        } finally {
            E2eScenarioContext.clear();
        }
    }
}
