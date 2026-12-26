package com.tencent.supersonic.chat.server.persistence.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.tencent.supersonic.chat.server.persistence.dataobject.ChatNodeDO;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

@Mapper
public interface ChatNodeMapper extends BaseMapper<ChatNodeDO> {

    /** 按会话取全部节点，seq 升序（树摘要/对账用） */
    @Select("select * from s2_chat_node where chat_id = #{chatId} order by seq asc")
    List<ChatNodeDO> selectByChatId(@Param("chatId") Long chatId);
}
