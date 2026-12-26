package com.tencent.supersonic.chat.server.rest;

import com.tencent.supersonic.chat.server.persistence.dataobject.ChatNodeDO;
import com.tencent.supersonic.chat.server.persistence.dataobject.ChatTreeDO;
import com.tencent.supersonic.chat.server.service.ChatSessionTreeService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 会话树 REST（issue #75，第一期仅服务端能力，前端候选时间线/切回交互后置）：
 *
 * <ul>
 * <li>GET /api/chat/session/{chatId}/tree —— fork 点 + 分支摘要</li>
 * <li>POST /api/chat/session/{chatId}/leaf {nodeId} —— 切 leaf（允许回退任意历史节点重问，新分支不丢弃后续，决策 4/5）</li>
 * </ul>
 *
 * <p>
 * 旧接口（/history/get 等）不变，仍走旧表。
 * </p>
 */
@RestController
@RequestMapping("/api/chat/session")
@Slf4j
public class ChatSessionTreeController {

    @Autowired
    private ChatSessionTreeService chatSessionTreeService;

    @GetMapping("/{chatId}/tree")
    public Map<String, Object> getTree(@PathVariable("chatId") Long chatId) {
        return chatSessionTreeService.getTreeSummary(chatId);
    }

    @PostMapping("/{chatId}/leaf")
    public ResponseEntity<Map<String, Object>> switchLeaf(@PathVariable("chatId") Long chatId,
            @RequestBody Map<String, Object> body) {
        Object nodeId = body == null ? null : body.get("nodeId");
        if (nodeId == null || String.valueOf(nodeId).isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("code", 400, "message", "nodeId 必填"));
        }
        try {
            chatSessionTreeService.moveLeaf(chatId, String.valueOf(nodeId));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest()
                    .body(Map.of("code", 400, "message", String.valueOf(e.getMessage())));
        }
        ChatTreeDO tree = chatSessionTreeService.getTree(chatId);
        return ResponseEntity.ok(Map.of("code", 200, "chatId", chatId, "leafId",
                tree == null ? null : tree.getLeafId()));
    }
}
