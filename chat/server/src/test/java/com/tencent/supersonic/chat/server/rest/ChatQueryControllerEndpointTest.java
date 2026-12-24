package com.tencent.supersonic.chat.server.rest;

import org.junit.jupiter.api.Test;
import org.springframework.web.bind.annotation.PostMapping;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 旧自定义 SSE 端点退役验证：/api/chat/query/parse/stream 不再存在；新 AG-UI 流端点 /stream 存在。
 */
class ChatQueryControllerEndpointTest {

    private List<String> postMappings() {
        List<String> paths = new ArrayList<>();
        for (Method method : ChatQueryController.class.getDeclaredMethods()) {
            PostMapping mapping = method.getAnnotation(PostMapping.class);
            if (mapping != null) {
                paths.addAll(Arrays.asList(mapping.value()));
                paths.addAll(Arrays.asList(mapping.path()));
            }
        }
        return paths;
    }

    @Test
    void oldParseStreamEndpointRemoved() {
        assertFalse(postMappings().contains("parse/stream"),
                "已退役的自定义 SSE 端点 /parse/stream 不应再映射");
    }

    @Test
    void newAgUiStreamEndpointPresent() {
        assertTrue(postMappings().contains("stream"),
                "AG-UI 全链路流式端点 /stream 应存在");
    }
}
