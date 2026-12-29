package com.tencent.supersonic.chat;

import com.tencent.supersonic.BaseApplication;
import com.tencent.supersonic.chat.server.persistence.dataobject.ChatParseDO;
import com.tencent.supersonic.chat.server.persistence.mapper.ChatParseMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.Collections;
import java.util.Date;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 多轮改写 / LLM 长输出场景：改写后的长问题文本写入 s2_chat_parse.query_text 不得再触发
 * value too long for type character varying(500)（该溢出曾导致整轮 parse.state=FAILED）。
 *
 * <p>
 * 根因链路：NL2SQLParser.rewriteMultiTurn 把改写结果回写 request.queryText（chat/server
 * NL2SQLParser.java），最终经 ChatQueryRepositoryImpl.getChatParseDO →
 * ChatParseMapper.batchSaveParseInfo 落库；旧 schema 中 query_text 为 varchar(500)，
 * 超长改写文本插入即失败，该轮 parse 落 FAILED。
 * 修复：三方言（PG/MySQL/H2）将 s2_chat_parse.query_text 加宽为 text，存量库走
 * config.update/sql-update-*.sql 20261229 迁移段。
 * </p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
public class ChatParseLongQueryTextPersistenceTest extends BaseApplication {

    @Autowired
    private ChatParseMapper chatParseMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    /**
     * 修复前 RED：>500 字符的 query_text 插入撞 varchar(500) 上限（value too long）；
     * 修复后 GREEN：超长改写文本完整落库、完整回读，无截断。
     */
    @Test
    public void longRewrittenQueryTextPersistsWithoutTruncation() {
        // 模拟多轮改写产物：指代消解 + 历史上下文展开后的长问句（LLM 输出常见 >500 字符）
        StringBuilder rewritten = new StringBuilder("超音数访问次数最高的部门是哪个");
        while (rewritten.length() < 800) {
            rewritten.append("，并对比上个月同部门访问次数与环比增幅（多轮改写补充的历史上下文）");
        }
        String queryText = rewritten.toString();
        assertTrue(queryText.length() > 500, "前置条件：改写文本必须超过旧 varchar(500) 上限");

        ChatParseDO parseDO = new ChatParseDO();
        long questionId = System.currentTimeMillis();
        parseDO.setQuestionId(questionId);
        parseDO.setChatId(1);
        parseDO.setParseId(1);
        parseDO.setQueryText(queryText);
        parseDO.setUserName("varchar500-test");
        parseDO.setParseInfo("{\"queryId\":" + questionId + "}");
        parseDO.setIsCandidate(0);
        parseDO.setCreateTime(new Date());

        try {
            // 修复前此处抛 value too long for type character varying(500)，整轮 parse FAILED
            chatParseMapper.batchSaveParseInfo(Collections.singletonList(parseDO));

            ChatParseDO reloaded = chatParseMapper.getParseInfo(questionId, 1);
            assertTrue(reloaded != null, "超长 parse 行必须能落库并回读");
            assertEquals(queryText, reloaded.getQueryText(),
                    "超长 query_text 必须原样保留（无截断、无丢失）");
            assertEquals(Long.valueOf(questionId), reloaded.getQuestionId());
            assertEquals(Integer.valueOf(1), reloaded.getParseId());
        } finally {
            chatParseMapper.deleteByQuestionId(questionId);
        }
    }

    /**
     * schema 守卫：s2_chat_parse.query_text 必须是无 varchar 长度上限的 text 列。
     * H2 2.x 对 TEXT/CLOB 列返回 CHARACTER_MAXIMUM_LENGTH = 1000000000（1G 上限）；
     * 修复前 varchar(500) 时该值为 500，超长插入即 value too long。
     */
    @Test
    public void queryTextColumnIsUnboundedText() {
        List<Long> maxLengths = jdbcTemplate.queryForList(
                "SELECT CHARACTER_MAXIMUM_LENGTH FROM INFORMATION_SCHEMA.COLUMNS "
                        + "WHERE TABLE_NAME = 's2_chat_parse' AND COLUMN_NAME = 'query_text'",
                Long.class);
        assertEquals(1, maxLengths.size(), "s2_chat_parse.query_text 必须恰好存在一列");
        Long maxLength = maxLengths.get(0);
        assertTrue(maxLength == null || maxLength >= 1_000_000_000,
                "s2_chat_parse.query_text 应为无 varchar 上限的 text 列，而非 varchar(500)，"
                        + "实际 CHARACTER_MAXIMUM_LENGTH=" + maxLength);
    }
}
