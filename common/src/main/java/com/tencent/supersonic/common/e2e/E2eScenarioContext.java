package com.tencent.supersonic.common.e2e;

import org.apache.commons.lang3.StringUtils;

/**
 * e2e 场景 key 上下文：HTTP 请求头 {@code X-E2E-Scenario} 经 {@link E2eScenarioFilter} 读入请求线程， 由 LLM
 * 客户端包装层（{@link E2eLlmReplaySupport}）在「创建模型实例」时捕获（解析链路存在 parallelStream/独立线程池等线程切换，实例级快照比
 * ThreadLocal 透传更稳），用于 replay 按场景匹配金样。
 *
 * <p>
 * AG-UI 流式链路在独立线程池执行解析（ChatStreamServiceImpl.STREAM_EXECUTOR），提交任务时需把 HTTP 线程上的场景 key 一次性带入工作线程（见该类
 * stream() 的传播）。
 * </p>
 */
public final class E2eScenarioContext {

    /** e2e 场景透传请求头；e2e 用例显式携带，服务端原样透传到大模型调用层 */
    public static final String HEADER = "X-E2E-Scenario";

    private static final ThreadLocal<String> SCENARIO = new ThreadLocal<>();

    private E2eScenarioContext() {}

    public static void set(String scenario) {
        SCENARIO.set(StringUtils.trimToNull(scenario));
    }

    /** 当前线程的场景 key；未设置/为空返回 null */
    public static String get() {
        return SCENARIO.get();
    }

    public static void clear() {
        SCENARIO.remove();
    }

    /** 在「有场景」的线程上一次性快照，用于跨线程任务提交前捕获 */
    public static String capture() {
        return SCENARIO.get();
    }
}
