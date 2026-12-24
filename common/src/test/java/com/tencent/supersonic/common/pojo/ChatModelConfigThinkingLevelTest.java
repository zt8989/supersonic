package com.tencent.supersonic.common.pojo;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tencent.supersonic.common.pojo.exception.InvalidArgumentException;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 候选思考强度（固定有序下拉多选，不支持自定义）规则：候选固定为 off → minimal → low → medium → high → xhigh → max （xhigh/max
 * 为不同厂商的最大强度命名），其他值一律 400； 通过校验的列表按候选顺序去重、排序归一化。
 */
class ChatModelConfigThinkingLevelTest {

    @Test
    void candidatesFixedAndOrdered() {
        assertThat(ChatModelConfig.THINKING_LEVEL_CANDIDATES).containsExactly("off", "minimal",
                "low", "medium", "high", "xhigh", "max");
    }

    @Test
    void candidatesPassAndNormalizedToCandidateOrder() {
        List<String> levels = ChatModelConfig.validateThinkingLevels(
                Arrays.asList("max", "high", "off", "low", "medium", "xhigh", "minimal"));
        assertThat(levels).containsExactly("off", "minimal", "low", "medium", "high", "xhigh",
                "max");
    }

    @Test
    void duplicatesRemovedAndOrderNormalized() {
        List<String> levels =
                ChatModelConfig.validateThinkingLevels(Arrays.asList("high", "low", "high", "off"));
        assertThat(levels).containsExactly("off", "low", "high");
    }

    @Test
    void nonCandidateValueRejected() {
        assertThatThrownBy(
                () -> ChatModelConfig.validateThinkingLevels(Arrays.asList("low", "gpt51_none")))
                        .isInstanceOf(InvalidArgumentException.class).hasMessageContaining("不合法");
        assertThatThrownBy(() -> ChatModelConfig.validateThinkingLevels(Arrays.asList("none")))
                .isInstanceOf(InvalidArgumentException.class).hasMessageContaining("不合法");
    }

    @Test
    void caseAndFormatVariantsRejected() {
        assertThatThrownBy(() -> ChatModelConfig.validateThinkingLevels(Arrays.asList("High")))
                .isInstanceOf(InvalidArgumentException.class).hasMessageContaining("不合法");
        assertThatThrownBy(
                () -> ChatModelConfig.validateThinkingLevels(Arrays.asList("low medium")))
                        .isInstanceOf(InvalidArgumentException.class).hasMessageContaining("不合法");
        assertThatThrownBy(() -> ChatModelConfig.validateThinkingLevels(Arrays.asList("级别高")))
                .isInstanceOf(InvalidArgumentException.class).hasMessageContaining("不合法");
    }

    @Test
    void nullAndEmptyAllowed() {
        assertThat(ChatModelConfig.validateThinkingLevels(null)).isNull();
        assertThat(ChatModelConfig.validateThinkingLevels(Collections.emptyList())).isEmpty();
    }

    @Test
    void blankValueRejected() {
        assertThatThrownBy(() -> ChatModelConfig.validateThinkingLevels(Arrays.asList("low", "")))
                .isInstanceOf(InvalidArgumentException.class).hasMessageContaining("空值");
        assertThatThrownBy(() -> ChatModelConfig.validateThinkingLevels(Arrays.asList("  ")))
                .isInstanceOf(InvalidArgumentException.class).hasMessageContaining("空值");
    }

    /** 反序列化兼容：thinkingLevels 以空字符串提交不再 JSON parse error，归一为 null */
    @Test
    void emptyStringDeserializedToNull() throws Exception {
        ChatModelConfig config =
                new ObjectMapper().readValue("{\"thinkingLevels\":\"\"}", ChatModelConfig.class);
        assertThat(config.getThinkingLevels()).isNull();
    }

    /** 反序列化兼容：thinkingLevels 以单个字符串提交归一为单元素列表 */
    @Test
    void singleStringDeserializedToList() throws Exception {
        ChatModelConfig config = new ObjectMapper().readValue("{\"thinkingLevels\":\"high\"}",
                ChatModelConfig.class);
        assertThat(config.getThinkingLevels()).containsExactly("high");
    }

    /** 正常形态：JSON 数组反序列化不变 */
    @Test
    void arrayDeserializedAsList() throws Exception {
        ChatModelConfig config = new ObjectMapper()
                .readValue("{\"thinkingLevels\":[\"high\",\"off\"]}", ChatModelConfig.class);
        assertThat(config.getThinkingLevels()).containsExactly("high", "off");
    }
}
