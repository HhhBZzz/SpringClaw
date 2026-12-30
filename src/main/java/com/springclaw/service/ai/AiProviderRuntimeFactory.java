package com.springclaw.service.ai;

import com.springclaw.config.ai.SpringClawAiProperties;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.util.StringUtils;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

final class AiProviderRuntimeFactory {

    private final SpringClawAiProperties aiProperties;
    private final ObservationRegistry observationRegistry;

    AiProviderRuntimeFactory(SpringClawAiProperties aiProperties, ObservationRegistry observationRegistry) {
        this.aiProperties = aiProperties;
        this.observationRegistry = observationRegistry;
    }

    AiProviderRuntime buildRuntime(String providerId,
                                   boolean enabled,
                                   String apiKey,
                                   String baseUrl,
                                   String model,
                                   List<String> models,
                                   double temperature) {
        String sanitizedBaseUrl = sanitizeBaseUrl(baseUrl);
        List<String> availableModels = sanitizeModels(model, models);
        String defaultModel = availableModels.isEmpty() ? safe(model).trim() : availableModels.get(0);
        String unavailableReason = validateProvider(enabled, apiKey, sanitizedBaseUrl, defaultModel);
        if (unavailableReason != null) {
            return AiProviderRuntime.unavailable(
                    providerId,
                    sanitizedBaseUrl,
                    defaultModel,
                    availableModels,
                    enabled,
                    unavailableReason
            );
        }

        OpenAiClients.Clients clients = OpenAiClients.create(
                sanitizedBaseUrl,
                apiKey,
                aiProperties.getRequestTimeoutSeconds(),
                observationRegistry
        );

        return AiProviderRuntime.available(
                providerId,
                sanitizedBaseUrl,
                defaultModel,
                availableModels,
                temperature,
                clients,
                observationRegistry
        );
    }

    static String sanitizeBaseUrl(String baseUrl) {
        String sanitized = safe(baseUrl).trim();
        while (sanitized.endsWith("/")) {
            sanitized = sanitized.substring(0, sanitized.length() - 1);
        }
        return sanitized;
    }

    private List<String> sanitizeModels(String defaultModel, List<String> configuredModels) {
        Set<String> ordered = new LinkedHashSet<>();
        if (StringUtils.hasText(defaultModel)) {
            ordered.add(defaultModel.trim());
        }
        if (configuredModels != null) {
            configuredModels.stream()
                    .filter(StringUtils::hasText)
                    .map(String::trim)
                    .forEach(ordered::add);
        }
        return List.copyOf(ordered);
    }

    private String validateProvider(boolean enabled, String apiKey, String baseUrl, String model) {
        if (!enabled) {
            return "已禁用";
        }
        if (!StringUtils.hasText(apiKey) || "test-key".equals(apiKey)) {
            return "未配置有效 API Key";
        }
        if (!StringUtils.hasText(baseUrl)) {
            return "未配置 base-url";
        }
        if (!StringUtils.hasText(model)) {
            return "未配置模型名";
        }
        return null;
    }

    private static String safe(String text) {
        return text == null ? "" : text;
    }
}