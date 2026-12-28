package com.tencent.supersonic.chat;

import com.google.common.collect.Lists;
import com.google.common.collect.Sets;
import com.tencent.supersonic.BaseApplication;
import com.tencent.supersonic.common.pojo.ModelRela;
import com.tencent.supersonic.common.pojo.User;
import com.tencent.supersonic.common.pojo.enums.Text2SQLType;
import com.tencent.supersonic.headless.api.pojo.MetaFilter;
import com.tencent.supersonic.headless.api.pojo.SemanticParseInfo;
import com.tencent.supersonic.headless.api.pojo.enums.MapModeEnum;
import com.tencent.supersonic.headless.api.pojo.request.DatabaseReq;
import com.tencent.supersonic.headless.api.pojo.request.QueryNLReq;
import com.tencent.supersonic.headless.api.pojo.response.DataSetResp;
import com.tencent.supersonic.headless.api.pojo.response.DatabaseResp;
import com.tencent.supersonic.headless.api.pojo.response.ModelResp;
import com.tencent.supersonic.headless.api.pojo.response.ParseResp;
import com.tencent.supersonic.headless.server.facade.service.ChatLayerService;
import com.tencent.supersonic.headless.server.service.DataSetService;
import com.tencent.supersonic.headless.server.service.DatabaseService;
import com.tencent.supersonic.headless.server.service.DatasourceMetadataService;
import com.tencent.supersonic.headless.server.service.ModelRelaService;
import com.tencent.supersonic.headless.server.service.ModelService;
import com.tencent.supersonic.util.DataUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.jdbc.DataSourceProperties;
import org.springframework.boot.test.context.SpringBootTest;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * E2E regression for "Graph must contain the source vertex!"（owner 内网实测）：
 *
 * <p>
 * 数据集包含多个模型且存在 join 关系时，SqlBuilder.probeRelatedModels 会用 join 关系建图并对查询中的 模型求最短路径。当查询涉及的某个模型没有出现在任何
 * join 关系里（如数据集里新加了未配置关系的模型）， 修复前 DijkstraShortestPath.getPath 直接抛
 * IllegalArgumentException，导致整个问答意图解析失败 （parse 返回 PENDING，候选 S2SQL 全部带 "Graph must contain the
 * source vertex!"）。
 * </p>
 *
 * <p>
 * 本测试构建同类场景：数据集 = 模型A + 模型B（A-B 配置 join 关系）+ 模型C（不在任何 join 关系里）， 问题同时命中 C 的指标与 A
 * 的维度。修复后探测必须静默回退为原模型集合，解析正常完成； 当 A 与 C 之间也配置了 join 关系（正路径）时，探测按 join 图路径渲染带 ON 条件的 join。
 * </p>
 */
@SpringBootTest(classes = com.tencent.supersonic.StandaloneLauncher.class)
public class ChatJoinGraphGuardTest extends BaseApplication {

    @Autowired
    private DatabaseService databaseService;
    @Autowired
    private DatasourceMetadataService datasourceMetadataService;
    @Autowired
    private ModelRelaService modelRelaService;
    @Autowired
    private DataSetService dataSetService;
    @Autowired
    private ChatLayerService chatLayerService;
    @Autowired
    private ModelService modelService;
    @Autowired
    private DataSourceProperties dataSourceProperties;

    private final List<Runnable> cleanups = new ArrayList<>();

    @AfterEach
    public void tearDown() {
        for (int i = cleanups.size() - 1; i >= 0; i--) {
            try {
                cleanups.get(i).run();
            } catch (Exception ignored) {
                // best effort cleanup
            }
        }
        cleanups.clear();
    }

    private DatabaseResp createTestDatabase() {
        User admin = DataUtils.getUser();
        DatabaseReq req = new DatabaseReq();
        req.setName("join-graph-guard-db-" + System.currentTimeMillis());
        req.setType("H2");
        req.setUrl(dataSourceProperties.getUrl());
        req.setUsername(dataSourceProperties.getUsername());
        req.setPassword(dataSourceProperties.getPassword());
        req.setDescription("join graph guard integration test database");
        DatabaseResp database = databaseService.createOrUpdateDatabase(req, admin);
        cleanups.add(() -> databaseService.deleteDatabase(database.getId(), admin));
        return database;
    }

    private ModelResp createModel(DatabaseResp database, String name, String bizName, String sql)
            throws Exception {
        ModelResp model = datasourceMetadataService.createModel(database.getId(),
                new java.util.HashMap<>(
                        java.util.Map.of("name", name, "bizName", bizName, "sql", sql)),
                DataUtils.getUser());
        // 显式删除模型：deleteDatabase 不级联清理模型，残留模型会泄漏进共享 H2 里
        // 其它测试的模型列表断言（如 SchemaAuthTest.test_getModelList_jack）
        cleanups.add(() -> modelService.deleteModel(model.getId(), DataUtils.getUser()));
        return model;
    }

    private Long createDataset(Long domainId, List<Long> modelIds) {
        List<com.tencent.supersonic.headless.api.pojo.DataSetModelConfig> configs =
                new ArrayList<>();
        for (Long modelId : modelIds) {
            com.tencent.supersonic.headless.api.pojo.DataSetModelConfig config =
                    new com.tencent.supersonic.headless.api.pojo.DataSetModelConfig();
            config.setId(modelId);
            config.setIncludesAll(true);
            configs.add(config);
        }
        com.tencent.supersonic.headless.api.pojo.request.DataSetReq req =
                new com.tencent.supersonic.headless.api.pojo.request.DataSetReq();
        req.setName("join图探测数据集" + System.currentTimeMillis());
        req.setBizName("join_graph_guard_ds_" + System.currentTimeMillis());
        req.setDomainId(domainId);
        com.tencent.supersonic.headless.api.pojo.DataSetDetail detail =
                new com.tencent.supersonic.headless.api.pojo.DataSetDetail();
        detail.setDataSetModelConfigs(configs);
        req.setDataSetDetail(detail);
        DataSetResp created = dataSetService.save(req, DataUtils.getUser());
        cleanups.add(() -> dataSetService.delete(created.getId(), DataUtils.getUser()));
        return created.getId();
    }

    /** 数据集 = A + B（A-B join）+ C（孤立模型），问题命中 C 的指标 + A/B 的维度 page。 */
    @Test
    public void parseWithModelMissingFromJoinGraphMustNotThrow() throws Exception {
        DatabaseResp database = createTestDatabase();
        long suffix = System.currentTimeMillis();

        ModelResp modelA = createModel(database, "join图模型A" + suffix, "jgg_a_" + suffix,
                "select user_name, page, 1 as pv from s2_pv_uv_statis");
        ModelResp modelB = createModel(database, "join图模型B" + suffix, "jgg_b_" + suffix,
                "select user_name, page, 1 as pv from s2_pv_uv_statis");
        // 孤立模型 C：不在任何 join 关系里，有自己的指标 probe_amt
        ModelResp modelC = createModel(database, "join图孤立模型C" + suffix, "jgg_c_" + suffix,
                "select user_name, 7 as probe_amt from s2_pv_uv_statis");
        datasourceMetadataService.createMetric(database.getId(), modelC.getId(),
                java.util.Map.of("name", "探测金额" + suffix, "bizName", "probe_amt_" + suffix, "expr",
                        "probe_amt", "defaultAgg", "SUM", "description", "join图守卫指标"),
                DataUtils.getUser());

        ModelRela rela = new ModelRela();
        rela.setDomainId(modelA.getDomainId());
        rela.setFromModelId(modelA.getId());
        rela.setToModelId(modelB.getId());
        rela.setJoinType("inner join");
        com.tencent.supersonic.common.pojo.JoinCondition joinCondition =
                new com.tencent.supersonic.common.pojo.JoinCondition();
        joinCondition.setLeftField("user_name");
        joinCondition
                .setOperator(com.tencent.supersonic.common.pojo.enums.FilterOperatorEnum.EQUALS);
        joinCondition.setRightField("user_name");
        rela.setJoinConditions(Lists.newArrayList(joinCondition));
        modelRelaService.save(rela, DataUtils.getUser());

        Long datasetId = createDataset(modelA.getDomainId(),
                Lists.newArrayList(modelA.getId(), modelB.getId(), modelC.getId()));

        QueryNLReq queryNLReq = new QueryNLReq();
        queryNLReq.setQueryText("探测金额" + suffix + "按page统计");
        queryNLReq.setDataSetIds(Sets.newHashSet(datasetId));
        queryNLReq.setText2SQLType(Text2SQLType.ONLY_RULE);
        queryNLReq.setMapModeEnum(MapModeEnum.STRICT);
        queryNLReq.setUser(User.getDefaultUser());

        ParseResp parseResp = chatLayerService.parse(queryNLReq);

        assertFalse(
                parseResp.getErrorMsg() != null && parseResp.getErrorMsg()
                        .contains("Graph must contain the source vertex!"),
                "意图解析不得再抛 Graph must contain the source vertex!: " + parseResp.getErrorMsg());
        assertFalse(parseResp.getSelectedParses().isEmpty(),
                "解析应产出候选: state=" + parseResp.getState() + ", errorMsg=" + parseResp.getErrorMsg());
        SemanticParseInfo top = parseResp.getSelectedParses().get(0);
        assertNotNull(top.getSqlInfo(), "候选应带 sqlInfo");
        String querySql = top.getSqlInfo().getQuerySQL();
        assertNotNull(querySql, "解析阶段的语义翻译应产出 querySQL（修复前此处被探测异常打断）");
        assertTrue(querySql.contains(modelA.getDomainId() >= 0 ? "JOIN" : "JOIN"),
                "多模型查询应渲染 join: " + querySql);
    }

    /** 正路径：A-C 之间也配置 join 关系后，探测按 join 图找到路径并渲染带 ON 条件的 join。 */
    @Test
    public void parseWithFullJoinGraphUsesRelationCondition() throws Exception {
        DatabaseResp database = createTestDatabase();
        long suffix = System.currentTimeMillis();

        ModelResp modelA = createModel(database, "join正路模型A" + suffix, "jggp_a_" + suffix,
                "select user_name, page, 1 as pv from s2_pv_uv_statis");
        ModelResp modelC = createModel(database, "join正路模型C" + suffix, "jggp_c_" + suffix,
                "select user_name, 7 as probe_amt from s2_pv_uv_statis");
        datasourceMetadataService.createMetric(database.getId(), modelC.getId(),
                java.util.Map.of("name", "探测金额" + suffix, "bizName", "probe_amt_" + suffix, "expr",
                        "probe_amt", "defaultAgg", "SUM", "description", "join图正路指标"),
                DataUtils.getUser());

        ModelRela rela = new ModelRela();
        rela.setDomainId(modelA.getDomainId());
        rela.setFromModelId(modelA.getId());
        rela.setToModelId(modelC.getId());
        rela.setJoinType("inner join");
        com.tencent.supersonic.common.pojo.JoinCondition joinCondition =
                new com.tencent.supersonic.common.pojo.JoinCondition();
        joinCondition.setLeftField("user_name");
        joinCondition
                .setOperator(com.tencent.supersonic.common.pojo.enums.FilterOperatorEnum.EQUALS);
        joinCondition.setRightField("user_name");
        rela.setJoinConditions(Lists.newArrayList(joinCondition));
        modelRelaService.save(rela, DataUtils.getUser());

        Long datasetId = createDataset(modelA.getDomainId(),
                Lists.newArrayList(modelA.getId(), modelC.getId()));

        QueryNLReq queryNLReq = new QueryNLReq();
        queryNLReq.setQueryText("探测金额" + suffix + "按page统计");
        queryNLReq.setDataSetIds(Sets.newHashSet(datasetId));
        queryNLReq.setText2SQLType(Text2SQLType.ONLY_RULE);
        queryNLReq.setMapModeEnum(MapModeEnum.STRICT);
        queryNLReq.setUser(User.getDefaultUser());

        ParseResp parseResp = chatLayerService.parse(queryNLReq);
        assertNotEquals(ParseResp.ParseState.FAILED, parseResp.getState(),
                "正路径解析不应失败: " + parseResp.getErrorMsg());
        assertFalse(parseResp.getSelectedParses().isEmpty());
        String querySql = parseResp.getSelectedParses().get(0).getSqlInfo().getQuerySQL();
        assertNotNull(querySql);
        assertTrue(querySql.toUpperCase().contains("ON"), "join 关系应渲染 ON 条件: " + querySql);
    }
}
