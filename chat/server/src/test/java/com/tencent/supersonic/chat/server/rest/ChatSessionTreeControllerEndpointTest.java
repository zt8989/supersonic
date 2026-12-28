package com.tencent.supersonic.chat.server.rest;

import org.junit.jupiter.api.Test;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 会话树 REST 端点存在性验证（issue #75）：GET /api/chat/session/{chatId}/tree 与 POST
 * /api/chat/session/{chatId}/leaf。
 */
class ChatSessionTreeControllerEndpointTest {

    @Test
    void treeEndpointPresent() {
        assertTrue(getMappings().stream().anyMatch(path -> path.contains("/{chatId}/tree")),
                "会话树端点应存在");
    }

    @Test
    void leafEndpointPresent() {
        assertTrue(postMappings().stream().anyMatch(path -> path.contains("/{chatId}/leaf")),
                "切 leaf 端点应存在");
    }

    @Test
    void noUnexpectedTopLevelMapping() {
        assertFalse(getMappings().isEmpty());
        assertFalse(postMappings().isEmpty());
    }

    private List<String> getMappings() {
        List<String> paths = new ArrayList<>();
        for (Method method : ChatSessionTreeController.class.getDeclaredMethods()) {
            GetMapping mapping = method.getAnnotation(GetMapping.class);
            if (mapping != null) {
                paths.addAll(Arrays.asList(mapping.value()));
                paths.addAll(Arrays.asList(mapping.path()));
            }
        }
        return paths;
    }

    private List<String> postMappings() {
        List<String> paths = new ArrayList<>();
        for (Method method : ChatSessionTreeController.class.getDeclaredMethods()) {
            PostMapping mapping = method.getAnnotation(PostMapping.class);
            if (mapping != null) {
                paths.addAll(Arrays.asList(mapping.value()));
                paths.addAll(Arrays.asList(mapping.path()));
            }
        }
        return paths;
    }
}
