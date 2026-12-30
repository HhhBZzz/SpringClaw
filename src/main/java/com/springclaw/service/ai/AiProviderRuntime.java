package com.springclaw.service.ai;

import io.micrometer.observation.ObservationRegistry;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.util.StringUtils;

import java.util.Map;
import java.util.List;
import java.util.Locale;
import java.util.LinkedHashSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicReference;

final class AiProviderRuntime {

    private final String providerId;
    private final String baseUrl;
    private final String defaultModel;
    private final List<String> availableModels;
    private final boolean enabled;
    private final String unavailableReason;
    private final double temperature;
    private final OpenAiClients.Clients clients;
    private final ObservationRegistry observationRegistry;
    private final ConcurrentMap<String, ChatClient> chatClientCache = new ConcurrentHashMap<>();
    private final AtomicReference<String> activeModel;

    private AiProviderRuntime(String providerId,
                              String baseUrl,
                              String defaultModel,
                              List<String> availableModels,
                              boolean enabled,
                              String unavailableReason,
                              double temperature,
                              OpenAiClients.Clients clients,
                              ObservationRegistry observationRegistry) {
        this.providerId = providerId;
        this.baseUrl = baseUrl;
        this.defaultModel = defaultModel;
        this.availableModels = List.copyOf(availableModels == null ? List.of() : availableModels);
        this.enabled = enabled;
        this.unavailableReason = unavailableReason;
        this.temperature = temperature;
        this.clients = clients;
        this.observationRegistry = observationRegistry;
        this.activeModel = new AtomicReference<>(defaultModel);
    }

    static AiProviderRuntime unavailable(String providerId,
                                         String baseUrl,
                                         String defaultModel,
                                         List<String> availableModels,
                                         boolean enabled,
                                         String unavailableReason) {
        return new AiProviderRuntime(
                providerId,
                baseUrl,
                defaultModel,
                availableModels,
                enabled,
                unavailableReason,
                0.2D,
                null,
                null
        );
    }

    static AiProviderRuntime available(String providerId,
                                       String baseUrl,
                                       String defaultModel,
                                       List<String> availableModels,
                                       double temperature,
                                       OpenAiClients.Clients clients,
                                       ObservationRegistry observationRegistry) {
        return new AiProviderRuntime(
                providerId,
                baseUrl,
                defaultModel,
                availableModels,
                true,
                "",
                temperature,
                clients,
                observationRegistry
        );
    }

    String providerId() {
        return providerId;
    }

    String baseUrl() {
        return baseUrl;
    }

    String defaultModel() {
        return defaultModel;
    }

    List<String> availableModels() {
        return availableModels;
    }

    boolean enabled() {
        return enabled;
    }

    boolean available() {
        return enabled && clients != null && !StringUtils.hasText(unavailableReason);
    }

    String availableReason() {
        return available() ? "" : unavailableReason;
    }

    String currentModel() {
        return activeModel.get();
    }

    void setActiveModel(String modelId) {
        String resolved = resolveModel(modelId);
        if (StringUtils.hasText(resolved)) {
            activeModel.set(resolved);
        }
    }

    void restoreActiveModel(String preferredModel) {
        String resolved = resolveModel(preferredModel);
        activeModel.set(StringUtils.hasText(resolved) ? resolved : defaultModel);
    }

    boolean matchesModelExactly(String hint) {
        if (!StringUtils.hasText(hint)) {
            return false;
        }
        String normalizedHint = normalizeModelToken(hint);
        return availableModels.stream().anyMatch(model ->
                model.equalsIgnoreCase(hint.trim()) || normalizeModelToken(model).equals(normalizedHint)
        );
    }

    boolean matchesModelFuzzy(String hint) {
        if (!StringUtils.hasText(hint)) {
            return false;
        }
        String normalizedHint = normalizeModelToken(hint);
        return availableModels.stream().anyMatch(model -> matchesModelToken(normalizedHint, model));
    }

    String resolveModel(String hint) {
        if (!StringUtils.hasText(hint)) {
            return currentModel();
        }
        String trimmed = hint.trim();
        String normalizedHint = normalizeModelToken(trimmed);
        if (!StringUtils.hasText(normalizedHint)) {
            return currentModel();
        }

        List<String> exactMatches = availableModels.stream()
                .filter(model -> model.equalsIgnoreCase(trimmed) || normalizeModelToken(model).equals(normalizedHint))
                .toList();
        if (exactMatches.size() == 1) {
            return exactMatches.get(0);
        }
        if (exactMatches.size() > 1) {
            return "";
        }

        List<String> fuzzyMatches = availableModels.stream()
                .filter(model -> matchesModelToken(normalizedHint, model))
                .toList();
        if (fuzzyMatches.size() == 1) {
            return fuzzyMatches.get(0);
        }
        return "";
    }

    List<String> failoverModels(String failedModel) {
        LinkedHashSet<String> ordered = new LinkedHashSet<>();
        String resolvedFailed = resolveModel(failedModel);
        String current = currentModel();

        if (StringUtils.hasText(defaultModel)
                && !sameModel(defaultModel, resolvedFailed)
                && !sameModel(defaultModel, current)) {
            ordered.add(defaultModel);
        }

        for (String model : availableModels) {
            if (!StringUtils.hasText(model)) {
                continue;
            }
            if (sameModel(model, resolvedFailed) || sameModel(model, current)) {
                continue;
            }
            ordered.add(model);
        }
        return List.copyOf(ordered);
    }

    ChatClient activeChatClient() {
        return chatClientFor(currentModel());
    }

    private ChatClient chatClientFor(String model) {
        if (!available()) {
            return null;
        }
        String resolvedModel = StringUtils.hasText(resolveModel(model)) ? resolveModel(model) : model;
        if (!StringUtils.hasText(resolvedModel)) {
            resolvedModel = defaultModel;
        }
        String finalModel = resolvedModel;
        return chatClientCache.computeIfAbsent(finalModel, this::buildChatClient);
    }

    /** 请求级 failover 专用：为指定 model 返回 ChatClient，不改 activeModel、不污染全局状态。null 表示不可解析或不可用。 */
    ChatClient chatClientForModel(String modelHint) {
        if (!available()) {
            return null;
        }
        String resolved = resolveModel(modelHint);
        if (!StringUtils.hasText(resolved)) {
            return null;
        }
        return chatClientFor(resolved);
    }

    void close() {
        if (clients != null) {
            clients.close();
        }
    }

    private ChatClient buildChatClient(String model) {
        OpenAiChatOptions.Builder options = OpenAiChatOptions.builder()
                .model(model)
                .temperature(temperature)
                .replayReasoningContent(false);
        if ("deepseek".equalsIgnoreCase(providerId) && normalizeModelToken(model).contains("deepseekv4")) {
            // DeepSeek V4 enables thinking by default. The current Spring AI tool path
            // does not persist reasoning_content, so keep the normal chat path non-thinking.
            options.extraBody(Map.of("thinking", Map.of("type", "disabled")));
        }
        OpenAiChatModel chatModel = OpenAiChatModel.builder()
                .openAiClient(clients.sync())
                .openAiClientAsync(clients.async())
                .options(options.build())
                .observationRegistry(observationRegistry)
                .build();
        return ChatClient.builder(chatModel).build();   // Task 10 在这里包上 GuardedChatModel
    }

    private boolean matchesModelToken(String normalizedHint, String model) {
        if (!StringUtils.hasText(normalizedHint) || !StringUtils.hasText(model)) {
            return false;
        }
        String normalizedModel = normalizeModelToken(model);
        return normalizedModel.contains(normalizedHint) || normalizedHint.contains(normalizedModel);
    }

    private String normalizeModelToken(String text) {
        if (!StringUtils.hasText(text)) {
            return "";
        }
        return text.toLowerCase(Locale.ROOT)
                .replace(" ", "")
                .replace("-", "")
                .replace("_", "")
                .replace(".", "");
    }

    private boolean sameModel(String left, String right) {
        return StringUtils.hasText(left)
                && StringUtils.hasText(right)
                && left.trim().equalsIgnoreCase(right.trim());
    }
}