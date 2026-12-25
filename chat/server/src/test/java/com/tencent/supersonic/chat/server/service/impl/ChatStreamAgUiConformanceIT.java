package com.tencent.supersonic.chat.server.service.impl;

import com.agui.community.client.HttpAgent;
import com.agui.community.core.agent.RunAgentInput;
import com.agui.community.core.event.CustomEvent;
import com.agui.community.core.event.Event;
import com.agui.community.core.serialization.Serializer;
import com.agui.community.core.tool.Tool;
import com.tencent.supersonic.chat.server.stream.AgUiSerializer;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * AG-UI 一致性集成测试（java-client HttpAgent 订阅真实端点）： 用官方 java-client 的 HttpAgent 以
 * Flow.Publisher&lt;Event&gt; 消费真实 /api/chat/query/stream， 断言事件序列与载荷与官方 SDK 完全兼容（与 TS
 * 侧 @ag-ui/client e2e 形成双侧验收）。
 *
 * <p>
 * 需要真实实例：{@code mvn test -Dtest=ChatStreamAgUiConformanceIT -Dagui.it.url=http://localhost:9080
 * -Dagui.it.user=e2e_bot -Dagui.it.password=... -Dagui.it.agentId=6}；未提供 agui.it.url 时跳过。
 * </p>
 */
class ChatStreamAgUiConformanceIT {

    private static final String URL = System.getProperty("agui.it.url");
    private static final String USER = System.getProperty("agui.it.user", "e2e_bot");
    private static final String PASSWORD = System.getProperty("agui.it.password", "123456");
    private static final String AGENT_ID = System.getProperty("agui.it.agentId", "6");
    private static final String QUESTION = System.getProperty("agui.it.question", "各公司名称的探测金额是多少");

    private final Serializer serializer = new AgUiSerializer();

    private String login() throws Exception {
        // 前端登录发送的是 encryptPassword(password)（CryptoJS AES-ECB，key=supersonic@2024，
        // 15 字节 key 在 CryptoJS 里按 3 word(96-bit) 调度，Java 标准 JCE 不支持），
        // 后端按 PBKDF2(请求密码串) 对比，所以这里直接传同款密文（由 TS 侧脚本生成）。
        String passwordEnc = System.getProperty("agui.it.passwordEnc",
                System.getProperty("agui.it.password", PASSWORD));
        String body = serializer.serialize(Map.of("name", USER, "password", passwordEnc));
        java.net.http.HttpClient client = java.net.http.HttpClient.newHttpClient();
        java.net.http.HttpRequest request =
                java.net.http.HttpRequest.newBuilder().uri(URI.create(URL + "/api/auth/user/login"))
                        .header("Content-Type", "application/json")
                        .POST(java.net.http.HttpRequest.BodyPublishers.ofString(body)).build();
        String resp =
                client.send(request, java.net.http.HttpResponse.BodyHandlers.ofString()).body();
        Map<String, Object> payload = serializer.deserialize(resp, Map.class);
        Assertions.assertEquals(200, ((Number) payload.get("code")).intValue(), "登录失败：" + resp);
        return String.valueOf(payload.get("data"));
    }

    @Test
    void consumeRealStreamWithJavaClientHttpAgent() throws Exception {
        Assumptions.assumeTrue(URL != null && !URL.isBlank(), "agui.it.url 未提供，跳过真实端点一致性测试");
        String token = login();

        java.net.URI streamUri = java.net.URI.create(URL + "/api/chat/query/stream?access_token="
                + java.net.URLEncoder.encode(token, java.nio.charset.StandardCharsets.UTF_8));
        HttpAgent agent =
                new HttpAgent(streamUri, serializer, java.net.http.HttpClient.newHttpClient(),
                        Runnable::run, java.time.Duration.ofSeconds(120));
        Map<String, Object> forwardedProps = new LinkedHashMap<>();
        forwardedProps.put("queryText", QUESTION);
        forwardedProps.put("chatId", 1);
        forwardedProps.put("agentId", Integer.valueOf(AGENT_ID));
        RunAgentInput input = new RunAgentInput("1", "it-" + System.currentTimeMillis(), null,
                List.of(), List.<Tool>of(), List.of(), forwardedProps);

        List<Event> events = new ArrayList<>();
        List<Throwable> errors = new ArrayList<>();
        CompletableFuture<Void> done = new CompletableFuture<>();
        agent.run(input).subscribe(new java.util.concurrent.Flow.Subscriber<>() {
            @Override
            public void onSubscribe(java.util.concurrent.Flow.Subscription s) {
                s.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(Event item) {
                events.add(item);
            }

            @Override
            public void onError(Throwable throwable) {
                errors.add(throwable);
                done.complete(null);
            }

            @Override
            public void onComplete() {
                done.complete(null);
            }
        });
        done.get(120, TimeUnit.SECONDS);
        Assertions.assertTrue(errors.isEmpty(), "官方 HttpAgent 消费流不应报错：" + errors);

        List<String> types = new ArrayList<>();
        for (Event event : events) {
            types.add(event.type().name());
        }
        Assertions.assertEquals("RUN_STARTED", types.get(0));
        Assertions.assertEquals("RUN_FINISHED", types.get(types.size() - 1));
        Assertions.assertFalse(types.contains("RUN_ERROR"), "不应出现 RUN_ERROR：" + types);
        Assertions.assertTrue(types.contains("STATE_SNAPSHOT"), types.toString());
        Assertions.assertTrue(types.contains("TOOL_CALL_RESULT"), types.toString());
        Assertions.assertTrue(types.contains("STATE_DELTA"), types.toString());

        // CUSTOM(a2ui)：官方 A2UI v1.0 三段消息（createSurface → updateDataModel → updateComponents）
        List<CustomEvent> a2ui = new ArrayList<>();
        for (Event event : events) {
            if (event instanceof CustomEvent custom && "a2ui".equals(custom.name())) {
                a2ui.add(custom);
            }
        }
        Assertions.assertEquals(3, a2ui.size(), "a2ui 消息数：" + types);
        Assertions.assertEquals("1.0", ((Map<?, ?>) a2ui.get(0).value()).get("version"));
        Assertions.assertNotNull(((Map<?, ?>) a2ui.get(0).value()).get("createSurface"));
        Assertions.assertNotNull(((Map<?, ?>) a2ui.get(1).value()).get("updateDataModel"));
        Assertions.assertNotNull(((Map<?, ?>) a2ui.get(2).value()).get("updateComponents"));
    }
}
