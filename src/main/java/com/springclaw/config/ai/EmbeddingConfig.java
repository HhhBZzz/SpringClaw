package com.springclaw.config.ai;

import com.springclaw.service.ai.OpenAiClients;
import io.micrometer.observation.ObservationRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.MetadataMode;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.openai.OpenAiEmbeddingModel;
import org.springframework.ai.openai.OpenAiEmbeddingOptions;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.redis.RedisVectorStore;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.data.redis.autoconfigure.DataRedisProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.StringUtils;
import redis.clients.jedis.DefaultJedisClientConfig;
import redis.clients.jedis.RedisClient;

import java.time.Duration;

/**
 * 独立 embedding / vector store 配置。
 *
 * 设计说明：
 * 1. 不依赖 Spring AI 自动推断 embedding provider，避免和聊天 provider 配置耦合。
 * 2. 向量记忆显式走 Redis Stack，metadata 字段固定下来，保证 filterExpression 可用。
 */
@Configuration
@ConditionalOnProperty(prefix = "springclaw.embedding", name = "enabled", havingValue = "true")
public class EmbeddingConfig {

    private static final Logger log = LoggerFactory.getLogger(EmbeddingConfig.class);

    @Bean
    @ConditionalOnMissingBean(name = "openClawEmbeddingClients")
    public OpenAiClients.Clients openClawEmbeddingClients(SpringClawEmbeddingProperties properties,
                                                           SpringClawAiProperties aiProperties,
                                                           ObservationRegistry observationRegistry,
                                                           @org.springframework.beans.factory.annotation.Value("${springclaw.embedding.embeddings-path:/embeddings}") String embeddingsPath) {
        if (!StringUtils.hasText(properties.getApiKey())) {
            throw new IllegalStateException("Embedding 已启用，但未配置 SPRINGCLAW_EMBEDDING_API_KEY");
        }
        String normalizedPath = embeddingsPath == null ? "" : embeddingsPath.trim();
        if (!"/embeddings".equals(normalizedPath)) {
            throw new IllegalStateException("springclaw.embedding.embeddings-path 只支持 /embeddings,当前值: " + embeddingsPath);
        }

        log.info("Embedding 已启用: baseUrl={}, model={}, dimensions={}",
                properties.getBaseUrl(), properties.getModel(), properties.getDimensions());
        return OpenAiClients.create(
                properties.getBaseUrl(),
                properties.getApiKey(),
                aiProperties.getRequestTimeoutSeconds(),
                observationRegistry
        );
    }

    @Bean
    @ConditionalOnMissingBean(EmbeddingModel.class)
    public EmbeddingModel openClawEmbeddingModel(@Qualifier("openClawEmbeddingClients") OpenAiClients.Clients clients,
                                                  SpringClawEmbeddingProperties properties,
                                                  ObservationRegistry observationRegistry) {
        return OpenAiEmbeddingModel.builder()
                .openAiClient(clients.sync())
                .options(OpenAiEmbeddingOptions.builder()
                        .model(properties.getModel())
                        .dimensions(properties.getDimensions())
                        .build())
                .metadataMode(MetadataMode.NONE)
                .observationRegistry(observationRegistry)
                .build();
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(RedisClient.class)
    public RedisClient openClawEmbeddingRedisClient(DataRedisProperties redisProperties) {
        DefaultJedisClientConfig.Builder clientConfig = DefaultJedisClientConfig.builder()
                .database(redisProperties.getDatabase())
                .ssl(redisProperties.getSsl() != null && redisProperties.getSsl().isEnabled());

        Duration timeout = redisProperties.getTimeout();
        if (timeout != null && !timeout.isNegative() && !timeout.isZero()) {
            int timeoutMillis = (int) timeout.toMillis();
            clientConfig.connectionTimeoutMillis(timeoutMillis);
            clientConfig.socketTimeoutMillis(timeoutMillis);
        }
        if (StringUtils.hasText(redisProperties.getUsername())) {
            clientConfig.user(redisProperties.getUsername());
        }
        if (StringUtils.hasText(redisProperties.getPassword())) {
            clientConfig.password(redisProperties.getPassword());
        }

        return RedisClient.builder()
                .hostAndPort(redisProperties.getHost(), redisProperties.getPort())
                .clientConfig(clientConfig.build())
                .build();
    }

    @Bean
    @ConditionalOnMissingBean(VectorStore.class)
    public VectorStore openClawRedisVectorStore(EmbeddingModel embeddingModel,
                                                RedisClient redisClient,
                                                @org.springframework.beans.factory.annotation.Value("${spring.ai.vectorstore.redis.index-name:springclaw-memory}") String indexName,
                                                @org.springframework.beans.factory.annotation.Value("${spring.ai.vectorstore.redis.prefix:springclaw:}") String prefix,
                                                @org.springframework.beans.factory.annotation.Value("${spring.ai.vectorstore.redis.initialize-schema:false}") boolean initializeSchema) {
        RedisVectorStore vectorStore = RedisVectorStore.builder(redisClient, embeddingModel)
                .indexName(indexName)
                .prefix(prefix)
                .initializeSchema(initializeSchema)
                .metadataFields(
                        RedisVectorStore.MetadataField.tag("sessionKey"),
                        RedisVectorStore.MetadataField.tag("channel"),
                        RedisVectorStore.MetadataField.tag("userId"),
                        RedisVectorStore.MetadataField.tag("role"),
                        RedisVectorStore.MetadataField.numeric("timestamp")
                )
                .build();

        log.info("Redis 向量记忆已启用: indexName={}, prefix={}, initializeSchema={}",
                indexName, prefix, initializeSchema);
        return vectorStore;
    }
}