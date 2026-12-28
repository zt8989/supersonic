package com.tencent.supersonic.common.e2e;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * e2e LLM 回放/录制开关（{@link E2eLlmMode#CONFIG_KEY} 系列配置项）。
 *
 * <p>
 * Spring Boot 标准绑定：application.yaml / application-&lt;profile&gt;.yaml（spring profile 覆盖）、 启动参数
 * {@code --s2.e2e.llm.mode=replay}、环境变量 {@code S2_E2E_LLM_MODE}（relaxed binding）均可。 默认
 * live，不影响任何现有链路。
 * </p>
 */
@Data
@Component
@ConfigurationProperties(prefix = "s2.e2e.llm")
public class E2eLlmProperties {

    /** live / record / replay，默认 live */
    private E2eLlmMode mode = E2eLlmMode.LIVE;

    /**
     * 金样（golden fixtures）目录，replay 读取 / record 写入共用。默认取仓库内路径
     * {@code ./scripts/e2e/fixtures/llm}（相对工作目录）；独立验收部署时用环境变量 {@code S2_E2E_LLM_FIXTURES_DIR}
     * 指到金样目录。
     */
    private String fixturesDir = "./scripts/e2e/fixtures/llm";
}
