package com.tencent.supersonic.chat;

import com.tencent.supersonic.BaseApplication;
import com.tencent.supersonic.chat.server.persistence.dataobject.ChatMemoryDO;
import com.tencent.supersonic.chat.server.persistence.dataobject.ChatParseDO;
import com.tencent.supersonic.chat.server.persistence.mapper.ChatParseMapper;
import com.tencent.supersonic.chat.server.persistence.repository.ChatMemoryRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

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
 * 修复：三方言（PG/MySQL/H2）将相关列加宽为 text，存量库走
 * config.update/sql-update-*.sql 20261229 迁移段（含扩面审计：s2_chat_memory.question、
 * s2_chat.last_question、s2_chat_statistics.query_text、s2_chat_query.similar_queries /
 * parse_time_cost / parse_error_msg、s2_model.filter_sql）。
 * </p>
 *
 * <p>
 * 测试隔离：本类与其他套件类共享同一 Spring 上下文与 H2 内存库（应用内
 * ContextUtils 静态持有上下文，任何“新建/销毁上下文”式隔离都会污染后续用例），
 * 因此改用 {@code @Transactional} 回滚式隔离：所有写入在用例结束时回滚，
 * 对共享库<b>零持久写入</b>；同时使用专用沙箱 chatId，不触碰共享 demo 会话。
 * 断言本身不变。不要给本类加 @DirtiesContext 或私有 datasource——那会通过
 * ContextUtils 静态引用破坏全量套件（曾致大面积 context closed/OOB 失败）。
 * </p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Transactional
public class ChatParseLongQueryTextPersistenceTest extends BaseApplication {

    /** 本类专用沙箱 chatId，不与共享 demo 会话（chatId=1）混用 */
    private static final long SANDBOX_CHAT_ID = 9045L;

    @Autowired
    private ChatParseMapper chatParseMapper;

    @Autowired
    private ChatMemoryRepository chatMemoryRepository;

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
        parseDO.setChatId((int) SANDBOX_CHAT_ID);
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
     * schema 守卫：审计过的长文本承载列必须全部无 varchar 上限（text 列）。
     * H2 2.x 对 TEXT/CLOB 列返回 CHARACTER_MAXIMUM_LENGTH = 1000000000（1G 上限）；
     * varchar(n) 列返回 n。逐列列出修复前宽度，防止回归。
     */
    @Test
    public void queryTextColumnIsUnboundedText() {
        String[][] auditedColumns = {
                {"s2_chat_parse", "query_text", "500"},
                {"s2_chat_memory", "question", "655"},
                {"s2_chat", "last_question", "200"},
                {"s2_chat_statistics", "query_text", "200"},
                {"s2_chat_query", "similar_queries", "1024"},
                {"s2_chat_query", "parse_time_cost", "1024"},
                {"s2_chat_query", "parse_error_msg", "2000"},
                {"s2_model", "filter_sql", "1000"},
                {"s2_chat_config", "recommended_questions", "1500"},
        };
        for (String[] col : auditedColumns) {
            List<Long> maxLengths = jdbcTemplate.queryForList(
                    "SELECT CHARACTER_MAXIMUM_LENGTH FROM INFORMATION_SCHEMA.COLUMNS "
                            + "WHERE TABLE_NAME = ? AND COLUMN_NAME = ?",
                    Long.class, col[0], col[1]);
            assertTrue(maxLengths != null && maxLengths.size() == 1,
                    col[0] + "." + col[1] + " 必须恰好存在一列");
            Long maxLength = maxLengths.get(0);
            assertTrue(maxLength == null || maxLength >= 1_000_000_000,
                    col[0] + "." + col[1] + " 应为无 varchar 上限的 text 列（修复前 varchar(" + col[2]
                            + "）），实际 CHARACTER_MAXIMUM_LENGTH=" + maxLength);
        }
    }

    /**
     * e2e 实测主因回归：同一长改写文本（验收样本 714 字符）经
     * SqlExecutor.createMemory ← Text2SQLExemplar.question 写入 s2_chat_memory.question，
     * 旧 varchar(655) 下触发 value too long for type character varying(655)，整轮 parse FAILED。
     * 加宽为 text 后长文本必须完整落库、完整回读。
     */
    @Test
    public void longRewrittenMemoryQuestionPersistsWithoutTruncation() {
        // 复刻验收报告样本长度：714 字符多轮改写文本
        StringBuilder rewritten = new StringBuilder("超音数访问次数最高的部门是哪个");
        while (rewritten.length() < 714) {
            rewritten.append("，并对比上个月同部门访问次数与环比增幅（多轮改写补充的历史上下文）");
        }
        String question = rewritten.substring(0, 714);
        assertTrue(question.length() >= 714, "前置条件：memory question 必须达到验收样本长度 714 字符");

        ChatMemoryDO memoryDO = ChatMemoryDO.builder()
                .agentId(1)
                .queryId(System.currentTimeMillis())
                .question(question)
                .s2sql("SELECT department, SUM(pv) FROM s2_pv_uv_statis GROUP BY department")
                .status("ENABLED")
                .createdBy("varchar500-test")
                .createdAt(new Date())
                .build();
        try {
            // 修复前此处抛 value too long for type character varying(655)，整轮 parse FAILED
            chatMemoryRepository.createMemory(memoryDO);
            assertTrue(memoryDO.getId() != null, "createMemory 必须回填自增主键");

            ChatMemoryDO reloaded = chatMemoryRepository.getMemory(memoryDO.getId());
            assertTrue(reloaded != null, "超长 memory 行必须能落库并回读");
            assertEquals(question, reloaded.getQuestion(),
                    "超长 s2_chat_memory.question 必须原样保留（无截断、无丢失）");
        } finally {
            if (memoryDO.getId() != null) {
                chatMemoryRepository.batchDelete(Collections.singletonList(memoryDO.getId()));
            }
        }
    }
}
