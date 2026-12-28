package com.tencent.supersonic.chat.server.persistence.dataobject;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/**
 * 会话树节点（issue #75，表 s2_chat_node）。只追加，永不 UPDATE/DELETE； 变化 = 追加新节点 + 移动
 * s2_chat_tree.leaf_id。payload 为 JSON 字符串（PG jsonb 列依赖 JDBC url stringtype=unspecified 兼容）。
 */
@Data
@TableName("s2_chat_node")
public class ChatNodeDO {

    /** 节点 id（uuid，无连字符） */
    @TableId(type = IdType.INPUT)
    private String id;

    private Long chatId;

    /** AG-UI run id（session 节点为空） */
    private String runId;

    /** 父节点 id（session 根为空） */
    private String parentId;

    /** 会话内追加序号（从 1 单调递增，UNIQUE(chat_id, seq)） */
    private Long seq;

    /** 节点类型，见 {@link com.tencent.supersonic.chat.server.pojo.session.ChatNodeTypes} */
    private String type;

    /** JSON 载荷 */
    private String payload;

    private Date createdAt;

    private String createdBy;
}
