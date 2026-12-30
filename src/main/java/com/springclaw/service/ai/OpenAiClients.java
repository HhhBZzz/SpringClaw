package com.springclaw.service.ai;

import com.openai.client.OpenAIClient;
import com.openai.client.OpenAIClientAsync;
import com.openai.client.OpenAIClientAsyncImpl;
import com.openai.client.OpenAIClientImpl;
import com.openai.core.ClientOptions;
import com.openai.core.Timeout;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.ai.openai.http.okhttp.SpringAiOpenAiHttpClient;

import java.time.Duration;
import java.util.Locale;

/**
 * OpenAI 兼容客户端的统一创建入口。
 */
public final class OpenAiClients {

    private OpenAiClients() {
    }

    /** 同一份 ClientOptions 建出来的同步、异步两个客户端;共用连接池与线程池。 */
    public record Clients(OpenAIClient sync, OpenAIClientAsync async) implements AutoCloseable {
        @Override public void close() { sync.close(); async.close(); }
    }

    public static Clients create(String baseUrl, String apiKey, int requestTimeoutSeconds, ObservationRegistry registry) {
        Timeout timeout = timeout(requestTimeoutSeconds);
        ClientOptions options = ClientOptions.builder()
                .httpClient(SpringAiOpenAiHttpClient.builder().observationRegistry(registry).timeout(timeout).build())
                .baseUrl(normalizeBaseUrl(baseUrl))
                .apiKey(apiKey)
                .timeout(timeout)
                .maxRetries(0)
                .build();
        return new Clients(new OpenAIClientImpl(options), new OpenAIClientAsyncImpl(options));
    }

    public static String normalizeBaseUrl(String baseUrl) {
        String sanitized = baseUrl == null ? "" : baseUrl.trim();
        while (sanitized.endsWith("/")) {
            sanitized = sanitized.substring(0, sanitized.length() - 1);
        }
        return sanitized.toLowerCase(Locale.ROOT).matches(".*/v\\d+$") ? sanitized : sanitized + "/v1";
    }

    static Timeout timeout(int requestTimeoutSeconds) {
        Duration connectReadWrite = Duration.ofSeconds(Math.max(2, requestTimeoutSeconds));
        return Timeout.builder()
                .connect(connectReadWrite)
                .read(connectReadWrite)
                .write(connectReadWrite)
                .request(Duration.ZERO)
                .build();
    }
}