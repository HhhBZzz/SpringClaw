package com.springclaw.testsupport;

import com.springclaw.testsupport.ScriptedModelServer.RecordedRequest;
import com.springclaw.testsupport.ScriptedModelServer.Reply;
import com.springclaw.testsupport.ScriptedModelServer.StreamPiece;
import com.springclaw.testsupport.ScriptedModelServer.Usage;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

class ScriptedModelServerTest {

    private static final String CHAT_PATH = "/v1/chat/completions";
    private static final String CHAT_BODY = "{\"model\":\"any\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}";
    private static final String STREAM_BODY = "{\"stream\":true,\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}";

    private final HttpClient client = HttpClient.newHttpClient();

    @Test
    void answersNonStreamingCompletion() throws Exception {
        try (ScriptedModelServer server = ScriptedModelServer.start(ScriptedModelServer.answer("你好"))) {
            HttpResponse<String> response = post(server, CHAT_PATH, CHAT_BODY);

            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.headers().firstValue("Content-Type")).contains("application/json");
            assertThat(response.body())
                .contains("\"content\":\"你好\"")
                .contains("\"finish_reason\":\"stop\"")
                .contains("\"id\":\"chatcmpl-scripted\"")
                .contains("\"object\":\"chat.completion\"")
                .contains("\"created\":")
                .contains("\"model\":\"scripted-model\"")
                .contains("\"usage\":{\"prompt_tokens\":11,\"completion_tokens\":7,\"total_tokens\":18}");

            assertThat(server.requestCount()).isEqualTo(1);
            RecordedRequest recorded = server.requests().get(0);
            assertThat(recorded.path()).isEqualTo(CHAT_PATH);
            assertThat(recorded.headers()).containsEntry("authorization", "Bearer k");
            assertThat(recorded.body()).isEqualTo(CHAT_BODY);
            assertThat(recorded.stream()).isFalse();
        }
    }

    @Test
    void streamsPiecesWithUsageAndDoneMarker() throws Exception {
        Reply reply = ScriptedModelServer.stream(
            StreamPiece.reasoning("先想"),
            StreamPiece.content("你"),
            StreamPiece.contentAfter(0, "好"));
        try (ScriptedModelServer server = ScriptedModelServer.start(reply)) {
            HttpResponse<String> response = post(server, CHAT_PATH,
                "{\"stream\":true,\"include_usage\":true,\"messages\":[]}");

            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.headers().firstValue("Content-Type")).contains("text/event-stream");
            assertThat(response.body())
                .containsSubsequence(
                    "\"delta\":{\"reasoning_content\":\"先想\"}",
                    "\"delta\":{\"content\":\"你\"}",
                    "\"delta\":{\"content\":\"好\"}",
                    "\"delta\":{},\"finish_reason\":\"stop\"",
                    "\"choices\":[],\"usage\":{\"prompt_tokens\":11,\"completion_tokens\":7,\"total_tokens\":18}")
                .endsWith("data: [DONE]\n\n");
            assertThat(server.requests().get(0).stream()).isTrue();
        }
    }

    @Test
    void cutStreamHasNoFinishReasonNorDoneMarker() throws Exception {
        Reply reply = ScriptedModelServer.streamCut(StreamPiece.content("半截"), StreamPiece.content("回答"));
        try (ScriptedModelServer server = ScriptedModelServer.start(reply)) {
            HttpResponse<InputStream> response = client.send(
                request(server, CHAT_PATH, STREAM_BODY), HttpResponse.BodyHandlers.ofInputStream());

            String arrived = readWhatArrives(response.body());

            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(arrived)
                .contains("\"content\":\"半截\"", "\"content\":\"回答\"")
                .doesNotContain("\"finish_reason\":\"", "[DONE]");
        }
    }

    @Test
    void servesEmbeddingsOnVersionedPath() throws Exception {
        try (ScriptedModelServer server = ScriptedModelServer.start()) {
            HttpResponse<String> response = post(server, "/v1/embeddings", "{\"model\":\"any\",\"input\":\"hi\"}");

            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.body())
                .contains("\"embedding\":[0.1,0.2,0.3,0.4]")
                .contains("\"model\":\"scripted-embedding\"");
        }
    }

    @Test
    void recordsRequestsAndRepeatsLastReply() throws Exception {
        try (ScriptedModelServer server = ScriptedModelServer.start(
                 ScriptedModelServer.answer("第一条"), ScriptedModelServer.answer("第二条"))) {
            String first = post(server, CHAT_PATH, CHAT_BODY).body();
            String second = post(server, CHAT_PATH, STREAM_BODY).body();
            String third = post(server, CHAT_PATH, CHAT_BODY).body();

            assertThat(first).contains("\"content\":\"第一条\"");
            assertThat(second).contains("\"content\":\"第二条\"");
            assertThat(third).contains("\"content\":\"第二条\"").doesNotContain("第一条");
            assertThat(server.requestCount()).isEqualTo(3);
            assertThat(server.requests()).extracting(RecordedRequest::stream).containsExactly(false, true, false);
        }
    }

    @Test
    void answersToolCallWithNullContentAndToolCalls() throws Exception {
        Reply reply = ScriptedModelServer.toolCall("call_1", "get_weather", "{\"city\":\"北京\"}");
        try (ScriptedModelServer server = ScriptedModelServer.start(reply)) {
            HttpResponse<String> response = post(server, CHAT_PATH, CHAT_BODY);

            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.body())
                .contains("\"message\":{\"role\":\"assistant\",\"content\":null,\"tool_calls\":[{\"id\":\"call_1\","
                    + "\"type\":\"function\",\"function\":{\"name\":\"get_weather\","
                    + "\"arguments\":\"{\\\"city\\\":\\\"北京\\\"}\"}}]}")
                .contains("\"finish_reason\":\"tool_calls\"")
                .contains("\"usage\":{\"prompt_tokens\":11,\"completion_tokens\":7,\"total_tokens\":18}");
        }
    }

    @Test
    void streamsToolCallFrameThenToolCallsFinishThenDone() throws Exception {
        Reply reply = ScriptedModelServer.toolCall("call_1", "get_weather", "{}");
        try (ScriptedModelServer server = ScriptedModelServer.start(reply)) {
            HttpResponse<String> response = post(server, CHAT_PATH, STREAM_BODY);

            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.headers().firstValue("Content-Type")).contains("text/event-stream");
            assertThat(response.body())
                .containsSubsequence(
                    "\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_1\",\"type\":\"function\","
                        + "\"function\":{\"name\":\"get_weather\",\"arguments\":\"{}\"}}]},\"finish_reason\":null",
                    "\"delta\":{},\"finish_reason\":\"tool_calls\"",
                    "data: [DONE]")
                .doesNotContain("\"content\":");
        }
    }

    @Test
    void carriesToolCallReasoningInBothModes() throws Exception {
        Reply reply = ScriptedModelServer.toolCallWithReasoning("call_2", "search", "{\"q\":\"x\"}", "先想想");
        try (ScriptedModelServer server = ScriptedModelServer.start(reply)) {
            assertThat(post(server, CHAT_PATH, CHAT_BODY).body())
                .contains("\"message\":{\"role\":\"assistant\",\"content\":null,\"reasoning_content\":\"先想想\","
                    + "\"tool_calls\":[{\"id\":\"call_2\"");

            assertThat(post(server, CHAT_PATH, STREAM_BODY).body())
                .containsSubsequence(
                    "\"delta\":{\"reasoning_content\":\"先想想\"}",
                    "\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_2\"",
                    "\"delta\":{},\"finish_reason\":\"tool_calls\"",
                    "data: [DONE]");
        }
    }

    @Test
    void returnsFailureWithOriginalStatusAndBody() throws Exception {
        String body = "{\"error\":{\"message\":\"upstream down\"}}";
        try (ScriptedModelServer server = ScriptedModelServer.start(ScriptedModelServer.failure(503, body))) {
            HttpResponse<String> response = post(server, CHAT_PATH, CHAT_BODY);

            assertThat(response.statusCode()).isEqualTo(503);
            assertThat(response.headers().firstValue("Content-Type")).contains("application/json");
            assertThat(response.body()).isEqualTo(body);
        }
    }

    @Test
    void returnsFailureVerbatimToStreamingRequestsInsteadOfSse() throws Exception {
        try (ScriptedModelServer server =
                 ScriptedModelServer.start(ScriptedModelServer.failure(200, "not json at all"))) {
            HttpResponse<String> response = post(server, CHAT_PATH, STREAM_BODY);

            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.headers().firstValue("Content-Type")).contains("application/json");
            assertThat(response.body()).isEqualTo("not json at all").doesNotContain("data:");
            assertThat(server.requests().get(0).stream()).isTrue();
        }
    }

    @Test
    void includesCachedTokensInUsageForBothModes() throws Exception {
        Reply reply = ScriptedModelServer.answerWithUsage("答", new Usage(11, 7, 5));
        try (ScriptedModelServer server = ScriptedModelServer.start(reply)) {
            assertThat(post(server, CHAT_PATH, CHAT_BODY).body())
                .contains("\"usage\":{\"prompt_tokens\":11,\"completion_tokens\":7,\"total_tokens\":18,"
                    + "\"prompt_tokens_details\":{\"cached_tokens\":5}}");

            assertThat(post(server, CHAT_PATH, "{\"stream\":true,\"include_usage\":true,\"messages\":[]}").body())
                .contains("\"choices\":[],\"usage\":{\"prompt_tokens\":11,\"completion_tokens\":7,\"total_tokens\":18,"
                    + "\"prompt_tokens_details\":{\"cached_tokens\":5}}");
        }
    }

    @Test
    void escapesJsonSpecialCharactersInContent() throws Exception {
        String escaped = "\"content\":\"引号\\\" 换行\\n 反斜杠\\\\ 制表\\t\"";
        try (ScriptedModelServer server =
                 ScriptedModelServer.start(ScriptedModelServer.answer("引号\" 换行\n 反斜杠\\ 制表\t"))) {
            assertThat(post(server, CHAT_PATH, CHAT_BODY).body()).contains(escaped);
            assertThat(post(server, CHAT_PATH, STREAM_BODY).body()).contains("\"delta\":{" + escaped + "}");
        }
    }

    @Test
    void resetSwapsScriptAndKeepsRecordedRequests() throws Exception {
        try (ScriptedModelServer server = ScriptedModelServer.start(ScriptedModelServer.answer("旧"))) {
            assertThat(post(server, CHAT_PATH, CHAT_BODY).body()).contains("\"content\":\"旧\"");

            server.reset(ScriptedModelServer.answer("新"));

            assertThat(post(server, CHAT_PATH, CHAT_BODY).body()).contains("\"content\":\"新\"");
            assertThat(post(server, CHAT_PATH, CHAT_BODY).body()).contains("\"content\":\"新\"").doesNotContain("旧");
            assertThat(server.requestCount()).isEqualTo(3);
        }
    }

    private HttpResponse<String> post(ScriptedModelServer server, String path, String body) throws Exception {
        return client.send(request(server, path, body), HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest request(ScriptedModelServer server, String path, String body) {
        return HttpRequest.newBuilder(URI.create(server.baseUrl() + path))
            .header("Authorization", "Bearer k")
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build();
    }

    private static String readWhatArrives(InputStream body) throws IOException {
        ByteArrayOutputStream arrived = new ByteArrayOutputStream();
        byte[] buffer = new byte[1024];
        try (body) {
            for (int n = body.read(buffer); n != -1; n = body.read(buffer)) {
                arrived.write(buffer, 0, n);
            }
        } catch (IOException | UncheckedIOException cut) {
            // 服务端写完最后一片就断开:EOF 与连接被关都算读完,已读到的就是全部
        }
        return arrived.toString(StandardCharsets.UTF_8);
    }
}
