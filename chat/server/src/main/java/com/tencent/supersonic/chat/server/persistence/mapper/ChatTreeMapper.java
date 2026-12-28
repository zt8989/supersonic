package com.tencent.supersonic.chat.server.persistence.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.tencent.supersonic.chat.server.persistence.dataobject.ChatTreeDO;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface ChatTreeMapper extends BaseMapper<ChatTreeDO> {

    /**
     * 取会话树元数据并加行锁（FOR UPDATE）：每会话单写者语义下分配 seq = node_count + 1， 写节点后更新
     * leaf_id/node_count。H2/PostgreSQL/MySQL 均支持该语法。
     */
    @Select("select * from s2_chat_tree where chat_id = #{chatId} for update")
    ChatTreeDO selectByChatIdForUpdate(@Param("chatId") Long chatId);
}
