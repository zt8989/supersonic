package com.tencent.supersonic.chat.server.persistence.dataobject;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/**
 * 会话树元数据（issue #75，表 s2_chat_tree）：每会话一行，leaf 指针 + 节点计数。 并发：每会话单写者， 追加时对本行 FOR UPDATE 取 seq =
 * node_count + 1。
 */
@Data
@TableName("s2_chat_tree")
public class ChatTreeDO {

    @TableId(type = IdType.INPUT)
    private Long chatId;

    private Long agentId;

    /** 活跃叶子节点 id（活跃链 = leaf → session 根回溯） */
    private String leafId;

    /** 已追加节点数（含 session 根），seq 分配依据 */
    private Long nodeCount;

    private Date updatedAt;
}
