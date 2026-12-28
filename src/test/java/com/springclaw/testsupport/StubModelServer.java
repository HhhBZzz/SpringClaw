package com.springclaw.testsupport;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 进程内的假模型(OpenAI 兼容的 /chat/completions):抽取器只抽「请记住:」后面的话,审查器一律通过,其余调用返回固定回答。 */
public final class StubModelServer implements AutoCloseable {

    public enum Kind { EXTRACTION, JUDGE, OTHER }

    public record ModelRequest(Kind kind, String model, String systemPrompt, String userPrompt) {
    }

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern RUN_ID = Pattern.compile("\"sourceRunId\":\"([^\"]+)\"");
    private static final Pattern SOURCE_EVENT = Pattern.compile(
            "(?m)^- eventKey=(\\S+), role=(\\w+), type=(\\w+), content=(.*)$");
    private static final Pattern REMEMBERED_FACT = Pattern.compile("请记住[:：]\\s*(.+)");

    private final HttpServer server;
    private final List<ModelRequest> requests = new CopyOnWriteArrayList<>();

    private StubModelServer(HttpServer server) {
        this.server = server;
    }

    public static StubModelServer start() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        StubModelServer stub = new StubModelServer(server);
        server.createContext("/", stub::handle);
        server.start();
        return stub;
    }

    public String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
    }

    public List<ModelRequest> requests() {
        return List.copyOf(requests);
    }

    public void reset() {
        requests.clear();
    }

    @Override
    public void close() {
        server.stop(0);
    }

    private void handle(HttpExchange exchange) throws IOException {
        int status = 200;
        String body;
        try {
            if (!"POST".equals(exchange.getRequestMethod())
                    || !exchange.getRequestURI().getPath().endsWith("/chat/completions")) {
                respond(exchange, 404, "{\"error\":{\"message\":\"stub model: not found\"}}");
                return;
            }
            JsonNode request = JSON.readTree(exchange.getRequestBody().readAllBytes());
            StringBuilder system = new StringBuilder();
            StringBuilder user = new StringBuilder();
            for (JsonNode message : request.path("messages")) {
                String content = message.path("content").asText("");
                if ("system".equals(message.path("role").asText())) {
                    system.append(content).append('\n');
                } else if ("user".equals(message.path("role").asText())) {
                    user.append(content).append('\n');
                }
            }
            Kind kind = classify(system.toString());
            requests.add(new ModelRequest(
                    kind,
                    request.path("model").asText(""),
                    system.toString(),
                    user.toString()
            ));
            body = completion(answer(kind, user.toString()));
        } catch (RuntimeException ex) {
            status = 500;
            body = "{\"error\":{\"message\":\"stub model: " + ex.getClass().getSimpleName() + "\"}}";
        }
        respond(exchange, status, body);
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] payload = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, payload.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(payload);
        } finally {
            exchange.close();
        }
    }

    private static Kind classify(String systemPrompt) {
        if (systemPrompt.contains("你是记忆抽取器")) {
            return Kind.EXTRACTION;
        }
        if (systemPrompt.contains("你是记忆审查器")) {
            return Kind.JUDGE;
        }
        return Kind.OTHER;
    }

    private static String answer(Kind kind, String userPrompt) throws IOException {
        return switch (kind) {
            case EXTRACTION -> extraction(userPrompt);
            case JUDGE -> judge();
            case OTHER -> "（本地假模型的固定回答）";
        };
    }

    private static String extraction(String userPrompt) throws IOException {
        String runId = firstGroup(RUN_ID, userPrompt);
        String fact = null;
        List<String> eventKeys = new ArrayList<>();
        Matcher events = SOURCE_EVENT.matcher(userPrompt);
        while (events.find()) {
            eventKeys.add(events.group(1));
            String remembered = firstGroup(REMEMBERED_FACT, events.group(4));
            if (fact == null && "USER".equals(events.group(2)) && remembered != null) {
                fact = remembered;
            }
        }
        ObjectNode result = JSON.createObjectNode();
        result.put("schema", "springclaw.semantic-memory-extraction.v1");
        ArrayNode candidates = result.putArray("candidates");
        if (fact == null || runId == null) {
            return JSON.writeValueAsString(result);
        }
        ObjectNode candidate = candidates.addObject();
        candidate.put("kind", "USER_PREFERENCE");
        candidate.put("content", fact);
        candidate.put("subject", "user");
        candidate.put("scopeType", "PERSONAL_USER");
        candidate.put("importance", 0.9);
        candidate.put("confidence", 0.9);
        ArrayNode sourceEventKeys = candidate.putArray("sourceEventKeys");
        eventKeys.forEach(sourceEventKeys::add);
        candidate.put("sourceRunId", runId);
        candidate.put("reason", "用户明确要求记住");
        candidate.put("hypothetical", false);
        return JSON.writeValueAsString(result);
    }

    private static String judge() throws IOException {
        ObjectNode verdict = JSON.createObjectNode();
        verdict.put("schema", "springclaw.semantic-memory-judge.v1");
        verdict.put("verdict", "ACCEPT");
        verdict.put("confidence", 0.9);
        verdict.put("evidenceGrounded", true);
        verdict.put("hypothetical", false);
        verdict.put("sensitive", false);
        verdict.put("reason", "用户原话");
        return JSON.writeValueAsString(verdict);
    }

    private static String completion(String content) throws IOException {
        ObjectNode completion = JSON.createObjectNode();
        completion.put("id", "chatcmpl-stub");
        completion.put("object", "chat.completion");
        completion.put("created", Instant.now().getEpochSecond());
        completion.put("model", "stub-model");
        ObjectNode choice = completion.putArray("choices").addObject();
        choice.put("index", 0);
        choice.putObject("message").put("role", "assistant").put("content", content);
        choice.put("finish_reason", "stop");
        ObjectNode usage = completion.putObject("usage");
        usage.put("prompt_tokens", 1);
        usage.put("completion_tokens", 1);
        usage.put("total_tokens", 2);
        return JSON.writeValueAsString(completion);
    }

    private static String firstGroup(Pattern pattern, String text) {
        Matcher matcher = pattern.matcher(text);
        return matcher.find() ? matcher.group(1) : null;
    }
}
