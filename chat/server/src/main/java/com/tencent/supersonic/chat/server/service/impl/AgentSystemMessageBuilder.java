package com.tencent.supersonic.chat.server.service.impl;

import com.tencent.supersonic.chat.server.agent.Agent;
import com.tencent.supersonic.chat.server.pojo.session.SessionNodePayloads;
import com.tencent.supersonic.common.pojo.ChatApp;
import com.tencent.supersonic.common.util.JsonUtil;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * system 消息构造器（issue #75，决策 6）：system 节点 payload 来自 agent 配置
 * （instructions=语义SQL解析应用提示词模板、tools=工具集、schemaMappingTemplate=数据集绑定、 exemplars=助手示例问题），hash 为
 * sections 规范化 JSON 的 SHA-256。
 *
 * <p>
 * 变更检测 = hash 对比活跃链最新 system 消息：schema 版本（数据集绑定变化）/agent 配置/工具集变化都会 改变 hash，hash 相同不追加新 system
 * 节点（run 条目带 promptRef 指向活跃链最新 system 节点）。 已知取舍：数据集内部字段增删不改 agent 绑定时 hash 不变，数据集级 schema
 * 指纹后续接入语义层后补充。
 * </p>
 */
@Component
@Slf4j
public class AgentSystemMessageBuilder {

    /** hash 长度截断（promptId 用短 hash） */
    private static final int SHORT_HASH_LEN = 12;

    /**
     * 构造 system payload（role/hash/blocks/sections）。agent 为空时返回最小 payload（仅角色与空 sections，hash
     * 基于空配置），保证会话仍有 system 锚点。
     */
    public Map<String, Object> buildSystemPayload(Agent agent, String modelKey) {
        Map<String, Object> sections = new LinkedHashMap<>();
        sections.put("instructions", resolveInstructions(agent));
        sections.put("schemaMappingTemplate", resolveSchemaMappingTemplate(agent));
        sections.put("exemplars", resolveExemplars(agent));
        sections.put("tools", resolveTools(agent));
        if (StringUtils.isNotBlank(modelKey)) {
            sections.put("model", modelKey);
        }
        String fullText = JsonUtil.toString(sections);
        String hash = sha256Hex(fullText);
        return SessionNodePayloads.systemMessage("sys-" + hash.substring(0, SHORT_HASH_LEN), hash,
                fullText, sections);
    }

    private String resolveInstructions(Agent agent) {
        if (agent == null) {
            return "";
        }
        ChatApp chatApp = agent.getChatAppConfig() == null ? null
                : agent.getChatAppConfig().get(
                        com.tencent.supersonic.headless.chat.parser.llm.OnePassSCSqlGenStrategy.APP_KEY);
        String prompt = chatApp == null ? null : chatApp.getPrompt();
        return StringUtils.defaultString(prompt);
    }

    private Object resolveSchemaMappingTemplate(Agent agent) {
        if (agent == null) {
            return new ArrayList<>();
        }
        // 数据集绑定（含 filterSql/数据集 id/name）：agent 配置变化与数据集级 schema 版本的代理指纹
        try {
            return new ArrayList<>(agent.getParserTools(
                    com.tencent.supersonic.chat.server.agent.AgentToolType.DATASET));
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }

    private Object resolveExemplars(Agent agent) {
        if (agent == null || agent.getExamples() == null) {
            return new ArrayList<String>();
        }
        return new ArrayList<>(agent.getExamples());
    }

    private Object resolveTools(Agent agent) {
        if (agent == null) {
            return new ArrayList<String>();
        }
        try {
            return new ArrayList<>(agent.getTools(null));
        } catch (Exception e) {
            return new ArrayList<String>();
        }
    }

    /** SHA-256 十六进制（小写） */
    public static String sha256Hex(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes =
                    digest.digest((text == null ? "" : text).getBytes(StandardCharsets.UTF_8));
            StringBuilder builder = new StringBuilder(bytes.length * 2);
            for (byte b : bytes) {
                builder.append(Character.forDigit((b >> 4) & 0xF, 16));
                builder.append(Character.forDigit(b & 0xF, 16));
            }
            return builder.toString();
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
