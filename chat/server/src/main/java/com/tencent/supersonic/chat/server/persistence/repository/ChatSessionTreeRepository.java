package com.tencent.supersonic.chat.server.persistence.repository;

import com.tencent.supersonic.chat.server.persistence.dataobject.ChatNodeDO;
import com.tencent.supersonic.chat.server.persistence.dataobject.ChatTreeDO;

import java.util.List;

/**
 * 会话树持久化仓储（issue #75，表 s2_chat_node / s2_chat_tree）。只追加，不改写节点。
 */
public interface ChatSessionTreeRepository {

    /** 插入节点（id/seq 由上层分配） */
    void insertNode(ChatNodeDO node);

    /** 插入会话树元数据行（新会话首节点时） */
    void insertTree(ChatTreeDO tree);

    /** 更新树元数据（leaf_id / node_count / updated_at） */
    void updateTree(ChatTreeDO tree);

    /** 取树元数据并加行锁（FOR UPDATE） */
    ChatTreeDO getTreeForUpdate(Long chatId);

    ChatTreeDO getTree(Long chatId);

    ChatNodeDO getNode(String nodeId);

    List<ChatNodeDO> getChildren(String parentId);

    List<ChatNodeDO> getNodesByChatId(Long chatId);
}
