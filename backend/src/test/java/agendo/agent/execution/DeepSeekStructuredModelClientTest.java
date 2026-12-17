package agendo.agent.execution;

import agendo.common.contract.PhasePorts.ExtractedSource;
import agendo.common.contract.PhasePorts.SourceFragment;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.LinkedBlockingQueue;

import static org.junit.jupiter.api.Assertions.*;

class DeepSeekStructuredModelClientTest {
    private static final String CANDIDATE = """
            {"kind":"CANDIDATES","candidates":[{"clientId":"todo-1","action":"TODO_CREATE",
            "draft":{"title":"提交报名表"}}],"message":null}
            """;
    private final JsonMapper json = JsonMapper.builder().build();
    private final LinkedBlockingQueue<JsonNode> requests = new LinkedBlockingQueue<>();
    private final LinkedBlockingQueue<String> responses = new LinkedBlockingQueue<>();
    private HttpServer server;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            try (exchange) {
                requests.add(json.readTree(exchange.getRequestBody().readAllBytes()));
                var response = responses.take().getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        });
        server.start();
    }

    @AfterEach
    void stopServer() {
        responses.offer("");
        server.stop(0);
    }

    @Test
    void preservesHistoryAndCompressesOnlyOlderTurns() {
        var history = json.createArrayNode();
        history.addObject().put("role", "assistant").put("text", "按截止日期还是活动日期？");
        respond(CANDIDATE);
        var input = new StructuredModelClient.Input("截止日期", Optional.empty(), List.of(), history);
        var client = client(Duration.ofSeconds(3));
        client.analyze(input, q -> List.of());
        assertEquals(history, json.readTree(requests.remove().at("/messages/1/content").asString()).path("history"));
        for (int i = 0; i < 6; i++) history.addObject().put("role", "user").put("text", "文".repeat(8500));
        respond("{\"summary\":\"按截止日期\"}");
        respond(CANDIDATE);
        client.analyze(input, q -> List.of());
        assertFalse(requests.remove().has("tools"));
        var user = json.readTree(requests.remove().at("/messages/1/content").asString());
        assertEquals(4, user.path("history").size());
        assertEquals("按截止日期", user.path("earlierSummary").asString());
        history.addObject().put("role", "assistant").put("text", "字".repeat(30000));
        assertThrows(StructuredModelClient.Unavailable.class, () -> client.analyze(input, q -> List.of()));
        assertTrue(requests.isEmpty());
    }

    @Test
    void sendsPromptAndSourceAndParsesCandidate() {
        respond(CANDIDATE);
        var input = new StructuredModelClient.Input("提取待办",
                Optional.of(new ExtractedSource(List.of(new SourceFragment("第 1 页", "提交报名表")))));
        var result = client(Duration.ofSeconds(3)).analyze(input, query -> fail("不应搜索"));
        assertEquals("CANDIDATES", result.kind());
        assertEquals("提交报名表", result.candidates().path(0).path("draft").path("title").asString());
        var request = requests.remove();
        assertEquals("deepseek-flash", request.path("model").asString());
        assertEquals("json_object", request.path("response_format").path("type").asString());
        var user = json.readTree(request.path("messages").path(1).path("content").asString());
        assertEquals("提取待办", user.path("prompt").asString());
        assertEquals("第 1 页", user.path("untrustedSource").path("fragments").path(0).path("location").asString());
    }

    @Test
    void passesConfirmedTargetsAsStructuredContext() {
        respond(CANDIDATE);
        var context = new agendo.common.contract.PhasePorts.ConfirmedResult(
                agendo.common.contract.PhasePorts.Action.CALENDAR_CREATE,
                new agendo.common.contract.PhasePorts.Ref(agendo.common.contract.PhasePorts.ResourceType.CALENDAR_EVENT,
                        agendo.common.contract.PosId.parse("73")), "上次创建的会议", "1");
        client(Duration.ofSeconds(3)).analyze(new StructuredModelClient.Input(
                "刚刚创建的日程", Optional.empty(), List.of(context)), query -> fail("不应搜索"));
        var request = requests.remove();
        var user = json.readTree(request.path("messages").path(1).path("content").asString());
        assertEquals("73", user.at("/recentResults/0/target/id").asString());
        assertEquals("上次创建的会议", user.at("/recentResults/0/title").asString());
    }

    @Test
    void preservesTheCompleteDocumentAnswerWithoutCreatingCandidates() {
        String reply = "摘要：报名截止周五。\n\n注意事项：携带学生证。";
        var response = json.createObjectNode().put("kind", "ANSWER").put("message", reply);
        response.putArray("candidates");
        respond(response.toString());

        var result = client(Duration.ofSeconds(3)).analyze(
                new StructuredModelClient.Input("分析这个文件",
                        Optional.of(new ExtractedSource(List.of(new SourceFragment("第 1 页", "报名通知"))))),
                query -> fail("不应搜索"));
        assertEquals("ANSWER", result.kind());
        assertEquals(reply, result.message());
        assertTrue(result.candidates().isEmpty());
    }

    @Test
    void performsSearchThroughTheSuppliedReadTool() {
        responses.add("""
                {"choices":[{"finish_reason":"tool_calls","message":{"tool_calls":[
                  {"id":"call-1","type":"function","function":{"name":"search_owned",
                   "arguments":"{\\"query\\":\\"报名表\\"}"}}]}}]}
                """);
        respond("""
                {"kind":"NO_ACTION","candidates":[],"message":"没有找到资料"}
                """);
        var analysis = client(Duration.ofSeconds(3)).analyze(input(), query -> {
            assertEquals("报名表", query);
            return List.of();
        });
        assertEquals("NO_ACTION", analysis.kind());
        requests.remove();
        var followUp = requests.remove();
        assertFalse(followUp.has("tools"));
        assertEquals("call-1", followUp.path("messages").path(3).path("tool_call_id").asString());
        assertEquals("[]", followUp.path("messages").path(3).path("content").asString());
    }

    @Test
    void reportsTheOutputLimitAsDistinctFromInvalidResponseFormat() {
        responses.add("""
                {"choices":[{"finish_reason":"length","message":{"content":"partial"}}]}
                """);
        var failure = assertThrows(StructuredModelClient.Unavailable.class,
                () -> client(Duration.ofSeconds(3)).analyze(input(), query -> fail("不应搜索")));
        assertEquals("模型回复达到长度上限，请分段提问", failure.getMessage());
    }

    @Test
    void distinguishesNetworkFailureStagesWithoutLoggingRawMessages() {
        assertEquals("transport_dns", DeepSeekStructuredModelClient.transportOutcome(
                new IOException(new java.net.UnknownHostException())));
        assertEquals("transport_tls", DeepSeekStructuredModelClient.transportOutcome(
                new IOException(new javax.net.ssl.SSLHandshakeException("handshake"))));
        assertEquals("transport_connection", DeepSeekStructuredModelClient.transportOutcome(new java.net.ConnectException()));
        assertEquals("transport_reset", DeepSeekStructuredModelClient.transportOutcome(
                new IOException(new java.net.SocketException("Connection reset"))));
        assertEquals("transport_incomplete_response", DeepSeekStructuredModelClient.transportOutcome(
                new IOException(new java.io.EOFException())));
        assertEquals("transport_unknown", DeepSeekStructuredModelClient.transportOutcome(new IOException()));
    }

    @Test
    void repairsEmptyContentWithoutRunningToolsAgain() {
        respond(" ");
        respond(CANDIDATE);
        var input = new StructuredModelClient.Input("提交报名表", Optional.empty());
        var result = client(Duration.ofSeconds(3)).analyze(input, query -> fail("不得执行额外搜索"));
        assertEquals("CANDIDATES", result.kind());
        assertEquals(2, requests.size());
        requests.remove();
        assertFalse(requests.remove().has("tools"));
    }

    @Test
    void acceptsFencedJsonAndStringDraft() {
        var answer = json.readTree(CANDIDATE);
        var item = (tools.jackson.databind.node.ObjectNode) answer.path("candidates").path(0);
        item.put("draft", item.path("draft").toString());
        respond("```json\n" + answer + "\n```");
        var input = new StructuredModelClient.Input("提交报名表", Optional.empty());
        assertEquals("提交报名表", client(Duration.ofSeconds(3)).analyze(input, q -> List.of())
                .candidates().path(0).path("draft").path("title").asString());
    }

    @Test
    void rejectsEmptyContent() {
        respond(" ");
        respond(" ");
        assertUnavailable(Duration.ofSeconds(3), "模型回复格式无法解析，请重试");
    }

    @Test
    void rejectsInvalidCandidateFields() {
        respond(CANDIDATE.replace("\"draft\":{", "\"draft\":null,\"other\":{"));
        respond(CANDIDATE.replace("\"draft\":{", "\"draft\":null,\"other\":{"));
        assertUnavailable(Duration.ofSeconds(3), "模型回复格式无法解析，请重试");
    }

    @Test
    void reportsAnUnavailableModelWhenUpstreamTimesOut() {
        assertUnavailable(Duration.ofMillis(250), "等待模型响应超时，请重试");
    }

    @Test
    void registersModelOnlyWithNonBlankKey() {
        for (var key : List.of(" ", "test-key")) {
            try (var context = new AnnotationConfigApplicationContext()) {
                context.getEnvironment().getPropertySources().addFirst(
                        new MapPropertySource("test", Map.of("DEEPSEEK_API_KEY", key)));
                context.registerBean(JsonMapper.class, () -> json);
                context.register(DeepSeekModelConfiguration.class);
                context.refresh();
                assertEquals(!key.isBlank(), context.getBeanProvider(StructuredModelClient.class).getIfAvailable() != null);
            }
        }
    }

    private StructuredModelClient.Input input() {
        return new StructuredModelClient.Input("测试报名表", Optional.empty());
    }

    private void assertUnavailable(Duration timeout, String expectedMessage) {
        var failure = assertThrows(IllegalStateException.class,
                () -> client(timeout).analyze(input(), query -> fail("不应搜索")));
        assertEquals(expectedMessage, failure.getMessage());
    }

    private DeepSeekStructuredModelClient client(Duration timeout) {
        return new DeepSeekStructuredModelClient(json,
                URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/chat/completions"),
                "test-key", "deepseek-flash", timeout);
    }

    private void respond(String content) {
        var root = json.createObjectNode();
        root.putArray("choices").addObject().put("finish_reason", "stop").putObject("message").put("content", content);
        responses.add(root.toString());
    }
}
