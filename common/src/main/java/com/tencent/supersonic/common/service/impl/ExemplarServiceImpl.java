package com.tencent.supersonic.common.service.impl;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.common.collect.Lists;
import com.tencent.supersonic.common.config.EmbeddingConfig;
import com.tencent.supersonic.common.pojo.Text2SQLExemplar;
import com.tencent.supersonic.common.service.EmbeddingService;
import com.tencent.supersonic.common.service.ExemplarService;
import com.tencent.supersonic.common.util.JsonUtil;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.store.embedding.RetrieveQuery;
import dev.langchain4j.store.embedding.RetrieveQueryResult;
import dev.langchain4j.store.embedding.TextSegmentConvert;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.CommandLineRunner;
import org.springframework.core.annotation.Order;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;

import java.io.InputStream;
import java.util.List;

@Service
@Slf4j
@Order(0)
public class ExemplarServiceImpl implements ExemplarService, CommandLineRunner {

    private static final String SYS_EXEMPLAR_FILE = "s2-exemplar.json";

    private TypeReference<List<Text2SQLExemplar>> valueTypeRef =
            new TypeReference<List<Text2SQLExemplar>>() {};

    private final ObjectMapper objectMapper = JsonUtil.INSTANCE.getObjectMapper();

    @Autowired
    private EmbeddingConfig embeddingConfig;

    @Autowired
    private EmbeddingService embeddingService;

    public void storeExemplar(String collection, Text2SQLExemplar exemplar) {
        Metadata metadata = Metadata
                .from(JsonUtil.toMap(JsonUtil.toString(exemplar), String.class, Object.class));
        TextSegment segment = TextSegment.from(exemplar.getQuestion(), metadata);
        TextSegmentConvert.addQueryId(segment, exemplar.getQuestion());

        embeddingService.addQuery(collection, Lists.newArrayList(segment));
    }

    public void removeExemplar(String collection, Text2SQLExemplar exemplar) {
        Metadata metadata = Metadata
                .from(JsonUtil.toMap(JsonUtil.toString(exemplar), String.class, Object.class));
        TextSegment segment = TextSegment.from(exemplar.getQuestion(), metadata);
        TextSegmentConvert.addQueryId(segment, exemplar.getQuestion());

        embeddingService.deleteQuery(collection, Lists.newArrayList(segment));
    }

    public List<Text2SQLExemplar> recallExemplars(String query, int num) {
        String collection = embeddingConfig.getText2sqlCollectionName();
        return recallExemplars(collection, query, num);
    }

    /**
     * 召回 exemplar。对空向量集合/未就绪场景（fresh 库初始化时序）的返回契约：一律返回空列表，
     * 绝不抛异常让上层越界；上层（PromptHelper/OnePassSCSqlGenStrategy）据空列表显式降级为无 exemplar 生成。
     */
    public List<Text2SQLExemplar> recallExemplars(String collection, String query, int num) {
        List<Text2SQLExemplar> exemplars = Lists.newArrayList();
        // 契约 1：召回个数非正数时直接返回空列表
        if (num <= 0) {
            return exemplars;
        }
        RetrieveQuery retrieveQuery =
                RetrieveQuery.builder().queryTextsList(Lists.newArrayList(query)).build();
        List<RetrieveQueryResult> results =
                embeddingService.retrieveQuery(collection, retrieveQuery, num);
        // 契约 2：向量集合为空/尚未灌入数据时，召回结果可能为 null 或空，返回空列表
        if (CollectionUtils.isEmpty(results)) {
            return exemplars;
        }
        results.forEach(ret -> {
            ret.getRetrieval().forEach(r -> {
                Text2SQLExemplar tmp = // 传递相似度，可以作为样本筛选的依据
                        JsonUtil.mapToObject(r.getMetadata(), Text2SQLExemplar.class);
                tmp.setSimilarity(r.getSimilarity());
                exemplars.add(tmp);
            });
        });

        return exemplars;
    }

    @Override
    public void run(String... args) {
        loadSysExemplars();
    }

    public void loadSysExemplars() {
        try {
            ClassPathResource resource = new ClassPathResource(SYS_EXEMPLAR_FILE);
            InputStream inputStream = resource.getInputStream();
            List<Text2SQLExemplar> exemplars = objectMapper.readValue(inputStream, valueTypeRef);
            String collection = embeddingConfig.getText2sqlCollectionName();
            exemplars.stream().forEach(e -> storeExemplar(collection, e));
        } catch (Exception e) {
            log.error("Failed to load system exemplars", e);
        }
    }
}
