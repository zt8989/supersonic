package com.tencent.supersonic.common.e2e;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ChatMessageSerializer;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import org.apache.commons.lang3.StringUtils;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 归一化 prompt 指纹：replay 兜底匹配（场景 key 缺失/未命中时）。
 *
 * <p>
 * 归一化规则（与金样生成脚本 scripts/e2e/fixtures/build_llm_golden_from_logs.py 严格一致， 改动任一侧必须同步另一侧并跑
 * {@code E2eGoldenFixtureConsistencyTest}）：
 * </p>
 * <ol>
 * <li>把 ISO 日期（yyyy-MM-dd）替换为 {@code #D#}——prompt 里的 CurrentDate/示例日期随验收日期漂移， 不归一会导致指纹日日不同；</li>
 * <li>截断 langchain4j 结构化输出格式说明后缀（AiServices 会把 “You must answer strictly …”
 * 一段追加到用户消息末尾；截断后，录制/回放两侧以及离线脚本只对核心 prompt 计指纹）；</li>
 * <li>折叠全部空白（含换行）为单个空格并 trim；</li>
 * <li>逐条消息拼 {@code 角色+\n+归一化文本}，消息间 {@code \n---\n}，SHA-256 hex。</li>
 * </ol>
 */
public final class E2eLlmFingerprints {

    /** 结构化输出格式说明的起始短语（langchain4j 1.0.1 PojoOutputParser 等，覆盖 JSON/enum/list 变体） */
    public static final String FORMAT_INSTRUCTION_MARKER = "You must answer strictly";

    /** prompt 中的运行日期（CurrentDate 等），归一为 #D#，避免验收日期漂移导致指纹失配 */
    static final Pattern ISO_DATE = Pattern.compile("\\d{4}-\\d{2}-\\d{2}");

    /** 全部空白折叠为单空格 */
    static final Pattern WHITESPACE = Pattern.compile("\\s+");

    public static final String MESSAGE_SEPARATOR = "\n---\n";

    private E2eLlmFingerprints() {}

    /** 对一段 prompt 文本做归一化（日期→#D# → 截断格式说明 → 空白折叠） */
    public static String normalize(String raw) {
        if (raw == null) {
            return "";
        }
        String text = ISO_DATE.matcher(raw).replaceAll("#D#");
        int cut = text.indexOf(FORMAT_INSTRUCTION_MARKER);
        if (cut >= 0) {
            text = text.substring(0, cut);
        }
        return WHITESPACE.matcher(text).replaceAll(" ").trim();
    }

    /** 按消息列表计算指纹：role + 归一化文本，逐条拼接后 SHA-256 */
    public static String fingerprint(List<ChatMessage> messages) {
        if (messages == null || messages.isEmpty()) {
            return sha256Hex("");
        }
        StringBuilder sb = new StringBuilder();
        for (ChatMessage message : messages) {
            if (sb.length() > 0) {
                sb.append(MESSAGE_SEPARATOR);
            }
            sb.append(roleOf(message)).append('\n').append(normalize(messageText(message)));
        }
        return sha256Hex(sb.toString());
    }

    /** 单条消息参与指纹的文本（AI 消息附工具调用请求的序列化形态） */
    static String messageText(ChatMessage message) {
        if (message instanceof UserMessage) {
            UserMessage user = (UserMessage) message;
            if (user.hasSingleText()) {
                return user.singleText();
            }
            return ChatMessageSerializer.messageToJson(user);
        }
        if (message instanceof AiMessage) {
            AiMessage ai = (AiMessage) message;
            String text = StringUtils.defaultString(ai.text());
            if (ai.hasToolExecutionRequests()) {
                text = text + "\n" + ChatMessageSerializer.messageToJson(ai);
            }
            return text;
        }
        if (message instanceof SystemMessage) {
            return StringUtils.defaultString(((SystemMessage) message).text());
        }
        if (message instanceof ToolExecutionResultMessage) {
            return StringUtils.defaultString(((ToolExecutionResultMessage) message).text());
        }
        return ChatMessageSerializer.messageToJson(message);
    }

    static String roleOf(ChatMessage message) {
        return message.type().name();
    }

    public static String sha256Hex(String input) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16))
                        .append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
