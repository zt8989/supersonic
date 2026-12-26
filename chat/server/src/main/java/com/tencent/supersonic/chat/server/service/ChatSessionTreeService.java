package com.tencent.supersonic.chat.server.service;

import com.tencent.supersonic.chat.server.persistence.dataobject.ChatNodeDO;
import com.tencent.supersonic.chat.server.persistence.dataobject.ChatTreeDO;

import java.util.List;
import java.util.Map;

/**
 * 会话树服务（issue #75）：追加式节点树 + 活跃链回溯 + leaf 移动。 节点永不 UPDATE/DELETE；变化 = 追加新节点 + 移动 leaf。并发：每会话单写者，JVM
 * 内按 chatId 串行 + s2_chat_tree 行 FOR UPDATE 分配 seq = node_count + 1。
 */
public interface ChatSessionTreeService {

    /** 确保会话存在 session 根节点与树元数据行（幂等） */
    void ensureSession(Long chatId, Long agentId, String title, String createdBy);

    /**
     * 追加节点并移动 leaf（叶子推进）。parentId 为空时挂到当前 leaf 下（顺链追加）。
     */
    ChatNodeDO appendNode(Long chatId, String runId, String parentId, String type,
            Map<String, Object> payload, String createdBy);

    /**
     * 追加分支节点但不移动 leaf（如多候选：每个候选一个分支节点，parent = state 节点， 活跃链只在 top1 候选之后继续）。
     */
    ChatNodeDO appendBranchNode(Long chatId, String runId, String parentId, String type,
            Map<String, Object> payload, String createdBy);

    /**
     * 移动活跃叶子到指定节点（切 leaf；第一期仅服务端能力，前端交互后置）。 允许回退任意历史节点重问（决策 4： 新分支，不丢弃后续），默认允许。
     */
    void moveLeaf(Long chatId, String nodeId);

    ChatTreeDO getTree(Long chatId);

    ChatNodeDO getNode(String nodeId);

    List<ChatNodeDO> getChildren(String parentId);

    /** 活跃链：leaf → session 根回溯 */
    List<ChatNodeDO> getActiveChain(Long chatId);

    /** 活跃链（根 → leaf 顺序） */
    List<ChatNodeDO> getActiveChainForward(Long chatId);

    /**
     * LLM 上下文还原（审计/回放用，服务端方法，不暴露 REST）：活跃链 message 节点 payload 序列。
     */
    List<Map<String, Object>> buildLlmContext(Long chatId);

    /** 树摘要（fork 点 + 分支摘要，REST GET /api/chat/session/{chatId}/tree 响应体） */
    Map<String, Object> getTreeSummary(Long chatId);

    /**
     * 活跃链上指定 queryId 的最近一次 run 片段（run:started → 终态，含 a2ui/state 等）， 供历史卡片重建（升级 PR #73
     * 的确定性重建：按开关从树读）。
     */
    List<ChatNodeDO> findLatestRunSegment(Long chatId, Long queryId);

    /** 会话是否已有树节点（旧会话无树节点：前端按现有方式展示，不回填） */
    boolean hasTree(Long chatId);
}
