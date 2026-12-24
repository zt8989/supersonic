package com.tencent.supersonic.common.pojo;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.tencent.supersonic.common.pojo.exception.InvalidArgumentException;
import com.tencent.supersonic.common.util.AESEncryptionUtil;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.io.Serializable;
import java.util.Arrays;
import java.util.Collections;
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
     * 可选思考强度多选（模型管理页配置）。候选值见 {@link #THINKING_LEVEL_CANDIDATES}； 为空/未配置 =
     * 该模型不启用思考强度选项，助理侧不展示思考强度下拉。随 config 持久化于 s2_chat_model.config JSON。
     */
    private List<String> thinkingLevels;
    /**
     * 本次调用生效的思考强度（运行期由助理的 ChatApp.thinkingLevel 注入），仅传递给底层模型，不持久化。 取值约定：OpenAI 兼容接口映射为
     * reasoning_effort（langchain4j 1.0.1 原生支持）。
     */
    @JsonIgnore
    private String reasoningEffort;

    /**
     * 思考强度候选值：off=关闭思考（等价于不发送 reasoning_effort）；minimal/low/medium/high/xhigh=思考力度档位。 注意：OpenAI 的
     * reasoning_effort 合法取值随模型变化（gpt-5: low/medium/high；gpt-5.1: minimal/none； gpt-5.1-codemax:
     * xhigh），其他厂商（兼容 OpenAI 协议）也可能有自己的取值， 因此除候选外还允许自定义值（小写字母数字与 -/_，见
     * {@link #THINKING_LEVEL_PATTERN}）， 自定义项原样透传 reasoning_effort。
     */
    public static final List<String> THINKING_LEVEL_CANDIDATES =
            Arrays.asList("off", "minimal", "low", "medium", "high", "xhigh");

    /** 自定义思考强度的合法取值：非空、小写字母数字与 -/_ */
    public static final String THINKING_LEVEL_PATTERN = "^[a-z0-9_-]+[a-z0-9_-]*$";

    /**
     * 校验并规范化可选思考强度列表：每个取值非空且匹配 {@link #THINKING_LEVEL_PATTERN} （内置候选
     * off/minimal/low/medium/high/xhigh 均满足该模式，其余为自定义值原样保存）； 列表内不允许重复（含与内置候选重复的自定义值）。不合法时抛
     * {@link InvalidArgumentException}（REST 层映射 400）。
     *
     * @return 原顺序的去空校验后的列表（值本身不改写，自定义项原样保留）
     */
    public static List<String> validateThinkingLevels(List<String> levels) {
        if (levels == null) {
            return null;
        }
        for (String level : levels) {
            if (level == null || level.trim().isEmpty()) {
                throw new InvalidArgumentException("可选思考强度存在空值");
            }
            if (!level.matches(THINKING_LEVEL_PATTERN)) {
                throw new InvalidArgumentException(
                        String.format("可选思考强度取值不合法：%s（只允许小写字母数字与 -/_）", level));
            }
        }
        List<String> duplicates =
                levels.stream().distinct().filter(level -> Collections.frequency(levels, level) > 1)
                        .collect(Collectors.toList());
        if (!duplicates.isEmpty()) {
            throw new InvalidArgumentException(String.format("可选思考强度存在重复值：%s", duplicates));
        }
        return levels;
    }

    public String keyDecrypt() {
        return AESEncryptionUtil.aesDecryptECB(getApiKey());
    }
}
