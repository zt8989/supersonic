package com.tencent.supersonic.chat.api.pojo.response;

import com.tencent.supersonic.headless.api.pojo.SemanticParseInfo;
import com.tencent.supersonic.headless.api.pojo.response.ParseTimeCostResp;
import lombok.Data;

import java.util.Date;
import java.util.List;
import java.util.Map;

@Data
public class QueryResp {

    private Long questionId;
    private Date createTime;
    private Long chatId;
    private Integer agentId;
    private Integer score;
    private String feedback;
    private String queryText;
    private QueryResult queryResult;
    private List<SemanticParseInfo> parseInfos;
    private List<SimilarQueryRecallResp> similarQueries;
    private ParseTimeCostResp parseTimeCost = new ParseTimeCostResp();
    /** 解析终态 COMPLETED / FAILED / PENDING（历史记录用，FAILED 时配合 parseErrorMsg 展示失败原因） */
    private String parseState;
    private String parseErrorMsg;
    /**
     * 历史 AG-UI 卡片确定性重建的 A2UI v1.0 消息（createSurface/updateDataModel/updateComponents envelope）； 非
     * AG-UI 历史记录（或 FAILED 记录）为空，前端走原渲染路径
     */
    private List<Map<String, Object>> a2uiMessages;
}
