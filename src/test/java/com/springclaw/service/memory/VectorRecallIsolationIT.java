package com.springclaw.service.memory;

import com.springclaw.service.memory.impl.VectorMemoryService;
import com.springclaw.testsupport.ExternalServiceGuard;
import com.springclaw.testsupport.TestRedisClients;
import com.springclaw.testsupport.UpgradeBaseline;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mockito.AdditionalAnswers;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.redis.RedisVectorStore;
import redis.clients.jedis.RedisClient;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.ai.vectorstore.redis.RedisVectorStore.MetadataField.numeric;
import static org.springframework.ai.vectorstore.redis.RedisVectorStore.MetadataField.tag;

/**
 * 换栈护栏:向量记忆召回不串会话、不串用户,sessionKey / userId 里的单引号不触发降级;
 * 并给旧栈 {@link RedisVectorStore} 写进 Redis 的一条 JSON 记录留一份可读快照,升级后逐条比对({@link UpgradeBaseline})。
 *
 * 用真实 Redis Stack(scripts/it.sh 起的一次性容器),自己建 RedisVectorStore 与 VectorMemoryService,不起 Spring 上下文;
 * 没有 REDIS_PORT 时整个类跳过。索引与键前缀是专用值,跑之前与跑完之后各清一次。
 * 被测对象拿到的是只记录调用、其余全部转给真实库的 {@link VectorStore} 接口替身,用来看它到底发出了什么检索。
 */
@EnabledIfEnvironmentVariable(named = "REDIS_PORT", matches = ".+")
class VectorRecallIsolationIT {

    private static final String INDEX_NAME = "springclaw-upgrade-baseline";
    private static final String PREFIX = "springclaw-upgrade-baseline:";

    private static RedisClient client;
    private static RedisVectorStore store;
    private static VectorStore observed;
    private static VectorMemoryService memoryService;

    @BeforeAll
    static void setUp() {
        String host = System.getenv().getOrDefault("REDIS_HOST", "127.0.0.1");
        int port = Integer.parseInt(System.getenv("REDIS_PORT"));
        // 自己建的客户端不经过 Spring 上下文,守卫看不到,所以连接前显式过一遍:本机 6379 上可能是别人正在用的服务。
        ExternalServiceGuard.refuseDefaultEndpoint("redis://" + host + ":" + port, "Redis", 6379);
        client = TestRedisClients.singleton(host, port);
        dropIndex();

        store = RedisVectorStore.builder(client, new ConstantEmbeddingModel())
                .indexName(INDEX_NAME)
                .prefix(PREFIX)
                .initializeSchema(true)
                .metadataFields(tag("sessionKey"), tag("channel"), tag("userId"), tag("role"), numeric("timestamp"))
                .build();
        // 索引在 afterPropertiesSet 里建;这里不经 Spring 容器,要自己调
        store.afterPropertiesSet();
        observed = mock(VectorStore.class, AdditionalAnswers.delegatesTo(store));
        memoryService = new VectorMemoryService(observed, true, 12);

        store.add(List.of(
                document("o-neil-turn", "花生过敏", "feishu:ou_o'neil", "user-o'neil"),
                document("plain-turn", "喜欢徒步", "boring-session", "plain-user")));
    }

    @AfterAll
    static void tearDown() {
        if (client == null) {
            return;
        }
        dropIndex();
        client.close();
    }

    @Test
    void recallWithQuoteInSessionKeyReturnsOnlyThatSession() {
        List<Document> docs = memoryService.recallBySession("feishu:ou_o'neil", "过敏", 5);

        assertThat(docs).isNotEmpty();
        assertThat(docs).allSatisfy(doc ->
                assertThat(doc.getMetadata().get("sessionKey")).isEqualTo("feishu:ou_o'neil"));
    }

    @Test
    void recallNeverCrossesUsers() {
        List<Document> docs = memoryService.recallByUser("user-o'neil", "过敏", 5);

        assertThat(docs).isNotEmpty();
        assertThat(docs).allSatisfy(doc ->
                assertThat(doc.getMetadata().get("userId")).isEqualTo("user-o'neil"));
    }

    @Disabled("旧栈现状:Spring AI 1.1.2 的 RedisFilterExpressionConverter 把 TAG 过滤值原样写进 @{...},不转义 RediSearch 的特殊字符,"
            + "sessionKey 里的「:」与 userId 里的「-」让带过滤条件的检索抛 JedisDataException: Syntax error,"
            + "VectorMemoryService 悄悄退回不带过滤条件的检索、再在内存里按 metadata 过滤——实测两次召回共 4 次检索,"
            + "每次召回的第 2 次没有 filterExpression;召回结果仍正确、vectorFailureCount 仍为 0、不打日志。升级后在 Task 18 启用")
    @Test
    void quoteInSessionKeyIsHandledWithoutFallback() {
        clearInvocations(observed);

        memoryService.recallBySession("feishu:ou_o'neil", "过敏", 5);
        memoryService.recallByUser("user-o'neil", "过敏", 5);

        // 没退回时每次召回恰好发 1 次带过滤条件的检索;退回时每次 2 次,第 2 次没有 filterExpression
        ArgumentCaptor<SearchRequest> requests = ArgumentCaptor.forClass(SearchRequest.class);
        verify(observed, times(2)).similaritySearch(requests.capture());
        assertThat(requests.getAllValues())
                .extracting(SearchRequest::getFilterExpression)
                .allSatisfy(expression -> assertThat(expression).isNotNull());
        assertThat(memoryService.runtimeStatus().vectorFailureCount()).isZero();
    }

    @Test
    void oldStackVectorRecordIsRecordedForUpgrade() {
        store.add(List.of(document("baseline-doc", "基线向量记录", "baseline-session", "baseline-user")));

        String key = PREFIX + "baseline-doc";
        UpgradeBaseline.assertEqualsToBaseline("redis-vector-record", UpgradeBaseline.canonicalJson(
                Map.of("key", key, "json", client.jsonGet(key))));
    }

    private static void dropIndex() {
        if (client.ftList().contains(INDEX_NAME)) {
            client.ftDropIndexDD(INDEX_NAME);
        }
    }

    private static Document document(String id, String text, String sessionKey, String userId) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("sessionKey", sessionKey);
        metadata.put("channel", "api");
        metadata.put("userId", userId);
        metadata.put("role", "assistant");
        metadata.put("timestamp", 1L);
        return new Document(id, text, metadata);
    }

    /** 每条输入都给同一个向量:召回结果只由 metadata 过滤决定,与相似度无关。 */
    private static final class ConstantEmbeddingModel implements EmbeddingModel {

        private static final float[] VECTOR = {0.2f, 0.2f, 0.2f, 0.2f};

        @Override
        public EmbeddingResponse call(EmbeddingRequest request) {
            List<Embedding> embeddings = new ArrayList<>();
            for (int index = 0; index < request.getInstructions().size(); index++) {
                embeddings.add(new Embedding(VECTOR, index));
            }
            return new EmbeddingResponse(embeddings);
        }

        @Override
        public float[] embed(Document document) {
            return VECTOR;
        }

        @Override
        public int dimensions() {
            return VECTOR.length;
        }
    }
}
