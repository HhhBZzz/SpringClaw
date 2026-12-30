package com.springclaw.testsupport;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** 进程内、只绑回环地址的 OpenAI 兼容假模型:/chat/completions 按脚本顺序应答(用完重复最后一条),/embeddings 固定回一个向量。 */
public final class ScriptedModelServer implements AutoCloseable {

    public record StreamPiece(long delayMillis, String content, String reasoningContent) {
        public static StreamPiece content(String content) {
            return new StreamPiece(0, content, null);
        }

        public static StreamPiece contentAfter(long delayMillis, String content) {
            return new StreamPiece(delayMillis, content, null);
        }

        public static StreamPiece reasoning(String reasoningContent) {
            return new StreamPiece(0, null, reasoningContent);
        }
    }

    public record Reply(int status, String body, StreamPiece[] pieces, boolean endWithDone) {
    }

    public record RecordedRequest(String path, Map<String, String> headers, String body) {
        public boolean stream() {
            return body.contains("\"stream\":true");
        }
    }

    public record Usage(int promptTokens, int completionTokens, int cachedTokens) {
    }

    private static final Usage DEFAULT_USAGE = new Usage(11, 7, 0);
    private static final String TOOL_CALLS = "\"tool_calls\":";
    private static final String EMBEDDINGS_BODY = "{\"object\":\"list\",\"data\":[{\"object\":\"embedding\","
        + "\"index\":0,\"embedding\":[0.1,0.2,0.3,0.4]}],\"model\":\"scripted-embedding\","
        + "\"usage\":{\"prompt_tokens\":1,\"total_tokens\":1}}";
    private static final String NOT_FOUND_BODY = "{\"error\":{\"message\":\"scripted model: not found\"}}";
    private static final String NO_REPLY_BODY = "{\"error\":{\"message\":\"scripted model: no reply scripted\"}}";

    private final HttpServer server;
    private final ExecutorService executor;
    private final List<RecordedRequest> requests = new CopyOnWriteArrayList<>();
    private Reply[] replies = new Reply[0];
    private int cursor;

    private ScriptedModelServer(HttpServer server, ExecutorService executor) {
        this.server = server;
        this.executor = executor;
    }

    public static Reply answer(String content) {
        return answerWithUsage(content, DEFAULT_USAGE);
    }

    public static Reply answerWithUsage(String content, Usage usage) {
        return new Reply(200, completion(assistant(content, null), "stop", usage),
            new StreamPiece[]{StreamPiece.content(content)}, true);
    }

    public static Reply answerWithReasoning(String content, String reasoningContent) {
        return new Reply(200, completion(assistant(content, reasoningContent), "stop", DEFAULT_USAGE),
            new StreamPiece[]{StreamPiece.reasoning(reasoningContent), StreamPiece.content(content)}, true);
    }

    public static Reply toolCall(String callId, String toolName, String argumentsJson) {
        return toolCallWithReasoning(callId, toolName, argumentsJson, null);
    }

    public static Reply toolCallWithReasoning(String callId, String toolName, String argumentsJson,
                                              String reasoningContent) {
        String message = "{\"role\":\"assistant\",\"content\":null" + reasoningField(reasoningContent)
            + ",\"tool_calls\":[{\"id\":" + escape(callId) + ",\"type\":\"function\",\"function\":{\"name\":"
            + escape(toolName) + ",\"arguments\":" + escape(argumentsJson) + "}}]}";
        StreamPiece[] pieces = reasoningContent == null
            ? new StreamPiece[0]
            : new StreamPiece[]{StreamPiece.reasoning(reasoningContent)};
        return new Reply(200, completion(message, "tool_calls", DEFAULT_USAGE), pieces, true);
    }

    public static Reply failure(int status, String body) {
        return new Reply(status, body, new StreamPiece[0], false);
    }

    public static Reply stream(StreamPiece... pieces) {
        return new Reply(200, completion(asNonStreaming(pieces), "stop", DEFAULT_USAGE), pieces, true);
    }

    public static Reply streamCut(StreamPiece... pieces) {
        return new Reply(200, completion(asNonStreaming(pieces), "stop", DEFAULT_USAGE), pieces, false);
    }

    public static ScriptedModelServer start(Reply... replies) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ExecutorService executor = Executors.newCachedThreadPool();
        ScriptedModelServer scripted = new ScriptedModelServer(server, executor);
        scripted.replies = replies;
        server.createContext("/", scripted::handle);
        server.setExecutor(executor);
        server.start();
        return scripted;
    }

    public void reset(Reply... replies) {
        synchronized (this) {
            this.replies = replies;
            this.cursor = 0;
        }
    }

    public String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    public List<RecordedRequest> requests() {
        return List.copyOf(requests);
    }

    public int requestCount() {
        return requests.size();
    }

    @Override
    public void close() {
        server.stop(0);
        executor.shutdownNow();
    }

    private void handle(HttpExchange exchange) throws IOException {
        try {
            RecordedRequest request = new RecordedRequest(exchange.getRequestURI().getPath(), headers(exchange),
                new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            requests.add(request);
            String path = request.path();
            if (path.endsWith("/chat/completions")) {
                serveChat(exchange, request);
            } else if (path.endsWith("/embeddings")) {
                respond(exchange, 200, EMBEDDINGS_BODY);
            } else {
                respond(exchange, 404, NOT_FOUND_BODY);
            }
        } catch (IOException disconnected) {
            // 客户端先断开了,这次交换作废
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException bug) {
            respond(exchange, 500,
                "{\"error\":{\"message\":\"scripted model: " + bug.getClass().getSimpleName() + "\"}}");
        } finally {
            exchange.close();
        }
    }

    private void serveChat(HttpExchange exchange, RecordedRequest request)
        throws IOException, InterruptedException {
        Reply reply = nextReply();
        if (reply == null) {
            respond(exchange, 500, NO_REPLY_BODY);
        } else if (request.stream() && (reply.pieces().length > 0 || reply.endWithDone())) {
            serveStream(exchange, reply, request);
        } else {
            // 只有 failure 既没有流式片也不以 [DONE] 收尾:流式请求也照样按原状态码与响应体返回
            respond(exchange, reply.status(), reply.body());
        }
    }

    private void serveStream(HttpExchange exchange, Reply reply, RecordedRequest request)
        throws IOException, InterruptedException {
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
        exchange.sendResponseHeaders(reply.status(), 0);
        OutputStream out = exchange.getResponseBody();
        long created = Instant.now().getEpochSecond();
        for (StreamPiece piece : reply.pieces()) {
            Thread.sleep(piece.delayMillis());
            write(out, chunk(created, piece.reasoningContent() != null
                ? "{\"reasoning_content\":" + escape(piece.reasoningContent()) + "}"
                : "{\"content\":" + escape(piece.content()) + "}", null));
        }
        if (!reply.endWithDone()) {
            return;   // streamCut:写完最后一片就断,收尾帧、usage 与 [DONE] 都不发
        }
        boolean toolCall = reply.body().contains(TOOL_CALLS);
        if (toolCall) {
            write(out, chunk(created, toolCallsDelta(reply.body()), null));
        }
        write(out, chunk(created, "{}", toolCall ? "tool_calls" : "stop"));
        if (request.body().contains("\"include_usage\":true")) {
            write(out, "data: {\"id\":\"chatcmpl-scripted\",\"object\":\"chat.completion.chunk\",\"created\":"
                + created + ",\"model\":\"scripted-model\",\"choices\":[],\"usage\":"
                + rawValue(reply.body(), "usage", 0) + "}\n\n");
        }
        write(out, "data: [DONE]\n\n");
    }

    private Reply nextReply() {
        synchronized (this) {
            if (replies.length == 0) {
                return null;
            }
            cursor = Math.min(cursor, replies.length - 1);
            return replies[cursor++];
        }
    }

    private static String toolCallsDelta(String body) {
        int at = body.indexOf(TOOL_CALLS);
        return "{\"tool_calls\":[{\"index\":0,\"id\":" + rawValue(body, "id", at)
            + ",\"type\":\"function\",\"function\":{\"name\":" + rawValue(body, "name", at)
            + ",\"arguments\":" + rawValue(body, "arguments", at) + "}}]}";
    }

    private static String chunk(long created, String delta, String finishReason) {
        return "data: {\"id\":\"chatcmpl-scripted\",\"object\":\"chat.completion.chunk\",\"created\":" + created
            + ",\"model\":\"scripted-model\",\"choices\":[{\"index\":0,\"delta\":" + delta
            + ",\"finish_reason\":" + escape(finishReason) + "}]}\n\n";
    }

    private static String completion(String message, String finishReason, Usage usage) {
        return "{\"id\":\"chatcmpl-scripted\",\"object\":\"chat.completion\",\"created\":"
            + Instant.now().getEpochSecond() + ",\"model\":\"scripted-model\",\"choices\":[{\"index\":0,\"message\":"
            + message + ",\"finish_reason\":" + escape(finishReason) + "}],\"usage\":" + usageJson(usage) + "}";
    }

    private static String assistant(String content, String reasoningContent) {
        return "{\"role\":\"assistant\",\"content\":" + escape(content) + reasoningField(reasoningContent) + "}";
    }

    private static String reasoningField(String reasoningContent) {
        return reasoningContent == null ? "" : ",\"reasoning_content\":" + escape(reasoningContent);
    }

    private static String usageJson(Usage usage) {
        return "{\"prompt_tokens\":" + usage.promptTokens() + ",\"completion_tokens\":" + usage.completionTokens()
            + ",\"total_tokens\":" + (usage.promptTokens() + usage.completionTokens())
            + (usage.cachedTokens() > 0
                ? ",\"prompt_tokens_details\":{\"cached_tokens\":" + usage.cachedTokens() + "}"
                : "")
            + "}";
    }

    /** 非流式请求撞上流式脚本时,把各片拼成一条完整回答。 */
    private static String asNonStreaming(StreamPiece[] pieces) {
        StringBuilder content = new StringBuilder();
        StringBuilder reasoning = new StringBuilder();
        for (StreamPiece piece : pieces) {
            if (piece.content() != null) {
                content.append(piece.content());
            }
            if (piece.reasoningContent() != null) {
                reasoning.append(piece.reasoningContent());
            }
        }
        return assistant(content.toString(), reasoning.length() == 0 ? null : reasoning.toString());
    }

    /** 取 {@code "key":} 后面那个值的原文(字符串含引号),用来把非流式 body 里的 tool_calls 字段与 usage 原样搬进 SSE 帧。 */
    private static String rawValue(String json, String key, int from) {
        int at = json.indexOf("\"" + key + "\":", from) + key.length() + 3;
        return json.charAt(at) == '"'
            ? json.substring(at, endOfString(json, at) + 1)
            : json.substring(at, endOfStructure(json, at));
    }

    private static int endOfString(String json, int openingQuote) {
        int i = openingQuote + 1;
        while (json.charAt(i) != '"') {
            i += json.charAt(i) == '\\' ? 2 : 1;
        }
        return i;
    }

    private static int endOfStructure(String json, int opening) {
        int depth = 0;
        for (int i = opening; i < json.length(); i++) {
            char c = json.charAt(i);
            if (c == '"') {
                i = endOfString(json, i);
            } else if (c == '{' || c == '[') {
                depth++;
            } else if (c == '}' || c == ']') {
                if (--depth == 0) {
                    return i + 1;
                }
            }
        }
        throw new IllegalArgumentException("unbalanced JSON");
    }

    private static String escape(String text) {
        if (text == null) {
            return "null";
        }
        StringBuilder out = new StringBuilder(text.length() + 2).append('"');
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                default -> out.append(c < 0x20 ? String.format("\\u%04x", (int) c) : String.valueOf(c));
            }
        }
        return out.append('"').toString();
    }

    private static Map<String, String> headers(HttpExchange exchange) {
        Map<String, String> headers = new HashMap<>();
        exchange.getRequestHeaders()
            .forEach((name, values) -> headers.put(name.toLowerCase(Locale.ROOT), String.join(",", values)));
        return Map.copyOf(headers);
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] payload = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, payload.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(payload);
        }
    }

    private static void write(OutputStream out, String frame) throws IOException {
        out.write(frame.getBytes(StandardCharsets.UTF_8));
        out.flush();
    }
}
