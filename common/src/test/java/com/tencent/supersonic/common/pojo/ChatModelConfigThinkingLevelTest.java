package com.tencent.supersonic.common.pojo;

import com.tencent.supersonic.common.pojo.exception.InvalidArgumentException;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 可选思考强度候选扩展（off/minimal/low/medium/high/xhigh + 自定义值）的校验规则：非空、 小写字母数字与
 * -/_、不允许重复（含与内置候选重复）；自定义项原样保留。
 */
class ChatModelConfigThinkingLevelTest {

    @Test
    void candidatesContainNewLevels() {
        assertThat(ChatModelConfig.THINKING_LEVEL_CANDIDATES).containsExactly("off", "minimal",
                "low", "medium", "high", "xhigh");
    }

    @Test
    void builtinCandidatesPass() {
        List<String> levels = ChatModelConfig.validateThinkingLevels(
                Arrays.asList("off", "minimal", "low", "medium", "high", "xhigh"));
        assertThat(levels).containsExactly("off", "minimal", "low", "medium", "high", "xhigh");
    }

    @Test
    void customLevelsPassAsIs() {
        List<String> levels = ChatModelConfig
                .validateThinkingLevels(Arrays.asList("low", "gpt51_none", "o4-mini_high"));
        assertThat(levels).containsExactly("low", "gpt51_none", "o4-mini_high");
    }

    @Test
    void nullAndBlankAllowed() {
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

    @Test
    void illegalCharacterRejected() {
        assertThatThrownBy(() -> ChatModelConfig.validateThinkingLevels(Arrays.asList("High")))
                .isInstanceOf(InvalidArgumentException.class).hasMessageContaining("不合法");
        assertThatThrownBy(
                () -> ChatModelConfig.validateThinkingLevels(Arrays.asList("low medium")))
                        .isInstanceOf(InvalidArgumentException.class).hasMessageContaining("不合法");
        assertThatThrownBy(() -> ChatModelConfig.validateThinkingLevels(Arrays.asList("级别高")))
                .isInstanceOf(InvalidArgumentException.class).hasMessageContaining("不合法");
    }

    @Test
    void duplicateRejected() {
        assertThatThrownBy(
                () -> ChatModelConfig.validateThinkingLevels(Arrays.asList("low", "low")))
                        .isInstanceOf(InvalidArgumentException.class).hasMessageContaining("重复");
        // 自定义值与内置候选重复同样拒绝
        assertThatThrownBy(
                () -> ChatModelConfig.validateThinkingLevels(Arrays.asList("low", "high", "high")))
                        .isInstanceOf(InvalidArgumentException.class).hasMessageContaining("重复");
    }
}
