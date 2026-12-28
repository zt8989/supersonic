package com.tencent.supersonic.common.e2e;

import com.tencent.supersonic.common.util.ContextUtils;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import lombok.extern.slf4j.Slf4j;

/**
 * LLM 客户端边界（ModelProvider）接入点：按 {@code s2.e2e.llm.mode} 把 live 模型包装成 record/replay
 * 形态。包装在「模型实例创建」时捕获当前线程的场景 key （{@link E2eScenarioContext}），因此解析链路后续的 parallelStream/线程池切换不影响匹配。
 */
@Slf4j
public final class E2eLlmReplaySupport {

    private static volatile E2eLlmFixtureStore sharedStore;

    private E2eLlmReplaySupport() {}

    public static E2eLlmMode currentMode() {
        try {
            E2eLlmProperties properties = ContextUtils.getBean(E2eLlmProperties.class);
            return properties != null ? properties.getMode() : E2eLlmMode.LIVE;
        } catch (Exception absent) {
            // 无 Spring 上下文（个别单测直连 ModelProvider）：保持 live 语义
            return E2eLlmMode.LIVE;
        }
    }

    public static E2eLlmFixtureStore fixtureStore() {
        if (sharedStore != null) {
            return sharedStore;
        }
        synchronized (E2eLlmReplaySupport.class) {
            if (sharedStore == null) {
                String dir = "./scripts/e2e/fixtures/llm";
                try {
                    E2eLlmProperties properties = ContextUtils.getBean(E2eLlmProperties.class);
                    if (properties != null && properties.getFixturesDir() != null) {
                        dir = properties.getFixturesDir();
                    }
                } catch (Exception absent) {
                    // 默认仓库路径
                }
                sharedStore = new E2eLlmFixtureStore(java.nio.file.Paths.get(dir));
            }
            return sharedStore;
        }
    }

    /** 仅供单测注入独立目录的 store（@After 恢复置 null） */
    public static void setSharedStoreForTest(E2eLlmFixtureStore store) {
        sharedStore = store;
    }

    /** 同步模型包装：live 原样返回，record/replay 返回包装实例 */
    public static ChatModel wrapChatModel(ChatModel inner) {
        E2eLlmMode mode = currentMode();
        if (mode == E2eLlmMode.LIVE) {
            return inner;
        }
        return new E2eReplayChatModel(inner, mode, fixtureStore(), E2eScenarioContext.get());
    }

    /** 流式模型包装：live 原样返回（含 null 透传），record/replay 返回包装实例 */
    public static StreamingChatModel wrapStreamingModel(StreamingChatModel inner) {
        if (inner == null) {
            return null;
        }
        E2eLlmMode mode = currentMode();
        if (mode == E2eLlmMode.LIVE) {
            return inner;
        }
        return new E2eReplayStreamingChatModel(inner, mode, fixtureStore(),
                E2eScenarioContext.get());
    }
}
