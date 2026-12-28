package com.tencent.supersonic.chat.server.service.impl;

import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.tencent.supersonic.chat.server.persistence.dataobject.ChatNodeDO;
import com.tencent.supersonic.chat.server.persistence.dataobject.ChatTreeDO;
import com.tencent.supersonic.chat.server.persistence.mapper.ChatNodeMapper;
import com.tencent.supersonic.chat.server.persistence.mapper.ChatTreeMapper;
import com.tencent.supersonic.chat.server.persistence.repository.impl.ChatSessionTreeRepositoryImpl;
import com.tencent.supersonic.chat.server.pojo.session.ChatNodeTypes;
import com.tencent.supersonic.chat.server.pojo.session.SessionNodePayloads;
import com.tencent.supersonic.chat.server.service.ChatSessionTreeService;
import org.apache.ibatis.session.SqlSessionFactory;
import org.h2.jdbcx.JdbcConnectionPool;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * 会话树服务 H2 单测（issue #75）：append/seq 单调、并发追加（同 chat 两线程）、fork 后活跃链回溯、 leaf 移动、多候选 3 分支、run 片段定位、tree
 * 摘要。
 */
class ChatSessionTreeServiceH2Test {

    private JdbcConnectionPool dataSource;
    private ChatSessionTreeService treeService;

    @BeforeEach
    void setUp() throws Exception {
        dataSource = JdbcConnectionPool.create("jdbc:h2:mem:treetest_" + System.nanoTime()
                + ";DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1", "sa", "");
        try (Connection connection = dataSource.getConnection();
                Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE s2_chat_node (" + "id varchar(40) NOT NULL, "
                    + "chat_id bigint NOT NULL, " + "run_id varchar(64) DEFAULT NULL, "
                    + "parent_id varchar(40) DEFAULT NULL, " + "seq bigint NOT NULL, "
                    + "type varchar(32) NOT NULL, " + "payload text NOT NULL, "
                    + "created_at timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP, "
                    + "created_by varchar(64) DEFAULT NULL, " + "PRIMARY KEY (id), "
                    + "CONSTRAINT uk_s2_chat_node_chat_seq UNIQUE (chat_id, seq))");
            statement.execute("CREATE TABLE s2_chat_tree (" + "chat_id bigint NOT NULL, "
                    + "agent_id bigint DEFAULT NULL, " + "leaf_id varchar(40) DEFAULT NULL, "
                    + "node_count bigint NOT NULL DEFAULT 0, "
                    + "updated_at timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP, "
                    + "PRIMARY KEY (chat_id))");
            statement.execute("CREATE INDEX idx_node_parent ON s2_chat_node (parent_id)");
            statement.execute("CREATE INDEX idx_node_run ON s2_chat_node (run_id)");
        }

        MybatisSqlSessionFactoryBean factoryBean = new MybatisSqlSessionFactoryBean();
        factoryBean.setDataSource(dataSource);
        SqlSessionFactory sqlSessionFactory = factoryBean.getObject();
        sqlSessionFactory.getConfiguration().addMapper(ChatNodeMapper.class);
        sqlSessionFactory.getConfiguration().addMapper(ChatTreeMapper.class);

        ChatSessionTreeRepositoryImpl repository = new ChatSessionTreeRepositoryImpl();
        // 自动提交会话：无 Spring 事务环境下每个 mapper 调用立即生效
        setField(repository, "chatNodeMapper",
                sqlSessionFactory.openSession(true).getMapper(ChatNodeMapper.class));
        setField(repository, "chatTreeMapper",
                sqlSessionFactory.openSession(true).getMapper(ChatTreeMapper.class));

        ChatSessionTreeServiceImpl impl = new ChatSessionTreeServiceImpl();
        setField(impl, "chatSessionTreeRepository", repository);
        treeService = impl;
    }

    private static void setField(Object target, String name, Object value) {
        try {
            Field field = target.getClass().getDeclaredField(name);
            field.setAccessible(true);
            field.set(target, value);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    private ChatNodeDO append(Long chatId, String runId, String type, Map<String, Object> payload) {
        return treeService.appendNode(chatId, runId, null, type, payload, "tester");
    }

    @Test
    void sessionRootCreatedOnceAndSeqMonotonic() {
        treeService.ensureSession(1L, 6L, "e2e助理", "admin");
        treeService.ensureSession(1L, 6L, "e2e助理", "admin");
        ChatNodeDO user = append(1L, "r1", ChatNodeTypes.MESSAGE,
                SessionNodePayloads.userMessage("问题", null));
        ChatNodeDO assistant = append(1L, "r1", ChatNodeTypes.MESSAGE, SessionNodePayloads
                .assistantMessage("call-1", "sql_generate", "思考", null, null, null, null));
        Assertions.assertNotNull(user);
        Assertions.assertNotNull(assistant);

        ChatTreeDO tree = treeService.getTree(1L);
        Assertions.assertEquals(3L, tree.getNodeCount());
        Assertions.assertEquals(assistant.getId(), tree.getLeafId());

        List<ChatNodeDO> chain = treeService.getActiveChainForward(1L);
        Assertions.assertEquals(3, chain.size());
        Assertions.assertEquals(ChatNodeTypes.SESSION, chain.get(0).getType());
        Assertions.assertEquals(1L, chain.get(0).getSeq());
        Assertions.assertEquals(2L, chain.get(1).getSeq());
        Assertions.assertEquals(3L, chain.get(2).getSeq());
    }

    @Test
    void concurrentAppendKeepsSeqUniqueAndMonotonic() throws Exception {
        treeService.ensureSession(2L, 6L, "并发", "admin");
        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        ConcurrentLinkedQueue<Exception> failures = new ConcurrentLinkedQueue<>();
        List<List<Long>> seqBuckets = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            seqBuckets.add(Collections.synchronizedList(new ArrayList<>()));
        }
        List<java.util.concurrent.Future<?>> tasks = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            final int bucket = i;
            tasks.add(executor.submit(() -> {
                try {
                    start.await();
                    for (int n = 0; n < 25; n++) {
                        ChatNodeDO node = append(2L, "run-" + bucket, ChatNodeTypes.CUSTOM,
                                SessionNodePayloads.runFinished("run-" + bucket, 1L, null));
                        seqBuckets.get(bucket).add(node.getSeq());
                    }
                } catch (Exception e) {
                    failures.add(e);
                }
            }));
        }
        start.countDown();
        for (java.util.concurrent.Future<?> task : tasks) {
            task.get(60, TimeUnit.SECONDS);
        }
        executor.shutdownNow();
        Assertions.assertTrue(failures.isEmpty(), "并发追加不应抛异常: " + failures);
        Set<Long> allSeqs = new HashSet<>();
        for (List<Long> bucket : seqBuckets) {
            allSeqs.addAll(bucket);
        }
        Assertions.assertEquals(50, allSeqs.size(), "seq 必须全局唯一");
        Assertions.assertTrue(Collections.min(allSeqs) >= 2L, "seq 从 2 起单调分配");
        Assertions.assertEquals(Collections.max(allSeqs), (long) allSeqs.size() + 1, "seq 必须连续无空洞");
        Assertions.assertEquals(51L, treeService.getTree(2L).getNodeCount());
    }

    @Test
    void multiCandidateForkProducesThreeBranchesAndChainFollowsTop1() {
        treeService.ensureSession(3L, 6L, "候选", "admin");
        append(3L, "r1", ChatNodeTypes.MESSAGE, SessionNodePayloads.userMessage("问题", null));

        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("candidates", List.of(1L, 2L, 3L));
        snapshot.put("top1", 1L);
        ChatNodeDO stateNode =
                append(3L, "r1", ChatNodeTypes.CUSTOM, SessionNodePayloads.state(snapshot));

        Map<String, Object> top1 = SessionNodePayloads.candidate(1L, 0.9, "METRIC_AGGREGATE", 7L,
                "数据集", "s2sql1", null, null, null, null, null, null, 1L);
        Map<String, Object> cand2 = SessionNodePayloads.candidate(2L, 0.5, "METRIC_AGGREGATE", 7L,
                "数据集", "s2sql2", null, null, null, null, null, null, 2L);
        Map<String, Object> cand3 = SessionNodePayloads.candidate(3L, 0.4, "METRIC_AGGREGATE", 7L,
                "数据集", "s2sql3", null, null, null, null, null, null, 3L);
        // top1 走 appendNode（活跃链推进），其余候选走 appendBranchNode（同父分支，不动 leaf）
        ChatNodeDO top1Node = treeService.appendNode(3L, "r1", stateNode.getId(),
                ChatNodeTypes.CUSTOM, top1, "tester");
        // top1 走 appendNode → leaf 推进到 top1 候选节点；后续分支节点不动 leaf
        Assertions.assertEquals(top1Node.getId(), treeService.getTree(3L).getLeafId());
        ChatNodeDO cand2Node = treeService.appendBranchNode(3L, "r1", stateNode.getId(),
                ChatNodeTypes.CUSTOM, cand2, "tester");
        ChatNodeDO cand3Node = treeService.appendBranchNode(3L, "r1", stateNode.getId(),
                ChatNodeTypes.CUSTOM, cand3, "tester");
        Assertions.assertEquals(top1Node.getId(), treeService.getTree(3L).getLeafId(),
                "分支节点不应移动 leaf");

        append(3L, "r1", ChatNodeTypes.MESSAGE,
                SessionNodePayloads.toolResult("tc-1", "sql_execute", "success", "ok", 12L));
        append(3L, "r1", ChatNodeTypes.CUSTOM, SessionNodePayloads.runFinished("r1", 100L, 100L));

        // state 节点下 3 分支
        List<ChatNodeDO> children = treeService.getChildren(stateNode.getId());
        Assertions.assertEquals(3, children.size());

        // 活跃链经过 top1 分支（不经过 cand2/cand3）
        List<String> chainIds = treeService.getActiveChain(3L).stream().map(ChatNodeDO::getId)
                .collect(Collectors.toList());
        Assertions.assertTrue(chainIds.contains(top1Node.getId()));
        Assertions.assertFalse(chainIds.contains(cand2Node.getId()));
        Assertions.assertFalse(chainIds.contains(cand3Node.getId()));

        // 树摘要：fork 点指向 state 节点，3 个分支
        Map<String, Object> summary = treeService.getTreeSummary(3L);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> forkPoints =
                (List<Map<String, Object>>) summary.get("forkPoints");
        Assertions.assertEquals(1, forkPoints.size());
        Assertions.assertEquals(stateNode.getId(), forkPoints.get(0).get("parentId"));
        Assertions.assertEquals(3, ((List<?>) forkPoints.get(0).get("branches")).size());
    }

    @Test
    void moveLeafRewindsActiveChainAndKeepsOtherBranches() {
        treeService.ensureSession(4L, 6L, "回退", "admin");
        ChatNodeDO user1 = append(4L, "r1", ChatNodeTypes.MESSAGE,
                SessionNodePayloads.userMessage("问题1", null));
        append(4L, "r1", ChatNodeTypes.CUSTOM, SessionNodePayloads.runFinished("r1", 10L, 100L));
        ChatNodeDO user2 = append(4L, "r2", ChatNodeTypes.MESSAGE,
                SessionNodePayloads.userMessage("问题2", null));
        append(4L, "r2", ChatNodeTypes.CUSTOM, SessionNodePayloads.runFinished("r2", 10L, 101L));

        // 回退到问题1（决策 4：允许回退任意历史节点，新分支不丢弃后续）
        treeService.moveLeaf(4L, user1.getId());
        List<ChatNodeDO> chain = treeService.getActiveChainForward(4L);
        Assertions.assertEquals(2, chain.size());
        Assertions.assertEquals(user1.getId(), chain.get(chain.size() - 1).getId());

        // 从回退点新问 → 新分支，旧后续保留
        ChatNodeDO branch = append(4L, "r3", ChatNodeTypes.MESSAGE,
                SessionNodePayloads.userMessage("问题3", null));
        Assertions.assertEquals(user1.getId(), branch.getParentId());
        Assertions.assertEquals(6L, treeService.getTree(4L).getNodeCount());

        List<ChatNodeDO> user1Children = treeService.getChildren(user1.getId());
        Assertions.assertEquals(2, user1Children.size());

        // LLM 上下文还原：活跃链 message 节点序列（回退后只含 session 链 + 问题3）
        treeService.moveLeaf(4L, branch.getId());
        List<Map<String, Object>> context = treeService.buildLlmContext(4L);
        Assertions.assertEquals(2, context.size());
        Assertions.assertEquals("问题1",
                ((Map<?, ?>) ((List<?>) ((Map<?, ?>) context.get(0)).get("blocks")).get(0))
                        .get("text"));
        Assertions.assertEquals("问题3",
                ((Map<?, ?>) ((List<?>) ((Map<?, ?>) context.get(1)).get("blocks")).get(0))
                        .get("text"));
    }

    @Test
    void moveLeafRejectsForeignNode() {
        treeService.ensureSession(5L, 6L, "A", "admin");
        treeService.ensureSession(6L, 6L, "B", "admin");
        ChatNodeDO foreign = append(5L, "r1", ChatNodeTypes.MESSAGE,
                SessionNodePayloads.userMessage("A 会话的问题", null));
        Assertions.assertThrows(IllegalArgumentException.class,
                () -> treeService.moveLeaf(6L, foreign.getId()));
    }

    @Test
    void findLatestRunSegmentReturnsRunBoundary() {
        treeService.ensureSession(7L, 6L, "片段", "admin");
        append(7L, "r0", ChatNodeTypes.CUSTOM,
                SessionNodePayloads.runStarted("r0", false, null, null, null, "hash-old", 100L));
        append(7L, "r0", ChatNodeTypes.CUSTOM, SessionNodePayloads.runFinished("r0", 10L, 100L));
        append(7L, "r1", ChatNodeTypes.CUSTOM,
                SessionNodePayloads.runStarted("r1", true, null, null, null, "hash", 100L));
        ChatNodeDO a2ui = append(7L, "r1", ChatNodeTypes.CUSTOM, SessionNodePayloads.a2ui(
                ChatNodeTypes.A2UI_UPDATE_DATA_MODEL, "chat_100",
                new LinkedHashMap<>(Map.of("updateDataModel", Map.of("surfaceId", "chat_100")))));
        ChatNodeDO terminal = append(7L, "r1", ChatNodeTypes.CUSTOM,
                SessionNodePayloads.runFinished("r1", 20L, 100L));

        List<ChatNodeDO> segment = treeService.findLatestRunSegment(7L, 100L);
        Assertions.assertEquals(3, segment.size());
        Assertions.assertEquals(a2ui.getId(), segment.get(1).getId());
        Assertions.assertEquals(terminal.getId(), segment.get(segment.size() - 1).getId());

        Assertions.assertTrue(treeService.findLatestRunSegment(7L, 999L).isEmpty());
        Assertions.assertTrue(treeService.hasTree(7L));
        Assertions.assertFalse(treeService.hasTree(99L));
    }
}
