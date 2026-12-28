package com.tencent.supersonic.chat.server.persistence.repository.impl;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.tencent.supersonic.chat.server.persistence.dataobject.ChatNodeDO;
import com.tencent.supersonic.chat.server.persistence.dataobject.ChatTreeDO;
import com.tencent.supersonic.chat.server.persistence.mapper.ChatNodeMapper;
import com.tencent.supersonic.chat.server.persistence.mapper.ChatTreeMapper;
import com.tencent.supersonic.chat.server.persistence.repository.ChatSessionTreeRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public class ChatSessionTreeRepositoryImpl implements ChatSessionTreeRepository {

    @Autowired
    private ChatNodeMapper chatNodeMapper;

    @Autowired
    private ChatTreeMapper chatTreeMapper;

    @Override
    public void insertNode(ChatNodeDO node) {
        chatNodeMapper.insert(node);
    }

    @Override
    public void insertTree(ChatTreeDO tree) {
        chatTreeMapper.insert(tree);
    }

    @Override
    public void updateTree(ChatTreeDO tree) {
        chatTreeMapper.updateById(tree);
    }

    @Override
    public ChatTreeDO getTreeForUpdate(Long chatId) {
        return chatTreeMapper.selectByChatIdForUpdate(chatId);
    }

    @Override
    public ChatTreeDO getTree(Long chatId) {
        return chatTreeMapper.selectById(chatId);
    }

    @Override
    public ChatNodeDO getNode(String nodeId) {
        return chatNodeMapper.selectById(nodeId);
    }

    @Override
    public List<ChatNodeDO> getChildren(String parentId) {
        return chatNodeMapper.selectList(
                new QueryWrapper<ChatNodeDO>().eq("parent_id", parentId).orderByAsc("seq"));
    }

    @Override
    public List<ChatNodeDO> getNodesByChatId(Long chatId) {
        return chatNodeMapper.selectByChatId(chatId);
    }
}
