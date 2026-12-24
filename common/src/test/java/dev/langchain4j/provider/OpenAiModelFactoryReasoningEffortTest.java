package dev.langchain4j.provider;

import com.sun.net.httpserver.HttpServer;
import com.tencent.supersonic.common.pojo.ChatModelConfig;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 思考强度透传规则（请求体断言，自建 HTTP mock 捕获 OpenAI 兼容请求）： reasoningEffort=minimal/xhigh/自定义值 原样出现在请求体
 * reasoning_effort； off 不出现（不发送 reasoning_effort）。流式与非流式两条路径都覆盖。
 */
class OpenAiModelFactoryReasoningEffortTest {

    private static HttpServer server;
    private static final List<String> capturedBodies = new CopyOnWriteArrayList<>();
    private static String baseUrl;

    @BeforeAll
    static void startMock() throws IOException {
        server = HttpServer.create(new InetSocketAddress(0), 0);
        // 非流式：普通 JSON 响应
        server.createContext("/v1/chat/completions", exchange -> {
            String body =
                    new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            capturedBodies.add(body);
            boolean stream = body.contains("\"stream\":true");
            byte[] response;
            if (stream) {
                exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
                response = ("data: {\"id\":\"c1\",\"object\":\"chat.completion.chunk\","
                        + "\"created\":1,\"model\":\"m\",\"choices\":[{\"index\":0,"
                        + "\"delta\":{\"content\":\"hi\"},\"finish_reason\":null}]}\n\n"
                        + "data: {\"id\":\"c1\",\"object\":\"chat.completion.chunk\","
                        + "\"created\":1,\"model\":\"m\",\"choices\":[{\"index\":0,"
                        + "\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n" + "data: [DONE]\n\n")
                                .getBytes(StandardCharsets.UTF_8);
            } else {
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                response = ("{\"id\":\"c1\",\"object\":\"chat.completion\",\"created\":1,"
                        + "\"model\":\"m\",\"choices\":[{\"index\":0,\"message\":{"
                        + "\"role\":\"assistant\",\"content\":\"hi\"},\"finish_reason\":\"stop\"}],"
                        + "\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":1,\"total_tokens\":2}}")
                                .getBytes(StandardCharsets.UTF_8);
            }
            exchange.sendResponseHeaders(200, response.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(response);
            }
        });
        server.start();
        baseUrl = "http://localhost:" + server.getAddress().getPort() + "/v1";
    }

    @AfterAll
    static void stopMock() {
        server.stop(0);
    }

    private static ChatModelConfig config(String reasoningEffort) {
        ChatModelConfig config = ChatModelConfig.builder().provider("OPEN_AI").baseUrl(baseUrl)
                .apiKey("sk-test").modelName("gpt-5").temperature(0.0).timeOut(30L).build();
        config.setReasoningEffort(reasoningEffort);
        return config;
    }

    private static void assertEffort(String effort, boolean streaming, boolean expectPresent)
            throws InterruptedException {
        int before = capturedBodies.size();
        if (streaming) {
            StreamingChatModel model = (StreamingChatModel) new OpenAiModelFactory()
                    .createChatStreamingModel(config(effort));
            CountDownLatch done = new CountDownLatch(1);
            model.chat(Collections.singletonList(UserMessage.from("hi")),
                    new StreamingChatResponseHandler() {
                        @Override
                        public void onPartialResponse(String token) {}

                        @Override
                        public void onCompleteResponse(ChatResponse response) {
                            done.countDown();
                        }

                        @Override
                        public void onError(Throwable t) {
                            done.countDown();
                        }
                    });
            assertThat(done.await(30, TimeUnit.SECONDS)).isTrue();
        } else {
            ChatModel model = new OpenAiModelFactory().createChatModel(config(effort));
            model.chat("hi");
        }
        for (int i = 0; i < 100 && capturedBodies.size() <= before; i++) {
            TimeUnit.MILLISECONDS.sleep(50);
        }
        assertThat(capturedBodies.size()).isGreaterThan(before);
        // langchain4j 序列化是带空格的 pretty JSON，比对前去掉空白
        String body = capturedBodies.get(capturedBodies.size() - 1).replaceAll("\\s", "");
        if (expectPresent) {
            assertThat(body).contains("\"reasoning_effort\":\"" + effort + "\"");
        } else {
            assertThat(body).doesNotContain("reasoning_effort");
        }
        if (streaming) {
            assertThat(body).contains("\"stream\":true");
        }
    }

    @Test
    void minimalPassedThroughNonStreaming() throws Exception {
        assertEffort("minimal", false, true);
    }

    @Test
    void xhighPassedThroughStreaming() throws Exception {
        assertEffort("xhigh", true, true);
    }

    @Test
    void maxPassedThroughNonStreaming() throws Exception {
        assertEffort("max", false, true);
    }

    @Test
    void maxPassedThroughStreaming() throws Exception {
        assertEffort("max", true, true);
    }

    @Test
    void customValuePassedThroughNonStreaming() throws Exception {
        assertEffort("gpt-5.1_none", false, true);
    }

    @Test
    void customValuePassedThroughStreaming() throws Exception {
        assertEffort("vendor_custom_high", true, true);
    }

    @Test
    void offOmittedNonStreaming() throws Exception {
        assertEffort("off", false, false);
    }

    @Test
    void offOmittedStreaming() throws Exception {
        assertEffort("off", true, false);
    }
}
