package com.tencent.supersonic.chat.server.service.impl;

import com.tencent.supersonic.chat.server.persistence.dataobject.ChatNodeDO;
import com.tencent.supersonic.chat.server.persistence.dataobject.ChatTreeDO;
import com.tencent.supersonic.chat.server.persistence.repository.ChatSessionTreeRepository;
import com.tencent.supersonic.chat.server.pojo.session.ChatNodeTypes;
import com.tencent.supersonic.chat.server.pojo.session.SessionNodePayloads;
import com.tencent.supersonic.chat.server.service.ChatSessionTreeService;
import com.tencent.supersonic.common.util.JsonUtil;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 会话树服务实现（issue #75）。
 *
 * <p>
 * 只追加，不改写：appendNode/appendBranchNode 只做 INSERT；切候选/改 SQL/重试等变化都是 「追加新节点 + 移动 leaf」。同父多子即分支。活跃链 =
 * leaf → session 根回溯。 并发：JVM 内按 chatId 串行（每会话单写者）+ s2_chat_tree 行 FOR UPDATE 分配 seq，
 * UNIQUE(chat_id, seq) 兜底。
 * </p>
 */
@Service("ChatSessionTreeService")
@Slf4j
public class ChatSessionTreeServiceImpl implements ChatSessionTreeService {

    /** 活跃链扫描上限（防御脏数据成环） */
    private static final int CHAIN_MAX_DEPTH = 100000;

    private static final int CHAIN_CYCLE_GUARD = 100000;

    @Autowired
    private ChatSessionTreeRepository chatSessionTreeRepository;

    /** 每会话单写者：chatId → 写锁 */
    private final ConcurrentHashMap<Long, Object> chatLocks = new ConcurrentHashMap<>();

    private Object lockOf(Long chatId) {
        return chatLocks.computeIfAbsent(chatId, k -> new Object());
    }

    @Override
    @Transactional
    public void ensureSession(Long chatId, Long agentId, String title, String createdBy) {
        if (chatSessionTreeRepository.getTree(chatId) != null) {
            return;
        }
        synchronized (lockOf(chatId)) {
            if (chatSessionTreeRepository.getTree(chatId) != null) {
                return;
            }
            ChatNodeDO sessionNode = new ChatNodeDO();
            sessionNode.setId(newNodeId());
            sessionNode.setChatId(chatId);
            sessionNode.setSeq(1L);
            sessionNode.setType(ChatNodeTypes.SESSION);
            sessionNode.setPayload(JsonUtil
                    .toString(SessionNodePayloads.session(chatId, agentId, title, createdBy)));
            sessionNode.setCreatedAt(new Date());
            sessionNode.setCreatedBy(createdBy);
            chatSessionTreeRepository.insertNode(sessionNode);

            ChatTreeDO tree = new ChatTreeDO();
            tree.setChatId(chatId);
            tree.setAgentId(agentId);
            tree.setLeafId(sessionNode.getId());
            tree.setNodeCount(1L);
            tree.setUpdatedAt(new Date());
            chatSessionTreeRepository.insertTree(tree);
        }
    }

    @Override
    @Transactional
    public ChatNodeDO appendNode(Long chatId, String runId, String parentId, String type,
            Map<String, Object> payload, String createdBy) {
        ChatNodeDO node = doAppend(chatId, runId, parentId, type, payload, createdBy, true);
        log.debug("session tree append node, chatId:{}, runId:{}, seq:{}, type:{}", chatId, runId,
                node.getSeq(), type);
        return node;
    }

    @Override
    @Transactional
    public ChatNodeDO appendBranchNode(Long chatId, String runId, String parentId, String type,
            Map<String, Object> payload, String createdBy) {
        return doAppend(chatId, runId, parentId, type, payload, createdBy, false);
    }

    private ChatNodeDO doAppend(Long chatId, String runId, String parentId, String type,
            Map<String, Object> payload, String createdBy, boolean moveLeaf) {
        synchronized (lockOf(chatId)) {
            ChatTreeDO tree = chatSessionTreeRepository.getTreeForUpdate(chatId);
            if (tree == null) {
                throw new IllegalStateException(
                        String.format("会话树不存在，chatId:%s，请先 ensureSession", chatId));
            }
            String effectiveParent = StringUtils.isNotBlank(parentId) ? parentId : tree.getLeafId();
            ChatNodeDO node = new ChatNodeDO();
            node.setId(newNodeId());
            node.setChatId(chatId);
            node.setRunId(runId);
            node.setParentId(effectiveParent);
            node.setSeq(tree.getNodeCount() + 1);
            node.setType(type);
            node.setPayload(JsonUtil.toString(payload));
            node.setCreatedAt(new Date());
            node.setCreatedBy(createdBy);
            chatSessionTreeRepository.insertNode(node);

            tree.setNodeCount(tree.getNodeCount() + 1);
            if (moveLeaf) {
                tree.setLeafId(node.getId());
            }
            tree.setUpdatedAt(new Date());
            chatSessionTreeRepository.updateTree(tree);
            return node;
        }
    }

    @Override
    @Transactional
    public void moveLeaf(Long chatId, String nodeId) {
        synchronized (lockOf(chatId)) {
            ChatNodeDO node = chatSessionTreeRepository.getNode(nodeId);
            if (node == null || !chatId.equals(node.getChatId())) {
                throw new IllegalArgumentException(
                        String.format("节点不存在或不属于该会话，chatId:%s, nodeId:%s", chatId, nodeId));
            }
            ChatTreeDO tree = chatSessionTreeRepository.getTreeForUpdate(chatId);
            if (tree == null) {
                throw new IllegalStateException(String.format("会话树不存在，chatId:%s", chatId));
            }
            tree.setLeafId(nodeId);
            tree.setUpdatedAt(new Date());
            chatSessionTreeRepository.updateTree(tree);
        }
    }

    @Override
    public ChatTreeDO getTree(Long chatId) {
        return chatSessionTreeRepository.getTree(chatId);
    }

    @Override
    public ChatNodeDO getNode(String nodeId) {
        return chatSessionTreeRepository.getNode(nodeId);
    }

    @Override
    public List<ChatNodeDO> getChildren(String parentId) {
        return chatSessionTreeRepository.getChildren(parentId);
    }

    @Override
    public List<ChatNodeDO> getActiveChain(Long chatId) {
        ChatTreeDO tree = chatSessionTreeRepository.getTree(chatId);
        if (tree == null || StringUtils.isBlank(tree.getLeafId())) {
            return Collections.emptyList();
        }
        List<ChatNodeDO> chain = new ArrayList<>();
        Set<String> visited = new HashSet<>();
        String cursor = tree.getLeafId();
        while (cursor != null && visited.size() < CHAIN_CYCLE_GUARD) {
            if (!visited.add(cursor)) {
                log.warn("session tree chain cycle detected, chatId:{}, nodeId:{}", chatId, cursor);
                break;
            }
            ChatNodeDO node = chatSessionTreeRepository.getNode(cursor);
            if (node == null) {
                break;
            }
            chain.add(node);
            cursor = node.getParentId();
        }
        return chain;
    }

    @Override
    public List<ChatNodeDO> getActiveChainForward(Long chatId) {
        List<ChatNodeDO> chain = getActiveChain(chatId);
        Collections.reverse(chain);
        return chain;
    }

    @Override
    public List<Map<String, Object>> buildLlmContext(Long chatId) {
        List<Map<String, Object>> context = new ArrayList<>();
        for (ChatNodeDO node : getActiveChainForward(chatId)) {
            if (!ChatNodeTypes.MESSAGE.equals(node.getType())) {
                continue;
            }
            try {
                Map<String, Object> payload = JsonUtil.toObject(node.getPayload(), Map.class);
                if (payload != null) {
                    context.add(payload);
                }
            } catch (Exception e) {
                log.warn("session tree llm context payload parse failed, nodeId:{}", node.getId());
            }
        }
        return context;
    }

    @Override
    public Map<String, Object> getTreeSummary(Long chatId) {
        ChatTreeDO tree = chatSessionTreeRepository.getTree(chatId);
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("chatId", chatId);
        if (tree == null) {
            summary.put("exists", false);
            return summary;
        }
        summary.put("exists", true);
        summary.put("agentId", tree.getAgentId());
        summary.put("leafId", tree.getLeafId());
        summary.put("nodeCount", tree.getNodeCount());
        summary.put("updatedAt",
                tree.getUpdatedAt() == null ? null : tree.getUpdatedAt().getTime());

        List<ChatNodeDO> nodes = chatSessionTreeRepository.getNodesByChatId(chatId);
        Map<String, ChatNodeDO> nodeById = new HashMap<>();
        Map<String, List<ChatNodeDO>> childrenByParent = new HashMap<>();
        for (ChatNodeDO node : nodes) {
            nodeById.put(node.getId(), node);
            childrenByParent.computeIfAbsent(node.getParentId(), k -> new ArrayList<>()).add(node);
        }

        List<Map<String, Object>> nodeSummaries = new ArrayList<>();
        for (ChatNodeDO node : nodes) {
            nodeSummaries.add(nodeSummary(node));
        }
        summary.put("nodes", nodeSummaries);

        // fork 点：同父 ≥2 子即分支
        List<Map<String, Object>> forkPoints = new ArrayList<>();
        for (Map.Entry<String, List<ChatNodeDO>> entry : childrenByParent.entrySet()) {
            if (entry.getValue().size() < 2) {
                continue;
            }
            Map<String, Object> fork = new LinkedHashMap<>();
            fork.put("parentId", entry.getKey());
            ChatNodeDO parent = nodeById.get(entry.getKey());
            fork.put("parentType", parent == null ? null : parent.getType());
            List<Map<String, Object>> branches = new ArrayList<>();
            for (ChatNodeDO child : entry.getValue()) {
                branches.add(nodeSummary(child));
            }
            fork.put("branches", branches);
            forkPoints.add(fork);
        }
        summary.put("forkPoints", forkPoints);
        return summary;
    }

    @Override
    public List<ChatNodeDO> findLatestRunSegment(Long chatId, Long queryId) {
        List<ChatNodeDO> chain = getActiveChainForward(chatId);
        int latestStart = -1;
        for (int i = 0; i < chain.size() && i < CHAIN_MAX_DEPTH; i++) {
            ChatNodeDO node = chain.get(i);
            if (!ChatNodeTypes.CUSTOM.equals(node.getType())) {
                continue;
            }
            Map<String, Object> payload = parsePayload(node);
            if (payload == null || !ChatNodeTypes.CUSTOM_RUN
                    .equals(String.valueOf(payload.get(ChatNodeTypes.KEY_CUSTOM_TYPE)))) {
                continue;
            }
            if (!ChatNodeTypes.RUN_STARTED.equals(String.valueOf(payload.get("phase")))) {
                continue;
            }
            Object nodeQueryId = payload.get(ChatNodeTypes.KEY_QUERY_ID);
            if (queryId == null ? nodeQueryId == null : queryId.equals(toLong(nodeQueryId))) {
                latestStart = i;
            }
        }
        if (latestStart < 0) {
            return Collections.emptyList();
        }
        // 收集 run:started → 最近一次 run 终态（finished/error）
        List<ChatNodeDO> segment = new ArrayList<>();
        for (int i = latestStart; i < chain.size() && i < CHAIN_MAX_DEPTH; i++) {
            ChatNodeDO node = chain.get(i);
            segment.add(node);
            if (i > latestStart && isRunTerminal(node)) {
                break;
            }
        }
        return segment;
    }

    @Override
    public boolean hasTree(Long chatId) {
        return chatSessionTreeRepository.getTree(chatId) != null;
    }

    private boolean isRunTerminal(ChatNodeDO node) {
        if (!ChatNodeTypes.CUSTOM.equals(node.getType())) {
            return false;
        }
        Map<String, Object> payload = parsePayload(node);
        if (payload == null || !ChatNodeTypes.CUSTOM_RUN
                .equals(String.valueOf(payload.get(ChatNodeTypes.KEY_CUSTOM_TYPE)))) {
            return false;
        }
        String phase = String.valueOf(payload.get("phase"));
        return ChatNodeTypes.RUN_FINISHED.equals(phase) || ChatNodeTypes.RUN_ERROR.equals(phase);
    }

    private Map<String, Object> nodeSummary(ChatNodeDO node) {
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("nodeId", node.getId());
        summary.put("seq", node.getSeq());
        summary.put("type", node.getType());
        summary.put("runId", node.getRunId());
        summary.put("parentId", node.getParentId());
        summary.put("createdAt",
                node.getCreatedAt() == null ? null : node.getCreatedAt().getTime());
        Map<String, Object> payload = parsePayload(node);
        if (payload != null) {
            Object phase = payload.get("phase");
            if (phase != null) {
                summary.put("phase", phase);
            }
            Object action = payload.get("action");
            if (action != null) {
                summary.put("action", action);
            }
            if (ChatNodeTypes.CUSTOM_CANDIDATE
                    .equals(String.valueOf(payload.get(ChatNodeTypes.KEY_CUSTOM_TYPE)))) {
                summary.put("candidateId", payload.get("candidateId"));
                summary.put("dataSetName", payload.get("dataSetName"));
                summary.put("queryMode", payload.get("queryMode"));
                summary.put("score", payload.get("score"));
            }
            if (ChatNodeTypes.ROLE_USER.equals(payload.get("role"))) {
                summary.put("queryText", firstUserBlockText(payload));
            }
            Object queryId = payload.get(ChatNodeTypes.KEY_QUERY_ID);
            if (queryId != null) {
                summary.put(ChatNodeTypes.KEY_QUERY_ID, queryId);
            }
            Object error = payload.get(ChatNodeTypes.KEY_ERROR);
            if (error instanceof Map) {
                summary.put(ChatNodeTypes.KEY_ERROR, error);
            }
        }
        return summary;
    }

    private String firstUserBlockText(Map<String, Object> payload) {
        Object blocks = payload.get("blocks");
        if (blocks instanceof List && !((List<?>) blocks).isEmpty()) {
            Object first = ((List<?>) blocks).get(0);
            if (first instanceof Map) {
                Object text = ((Map<?, ?>) first).get("text");
                return text == null ? null : String.valueOf(text);
            }
        }
        return null;
    }

    private Map<String, Object> parsePayload(ChatNodeDO node) {
        try {
            return JsonUtil.toObject(node.getPayload(), Map.class);
        } catch (Exception e) {
            return null;
        }
    }

    private Long toLong(Object value) {
        if (value instanceof Number) {
            return ((Number) value).longValue();
        }
        try {
            return Long.parseLong(String.valueOf(value));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private String newNodeId() {
        return UUID.randomUUID().toString().replace("-", "");
    }
}
