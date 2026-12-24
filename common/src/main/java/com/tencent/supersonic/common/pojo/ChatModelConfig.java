package com.tencent.supersonic.common.pojo;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.tencent.supersonic.common.pojo.exception.InvalidArgumentException;
import com.tencent.supersonic.common.util.AESEncryptionUtil;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Collectors;

/**
 * 大模型连接配置。apiKey 输出侧始终缺位：REST 模型列表与 MCP 任何响应都不回显秘钥（owner #59 决议）， 前端编辑表单因此拿不到原值——updateChatModel
 * 对空/缺位 apiKey 保留库内原值，仅非空才覆盖。
 */
@Data
@Builder
@AllArgsConstructor
@NoArgsConstructor
public class ChatModelConfig implements Serializable {
    private static final long serialVersionUID = 1L;
    private String provider;
    private String baseUrl;
    /** 输出侧始终缺位（REST/MCP 不回显）；输入侧空/缺位表示沿用库内原值 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String apiKey;
    /** 仅 testConnection 请求携带：apiKey 为空时按该 id 回填库内原值；WRITE_ONLY 保证不随任何响应/持久化输出 */
    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    private Integer id;
    private String modelName;
    private Double temperature = 0.0d;
    /** 单次大模型请求的超时时间（秒），即「模型管理 → 编辑大模型」里的“超时时间(秒)”，默认 60 */
    private Long timeOut = 60L;
    private String endpoint;
    private String secretKey;
    private Double topP;
    /**
     * HTTP 层重试次数（langchain4j 客户端，含超时/5xx 等任何异常的重试），默认 3，无 UI 字段，随 config 存于 s2_chat_model.config
     */
    private Integer maxRetries = 3;
    private Boolean logRequests = false;
    private Boolean logResponses = false;
    private Boolean enableSearch = false;
    private Boolean jsonFormat = false;
    private String jsonFormatType = "json_schema";
    /**
     * 候选的思考强度（模型管理页下拉多选，固定有序，不支持自定义）。候选与顺序含义见 {@link #THINKING_LEVEL_CANDIDATES}； 为空/未配置 =
     * 该模型不启用思考强度选项，助理侧隐藏思考强度下拉。随 config 持久化于 s2_chat_model.config JSON（按候选顺序归一化的列表）。
     */
    private List<String> thinkingLevels;

    /**
     * 兼容历史/误用请求体：thinkingLevels 以空字符串或单个字符串（而非 JSON 数组）提交时， 反序列化为 null / 单元素列表，避免 "Cannot coerce
     * empty String to ArrayList" 类 JSON parse error（500）。 正常形态仍是 JSON 数组，见字段注释。
     */
    @JsonSetter("thinkingLevels")
    void setThinkingLevelsRaw(Object raw) {
        if (raw == null) {
            this.thinkingLevels = null;
            return;
        }
        if (raw instanceof List) {
            this.thinkingLevels =
                    ((List<?>) raw).stream().map(String::valueOf).collect(Collectors.toList());
            return;
        }
        String value = String.valueOf(raw);
        this.thinkingLevels = value.trim().isEmpty() ? null : Collections.singletonList(value);
    }

    /**
     * 本次调用生效的思考强度（运行期由助理的 ChatApp.thinkingLevel 注入），仅传递给底层模型，不持久化。 取值约定：OpenAI 兼容接口映射为
     * reasoning_effort（langchain4j 1.0.1 原生支持）。
     */
    @JsonIgnore
    private String reasoningEffort;

    /**
     * 候选思考强度（固定有序，不支持自定义）：off=关闭思考（不发送 reasoning_effort，等价于 none）； minimal→low→medium→high
     * 思考力度从最小递增到较大；xhigh 与 max 是两个独立选项， 分别对应不同厂商对「最大思考强度」的命名 （如 OpenAI gpt-5.1-codex 的
     * xhigh、其他兼容厂商的 max）， 用户按所用模型支持的名字勾选其一。 顺序即 UI 展示与存储归一化顺序 （off → minimal → low → medium → high
     * → xhigh → max）。 仅接受这 7 个值，其他值一律 400（见 {@link #validateThinkingLevels}）。
     */
    public static final List<String> THINKING_LEVEL_CANDIDATES = Collections.unmodifiableList(
            Arrays.asList("off", "minimal", "low", "medium", "high", "xhigh", "max"));

    /**
     * 校验并规范化候选思考强度列表：每个取值非空且必须是 {@link #THINKING_LEVEL_CANDIDATES} 之一（不支持自定义值）， 其他取值抛
     * {@link InvalidArgumentException}（REST 层映射 400）。 通过校验的列表按候选固定顺序去重、排序后返回（存储归一化，保持 JSON 列表形态）。
     */
    public static List<String> validateThinkingLevels(List<String> levels) {
        if (levels == null) {
            return null;
        }
        List<String> normalized = new ArrayList<>();
        for (String level : levels) {
            if (level == null || level.trim().isEmpty()) {
                throw new InvalidArgumentException("候选思考强度存在空值");
            }
            String value = level.trim();
            if (!THINKING_LEVEL_CANDIDATES.contains(value)) {
                throw new InvalidArgumentException(String.format("候选思考强度取值不合法：%s（只允许 %s，不支持自定义值）",
                        value, String.join("/", THINKING_LEVEL_CANDIDATES)));
            }
            if (!normalized.contains(value)) {
                normalized.add(value);
            }
        }
        normalized.sort(Comparator.comparingInt(THINKING_LEVEL_CANDIDATES::indexOf));
        return normalized;
    }

    public String keyDecrypt() {
        return AESEncryptionUtil.aesDecryptECB(getApiKey());
    }
}
