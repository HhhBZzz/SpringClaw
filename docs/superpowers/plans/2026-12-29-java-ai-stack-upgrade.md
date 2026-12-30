# Java AI 技术栈升级 实施计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 把 SpringClaw 从 Spring Boot 3.5.7 + Spring AI 1.1.2 + Jackson 2 升到 Spring Boot 4.2.1 + Spring AI 2.1.1 + Jackson 3,对外行为与已存数据不变。

**Architecture:** 先在旧栈上补护栏(PR-0:可编排的假模型服务器、模型接入层行为、持久化 JSON 形状、HTTP/消息行为、向量召回隔离),再做一次性的升级屏障(依赖、Jackson 3、Boot 包名、模型接入层重写、配置键),然后让护栏逐项转绿并做数据兼容与回滚验证(PR-1),最后移除弃用路径并收尾文档(PR-2)。引擎、内核、消息账本、事件日志、Run 控制、工具治理、长期记忆一概不动。

**Tech Stack:** Java 17、Spring Boot 4.2.1、Spring AI 2.1.1(openai-java 4.101.0,OkHttp)、Jackson 3.1.9、Jedis 8.0.2、MyBatis-Plus 3.5.19(`mybatis-plus-spring-boot4-starter`)、Flyway 12.11.0、JUnit 6 + Mockito + AssertJ、Docker(`scripts/it.sh`)。

**Spec:** `docs/superpowers/specs/2026-12-29-java-ai-stack-upgrade-design.md`(下文「设计文档」;D1–D13、R1–R14、G1–G6 均指它)。

**执行位置:** 按设计文档 §7 Q1 的答复。Part 0 不依赖记忆改动,放哪个工作区都能做;Part 1、Part 2 在记忆改动合进主干之后新开的工作区做。

## Global Constraints

- 版本:Spring Boot `4.2.1`、Spring AI `2.1.1`、`mybatis-plus-spring-boot4-starter` `3.5.19`、Java `17`(D1、D13);Flyway、Jackson、Jedis 用 Boot 托管版本。
- 超时:`Timeout{connect = read = write = request-timeout-seconds, request = Duration.ZERO}`;`OpenAiChatOptions.timeout` 留空(D4)。
- 重试:客户端 `ClientOptions.maxRetries(0)`(D5)。
- 思考内容:`OpenAiChatOptions.replayReasoningContent(false)`(D12)。
- `OpenAiChatModel.Builder.toolCallingManager` 已弃用,不传(D4)。
- 注入点与字段的类型名保持 `ObjectMapper`,只换包名 `tools.jackson.databind`(D3)。
- 架构红线原文:「Claude must not change canonical memory contracts, scope rules, lifecycle states, or ContextSnapshot ownership without returning the change to the architecture gate.」Jackson 迁移碰到 `runtime/memory/contract/`、`runtime/contract/` 下的文件时只允许改 import 包名;`scripts/check-memory-redline-gate.sh` 必须通过。
- 事件日志只追加;Model-visible ⟺ logged。
- 不改 API 形状、不改记忆与上下文契约、不换引擎、不动持久层(非目标、反目标、D13)。
- 终态禁留:classic starter(测试侧的 `spring-boot-starter-test-classic` 除外)、`spring-boot-jackson2`、项目源码与测试里的 `com.fasterxml.jackson.databind`(注解包 `com.fasterxml.jackson.annotation` 保留)、`OpenAiApi`、`org.springframework.retry`。
- `reactor-netty-http` 的显式依赖保留(D2 补充)。
- 验证命令:单元类 `mvn -o test -Dtest=<类名>`;要起 Spring 上下文或连 Redis 的类 `scripts/it.sh mvn -o verify -Dit.test=<类名>`(集成类)或 `scripts/it.sh mvn -o test -Dtest=<类名>`(不起上下文但要 Redis 的单元类);全量 `scripts/it.sh mvn -o -B -ntp verify`。第一次用新依赖构建时去掉 `-o`。
- 推送、开 PR、合并、上线:每次单独请用户点头。Maven 运行期间不编辑源码。不打印任何密钥值。

## Review Focus

1. 供应商把流中途掐断(没有 `finish_reason`、没有 `[DONE]`)——期望:调用方收到错误或带中断提示的半截内容,不把半截当成完整答案。旧栈现状:当完整答案。→ Task 2 `streamCutMidStreamMustFail`(旧栈 `@Disabled`),Task 10 启用并加 `GuardedChatModelTest`。
2. 供应商返回 429/5xx 但响应体里没有「rate limit」之类关键词——期望:切换到下一个供应商/模型。旧栈现状:不切换。→ Task 2 `rateLimitWithoutKeywordsMustSwitch`(旧栈 `@Disabled`),Task 11 启用。
3. 供应商返回 200 但响应体不是合法 JSON——期望:算上游故障并切换(旧栈现状已如此;新栈默认会退化成不算故障)。→ Task 2 `nonJsonSuccessResponseMustSwitch`,Task 10–11 保住。
4. 会话键或用户名里带单引号等特殊字符时的向量召回——期望:只召回本会话/本用户,不报错、不跨用户。→ Task 7 `VectorRecallIsolationIT`,Task 18。
5. 旧版本写下的 JSON(账本事件负载、Run 状态、工具快照、异步结果、RabbitMQ 消息、向量记录)新版本读不出,或回滚后旧版本读不出新版本写的。→ Task 4 基线,Task 12,Task 17,Task 18。

(另三项在 Task 2 的硬断言里:base URL 拼出的实际请求路径、长流不被整体超时误杀、思考内容不回传。)

---

## 通用约定

- 路径缩写:`M/` = `src/main/java/com/springclaw/`,`T/` = `src/test/java/com/springclaw/`,`R/` = `src/main/resources/`,`TR/` = `src/test/resources/`。
- 基线工具(Task 3 起可用):`UpgradeBaseline`(包 `com.springclaw.testsupport`)。加 `-Dspringclaw.baseline.record=true` 是记录模式(写基线文件并通过);不加是比对模式(缺文件或内容不同即失败)。`-Dspringclaw.baseline.dir=<子目录>` 指定读写 `TR/upgrade-baseline/` 下的哪个子目录,不给就是根目录。基线文件随代码提交:根目录下的是旧栈写的内容,只许在旧栈上记录——唯一例外是 `ModelWireBaselineTest` 的 4 份(`chat-request-body`、`embedding-request-body`、`failure-decisions`、`bean-output-converter-format`):它们记的是线格式,由计划指定的新栈步骤(Task 10 Step 6、Task 11 Step 6、Task 13 Step 7)在与旧基线逐项对照之后重新记录;`after-upgrade/` 下的是新栈写的(Task 14 记向量记录 1 份,Task 17 记 11 份)。
- 「故意改坏」自检:改坏 → 跑指定测试、必须失败 → 还原(`git diff` 确认还原干净)→ 再跑通过。结果写进交付记录。
- 提交:每个任务末尾一次提交,`git add` 只加本任务列出的文件;提交说明用中文,前缀沿用仓库习惯(`test(...)`、`build(...)`、`fix(...)`、`refactor(...)`、`docs(...)`),结尾一行 `Co-Authored-By: Claude Sonnet 5 <noreply@anthropic.com>`。
- 交付记录:每个任务结束时写一段「改了什么 / 测试增删 / 没验证到的」,攒起来给 PR 描述用(G4 要求测试增删逐条说明)。
- 计划里写的行号是 2026-12-29 的;执行时以当前文件为准,行号对不上就按方法名找。

## Part 0:护栏(旧栈上做,产出 PR-0)

### Task 1:可编排应答的假模型服务器

**Files:**
- Create: `T/com/springclaw/testsupport/ScriptedModelServer.java`
- Create: `T/com/springclaw/testsupport/ScriptedModelServerTest.java`

**Interfaces:**
- Produces(后面的任务都靠它驱动真实的模型调用链路):

```java
public final class ScriptedModelServer implements AutoCloseable {
    public record StreamPiece(long delayMillis, String content, String reasoningContent) {
        public static StreamPiece content(String content);            // delayMillis = 0
        public static StreamPiece contentAfter(long delayMillis, String content);
        public static StreamPiece reasoning(String reasoningContent);  // delayMillis = 0
    }
    public record Reply(int status, String body, StreamPiece[] pieces, boolean endWithDone) {}
    public record RecordedRequest(String path, Map<String, String> headers, String body) {
        public boolean stream();   // 请求体含 "stream":true
    }
    public record Usage(int promptTokens, int completionTokens, int cachedTokens) {}
    public static Reply answer(String content);                                     // usage 11/7/0
    public static Reply answerWithUsage(String content, Usage usage);
    public static Reply answerWithReasoning(String content, String reasoningContent);
    public static Reply toolCall(String callId, String toolName, String argumentsJson);
    public static Reply toolCallWithReasoning(String callId, String toolName, String argumentsJson, String reasoningContent);
    public static Reply failure(int status, String body);
    public static Reply stream(StreamPiece... pieces);      // 正常收尾,以 [DONE] 结束
    public static Reply streamCut(StreamPiece... pieces);   // 发完最后一片就结束响应,没有 finish_reason、没有 [DONE]
    public static ScriptedModelServer start(Reply... replies) throws IOException;
    public void reset(Reply... replies);
    public String baseUrl();                              // http://127.0.0.1:<port>,不带版本段
    public List<RecordedRequest> requests();
    public int requestCount();
    public void close();
}
```

- [ ] **Step 1:写自测 `ScriptedModelServerTest`**(只用 JDK `java.net.http.HttpClient`,不用 Jackson,避免升级时改它)

```java
answersNonStreamingCompletion()          // POST baseUrl()+"/v1/chat/completions" → 200;体含 "content":"你好"、"finish_reason":"stop"、id/object/created/model/usage;requests().get(0).path() 等于 "/v1/chat/completions";headers.get("authorization") 等于 "Bearer k"
streamsPiecesWithUsageAndDoneMarker()    // 体含 "stream":true 与 "include_usage":true;响应体依次含每片内容、"finish_reason":"stop"、"prompt_tokens":11,以 "data: [DONE]" 收尾
cutStreamHasNoFinishReasonNorDoneMarker()// 对 streamCut(...) 的流式请求:能读到的响应体含各片内容,不含非 null 的 finish_reason(即不含 "finish_reason":")与 "[DONE]"(读到 EOF 或连接被关都算)
servesEmbeddingsOnVersionedPath()        // POST baseUrl()+"/v1/embeddings" → 200;体含 "embedding":[0.1,0.2,0.3,0.4]
recordsRequestsAndRepeatsLastReply()     // 两条应答、发三次请求:第三次拿到第二条应答的内容;requestCount() == 3;stream() 判断正确
```

- [ ] **Step 2:跑 `mvn -o test -Dtest=ScriptedModelServerTest`,确认编译失败(类不存在)**
- [ ] **Step 3:实现 `ScriptedModelServer`**(JDK `com.sun.net.httpserver.HttpServer`,应答文本手写拼 JSON,字符串转义自己写一个 `escape(String)`)

行为:
- 按路径后缀分派:路径以 `/chat/completions` 结尾的请求(实际收到的是 `/v1/chat/completions`)按顺序取下一条应答,用完重复最后一条;请求的路径、头(名字转小写)、体记进 `requests()`。
- 请求体含 `"stream":true` 时一律以 SSE 回:内容片 `data: {"id":"chatcmpl-scripted","object":"chat.completion.chunk","created":<秒>,"model":"scripted-model","choices":[{"index":0,"delta":{"content":<片>},"finish_reason":null}]}`;思考片同理,`delta` 换成 `{"reasoning_content":<片>}`;`toolCall(...)` 先发一帧 `delta.tool_calls[0] = {"index":0,"id":<id>,"type":"function","function":{"name":<名>,"arguments":<参数>}}`;收尾帧 `delta:{}` + `"finish_reason":"stop"`(工具调用是 `"tool_calls"`);请求体含 `"include_usage":true` 时在收尾帧后追加一帧 `choices:[]` 带 usage;`endWithDone` 为真再发 `data: [DONE]`。`streamCut` 写完最后一片就 `close()` 这次交换,后面的都不发。
- 非流式:`choices[0].message` 是 `{"role":"assistant","content":<内容>}`(带思考时加 `"reasoning_content":<思考>`;工具调用是 `"content":null` + `tool_calls[...]`),带 `id`、`object:"chat.completion"`、`created`、`model:"scripted-model"`、`usage`(`cachedTokens` 大于 0 时带 `"prompt_tokens_details":{"cached_tokens":<值>}`)。
- `failure(status, body)`:按给定状态码与原样响应体返回,两种模式都一样。
- 响应头:JSON 应答(含 `failure`)一律 `Content-Type: application/json`;SSE 一律 `text/event-stream`。200 非 JSON 那条也声明成 JSON——客户端按内容类型选解析器,声明成 JSON 才会去解析、才落到「解析失败」这条路。
- 路径以 `/embeddings` 结尾的请求(实际收到的是 `/v1/embeddings`):固定向量 `[0.1,0.2,0.3,0.4]`,`model:"scripted-embedding"`。

- [ ] **Step 4:跑 `mvn -o test -Dtest=ScriptedModelServerTest`,Expected: 5 个全过**
- [ ] **Step 5:Commit** `test(upgrade): 换栈护栏——可编排应答的假模型服务器`

### Task 2:模型接入层行为护栏

**Files:**
- Create: `T/com/springclaw/service/ai/ModelAccessTestSupport.java`
- Create: `T/com/springclaw/service/ai/ModelAccessGuardTest.java`

**Interfaces:**
- Consumes:Task 1 的 `ScriptedModelServer`。
- Produces(`ModelAccessTestSupport`,与 `AiProviderService` 同包,以使用包内构造器):

```java
final class ModelAccessTestSupport {
    static final String API_KEY = "test-upgrade-key";   // 不能是 "test-key":工厂把它当作「没配密钥」
    static final String MODEL_A = "m-a";
    static final String MODEL_B = "m-b";
    record TwoProviders(ScriptedModelServer a, ScriptedModelServer b) implements AutoCloseable {}
    record Probe<T>(List<T> items, Throwable error, boolean completed) {}
    static TwoProviders servers() throws IOException;                 // 两个服务器,默认应答 answer("默认回答")
    static SpringClawAiProperties properties(String aBaseUrl, String bBaseUrl, int timeoutSeconds);
    static AiProviderService service(SpringClawAiProperties properties);
    static ModelTransportGuardService guard();                         // new ModelTransportGuardService(new ChatResponsePolicyService(""), 90, 2)
    static ModelCallExecutor executor(AiProviderService service, ModelTransportGuardService guard);
    static String call(AiProviderService service);                     // system("你是助手") + user("你好") → content()
    static Flux<String> stream(AiProviderService service);
    static <T> Probe<T> probe(Flux<T> flux);                           // subscribe + CountDownLatch,等到结束或出错
    static ChatClient withAdvisor(ChatClient chatClient, Advisor advisor);   // chatClient.mutate().defaultAdvisors(advisor).build()
    static class EchoTool { @Tool(description = "回显文本") public String echo(String text) { return text; } }
}
```

`properties(...)`:primary(密钥 `API_KEY`、地址 a、`model` = `models` = `["m-a"]`)、qwen(密钥 `API_KEY`、地址 b、`model` = `models` = `["m-b"]`)、其余三个 `enabled=false`;`setActiveProvider("primary")`、`setRequestTimeoutSeconds(timeoutSeconds)`。primary 只给一个模型,失败后才会切到 qwen。
`service(...)` 旧栈写法照抄 `T/com/springclaw/service/ai/AiProviderServiceTest.newService`(第 322–344 行:`ObservationRegistry.NOOP`、`StaticListableBeanFactory` 提供 `RestClient.Builder` 与 `WebClient.Builder`、`RetryTemplate.builder().maxAttempts(1).build()`、最后一个参数是 `key -> ""`——不读环境变量里的密钥),只有工具管理器不照抄:传 `ToolCallingManager.builder().build()`(不能传 `mock(ToolCallingManager.class)`:旧栈的工具循环在 `OpenAiChatModel` 内部,用的是传给它的这个管理器,mock 会让工具调用空指针;生产里是 `AiProviderRuntime` 传入的、由 `ToolCallingAutoConfiguration` 提供的同款管理器);`AiProviderStateService` 的打桩也照抄那个方法(`resolvePreferredProvider("primary")` 返回 `"primary"`、`resolvePreferredModel(anyString(), anyString())` 返回第二个入参、`switchMode()` 返回 `"runtime-memory"`)。
`executor(...)` = `new ModelCallExecutor(service, guard, mock(LlmUsageRecordService.class), 2, 0)`。

- [ ] **Step 1:写 `ModelAccessGuardTest`**(每个测试用新的 `TwoProviders`、新的 guard,互不串冷却状态)

通过的(旧栈现状):

```java
baseUrlWithoutVersionSegmentGetsExactlyOneV1()            // a.baseUrl() → a.requests().get(0).path() == "/v1/chat/completions"
baseUrlWithVersionSegmentOrTrailingSlashIsNotDuplicated() // a.baseUrl()+"/v1" 与 +"/v1/" → "/v1/chat/completions";a.baseUrl()+"/api/coding/v3" → "/api/coding/v3/chat/completions"
longStreamIsNotCutByWholeRequestTimeout()                 // 超时 2 秒;stream(contentAfter(600,"一"),…("二"),"三","四","五") 共约 3 秒 → probe.completed == true、error == null、items 拼接 == "一二三四五"
stallLongerThanReadTimeoutEndsWithError()                 // 超时 2 秒;stream(content("先到的一半"), contentAfter(5000,"迟到的后半")) → completed == false、error != null、耗时 < 4500 毫秒
connectionRefusedIsTransportFailure()                     // 端口取自 ServerSocket(0) 后关掉;call 抛错;guard.isTransportFailure(抛出的) == true(不断言耗时)
providerErrorSwitchesToNextProvider()                     // a.reset(failure(429, "{\"error\":{\"message\":\"Requests rate limit exceeded\",\"type\":\"rate_limit\"}}"));executor.execute(active, "test", true, c -> c.chatClient().prompt().user("你好").call().content()) → value == "默认回答"、result.client().providerId() == "qwen"、a.requestCount() == 1
gatewayErrorSwitchesToNextProvider()                      // 同上,应答 failure(503, "{\"error\":{\"message\":\"upstream unavailable\"}}")
unauthorizedErrorDoesNotSwitchAndDoesNotCool()            // a 应答 failure(401, "{\"error\":{\"message\":\"bad key\"}}"):executor.execute(active, "test", true, ASK) 抛错;a.requestCount() == 1、b.requestCount() == 0;guard.isModelCoolingDown("primary", MODEL_A) 与 isProviderCoolingDown("primary") 都是 false(要经执行器调用:直接 call 的话 guard 根本没被用到,这两个断言恒真)
nonJsonSuccessResponseMustSwitch()                        // a 应答 failure(200, "not json at all")【Review Focus 3】→ 切到 qwen;a.requestCount() == 1;guard.isModelCoolingDown("primary", MODEL_A) == true、guard.isProviderCoolingDown("primary") == false(旧栈现状:切换成功后执行器直接返回,不调 markProviderFailure,只冷却出错的模型)
reasoningContentIsNotSentBack()                           // a.reset(toolCallWithReasoning("call-1","echo","{\"text\":\"hi\"}","思考内容不得回传"), answer("hi"));带 .tools(new EchoTool()) 调用 → 结果 "hi";a.requests().get(1).body() 不含 "reasoning_content" 与 "思考内容不得回传"
semanticRecallRunsOncePerRequestEvenWithToolCalls()       // a.reset(toolCall("call-1","echo","{\"text\":\"hi\"}"), answer("hi"));mock MemoryService:recallBySession(eq("s-1"), anyString(), anyInt()) 返回一条 Document;advisor = new SemanticMemoryAdvisor(memoryService, 8, 400);withAdvisor(active.chatClient(), advisor) 后带 .advisors(spec -> spec.params(Map.of("chat_memory_conversation_id","s-1","springclaw.user_id","u-1"))) 与 .tools(new EchoTool()) 调用 → 结果 "hi";verify(memoryService, times(1)).recallBySession(eq("s-1"), anyString(), anyInt())。会话 ID 走 advisor 参数,与生产代码 `ConversationAdvisorSupport.apply` 同一接法(旧栈上 `.toolContext(...)` 进不了 advisor 的 `request.context()`)
```

`@Disabled` 的三条(注解里写明「旧栈现状:见设计文档附录 A「现状实测」;升级后在 Task 10/11 启用」;第三条的现状附录 A 里原先没登记,已补):

```java
streamCutMidStreamMustFail()          // 【Review Focus 1】a.reset(streamCut(content("前半"), content("后半")));probe(stream(active)) → completed == false、error != null、guard.isTransportFailure(error) == true、error.getMessage() 含 "premature end of stream"
rateLimitWithoutKeywordsMustSwitch()  // 【Review Focus 2】a 应答 failure(429, "{\"error\":{\"code\":\"RATE_LIMITED\",\"msg\":\"slow down\"}}") → 切到 qwen;a.requestCount() == 1
cachedPromptTokensAreReported()       // a.reset(answerWithUsage("ok", new Usage(11, 7, 5)));ChatResponse r = …call().chatResponse();TokenCacheUsageExtractor.extract(r.getMetadata().getUsage().getPromptTokens(), r.getMetadata().getUsage()).hitTokens() == 5
```

`ASK`(测试类里的常量,`ModelCallExecutor.ModelOperation<String>`)= `client -> client.chatClient().prompt().user("你好").call().content()`;`active` = `service.activeClient()`。

- [ ] **Step 2:跑 `mvn -o test -Dtest=ModelAccessGuardTest`,Expected: 11 过、3 跳过(上面三条 `@Disabled`);哪条在旧栈上不过,先查清原因再决定是改断言还是标 `@Disabled` 并写明现状**
- [ ] **Step 3:Commit** `test(upgrade): 换栈护栏——模型接入层行为`

### Task 3:基线工具与模型请求线格式基线

**Files:**
- Create: `T/com/springclaw/testsupport/UpgradeBaseline.java`
- Create: `T/com/springclaw/service/ai/ModelWireBaselineTest.java`
- Create(记录模式生成):`TR/upgrade-baseline/{chat-request-body,embedding-request-body,failure-decisions,bean-output-converter-format}.json`

**Interfaces:**
- Produces(`UpgradeBaseline`):

```java
public final class UpgradeBaseline {
    public static final String RECORD_PROPERTY = "springclaw.baseline.record";
    public static String canonicalJson(String json);        // 解析后对象键递归排序、紧凑输出;数字统一成 decimalValue().stripTrailingZeros().toPlainString()
    public static String canonicalJson(Object value);
    public static String shapeJson(String json);            // 只留结构:对象→各键的形状,数组→首元素的形状(空数组→[]),字符串→"string",数字→"number",布尔→"boolean",null→null
    public static String baselineResource(String directory, String name);   // 读 TR/upgrade-baseline/<directory>/<name>.json;directory 为空串表示根目录
    public static List<String> baselineNames(String directory);              // 该子目录下全部 .json 的基线名;目录不存在返回空列表
    public static ObjectMapper newMapper();                                   // 与注入到生产代码的 mapper 开关一致:旧栈正文见下,Task 9 换成新栈里与 Boot 4.2.1 注入的 JsonMapper 开关一致的写法(在 Task 9 实测确定)
    public static void assertEqualsToBaseline(String name, String actual);          // 记录模式:写进当前子目录并通过;比对模式:从当前子目录读,缺文件或不同则失败并打印两边
    public static void assertShapeEqualsToBaseline(String name, String json);       // 对 shapeJson(json) 做同样的事
}
```

`newMapper()` 旧栈正文是 `Jackson2ObjectMapperBuilder.json().featuresToDisable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS, SerializationFeature.WRITE_DURATIONS_AS_TIMESTAMPS).build()`。项目没有自己的 Jackson 配置(`src/main` 下没有 `ObjectMapper` bean、没有 builder customizer,`application.yml` 里没有 `spring.jackson.*`),生产代码从 Spring 拿到的 mapper 是 Boot 的 `JacksonAutoConfiguration` 建的。它不等于裸的 `Jackson2ObjectMapperBuilder.json().build()`:Boot 多关了上面两个开关,把 `Instant`、`Duration` 写成 ISO-8601 字符串,裸构建器写成数字、`LocalDateTime` 写成数组(2026-12-29 用一次性探针对比过开关与样本输出:上面这行与 Boot 注入的 mapper 开关全同、样本输出逐字相同)。这个 mapper 已注册 `JavaTimeModule`,读的时候容忍未知键。裸的 `new ObjectMapper()` 不行:读不了 `Instant` 字符串,还会把时间写成数字,和线上存的对不上。Task 4 的测试把它传给注入 mapper 的生产入口,并用它读回。

这个类里只有 `newMapper()` 的正文在 Task 9 随升级更换,其余升级前后原样编译,所以遍历 `JsonNode` 只用两版 Jackson(2.19.2 与 3.1.9)都有的方法:`isObject()`、`isArray()`、`isValueNode()`、`isNumber()`、`isTextual()`、`isBoolean()`、`isNull()`、`size()`、`get(int)`、`textValue()`、`booleanValue()`、`decimalValue()`、`properties()`(两版都返回 `Set<Map.Entry<String, JsonNode>>`)、`values()`(2.19.2 返回 `Iterator`、3.1.9 返回 `Collection`,只用增强 `for` 遍历,不声明它的类型)。不许用 `fields()`、`fieldNames()`、`elements()`(3.x 已删),也不许用 `propertyNames()`、`isString()`、`asString()`、`stringValue()`(2.19.2 没有)。

- [ ] **Step 1:写 `ModelWireBaselineTest`**(夹具用 Task 2 的 `ModelAccessTestSupport`)

```java
chatRequestKeepsModelVisibleFields()   // call 后解析 a.requests().get(0):model == MODEL_A、temperature == 0.2、stream == false、messages[0].role == "system"、messages[0].content == "你是助手"、messages[1].role == "user"、messages[1].content == "你好";headers.get("authorization") == "Bearer test-upgrade-key"
chatRequestBodyBeforeUpgrade()         // UpgradeBaseline.assertEqualsToBaseline("chat-request-body", canonicalJson(请求体))【一次性对照,Task 10 审完差异后删除】
failureDecisionsTable()                // 见下;UpgradeBaseline.assertEqualsToBaseline("failure-decisions", canonicalJson(表))
embeddingRequestHitsEmbeddingsPath()   // SpringClawEmbeddingProperties:密钥 API_KEY、baseUrl a.baseUrl()+"/v1"(旧栈按 base URL 原样拼 embeddingsPath,不补版本段:不带 /v1 时实际请求的是 /embeddings);EmbeddingModel m = new EmbeddingConfig().openClawEmbeddingModel(props, 一个没打桩的 ObjectProvider<RestClient.Builder> 替身:mock(ObjectProvider.class),getIfAvailable() 默认返回 null);m.embed("你好") 非空;a.requests().get(0).path() == "/v1/embeddings";请求体 model == "text-embedding-v4";assertEqualsToBaseline("embedding-request-body", canonicalJson(请求体))【一次性对照,Task 10 审完差异后删除】
beanOutputConverterFormat()            // new BeanOutputConverter<>(ProbeRecord.class).getFormat() → assertEqualsToBaseline("bean-output-converter-format", 文本);另硬断言:convert(new ProbeRecord("a", 1)) 得到同等对象
```

`ProbeRecord` 是测试里的 `record ProbeRecord(String name, int count) {}`。

`failureDecisionsTable()`:对下表每个场景,用新的 `TwoProviders`、`guard()` 跑一次,记 `{completed, errorType, transportFailure, coolsDown, reason}`。非流式场景用 `call()` 包在 try/catch 里;流式场景用 `probe(stream(...))`。`transportFailure` = `guard.isTransportFailure(error)`;先 `guard.markFailure("primary", error)` 再取 `coolsDown` = `guard.isProviderCoolingDown("primary")`;`reason` = `new ChatResponsePolicyService("").simplifyFailureReason(error.getMessage())`(没有 error 时为 null)。`reason` 里的端口号记成占位符 `<port>`:`connectRefused` 与 `stall` 两行的文案带着 `127.0.0.1:<随机端口>`(端口来自 `ServerSocket(0)` 与 `ScriptedModelServer` 绑的 `127.0.0.1:0`),旧栈原样透传,不占位的话同一份代码两次跑出的基线不同。只替换端口号,主机、路径与其余文案原样保留;只对 `reason` 这一列做。

| 键 | a 的应答 | 方式 |
|---|---|---|
| `connectRefused` | (地址指向已关闭的端口) | call |
| `stall` | `stream(content("一半"), contentAfter(5000, "后半"))` | stream |
| `http429WithKeyword` | `failure(429, …"rate limit"…)` | call |
| `http429WithoutKeyword` | `failure(429, {"error":{"code":"RATE_LIMITED","msg":"slow down"}})` | call |
| `http503` | `failure(503, …)` | call |
| `http401` | `failure(401, …)` | call |
| `nonJson200` | `failure(200, "not json at all")` | call |
| `streamCut` | `streamCut(content("前半"), content("后半"))` | stream |

- [ ] **Step 2:跑 `mvn -o test -Dtest=ModelWireBaselineTest -Dspringclaw.baseline.record=true`,Expected: 全过,4 个基线文件生成;打开 `failure-decisions.json` 确认内容与设计文档附录 A「现状实测」一致(不一致就以实测为准,在交付记录里写明);去掉 `-Dspringclaw.baseline.record=true` 再跑两次,Expected: 都是 5 过、0 失败,基线文件没有变化(同一份代码三次结果相同;不同就停下报告,不要自己加别的过滤)**
- [ ] **Step 3:改坏 `TR/upgrade-baseline/chat-request-body.json` 里任一值,跑 `mvn -o test -Dtest=ModelWireBaselineTest`,Expected: FAIL;还原后再跑,Expected: PASS**
- [ ] **Step 4:Commit** `test(upgrade): 换栈护栏——基线工具与模型请求线格式基线`

### Task 4:持久化 JSON 形状基线

**Files:**
- Create: `T/com/springclaw/architecture/PersistedJsonShapeBaselineTest.java`
- Create: `T/com/springclaw/architecture/PersistedJsonFixtures.java`
- Create(记录模式生成):`TR/upgrade-baseline/` 下表各文件

**Interfaces:**
- Consumes:`UpgradeBaseline.assertEqualsToBaseline`、`newMapper()`。
- Produces:每个名字对应一份「旧栈写出来的内容」,Task 12 与 Task 17 靠它判定形状有没有变。
- Produces:`PersistedJsonFixtures`(同包,包内可见)——每个基线名对应的固定输入与期望值(`static` 常量与工厂方法,命名为 `<基线名的驼峰形式>Input()` / `…Expected()`)。只放数据:不 import Jackson 与 Spring AI 的类型,Task 17 的互读测试要把它原样拷到旧代码里用。

| 测试方法 | 生产入口 | 夹具照抄 | 基线名 |
|---|---|---|---|
| `toolAuditPayloadShapeStaysReadable` | `MessageEventToolAuditService.recordInvoke(toolName, status, detail, ToolExecutionContext)` 写出的事件内容 | `T/com/springclaw/tool/runtime/impl/MessageEventToolAuditServiceTest` | `tool-audit-payload` |
| `toolInvocationSnapshotShapeStaysStable` | `ToolInvocationSnapshotService.capture("tool", "toolset", new Object[]{new ProbeArgs("z", 1), Map.of("b", 1, "a", "x"), "str"}, "low")` 返回值里的 `argumentsCanonicalJson`(`ProbeArgs` 是 `PersistedJsonFixtures` 里的 `record ProbeArgs(String zeta, int alpha) {}`,字段故意不按字母序) | `T/com/springclaw/service/proposal/ToolInvocationSnapshotServiceTest`(`newService`、`mockGit` 的写法) | `tool-invocation-snapshot` |
| `toolProposalListEncodesTheSameWay` | `ToolInvocationProposalEntity.encodeList(...)` | 同上 | `tool-proposal-list` |
| `memoryRecordTagsEncodeTheSameWay` | `MemoryRecordEntity.encodeList(...)` | 找该类的现有测试;没有就自建最小对象 | `memory-record-tags` |
| `asyncChatResultShapeStaysReadable` | `AsyncChatResultStore.markCompleted(...)` 传给 `RBucket.set(...)` 的 JSON(`RedissonClient`、`RBucket` 用 Mockito 替身,写法见 `AsyncChatResultStoreProjectionTest` 第 193 行起) | `T/com/springclaw/service/chat/async/AsyncChatResultStoreProjectionTest` | `async-chat-result` |
| `runStateAndRunEventShapeStayReadable` | `MySqlRunLifecycleStore.create(RunState, RunEvent.Draft)` 传给 `JdbcTemplate.update` 的 `state_json` 与 `event_json` 参数(`JdbcTemplate` 用 Mockito 替身) | `T/com/springclaw/runtime/contract/RunStateContractTest`、`RunEventContractTest` | `run-state`、`run-event` |
| `workspaceToolResultShapeStaysReadable` | `ToolExecutionResultSerializer.serialize(...)`(`result` 入参用 `LinkedHashMap`,不用 `Map.of`:`resultType` 记的是入参的类名,不把 JDK 内部类名记进基线) | `T/com/springclaw/service/workspace/ToolExecutionResultSerializerTest` | `workspace-tool-result` |
| `redisShortTermMemoryShapeStaysReadable` | `RedisShortTermMemoryStore.append(scope, entry)` 传给 `RScript.eval` 的第 3 个可变参数(即 Lua 里的 `ARGV[3]`;`RedissonClient`、`RScript` 用 Mockito 替身,写法见 `RedisShortTermMemoryStoreTest` 里的 `failingRedisson`),不需要真实 Redis | `T/com/springclaw/service/memory/store/RedisShortTermMemoryStoreTest` | `redis-short-term-memory` |
| `rabbitAsyncMessagesKeepHeadersAndBody` | `new RabbitMQConfig().rabbitMessageConverter().toMessage(payload, new MessageProperties())` 的头、`contentType` 与体;payload 分别取 `AsyncChatRequestMessage` 与 `AsyncChatResultPayload` 各一个固定实例 | — | `rabbit-message-async-request`、`rabbit-message-async-result` |

`toolInvocationSnapshotShapeStaysStable` 另加硬断言:`snapshot.argumentsHash()` 等于记录模式跑出来的字面量(64 位十六进制,写死在测试里),哈希算法升级前后必须一致——`argumentsHash` 是拿 `toolName`、`toolsetId` 与 `argumentsCanonicalJson` 拼起来算的 SHA-256,用户确认工具调用时靠它复算比对。Jackson 3 默认把对象属性改成按字母序输出,同一个入参的 JSON 会变、哈希跟着变;入参里那个 `ProbeArgs` 就是为了让这种变化落到这条断言上。

- [ ] **Step 1:写 `PersistedJsonFixtures` 与测试**(记录每个入口「写出的那个对象或文本」的 `canonicalJson`;RabbitMQ 的记 `{"headers": <头的映射>, "contentType": <`MessageProperties.getContentType()`>, "body": <体字符串>}`(`contentType` 决定消费端的转换器认不认这条消息,Task 12 Step 3 的判断靠它);读回用的 mapper,以及传给注入 mapper 的生产入口的 mapper——`MessageEventToolAuditService` 的公开构造器、`MySqlRunLifecycleStore`、`AsyncChatResultStore`、`ToolExecutionResultSerializer`——都取 `UpgradeBaseline.newMapper()`。随时间或随机变化的值在记基线之前换成固定占位符,规则写在 `PersistedJsonFixtures` 里,并且只替换同类型的值(值的类型变了就原样保留,让比对失败,这样占位符不会把「数字变成字符串」这类变化盖掉):`async-chat-result` 的 `completedAt`(`markCompleted` 取的是当前时间)→ 固定数字 `0`(它读回来是 `Long`,不能用字符串占位符——基线文件的内容要能被生产读路径原样读回,Task 17 新旧两个方向互读都靠它);`run-event` 的 `eventId`(`MySqlRunLifecycleStore` 给每条事件现生成随机 ID)→ `<uuid>`)
- [ ] **Step 2:跑 `mvn -o test -Dtest=PersistedJsonShapeBaselineTest -Dspringclaw.baseline.record=true`,Expected: 全过、11 个基线文件生成**
- [ ] **Step 3:跑 `mvn -o test -Dtest=PersistedJsonShapeBaselineTest`(比对模式);再改坏任一基线文件里的一个值,Expected: FAIL;还原后 PASS**
- [ ] **Step 4:Commit** `test(upgrade): 换栈护栏——持久化 JSON 形状基线`

### Task 5:HTTP 形状、健康检查与默认 HTTP 底层实现基线

**Files:**
- Create: `T/com/springclaw/architecture/ChatHttpShapeBaselineTest.java`
- Create: `T/com/springclaw/architecture/RestClientTransportBaselineTest.java`
- Modify: `T/com/springclaw/controller/ChatControllerSpringBootCanonicalSmokeIT.java`(加一个测试方法)
- Create(记录模式生成):`TR/upgrade-baseline/{http-chat-send,http-chat-async-accepted,http-chat-async-result,http-chat-async-result-miss,http-chat-history,http-chat-history-message,rest-client-user-agent}.json`

- [ ] **Step 1:写 `ChatHttpShapeBaselineTest`**(standalone MockMvc,写法参照 `T/com/springclaw/service/chat/impl/ChatControllerCanonicalHttpSmokeTest`;`ChatController` 依赖全 mock:send、async、poll 与空列表的 history 用公开的 10 参构造器;非空的 history 用例用公开的 13 参构造器(`conversationHistorySource` 传 `"canonical"`,`ConversationHistoryDeriver` 也是 mock——生产默认走 canonical 路径,10 参构造器把它写死成 `message-event`)。独立 MockMvc 不注册拦截器,所以不经过 `AuthService.authenticateToken`;登录用户靠 `RequestUserContextHolder.set(new RequestUserContext("u-1", "USER", <当前时间 + 60 秒>))` 放进去,`@AfterEach` 里 `RequestUserContextHolder.clear()`;请求上下文里有角色码,`resolveRoleByUserId` 不会被调到。打桩:`runIdentityFactory.create()` → `"r-1"`;`chatService.chat(any(AcceptedChatCommand.class))` → `new ChatResponse("r-1", "s-1", "固定回答", "m-a", 1L)`;`asyncChatResultStore.find("r-1", "u-1")` → 一个固定的 `AsyncChatResultPayload`。`messageEventService` 不用打桩:mock 的 `countSessionEvents` 默认返回 0、`listSessionEvents` 默认返回空列表,正好是「依赖返回空列表」)

```java
sendKeepsApiResponseEnvelope()      // POST /api/chat/send {sessionKey:"s-1", message:"hi", channel:"api", responseMode:"agent"} → 200;$.code == 0;UpgradeBaseline.assertShapeEqualsToBaseline("http-chat-send", 体)
asyncAcceptKeepsItsShape()          // POST /api/chat/async(同上) → $.code == 0、$.data.status == "QUEUED";assertShapeEqualsToBaseline("http-chat-async-accepted", 体)
asyncPollKeepsHitAndMissShapes()    // GET /api/chat/async/r-1 未命中:$.code == 40404、$.message == "未找到异步结果: r-1"、assertShapeEqualsToBaseline("http-chat-async-result-miss", 体)(`data: null` 也在里面);命中(asyncChatResultStore.find("r-1","u-1") 返回固定 payload):assertShapeEqualsToBaseline("http-chat-async-result", 体)
historyKeepsItsShape()              // GET /api/chat/history?sessionKey=s-1(依赖返回空列表):assertShapeEqualsToBaseline("http-chat-history", 体)
historyMessageKeepsItsShape()       // GET /api/chat/history?sessionKey=s-1(13 参构造器;conversationHistoryDeriver.deriveFull("s-1", 80) 返回 1 条固定 ConversationTurn:new ConversationTurn(ConversationTurn.Role.USER, "hi", "run-1", "api", "u-1", Instant.ofEpochMilli(1_700_000_000_000L), ConversationTurn.Source.CANONICAL)):200;$.code == 0;assertShapeEqualsToBaseline("http-chat-history-message", 体)
```

- [ ] **Step 2:在 `ChatControllerSpringBootCanonicalSmokeIT` 加 `healthEndpointStaysStatusOnly()`**:`GET /actuator/health` → 200、`$.status == "UP"`、`$.groups` 不存在
- [ ] **Step 3:写 `RestClientTransportBaselineTest`**(本地 JDK `HttpServer` 把收到的 `User-Agent` 头原样回显)

```java
defaultRestClientKeepsItsHttpLibrary()   // RestClient.builder().build().get(uri).retrieve().body(String.class) → assertEqualsToBaseline("rest-client-user-agent", 回显值里 "/" 前的库名——不含版本号,升级后版本会变);另硬断言:回显值以 "ReactorNetty/" 开头
```

- [ ] **Step 4:跑 `mvn -o test -Dtest='ChatHttpShapeBaselineTest,RestClientTransportBaselineTest' -Dspringclaw.baseline.record=true`,再跑 `scripts/it.sh mvn -o verify -Dit.test=ChatControllerSpringBootCanonicalSmokeIT`,Expected: 全过,7 个基线文件生成**
- [ ] **Step 5:Commit** `test(upgrade): 换栈护栏——HTTP 形状、健康检查、默认 HTTP 底层实现`

### Task 6:异步消息重试基线

**Files:**
- Create: `T/com/springclaw/service/chat/async/AsyncChatConsumerRetryIT.java`

**Interfaces:**
- Consumes:真实 RabbitMQ、Redis、MySQL(`scripts/it.sh` 提供)。
- Produces:固定「一条总失败的消息共处理 3 次后进死信队列」(旧栈是 `application.yml` 的 `spring.rabbitmq.listener.simple.retry.max-attempts: 3`;新栈按 D9、R11 写成 `max-retries: 2`,总次数相同)。

- [ ] **Step 1:写 `AsyncChatConsumerRetryIT`**:`@SpringBootTest` 的属性照抄 `ChatControllerSpringBootCanonicalSmokeIT` 的 `@SpringBootTest(properties = …)`,再追加四项,把交换机和三条队列换成这个测试专用的名字:`springclaw.rabbitmq.chat-exchange=chat.upgrade-retry.exchange`、`springclaw.rabbitmq.chat-request-queue=chat.upgrade-retry.request`、`springclaw.rabbitmq.chat-response-queue=chat.upgrade-retry.response`、`springclaw.rabbitmq.chat-dead-letter-queue=chat.upgrade-retry.dead`(同一轮 Failsafe 里,前面几个集成测试类的上下文还活着,它们的监听器也订阅着 `chat.request.queue`,会把这个测试发的消息抢走;换了名字,只有本测试上下文的监听器收这条队列,声明、转换器、消费者和重试配置仍然是项目自己的);`@AutoConfigureMockMvc`;替身只有三个:`@MockitoBean ChatServiceImpl chatService`(声明成具体类:主代码里 `TaskExecutionService` 按具体类型 `ChatServiceImpl` 注入,只实现接口 `ChatService` 的替身会让上下文起不来;消费者 `ChatMessageConsumer` 按接口注入,具体类的替身两处都满足)、`@MockitoSpyBean AsyncChatResultStore store`、`@MockitoBean AuthService`(打桩照抄那个类);`ChatMessageProducer`、`RunIdentityFactory`、`ChatMessageConsumer` 用真的(消息要真的发到队列,run 要真的被受理);另注入 `AmqpAdmin`。等待用 Awaitility(`spring-boot-starter-test` 自带;Task 9 之后若编译不过,说明新 starter 不再带它,就在 `pom.xml` 的测试依赖里显式加 `org.awaitility:awaitility`,版本由 Boot 托管)。

```java
aMessageThatAlwaysFailsIsProcessedThreeTimesThenDeadLettered() {
    // when(chatService.chat(any(AcceptedChatCommand.class))).thenThrow(new IllegalStateException("boom"));
    // doThrow(new IllegalStateException("store down")).when(store).markFailed(any(), anyString());
    // 经 MockMvc POST /api/chat/async(带 Bearer 头,请求体同 Task 5),$.code == 0
    verify(chatService, timeout(20_000).times(3)).chat(any(AcceptedChatCommand.class));
    verify(store, timeout(20_000).times(3)).markFailed(any(), anyString());
    // 第二条也要 timeout:第 3 次 chat 一登记,不带 timeout 的下一条会抢在第 3 次 markFailed 之前
    // Awaitility 至多 20 秒:amqpAdmin.getQueueInfo("chat.upgrade-retry.dead").getMessageCount() == 1
    // amqpAdmin.getQueueInfo("chat.upgrade-retry.request").getMessageCount() == 0
    // verify(chatService, times(3)).chat(any(AcceptedChatCommand.class))
    // verify(store, times(3)).markFailed(any(), anyString())
    // 最后两条不带 timeout:上面两条带 timeout 的数到 3 次就通过,只守得住「至少 3 次」;消息进了死信队列就不会再被处理,这里的次数是最终值,偏多、偏少都会失败
}
```

「处理 3 次」的依据(读代码核实):`consume` 里 `chatService.chat` 抛的错被 catch 住,但 `markFailed` 不在 try 里,它抛出的异常会传出 `consume`;监听器在进程内重试,`max-attempts: 3` 就是共处理 3 次(间隔 1 秒、2 秒;新栈的 `max-retries: 2` 总次数相同)。重试用尽后因为 `default-requeue-rejected: false`、抛的又不是 `AmqpRejectAndDontRequeueException`,消息经 `x-dead-letter-exchange` 进 `chat.dead-letter.queue`。消费方法被调到,说明监听器仍在用项目自己的 `MessageConverter`(转换失败进不到 `consume`);`requireMatchingAcceptance` 逐字段比对通过,说明消息反序列化无损。不加正向用例:`ChatService` 是 mock,不会把 run 推到 COMPLETED,`markCompleted` 会抛。

- [ ] **Step 2:跑 `scripts/it.sh mvn -o verify -Dit.test=AsyncChatConsumerRetryIT`,连跑 2 次,Expected: 两次都 PASS(这个测试靠时序,跑一次不算数)。「故意改坏」两个方向都要做:偏多——前面加环境变量 `SPRING_RABBITMQ_LISTENER_SIMPLE_RETRY_MAX_ATTEMPTS=4` 跑同一个命令(共处理 4 次),Expected: FAIL 在最后那两条不带 timeout 的 `times(3)` 上;偏少——把最后那条 `times(3)` 临时改成 `times(4)`,Expected: FAIL;都还原后再跑一次,Expected: PASS。若监听器实际行为与上面的假设不符(次数不是 3、或不进死信),查清原因写进交付记录;不放宽断言**
- [ ] **Step 3:Commit** `test(upgrade): 换栈护栏——异步消息重试到死信队列`

### Task 7:向量召回隔离护栏

**Files:**
- Create: `T/com/springclaw/testsupport/TestRedisClients.java`
- Create: `T/com/springclaw/service/memory/VectorRecallIsolationIT.java`
- Create(记录模式生成):`TR/upgrade-baseline/redis-vector-record.json`

**Interfaces:**
- Produces:
  - `TestRedisClients.singleton(String host, int port)`(旧栈返回 `JedisPooled`;Task 9 换成 `RedisClient`,调用方不变)。
  - `VectorRecallIsolationIT`(真实 Redis Stack;类上 `@EnabledIfEnvironmentVariable(named = "REDIS_PORT", matches = ".+")`;`@BeforeAll` 先调 `ExternalServiceGuard.refuseDefaultEndpoint(address, "Redis", 6379)`,写法照抄 `RedisShortTermMemoryStoreTest`)。

夹具:`ConstantEmbeddingModel`(内部类,实现 `EmbeddingModel`:`call(EmbeddingRequest)` 给每条输入返回同一个 4 维向量 `[0.2f,0.2f,0.2f,0.2f]`,`embed(Document)` 返回同一个向量,`dimensions()` = 4;两栈的 `embed(Document)` 都是必须实现的抽象方法,结果用 `new Embedding(vector, index)` 构造,两栈的构造器都是 `(float[], Integer)`);索引名与键前缀用固定值 `springclaw-upgrade-baseline` / `springclaw-upgrade-baseline:`(跑之前先 `FT.DROPINDEX … DD` 清掉上次残留,跑完再清一次);`RedisVectorStore.builder(client, EMBEDDINGS).indexName(..).prefix(..).initializeSchema(true).metadataFields(tag("sessionKey"), tag("channel"), tag("userId"), tag("role"), numeric("timestamp")).build()`;接着调 `store.afterPropertiesSet()`(索引在这一步建;`build()` 不建,不经 Spring 容器要自己调)。观测点 `VectorStore observed = mock(VectorStore.class, AdditionalAnswers.delegatesTo(store))`:Mockito 的接口替身,只记录调用,所有调用原样转给真实库(两版 `VectorStore` 的抽象方法相同,升级后这一行不用改);被测对象 `new VectorMemoryService(observed, true, 12)`。

- [ ] **Step 1:写测试**(两条文档:`sessionKey = "feishu:ou_o'neil"`、`userId = "user-o'neil"` 的「花生过敏」;`sessionKey = "boring-session"`、`userId = "plain-user"` 的「喜欢徒步」)

```java
recallWithQuoteInSessionKeyReturnsOnlyThatSession()   // recallBySession("feishu:ou_o'neil", "过敏", 5):非空;每条 metadata 的 sessionKey 都等于入参【Review Focus 4】
recallNeverCrossesUsers()                             // recallByUser("user-o'neil", "过敏", 5):非空;每条 metadata 的 userId 都等于入参【Review Focus 4】
quoteInSessionKeyIsHandledWithoutFallback()           // clearInvocations(observed);上面两次召回之后:verify(observed, times(2)).similaritySearch(ArgumentCaptor<SearchRequest>)——恰好 2 次,每次召回 1 次;每个请求的 getFilterExpression() 都非空;runtimeStatus().vectorFailureCount() == 0
oldStackVectorRecordIsRecordedForUpgrade()            // store.add(一条固定文档:new Document("baseline-doc", "基线向量记录", metadata)——sessionKey "baseline-session"、channel "api"、userId "baseline-user"、role "assistant"、timestamp 1L;向量由 ConstantEmbeddingModel 现算,这个构造器两栈都有);UpgradeBaseline.assertEqualsToBaseline("redis-vector-record", UpgradeBaseline.canonicalJson(Map.of("key", <前缀>baseline-doc, "json", client.jsonGet(<那个键>))))
```

第三条为什么看发出去的请求、而不只看计数:`VectorMemoryService.searchFromVector`(`M/service/memory/impl/VectorMemoryService.java:153–196`)带过滤条件的检索抛异常时,会退回再发一次**不带**过滤条件的检索、在内存里按元数据过滤一遍;这条退回路径不计数、不打日志,只有第二次也抛才让 `vectorFailureCount` 加一。退回之后召回结果照样正确,所以只看结果和计数都发现不了。发出去的请求不一样:没退回时每次召回 1 次检索、带过滤条件;退回时 2 次,第 2 次没有 `filterExpression`。夹具是整个类共用的,替身上的调用会跨用例累计,所以第三条开头先 `clearInvocations(observed)`。

第三条在旧栈上的实测结果(2026-12-30):红——每次召回 2 次检索(第 1 次带过滤条件,在 Redis 里报 `JedisDataException: Syntax error`;第 2 次不带),所以提交时带 `@Disabled`。升级后它也转不了绿——2.1.1 的转换器不转义「:」——怎么处理见 Task 18 Step 1。触发的是键里的「:」与「-」(飞书会话键都带「:」),不是单引号:1.1.2 的 `RedisFilterExpressionConverter` 不做 RediSearch 层的转义;把键里的这两个字符临时去掉、单引号保留,第三条就是绿的。详见设计文档附录 A「现状实测」。

`VectorStore.add` 只收 `List<Document>`(第四条是 `store.add(List.of(document))`)。基线记的是这条键的 JSON 内容,不记 `DUMP` 的字节:`RedisVectorStore` 用 `JSON.SET`(根路径)写入,键类型是 JSON(`TYPE` 返回 `ReJSON-RL`),`HGETALL` 对它报 `WRONGTYPE`;`DUMP` 的字节绑着服务器与模块自己的序列化格式,CI 的 Redis 镜像与本机的不是同一个构建。`client.jsonGet(key)` 返回服务端解析后的对象(整数会变成小数,`canonicalJson` 写回整数形式)。这个调用与 Task 18 的 `jsonSetWithEscape` 在 Jedis 6.0.0 与 8.0.2 上签名相同,Task 9 换客户端类型后调用处不用改。

- [ ] **Step 2:跑 `scripts/it.sh mvn -o verify -Dit.test=VectorRecallIsolationIT -Dspringclaw.baseline.record=true`,Expected: 全过;跑完 `git status --porcelain` 里已跟踪文件零改动——记录模式会连带重写 Task 3–5 的基线,内容相同时看不出差别,若有已跟踪文件被改,把差异存证后还原,不要提交(原因见 Task 8 Step 0)。再不带 `-Dspringclaw.baseline.record=true` 连跑 2 次,Expected: 两次都全过(确认 `jsonGet` 读回的内容每次一样;不一样就停下报告,不要自己加别的过滤)。「故意改坏」三次,每次还原后都再跑一次确认 PASS:① 改坏基线里的一个值,Expected: 第四条 FAIL;② 把 `recallNeverCrossesUsers` 期望的 userId 改成另一个用户,Expected: 第二条 FAIL;③ 模拟退回——临时把 `AdditionalAnswers.delegatesTo(store)` 换成自定义的 `Answer`:凡是 `getFilterExpression() != null` 的 `similaritySearch` 都抛 `IllegalStateException`(不能只抛第一次:夹具全类共用,第三条排在其它用例之后执行,「只抛第一次」会被前面的用例用掉),其余照旧转给真实库,Expected: 第三条 FAIL(每次召回 2 次检索,共 4 次,一半没有过滤条件),另两条关于召回结果的断言照样通过(退回之后在内存里过滤,结果相同)。这个改坏只在第三条本来是绿的时候才有意义;旧栈上第三条本来就红(见上面「实测结果」),要先临时把键里的「:」「-」去掉(单引号保留)得到绿,再加这个改坏。`quoteInSessionKeyIsHandledWithoutFallback` 若在旧栈上失败而前两条通过:给它加 `@Disabled("旧栈现状:…")` 并写明失败时看到了几次检索、哪一次没有过滤条件,留给 Task 18 Step 1 处理**。若某次运行只在 `ModelWireBaselineTest.failureDecisionsTable` 失败、差异是某格的 `reason` 变成「上游模型服务返回 50x…」:那是 Task 8 Step 0 要修的已知不稳定(端口号里碰巧带 502/503/504/429),同一条命令重跑一次,两次的命令与结果都写进报告
- [ ] **Step 3:Commit** `test(upgrade): 换栈护栏——向量召回隔离与旧格式向量记录`

### Task 8:PR-0 收尾

**Files:**
- Modify: `T/com/springclaw/service/ai/ModelWireBaselineTest.java`(Step 0:`decide()` 里两行的先后;Step 1:包住 `stall` 场景)
- Modify: `T/com/springclaw/service/ai/ModelAccessTestSupport.java`(Step 1:加一个包内可见的小工具;它和两个测试类同在 `com.springclaw.service.ai` 包)
- Modify: `T/com/springclaw/service/ai/ModelAccessGuardTest.java`(Step 1:包住 `stallLongerThanReadTimeoutEndsWithError`)
- 可能修改 Task 1–7 的其它测试(只在查清原因之后)
- Modify: `scripts/it.sh`(Step 3 补充:一次性 MySQL 的连接数上限 50 → 200)

- [ ] **Step 0:修 `ModelWireBaselineTest.decide()` 的不稳定**——现在是 `withPortPlaceholder(new ChatResponsePolicyService("").simplifyFailureReason(error.getMessage()))`:先简化失败原因,后把端口换成 `<port>`。`ChatResponsePolicyService.simplifyFailureReason`(`M/service/chat/impl/ChatResponsePolicyService.java:202` 起)按子串判 `"503"`、`"502"`、`"504"`、`"429"`,而报错文案里带着本机的临时端口号(49152–65535;按单个端口算约 3%,实际更高——macOS 顺序分配临时端口,落进 504x 一带时一次运行里的两个端口会一起中,Task 7 的 13 次完整运行里翻了 2 次);碰上时 `failure-decisions.json` 里 `connectRefused`、`stall` 两格的 `reason` 被改写成「上游模型服务返回 504，请求超时。」之类——比对模式偶发变红,记录模式会静默写坏基线(Task 7 的一次记录模式运行里实际发生过)。改成先换端口再简化:
  ```java
  error == null ? null : new ChatResponsePolicyService("").simplifyFailureReason(
          withPortPlaceholder(error.getMessage()))
  ```
  Run: `mvn -o test -Dtest=ModelWireBaselineTest`,连跑 3 次。Expected: 3 次都 PASS,跑完 `git status` 为空(基线内容不变:换成 `<port>` 之后文案里没有端口号,简化结果与端口里不含这些数字时相同)。基线内容若变了,停下报告——不要改基线,不要在旧栈上重新记录。
- [ ] **Step 1:压掉两处框架内部的读超时堆栈**——`ModelAccessGuardTest.stallLongerThanReadTimeoutEndsWithError` 与 `ModelWireBaselineTest.failureDecisionsTable` 的 `stall` 场景,每次运行都让 Spring AI 的 `MessageAggregator` 打 3 段 `ReadTimeoutException` 堆栈(这是 Part 0 新增用例必然触发的框架内部日志;主干的全量回归日志里没有)。在 `ModelAccessTestSupport` 里加一个包内可见的小工具:用 Logback 的 `Logger` 把 `org.springframework.ai.chat.model.MessageAggregator` 临时调到 OFF,`finally` 里恢复;两处测试用它包住触发超时的那一段。不新建全局日志配置,不动主干原有的 ERROR 行与 Reactor Netty 在 macOS 上的告警。Run: `mvn -o test -Dtest=ModelAccessGuardTest,ModelWireBaselineTest`。Expected: 两个类全过;输出里 `MessageAggregator` 0 行

- [ ] **Step 2:自检一**——把 `M/service/ai/AiProviderRuntimeFactory.java` 的 `resolveApiPaths` 临时改成永远返回 `/v1/chat/completions`,跑 `mvn -o test -Dtest=ModelAccessGuardTest`,Expected: `baseUrlWithVersionSegmentOrTrailingSlashIsNotDuplicated` FAIL;还原后 PASS
- [ ] **Step 3:全量回归**:`scripts/it.sh mvn -o -B -ntp verify`。Expected: BUILD SUCCESS、0 失败 0 错误;Surefire `Tests run: 1364, Failures: 0, Errors: 0, Skipped: 3`(3 条是 `ModelAccessGuardTest` 里等升级后启用的 `@Disabled`);Failsafe `Tests run: 41, Failures: 0, Errors: 0, Skipped: 2`(跳过的 2 条:`MemoryProviderEvaluationHarnessManualIT` 1 条、`VectorRecallIsolationIT` 的 `quoteInSessionKeyIsHandledWithoutFallback`;以实际为准,逐条列出并写明原因);日志里 `MessageAggregator` 0 行;` ERROR ` 行与主干对得上(主干 9 行,都是负向用例的预期日志或 Reactor Netty 在 macOS 上的告警),新增的每一行写明是哪条用例的预期日志;跑完 `git status` 只列出本任务改动的文件、无残留容器(`docker ps -a --filter name=springclaw-it-`)。数字对不上就查清原因写进交付记录,不要为了对数字改测试
  - **补充(2026-12-30,Task 8 实现者上报全量回归失败后更正):先改 `scripts/it.sh`,再跑全量。** 它启动一次性 MySQL 的参数里有 `--max-connections=50`。整套测试里每个起 Spring 上下文的测试类各占一个 10 条连接的池(Hikari 的默认值,项目没改),上下文被 Spring 缓存到 JVM 退出才释放。主干 6 个池已经贴着上限(第 6 个池只拿到 MySQL 给 SUPER 用户的 1 个额外槽位,靠它是最后一个上下文才通过);本计划新增的 `AsyncChatConsumerRetryIT` 是第 7 个,轮到 `SpringToolInvokerIT` 时一条连接都拿不到——`Too many connections`,上下文起不来(`ToolRuntimeAspectInterceptionIT` 与它共用上下文配置,跟着报错)。把那一行改成 `--max-connections=200`(7 个上下文共 70 条,给后续任务留余量),并在它上方加一两行注释写明原因(与脚本头部的注释同一风格)。这是测试环境的参数,不是产品代码;CI 用的是同一个脚本,自动一致
- [ ] **Step 4:Commit**(`git add` 只加本任务改动的文件——含 `scripts/it.sh`;没有改动就不提交):`test(upgrade): 换栈护栏收尾——全量回归通过`
- [ ] **Step 5:交付记录**——除常规内容(改了什么 / 测试增删 / 没验证到的)外,附 PR-0 正文的素材:新增用例清单(按任务分组,每条一句话说明守的是什么)、每条 `@Disabled` 的原因与计划启用的任务、Task 7 测到的旧栈现状(向量召回的服务端过滤对带「:」「-」的键失效,见设计文档附录 A「现状实测」)、Task 3 记录到的 `failure-decisions.json` 内容、测试增删的逐条说明(设计文档 G4)、集成测试要用 `scripts/it.sh`(需要 Docker)来跑的说明,以及 `scripts/it.sh` 里 MySQL 连接数上限从 50 调到 200 的改动与原因(Step 3 补充)
- [ ] **Step 6:全量回归通过后停下来,请用户点头后推送并开 PR-0**(标题「换栈前护栏(不改产品代码)」;正文 = Step 5 的素材)。CI 由应用监控,不自行轮询

---

## Part 1:升级主体(产出 PR-1)

PR-1 的内容是 Task 9–14(在 Task 14 末尾开 PR)加其后追加提交的 Task 16–18。Task 15、19、20 是验证与手册,其中 Task 19、20 是上线硬门禁:不阻塞 PR-1 合并,但在它们完成之前不得上线(A8)。Task 19 需要用户提供线上库的两份导出文件,见该任务 Step 1。

### Task 9:升级屏障

这是计划里唯一不按「先写失败测试」走的任务:内容是机械迁移与按已批准设计重写,验收靠 Task 10–14 让护栏转绿。整个过程是一次提交,中间状态不保证可编译。

**Files:**
- Modify: `pom.xml`
- Modify: Jackson 迁移涉及的全部 Java 文件(主代码与测试;`com.fasterxml.jackson.databind` 与 `com.fasterxml.jackson.core` 的 import)
- Modify: `M/config/ai/EmbeddingConfig.java`、`M/config/ai/SpringClawEmbeddingProperties.java`
- Modify: `M/service/ai/{AiProviderService,AiProviderRuntimeFactory,AiProviderRuntime}.java`
- Modify: `M/service/chat/impl/ModelTransportGuardService.java`(只去掉 `TransientAiException`)
- Modify: `M/config/mq/RabbitMQConfig.java`、`M/tool/pack/SystemHealthToolPack.java`
- Modify: `R/application.yml`、`R/application-prod.yml`
- Create: `M/service/ai/OpenAiClients.java`
- Delete: `M/service/ai/AiProviderPaths.java`(只被 `AiProviderRuntimeFactory.resolveApiPaths` 和 `AiProviderService` 的一个转发方法用)
- Modify(测试迁移):`T/com/springclaw/testsupport/{StubModelServer,TestRedisClients,UpgradeBaseline}.java`、`T/com/springclaw/service/ai/{AiProviderServiceTest,ModelAccessTestSupport,ModelWireBaselineTest}.java`、`T/com/springclaw/service/chat/impl/ModelCallExecutorTest.java`、`T/com/springclaw/service/chat/LocalSkillFallbackServiceTest.java`、`T/com/springclaw/service/memory/VectorRecallIsolationIT.java`、`T/com/springclaw/controller/ChatControllerSpringBootCanonicalSmokeIT.java`、`T/com/springclaw/service/memory/MemoryWriteRecallIT.java`、`T/com/springclaw/architecture/{ChatHttpShapeBaselineTest,PersistedJsonShapeBaselineTest}.java`(只在 `ChatController`/`RabbitMQConfig` 用法变化时)

**Interfaces:**
- Produces(`OpenAiClients`,public,包 `com.springclaw.service.ai`):

```java
public final class OpenAiClients {
    /** 同一份 ClientOptions 建出来的同步、异步两个客户端;共用连接池与线程池。 */
    public record Clients(OpenAIClient sync, OpenAIClientAsync async) implements AutoCloseable {
        @Override public void close() { sync.close(); async.close(); }
    }
    public static Clients create(String baseUrl, String apiKey, int requestTimeoutSeconds, ObservationRegistry registry);
    public static String normalizeBaseUrl(String baseUrl);   // 去首尾空白与末尾的 /;末尾不是 v<数字> 段就补 /v1
    static Timeout timeout(int requestTimeoutSeconds);       // connect = read = write = max(2, 值) 秒;request = Duration.ZERO
}
```

类型的来源:`OpenAIClient`、`OpenAIClientAsync`、`OpenAIClientImpl`、`OpenAIClientAsyncImpl` 在 `com.openai.client`;`Timeout`、`ClientOptions` 在 `com.openai.core`;`SpringAiOpenAiHttpClient` 在 `org.springframework.ai.openai.http.okhttp`。下限 2 秒沿用现在 `AiProviderService` 构造器里的 `Math.max(2, …)`。SDK 客户端有 `close()` 但没有实现 `AutoCloseable`,所以 `Clients` 自己实现它。

`create` 的正文(算法由设计 D4、D5 定死):

```java
Timeout timeout = timeout(requestTimeoutSeconds);
ClientOptions options = ClientOptions.builder()
        .httpClient(SpringAiOpenAiHttpClient.builder().observationRegistry(registry).timeout(timeout).build())
        .baseUrl(normalizeBaseUrl(baseUrl))
        .apiKey(apiKey)
        .timeout(timeout)      // 重载选到 timeout(Timeout)
        .maxRetries(0)
        .build();
return new Clients(new OpenAIClientImpl(options), new OpenAIClientAsyncImpl(options));
```

- Produces(改动后的构造器与 bean 方法):

```java
// AiProviderService(实现 DisposableBean)
@Autowired public AiProviderService(SpringClawAiProperties aiProperties, AiProviderStateService aiProviderStateService, ObservationRegistry observationRegistry)   // 委托给下面这个,envLookup 传 System.getenv()::get
public AiProviderService(SpringClawAiProperties aiProperties, AiProviderStateService aiProviderStateService, ObservationRegistry observationRegistry, Function<String, String> envLookup)   // 必须 public(Task 9 实测):ModelCallExecutorTest、LocalSkillFallbackServiceTest 跨包直接 new,包内可见编不过
public void destroy()          // 关闭 providers 里每个 runtime 持有的客户端

// AiProviderRuntimeFactory
AiProviderRuntimeFactory(SpringClawAiProperties aiProperties, ObservationRegistry observationRegistry)
AiProviderRuntime buildRuntime(String providerId, boolean enabled, String apiKey, String baseUrl, String model, List<String> models, double temperature)   // 签名不变

// AiProviderRuntime
static AiProviderRuntime available(String providerId, String baseUrl, String defaultModel, List<String> availableModels, double temperature, OpenAiClients.Clients clients, ObservationRegistry observationRegistry)
void close()

// EmbeddingConfig
@Bean @ConditionalOnMissingBean(name = "openClawEmbeddingClients")
public OpenAiClients.Clients openClawEmbeddingClients(SpringClawEmbeddingProperties properties, SpringClawAiProperties aiProperties, ObservationRegistry observationRegistry, @Value("${springclaw.embedding.embeddings-path:/embeddings}") String embeddingsPath)
@Bean @ConditionalOnMissingBean(EmbeddingModel.class)
public EmbeddingModel openClawEmbeddingModel(@Qualifier("openClawEmbeddingClients") OpenAiClients.Clients clients, SpringClawEmbeddingProperties properties, ObservationRegistry observationRegistry)
@Bean(destroyMethod = "close") @ConditionalOnMissingBean(RedisClient.class)
public RedisClient openClawEmbeddingRedisClient(DataRedisProperties redisProperties)
@Bean @ConditionalOnMissingBean(VectorStore.class)
public VectorStore openClawRedisVectorStore(EmbeddingModel embeddingModel, RedisClient redisClient, String indexName, String prefix, boolean initializeSchema)   // 三个 @Value 原样保留
```

`openClawEmbeddingClients` 开头保留现有的密钥检查:密钥为空就 `throw new IllegalStateException("Embedding 已启用，但未配置 SPRINGCLAW_EMBEDDING_API_KEY")`。

- [ ] **Step 1:`pom.xml`**:parent 版本 `3.5.7` → `4.2.1`(第 10 行);`spring-ai.version` → `2.1.1`(23 行);`mybatis-plus.version` → `3.5.19`(24 行);`spring-boot-starter-web` → `spring-boot-starter-webmvc`(42–45);`spring-boot-starter-aop` → `spring-boot-starter-aspectj`(58–61);`mybatis-plus-spring-boot3-starter` → `mybatis-plus-spring-boot4-starter`(63–67),**并显式加 `mybatis-plus-jsqlparser-4.9`(版本 `${mybatis-plus.version}`)——3.5.19 把 `PaginationInnerInterceptor` 从 extension 拆到了独立的 jsqlparser artifact,boot4-starter 的依赖链(starter → `mybatis-plus` 聚合 → spring → extension)不再带它,不加编不过(Task 9 实测)**;`spring-boot-starter-amqp` → `spring-boot-starter-rabbitmq`(80–83);`flyway-core`(153–156)→ `spring-boot-starter-flyway`(保留 `flyway-mysql`);测试侧 `spring-boot-starter-test` → `spring-boot-starter-test-classic`(163–167);`@AutoConfigureMockMvc` 所在的测试还需要 `spring-boot-starter-webmvc-test`(test scope)——`spring-boot-starter-test-classic` 没带来它就显式加上(**Task 9 实测:它经 `spring-boot-test-classic-modules` 编译范围传递带上了 `spring-boot-webmvc-test`,不必显式加**);`reactor-netty-http`(100–106)保留,注释改写为「保留它,`RestClient` 的默认底层实现才是 Reactor Netty(Framework 7.1 的探测顺序:HttpComponents → Jetty → Reactor Netty → JDK HttpClient → Simple)」,同一段注释里的「Spring Boot 3.5 BOM 已管理版本」改成「Spring Boot BOM 已管理版本」;`lombok.version` 不动
- [ ] **Step 2:Jackson 2 → 3**(一次性脚本放 `/tmp/sc-upgrade/`,不提交):`com.fasterxml.jackson.databind` → `tools.jackson.databind`;`com.fasterxml.jackson.core.type.TypeReference` → `tools.jackson.core.type.TypeReference`;`com.fasterxml.jackson.core.JsonProcessingException` → `tools.jackson.core.JacksonException`;5 处全限定名(`MarkdownSkillCatalogService:52`、`PythonSkillExecutor:51`、`LocalSkillFallbackService:200`、`AgentRuntimeEngineTest:420`、`AsyncChatResultStoreProjectionTest:197`)按同样规则改;删 `JavaTimeModule` 的 import 与用法(`MySqlRunLifecycleStore`、`RunEventContractTest`、`RunStateContractTest`)。然后逐个手改:
  - `MySqlRunLifecycleStore`(26–34 行):去掉 `.copy().registerModule(new JavaTimeModule())`,直接用注入的 mapper。
  - `RuntimeEvaluationHistoryService`(27–30 行):去掉 `.copy().findAndRegisterModules()`,直接用注入的 mapper。
  - `ToolInvocationSnapshotService`(37–38 行):`JsonMapper.builder().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS).build()`。
  - 两个契约测试:`new ObjectMapper()`。
  - `TokenCacheUsageExtractor:145`:`catch (JsonProcessingException | RuntimeException ex)` → `catch (RuntimeException ex)`。
  - 其余 `catch (JsonProcessingException` → `catch (JacksonException`。
  - `UpgradeBaseline`:换 Jackson import,`newMapper()` 的正文换成新栈里与 Boot 4.2.1 注入的 `JsonMapper` 开关一致的那种构建写法(删 `Jackson2ObjectMapperBuilder` 的 import);其余方法不动(Task 3 已限定只用两版都有的方法)。新写法不能想当然:旧栈这里按「裸构建器就是 Boot 注入的 mapper」写过一次,实测差两个开关。升级后先用一次性小程序把候选写法与容器里注入的 `JsonMapper` 逐个开关、逐类样本对比(全部相同才可用),把结论写进交付记录。
  - 完成后检索:`grep -rn "com.fasterxml.jackson\." src --include='*.java'` 只剩 `com.fasterxml.jackson.annotation`。
- [ ] **Step 3:Boot 包名**:`SystemHealthToolPack:5` → `org.springframework.boot.health.actuate.endpoint.HealthEndpoint`;`EmbeddingConfig:15` → `org.springframework.boot.data.redis.autoconfigure.DataRedisProperties`;测试里 `AutoConfigureMockMvc` → `org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc`。
- [ ] **Step 4:模型接入层重写**
  - 新建 `OpenAiClients`(签名与正文见上)。
  - `AiProviderRuntimeFactory`:构造器与 `buildRuntime` 签名见上;保留 `sanitizeBaseUrl`、`sanitizeModels`、`validateProvider`(文案不变);删除 `resolveApiPaths`、`AiProviderPaths`;建 `OpenAiClients.create(sanitizedBaseUrl, apiKey, aiProperties.getRequestTimeoutSeconds(), observationRegistry)`。
  - `AiProviderRuntime`:字段 `OpenAiApi openAiApi`、`ToolCallingManager`、`RetryTemplate` 换成 `OpenAiClients.Clients clients` + `ObservationRegistry`;`buildChatClient(model)` 的正文(DeepSeek V4 的判定条件就是现在文件里那一行,原样保留):

```java
OpenAiChatOptions.Builder options = OpenAiChatOptions.builder().model(model).temperature(temperature).replayReasoningContent(false);
if ("deepseek".equalsIgnoreCase(providerId) && normalizeModelToken(model).contains("deepseekv4")) {
    options.extraBody(Map.of("thinking", Map.of("type", "disabled")));
}
OpenAiChatModel chatModel = OpenAiChatModel.builder()
        .openAiClient(clients.sync())
        .openAiClientAsync(clients.async())
        .options(options.build())
        .observationRegistry(observationRegistry)
        .build();
return ChatClient.builder(chatModel).build();   // Task 10 在这里包上 GuardedChatModel
```

  `ChatClient.builder(chatModel)` 不传观测注册表,是有意的:和旧栈的 `ChatClient.builder(model)` 一样,工具循环里的观测是 `ObservationRegistry.NOOP`,不新增指标。另外(读 2.1.1 源码核实):项目自建的 `ChatClient` 不用 Spring 容器里的 `ToolCallingManager` bean,`spring.ai.tools.*` 下的配置(含 `resolution.fallback.enabled`、`limits.*`)对它都不起作用。它自带一个默认管理器:解析器是空的、兜底关闭、单工具 40 次/合计 150 次;超限时管理器抛 `ToolCallLimitExceededException`,`ToolCallingAdvisor` 接住它、结束这一轮,把一条说明超限的文本当作回答直接返回给调用方(`ToolCallingAdvisor` 第 205、405 行两处 `catch`)。Task 13 的集成测试建立在这个事实上。

  - `AiProviderService`:构造器改法见上;删 `ToolCallingManager`、`RetryTemplate`、`RestClient.Builder`、`WebClient.Builder`、`ObjectProvider` 的 import 与参数;删它自己的三个成员——395 行的 `sanitizeBaseUrl`、399 行的 `resolveApiPaths`(两个都只是转发给工厂的静态方法,只被测试用)和 544 行的嵌套记录 `RequestPaths`(测试改测 `OpenAiClients.normalizeBaseUrl`;工厂里的 `sanitizeBaseUrl` 保留);加 `implements DisposableBean` 与 `destroy()`(依据:Spring AI 的 OkHttp 调度线程不是守护线程,不关会拖住应用退出)。
  - `EmbeddingConfig`:四个 bean 方法签名见上。`openClawEmbeddingClients` 开头保留现有的密钥检查(密钥为空抛 `IllegalStateException("Embedding 已启用，但未配置 SPRINGCLAW_EMBEDDING_API_KEY")`);`embeddingsPath` 去空白后不等于 `/embeddings` 就 `throw new IllegalStateException("springclaw.embedding.embeddings-path 只支持 /embeddings,当前值: " + embeddingsPath)`。`openClawEmbeddingModel` 正文:`OpenAiEmbeddingModel.builder().openAiClient(clients.sync()).options(OpenAiEmbeddingOptions.builder().model(properties.getModel()).dimensions(properties.getDimensions()).build()).metadataMode(MetadataMode.NONE).observationRegistry(observationRegistry).build()`。`openClawEmbeddingRedisClient`:`RedisClient.builder().hostAndPort(主机, 端口).clientConfig(DefaultJedisClientConfig.builder()` + 原来的库号、ssl、连接与读取超时、user、password 逐项照搬 + `).build()).build()`。`openClawRedisVectorStore` 正文不变(`builder(redisClient, embeddingModel)`,五个 `metadataFields` 原样)。
  - `SpringClawEmbeddingProperties`:删 `embeddingsPath` 字段。
  - `ModelTransportGuardService`:删 `TransientAiException` 的 import 与判断。
  - `RabbitMQConfig.rabbitMessageConverter()`:`new JacksonJsonMessageConverter()`。
- [ ] **Step 5:配置键**(`R/application.yml`,以当前文件为准)
  - 44–47 行注释改为「Spring AI 2.x 按模型家族自动装配;本项目一律自建,以下全部关闭」。
  - `spring.ai.model` 下加 `decision: none`。
  - `spring.ai.openai.chat.options.model`(60–62)→ `spring.ai.openai.chat.model`。
  - 删 `spring.ai.retry` 整块(66–72)。
  - `spring.ai.vectorstore` 下加 `type: none`(`redis` 子块保留)。
  - `spring.rabbitmq.listener.simple.retry.max-attempts: 3`(40)→ `max-retries: 2`。
  - `management.endpoint.health` 下加 `probes.enabled: false`。
  - 删 `springclaw.embedding.embeddings-path`(177)。
  - `R/application-prod.yml`:`server.error.include-message`、`include-stacktrace` 移到 `spring.web.error.*`。
- [ ] **Step 6:测试夹具迁移**
  - `AiProviderServiceTest`:4 处 `new AiProviderService(...)` 改用新的包内 4 参构造器;删 `ToolCallingManager`、`RetryTemplate`、`StaticListableBeanFactory` 相关行;凡断言 `RequestPaths`、`resolveApiPaths`、`sanitizeBaseUrl` 的用例(如 313–319 行对 `completionsPath()`、`embeddingsPath()` 的断言)删掉,换成 `OpenAiClients.normalizeBaseUrl` 的 4 条断言(`https://api.zhongzhuan.win` → 补 `/v1`;`…/v1`、`…/v1/` → 不重复;`…/api/coding/v3` → 原样)。
  - `ModelCallExecutorTest.newProviderService()`(164–196)、`LocalSkillFallbackServiceTest`(1065–1084)、`ModelAccessTestSupport.service(...)` 同样改法。
  - `ModelWireBaselineTest.embeddingRequestHitsEmbeddingsPath`:改为 `new EmbeddingConfig().openClawEmbeddingClients(props, new SpringClawAiProperties(), ObservationRegistry.NOOP, "/embeddings")` → `openClawEmbeddingModel(clients, props, ObservationRegistry.NOOP)`;`props` 的 base URL 仍是 `a.baseUrl()+"/v1"`(新栈同样按 base URL 原样拼 `/embeddings`,不另补版本段),路径断言不变。请求体基线 `embedding-request-body` 可能在这一步变,留给 Task 10 Step 6 处理。
  - `StubModelServer`:只换 Jackson import。
  - `TestRedisClients`:`static RedisClient singleton(String host, int port)`,正文 `RedisClient.builder().hostAndPort(host, port).build()`。
  - `VectorRecallIsolationIT`:测试里声明客户端类型的变量改成 `RedisClient`,删 `JedisPooled` 的 import;`RedisVectorStore.MetadataField` 两栈都是 `RedisVectorStore` 的嵌套 record,相关 import 不用动;`builder` 的第一个参数靠 `TestRedisClients.singleton` 的返回类型跟着变,调用处不改。
  - 其余 `@SpringBootTest` 类此时只求编译通过,跑通在 Task 14。
- [ ] **Step 7:`mvn -B -ntp -DskipTests package`(在线),Expected: BUILD SUCCESS(主代码与测试都编译)。编译错误逐个按 2.1.1 / 4.2.1 的实际 API 修,修的过程中发现本计划写错的签名,在计划文件里就地更正并在交付记录里列出**

  Task 9 实现时在 Step 7 发现的三处本计划没写到、只靠原文件迁移编不过的改动(都在 Task 9 里做了,后续 Task 不必再动):
  - **mybatis-plus 3.5.19 的 `IService`/`ServiceImpl` 挪了包**:`com.baomidou.mybatisplus.extension.service[.impl]` → `com.baomidou.mybatisplus.spring.service[.impl]`(FQCN 变了,12 个文件的 import 跟着换;新包在 `mybatis-plus-spring` artifact 里,boot4-starter 依赖链本来就有)。`MybatisPlusInterceptor`、`Page` 的 FQCN 没变,还在 extension。
  - **`MessageChatMemoryAdvisor.Builder` 没有 `conversationId(String)` 了**:Spring AI 2.1.1 里会话 ID 一律从请求上下文的 `chat_memory_conversation_id` 键取(`MemoryAdvisor.getConversationId` 断言非空,没有默认值兜底),`ChatMemoryConfig` 删掉了 `.conversationId("default")`。项目所有挂 advisor 的路径都走 `ConversationAdvisorSupport.apply`,那个键每次都放,不受影响。
  - **`WebhookController.parsePayload` 的 `catch (IOException)`**:Jackson 3 的 `readValue(String, …)` 只抛非受检 `JacksonException`,受检 `IOException` 的 catch 变成死分支编不过,改成 `catch (RuntimeException)`。
- [ ] **Step 8:Commit** `build(upgrade): 升到 Spring Boot 4.2.1 + Spring AI 2.1.1 + Jackson 3——依赖、包名、模型接入层、配置键`

### Task 10:接入层行为对齐(流截断守卫与根因)

**Files:**
- Create: `M/service/ai/GuardedChatModel.java`
- Create: `M/service/ai/ModelStreamTruncatedException.java`
- Create: `M/service/ai/ModelCallException.java`
- Modify: `M/service/ai/AiProviderRuntime.java`(`buildChatClient` 末行)
- Modify: `M/service/chat/impl/ModelTransportGuardService.java`(`isTransportFailure` 加一条类型判断)
- Create: `T/com/springclaw/service/ai/GuardedChatModelTest.java`
- Modify: `T/com/springclaw/service/ai/ModelAccessGuardTest.java`、`T/com/springclaw/service/ai/ModelWireBaselineTest.java`
- Delete: `TR/upgrade-baseline/{chat-request-body,embedding-request-body}.json`(一次性对照用)

**Interfaces:**
- Produces:

```java
public final class ModelStreamTruncatedException extends RuntimeException {
    public static final String MESSAGE = "模型输出在收到结束标记前被中断: premature end of stream before finish_reason";
    public ModelStreamTruncatedException() { super(MESSAGE); }
}
public final class ModelCallException extends RuntimeException {
    public ModelCallException(String message, Throwable cause) { super(message, cause); }
}
final class GuardedChatModel implements ChatModel {          // 包内可见
    GuardedChatModel(ChatModel delegate)
    @Override public ChatResponse call(Prompt prompt)        // 只做下面第 2 条规则(给 IO 类错误补根因);不做掐断判断
    @Override public Flux<ChatResponse> stream(Prompt prompt)
    @Override public ChatOptions getOptions()                // delegate.getOptions()(getDefaultOptions() 在 2.1.1 已弃用)
}
```

`stream` 的两条规则(算法;`call` 只做第 2 条):
1. 上游每个 `ChatResponse` 里只要有任意一代的 `getMetadata().getFinishReason()` 非空,就记「已收到结束原因」(2.1.1 的结束原因在 `ChatGenerationMetadata` 上,不在 `ChatResponseMetadata` 上)。上游正常结束而没记到,就以 `ModelStreamTruncatedException` 结束(已经发出去的片不收回)。
2. 错误是 `OpenAIIoException` 或 `OpenAIInvalidDataException` 时,换成 `ModelCallException(原信息 + " (" + 原因的简单类名 + ": " + 原因的信息 + ")", 原错误)`;「原因」取从 `getCause()` 起沿 cause 链往下第一个文案非空的 cause;一个带文案的 cause 都没有就不包装、原样传出;其它错误原样传出。原因:调用方(各引擎的 `doOnError`、`simplifyFailureReason`)只拿 `ex.getMessage()`,而 SDK 给的信息分不清是超时还是连不上——同步请求的连接失败与等响应头时读超时是「Request failed」,流式失败是「Stream failed」,响应体读不出来是「Error reading response」;真正的原因挂在 `cause` 上。(2026-12-30 更正:原写「且有 cause 时……最底层 cause」。Task 10 评审后协调者用探针经真实的 `OpenAiChatModel` 连跑 3 次实测——流读到一半停顿超时,异常链有两种形状,哪个先触发不确定:`OpenAIIoException → SocketTimeoutException("timeout") → SocketException("Socket closed")`(3 次里 2 次)与 `OpenAIIoException → SocketTimeoutException("Read timed out")`(1 次)。取最底层时,同一个读超时一会儿显示成 `Stream failed (SocketException: Socket closed)`、一会儿显示成 `Stream failed (SocketTimeoutException: Read timed out)`,调用方只看文案分不清是不是超时,Task 11 的失败判定基线也会跟着抖;取第一个带文案的 cause,两种形状都显示 `SocketTimeoutException`。)

- [ ] **Step 1:跑 `mvn -o test -Dtest=ModelAccessGuardTest`,Expected: 路径、长流、停顿、连接被拒、429 带关键词、401、思考内容、缓存 token、200 非 JSON 这几条转绿;`gatewayErrorSwitchesToNextProvider`、`semanticRecallRunsOncePerRequestEvenWithToolCalls` 仍失败(第一条归 Task 11,第二条归 Task 13,本任务不修)。503 那条这时不转绿是预期之内:新 SDK 的报错文案是「503: upstream unavailable」,旧文案规则要的是 `http 503` 或 `service unavailable`,对不上;`TransientAiException` 也已删,要等 Task 11 按异常类型判断。200 非 JSON 那条转绿靠的是旧 `isTransportFailure` 里的 `IOException` 判断:`OpenAIInvalidDataException` 的 cause 是 Jackson 的 `JsonParseException`,它继承 `IOException`。把 `streamCutMidStreamMustFail` 和 `cachedPromptTokensAreReported` 的 `@Disabled` 去掉后:前者 FAIL(`completed` 是 true),后者应当 PASS——它通过是一处行为变化(旧栈读不到缓存命中的 token 数,`hitTokens` 恒为 null),要在交付记录里单列「行为变化」写明;不通过就保留 `@Disabled` 并如实报告,不要为了转绿去改生产代码**
- [ ] **Step 2:写 `GuardedChatModelTest`**(用一个按脚本返回 `Flux<ChatResponse>` 的假 `ChatModel`,不连网络;`Probe` 用 `ModelAccessTestSupport.probe`)

```java
streamWithoutFinishReasonEndsWithTruncationError()   // 两片、没有结束原因 → completed == false、error 是 ModelStreamTruncatedException
streamWithFinishReasonCompletesNormally()            // 两片 + 一代带 finishReason "stop" 的响应 → completed == true、items.size() == 3
emptyStreamIsTreatedAsTruncated()                    // Flux.empty() → error 是 ModelStreamTruncatedException
callIsNotCheckedForTruncation()                      // call 返回的响应没有 finishReason,原样返回
callIoFailureMessageCarriesRootCause()               // 上游 call 抛 new OpenAIIoException("Request failed", new ConnectException("Failed to connect to /127.0.0.1:5")) → 抛出的是 ModelCallException;getMessage() 含 "Request failed"、"Failed to connect" 与 "ConnectException";getCause() 是那个 OpenAIIoException
ioFailureMessageCarriesRootCause()                   // 上游 Flux.error(new OpenAIIoException("Stream failed", new SocketTimeoutException("timeout"))) → error 是 ModelCallException;getMessage() 含 "timeout" 与 "SocketTimeoutException";getCause() 是那个 OpenAIIoException
ioFailureMessageKeepsTimeoutOverDeeperSocketClosed() // 上游 Flux.error(new OpenAIIoException("Stream failed", 深层挂着 SocketException("Socket closed") 的 SocketTimeoutException("timeout")))——SocketTimeoutException 没有 (String, Throwable) 构造器,深层 cause 用 initCause 挂:`SocketTimeoutException timeout = new SocketTimeoutException("timeout"); timeout.initCause(new SocketException("Socket closed"));` → error 是 ModelCallException;getMessage() 含 "SocketTimeoutException" 与 "timeout"、不含 "Socket closed"(2026-12-30 补:真实读超时的异常链,见规则 2;同日更正构造写法)
ioFailureMessageSkipsCauseWithoutMessage()             // 上游 Flux.error(new OpenAIIoException("Stream failed", 没有文案的外层 IOException,经 initCause 挂 ConnectException("Connection refused")))——不能用 new IOException(cause):JDK 会把它的信息设成 cause.toString(),用例就测不到「跳过」→ error 是 ModelCallException;getMessage() 以 "(ConnectException: Connection refused)" 结尾、不含 "IOException"(2026-12-30 补;同日更正构造写法并收紧断言,依据 Task 10 修复轮次 1 的重审)
ioFailureWithoutAnyCauseMessageIsPassedThrough()    // 上游 Flux.error(new OpenAIIoException("Stream failed", new IOException()))(有 cause,但整条链上只有 SDK 那一句)→ 传出的是同一个对象(2026-12-30 补:规则 2 的「一个带文案的 cause 都没有就不包装」分支)
ioFailureWithoutCauseIsPassedThrough()              // 上游 Flux.error(new OpenAIIoException("Stream failed"))(无 cause)→ 传出的是同一个对象
httpErrorIsPassedThrough()                           // 上游 Flux.error(RateLimitException.builder().headers(Headers.builder().build()).build()) → 传出的是同一个对象(Headers 是 com.openai.core.http.Headers,SDK 里没有 HttpHeaders 这个类)
optionsDelegate()
```

- [ ] **Step 3:跑 `mvn -o test -Dtest=GuardedChatModelTest`,Expected: 编译失败 → 实现三个类、在 `buildChatClient` 里改成 `ChatClient.builder(new GuardedChatModel(chatModel)).build()` → 全过**
- [ ] **Step 4:`ModelTransportGuardService.isTransportFailure` 的循环里加 `current instanceof ModelStreamTruncatedException` → true**;跑 `mvn -o test -Dtest='ModelAccessGuardTest,ModelTransportGuardServiceTest'`,Expected: `streamCutMidStreamMustFail` PASS(含 `isTransportFailure` 为 true),既有用例不变(Task 10 实测:Step 3 做完这条用例就已经全绿——既有的 `looksLikeConnectionClosedEarly` 按文案里的「premature end」已经判成传输故障;本步加的类型判断让判定不再依赖文案,自身没有可观察的红灯)
- [ ] **Step 5:四项配置自检**(每项:改坏 → 指定测试必须失败 → 还原 → 通过;另有一项要等 Task 11 Step 6,见该列表末尾)
  - `OpenAiClients.create` 里 `maxRetries(0)` 改 `maxRetries(2)`:`providerErrorSwitchesToNextProvider` 必须失败(a 收到 3 次请求)。
  - `OpenAiClients.timeout` 里 `request(Duration.ZERO)` 改成与其它三项相等:`longStreamIsNotCutByWholeRequestTimeout` 必须失败。
  - `buildChatClient` 里去掉 `replayReasoningContent(false)`:`reasoningContentIsNotSentBack` 必须失败。
  - `buildChatClient` 里把 `GuardedChatModel` 换回直接的 `chatModel`:`streamCutMidStreamMustFail` 必须失败。
  - 第五项放到 Task 11 Step 6 记录完新的 `failure-decisions.json` 之后做:`GuardedChatModel.call` 里去掉根因包装,跑 `mvn -o test -Dtest=ModelWireBaselineTest`,`failureDecisionsTable` 必须失败(`connectRefused` 的 `reason` 变成「Request failed」);还原。
- [ ] **Step 6:请求体差异**:跑 `mvn -o test -Dtest=ModelWireBaselineTest -Dspringclaw.baseline.record=true` 前先把 `TR/upgrade-baseline/chat-request-body.json` 与 `embedding-request-body.json` 另存到 `/tmp/sc-upgrade/`(文件名加 `.old`);记录后两份对比,差异清单写进交付记录与 PR 描述。逐条判定:只允许是「等价的写法差异」;出现模型可见的实质差异就在接入层消掉,消不掉的停下来报告用户。聊天请求的实质差异:多了会影响生成的字段、`temperature` 或 `stream` 的值变了。嵌入请求的实质差异:`model`、输入文本或维度变了——维度一变,新写进向量库的向量就和旧的对不上(Task 10 实测,2026-12-30:聊天请求体只差一处——新栈不写 `"stream":false`,OpenAI 接口缺省即 false,非流式请求不受影响,判为等价写法;嵌入请求体只差一处——新栈多了 `"encoding_format":"base64"`,这是 openai-java 4.101.0 的 `EmbeddingCreateParams.Body.Builder` 默认值、Spring AI 2.1.1 不改它,`model`、输入、`dimensions` 都不变,只改响应的传输编码、不改算出来的向量,判为等价写法;两处都没有在接入层消。记录模式会连带重写 `failure-decisions.json` 与 `bean-output-converter-format.json`,记录后用 `git checkout --` 还原这两份,不留给 Task 11/13)
- [ ] **Step 7:删除 `chatRequestBodyBeforeUpgrade` 测试方法与 `chat-request-body.json`;`embeddingRequestHitsEmbeddingsPath` 里删掉 `assertEqualsToBaseline("embedding-request-body", …)` 与那份基线(路径与 `model` 的硬断言留下);`chatRequestKeepsModelVisibleFields` 里 `body.path("stream").booleanValue()` 改成 `booleanValue(false)`(Task 10 实测:新栈不写 `stream:false`,Jackson 3 的 `MissingNode.booleanValue()` 直接抛 `JsonNodeException`,不改则下面的「全过」达不到),类头 Javadoc 相应去掉「聊天请求体、嵌入请求体」两项;跑 `mvn -o test -Dtest='ModelWireBaselineTest,ModelAccessGuardTest'`,Expected: 除 `rateLimitWithoutKeywordsMustSwitch`(仍 `@Disabled`)、`gatewayErrorSwitchesToNextProvider`、`failureDecisionsTable`(归 Task 11)、`beanOutputConverterFormat`(Task 13 Step 7)、`semanticRecallRunsOncePerRequestEvenWithToolCalls`(Task 13)外全过**
- [ ] **Step 8:Commit** `fix(upgrade): 流在收到结束原因前断开时报错,底层错误信息带上根因`

### Task 11:失败识别改造

**Files:**
- Modify: `M/service/chat/impl/ModelTransportGuardService.java`(`isTransportFailure`、`rootMessage`)
- Modify: `M/service/chat/impl/ChatResponsePolicyService.java`(`simplifyFailureReason`)
- Modify: `T/com/springclaw/service/chat/impl/{ModelTransportGuardServiceTest,ChatResponsePolicyServiceTest}.java`
- Modify: `T/com/springclaw/service/ai/ModelAccessGuardTest.java`、`T/com/springclaw/service/ai/ModelWireBaselineTest.java`、`TR/upgrade-baseline/failure-decisions.json`

**Interfaces:**
- Produces:`isTransportFailure` 与 `simplifyFailureReason` 签名不变;判定规则换成下面两段。

`isTransportFailure(Throwable)`(按顺序,沿 cause 链逐层看):

```java
// 1. ModelStreamTruncatedException → true
// 2. OpenAIIoException、OpenAIInvalidDataException、OpenAIRetryableException、SSLException、SocketTimeoutException、ConnectException、ResourceAccessException、IOException → true
// 3. OpenAIServiceException e → e.statusCode() 是 408、429 或 >= 500 才是 true;其余(400/401/403/404/422 等)直接返回 false
// 4. 文案规则(looksLikeTemporaryUpstreamFailure)保持不变
```

`simplifyFailureReason(String)` 改四处。现有规则与顺序都不动,只新增三条、并在一条现有规则上扩条件(顺序很重要:含 `timeout` 的连接类文案要先落到超时那一条):
- 现有的 `read timed out` / `sockettimeoutexception` 那一条,匹配条件并入 `timeout` 与 `timed out`,文案不变。
- 在它后面、`429` 那一条之前加:`failed to connect`、`connection refused`、`connectexception` → `"连接不上上游模型服务。"`
- 在 `/v1/v1/` 那一条之后加:`error reading response` → `"上游模型服务返回了无法解析的内容。"`
- 在它之后加:`401` 或 `403` → `"上游模型服务拒绝了请求，当前供应商的密钥无效或没有权限。"`(上游 401 的原文可能回显密钥片段,换成固定文案后不再进用户可见信息)
- 空值兜底「模型服务调用失败。」仍在最后。

- [ ] **Step 1:启用 `rateLimitWithoutKeywordsMustSwitch`(去掉 `@Disabled`),跑 `mvn -o test -Dtest=ModelAccessGuardTest`,Expected: 这一条 FAIL**
- [ ] **Step 2:按上面改 `isTransportFailure`,并在 `ModelTransportGuardServiceTest` 补用例**(SDK 的异常类都能直接构造。没有状态码的用构造器:`new OpenAIIoException("Stream failed", new SocketTimeoutException("timeout"))`、`new OpenAIInvalidDataException("Error reading response")`。带状态码的用 builder,`headers` 是必填项,传一个空的 `Headers`——`com.openai.core.http.Headers`,SDK 里没有 `HttpHeaders` 这个类:`RateLimitException.builder().headers(Headers.builder().build()).build()`、`InternalServerException.builder().statusCode(500).headers(Headers.builder().build()).build()`、`UnauthorizedException.builder().headers(Headers.builder().build()).build()`、`UnexpectedStatusCodeException.builder().statusCode(404).headers(Headers.builder().build()).build()`)

```java
ioExceptionIsTransportFailure()                 // OpenAIIoException(cause 是 SocketTimeoutException)→ true
invalidDataExceptionIsTransportFailure()        // OpenAIInvalidDataException → true【Review Focus 3】
rateLimitWithoutKeywordsIsTransportFailure()    // RateLimitException,信息里没有关键词 → true【Review Focus 2】
serverErrorIsTransportFailure()                 // InternalServerException → true
clientErrorIsNotTransportFailure()              // UnauthorizedException、statusCode 404 → false
plainRuntimeErrorIsNotTransportFailure()        // new IllegalStateException("x") → false
```

- [ ] **Step 3:跑 `mvn -o test -Dtest='ModelAccessGuardTest,ModelTransportGuardServiceTest'`,Expected: `ModelTransportGuardServiceTest` 全过;`ModelAccessGuardTest` 除 `semanticRecallRunsOncePerRequestEvenWithToolCalls`(Task 13)外全过——`nonJsonSuccessResponseMustSwitch`、`rateLimitWithoutKeywordsMustSwitch`、`gatewayErrorSwitchesToNextProvider`、`stallLongerThanReadTimeoutEndsWithError` 都在内**
- [ ] **Step 4:改 `simplifyFailureReason`,在 `ChatResponsePolicyServiceTest` 补 `timeoutVariantsMapToTimeoutText()`(现有文案规则不用改也能用:SDK 的报错文案固定是「<状态码>: <上游 message>」,所以 `429`、`503` 规则照旧匹配,新增的 `401`/`403` 规则也按状态码匹配。入参 → 期望:`"timeout"`、`"Stream failed (SocketTimeoutException: timeout)"`、`"Request failed (SocketTimeoutException: timeout)"`、`"connect timed out"` → 超时;`"Request failed (ConnectException: Failed to connect to /127.0.0.1:5)"`、`"Failed to connect to /127.0.0.1:5"` → 连接不上;`"Error reading response"`、`"Error reading response (JsonParseException: Unrecognized token 'not')"` → 无法解析;`"401: invalid api key"`、`"403: forbidden"` → 密钥文案)**
- [ ] **Step 4b(2026-12-30 补):`ModelTransportGuardService.rootMessage` 遇到 `ModelCallException` 时用它的信息。** 原因:接入层(Task 10 规则 2)已经把原因选好、拼进了 `ModelCallException` 的信息,而 `rootMessage` 仍取 cause 链最底层——同一个读超时最底层有时是 `SocketException("Socket closed")`,于是 `lastReason` 与 `disabledModelReason`(模型不可用或冷却期间,各引擎给用户的兜底回答里用的就是它)跟着抖:一会儿原样透出 `Socket closed`,一会儿是超时文案;200 非 JSON 时最底层是 Jackson 解析报错的原文,也会原样进用户可见信息。改法(只增不改既有分支):沿 cause 链找到第一个信息非空的 `ModelCallException` 就返回它的信息;链上没有 `ModelCallException` 时照旧取最底层(HTTP 错误、`ModelStreamTruncatedException` 与其它异常的行为都不变;Step 6 的 8 行期望不受影响——`transportFailure` 由 `isTransportFailure` 决定,`coolsDown` 由 `shouldCooldownProvider` 决定,它按文案判断不中时还会沿链找 `SocketTimeoutException`,换成接入层的信息后 8 行的判定不变;以实测为准)。先在 `ModelTransportGuardServiceTest` 补用例,跑 `mvn -o test -Dtest=ModelTransportGuardServiceTest`,Expected: 新用例 FAIL(`disabledModelReason` 返回的是 `Socket closed`);实现后全过:

```java
modelCallFailureReasonUsesWrappedMessage()      // new ModelCallException("Stream failed (SocketTimeoutException: timeout)", new OpenAIIoException("Stream failed", 深层经 initCause 挂 SocketException("Socket closed") 的 SocketTimeoutException("timeout")));markProviderFailure("deepseek", …) 两次后 isModelCallEnabled(activeClient()) == false,disabledModelReason(activeClient()) 含 "上游模型响应超时"、不含 "Socket closed"
```

- [ ] **Step 5:自检**——把 `isTransportFailure` 临时退回只看文案:跑 `mvn -o test -Dtest=ModelAccessGuardTest`,`rateLimitWithoutKeywordsMustSwitch`、`gatewayErrorSwitchesToNextProvider` 与 `nonJsonSuccessResponseMustSwitch` 必须失败(`nonJsonSuccessResponseMustSwitch` 平时靠第 2 条里的 `IOException` 类型判断通过,它的文案「Error reading response」里没有任何关键词);还原
- [ ] **Step 6:失败决策基线**:先把 `TR/upgrade-baseline/failure-decisions.json` 另存到 `/tmp/sc-upgrade/failure-decisions.old.json`;跑 `mvn -o test -Dtest=ModelWireBaselineTest -Dspringclaw.baseline.record=true`;新旧两份逐格对比(`reason` 里的端口号在旧基线里是占位符 `<port>`,见 Task 3)。`errorType` 每行都会变(异常换了类型),不算。其余只允许下表「与旧基线不同的格子」一列里的变化,出现表外的变化就查清原因再继续:

| 键 | 升级后应有 | 允许与旧基线不同的格子 |
|---|---|---|
| `connectRefused` | transportFailure true、coolsDown true、reason「连接不上上游模型服务。」 | reason(旧栈是 `I/O error on POST request for "http://127.0.0.1:<port>/v1/chat/completions": Connection refused`;transportFailure 与 coolsDown 旧栈就是 true,不应当变) |
| `stall` | completed false、transportFailure true、coolsDown false、reason 超时文案 | transportFailure;reason 若也变了,只能是变成超时文案 |
| `http429WithKeyword` | transportFailure true、coolsDown true、reason 限流文案 | 无 |
| `http429WithoutKeyword` | transportFailure true、coolsDown true、reason 限流文案 | transportFailure、coolsDown |
| `http503` | transportFailure true、coolsDown true | 无 |
| `http401` | transportFailure false、coolsDown false、reason 密钥文案 | reason |
| `nonJson200` | completed false、transportFailure true、coolsDown true、reason「上游模型服务返回了无法解析的内容。」 | reason(旧栈原样透传的是 RestClient 外层异常的文案 `Error while extracting response for type […OpenAiApi$ChatCompletion] and content type [application/json]`;Jackson 的报错在 cause 里,没有进 reason) |
| `streamCut` | completed false、transportFailure true、coolsDown false、reason「上游模型服务连接中断。」 | completed、transportFailure、reason |

  变化了的格子写进交付记录与 PR 描述(都是失败识别的修正,不是回归)。`stall` 行的原始文案有两种形状(`Stream failed (SocketTimeoutException: timeout)` 与 `Stream failed (SocketTimeoutException: Read timed out)`),都简化成超时文案,基线里记的是简化后的;记录模式会连带重写 `bean-output-converter-format.json`(归 Task 13 Step 7),记录后用 `git checkout --` 还原。再跑比对模式 `mvn -o test -Dtest=ModelWireBaselineTest`,Expected: PASS
- [ ] **Step 7:Commit** `fix(upgrade): 按底层异常类型识别传输故障,失败文案补上超时、连接不上与密钥无效;冷却期间的原因改用接入层拼好的信息`

### Task 12:JSON 形状基线转绿

**Files:**
- Modify: Task 9 里改过的手写 mapper 所在文件(哪些要动以本任务的结论表为准)
- Modify: `R/application.yml`(只有出现由默认值翻转引起的差异时才加键)
- Modify: `T/com/springclaw/architecture/PersistedJsonShapeBaselineTest.java`(只在测试自身的序列化写法需要适配时)

- [ ] **Step 1:跑 `mvn -o test -Dtest=PersistedJsonShapeBaselineTest`,逐条看失败**;每条失败的基线按下面顺序定性:
  - 只是对象键的顺序不同(3.x 默认按字母序):接受。但 `tool-invocation-snapshot` 的 `argumentsHash` 字面量变了不行——给算哈希用的 mapper 显式关掉字母序(`JsonMapper.builder().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS).disable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY).build()`),让哈希算法升级前后一致(用户确认工具调用时要复算比对,部署瞬间在途的提案也要能对上)。(2026-12-30 更正:实测 Jackson 3.1.9 的字母序只作用于非 creator 属性——属性全由 creator 提供的类(`record`;带 `@JsonCreator`、参数就是全部属性、且参数名可用或每个参数都带 `@JsonProperty` 的类;参数名可用时没加注解的多参构造器也算 creator)仍按声明序输出;既有 creator 又有别的 getter/setter 属性的类,creator 属性按声明序在前、其余按字母序在后;只有 getter/setter 的类按字母序;`Map` 保持插入序——所以 11 份基线在新栈上全部直接通过,`argumentsHash` 字面量没变,这一条没有被触发。现有 38 个 `@Tool` 方法的参数只有 `String`、`Boolean`、`Map<String,String>`,没有 bean;以后若新增带 getter/setter 属性的 bean 类参数(或既有构造器又有 setter 的类),新栈会把非 creator 属性按字母序写出,升级前写出的提案不含这类参数,升级前后的哈希仍然对得上。同日重审指出初版更正把「带 `@JsonCreator` 的类」一概写成按声明序、对「creator + 额外属性」的类不成立,已按三种情形补全。)
  - 报错是 `FAIL_ON_TRAILING_TOKENS` 或 `FAIL_ON_NULL_FOR_PRIMITIVES`:注入的 mapper 加 `spring.jackson.deserialization.fail-on-trailing-tokens: false` / `fail-on-null-for-primitives: false`(按 R4,PR 里写明是哪条基线逼出来的);手写的 `new ObjectMapper()` 只在确有需要的那个调用点换成 `JsonMapper.builder().disable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build()`。
  - 其它差异(字段增删、类型变、文案变):都是真问题,查到根因再改,不许改基线。
- [ ] **Step 2:出「手写 mapper 结论表」**:对 Jackson 迁移涉及的每个手写 mapper(主代码约 16 个文件),各写一行——它读写的是什么、有没有 java.time / 枚举 / 原始类型字段、受不受默认值翻转影响、做了什么处理;写进 PR 描述
- [ ] **Step 3:RabbitMQ 两种转换器的线格式是否一致,以 `rabbit-message-*` 两份基线为准**。头、`contentType` 或体有差异:新旧两个方向各补一条互读测试(把基线里的旧消息喂给新转换器的 `fromMessage`;把新转换器写出的消息喂给 `Jackson2JsonMessageConverter` 的只在旧栈临时工作区里跑,做法同 Task 17 Step 4),并在 PR 里写明上线时怎么处理队列里的在途消息(默认:排空后再切)
- [ ] **Step 4:跑 `mvn -o test -Dtest=PersistedJsonShapeBaselineTest`,Expected: 全过**
- [ ] **Step 5:Commit** `fix(upgrade): 持久化 JSON 形状与升级前一致`

### Task 13:Spring AI 行为适配

**Files:**
- Modify: `M/service/chat/impl/SemanticMemoryAdvisor.java:48-51`
- Create: `T/com/springclaw/tool/runtime/UninvitedToolIsNotExecutedIT.java`
- Create: `T/com/springclaw/service/chat/impl/ReasoningContentLedgerIT.java`
- Create: `T/com/springclaw/testsupport/ScriptedModelProviders.java`(2026-12-30 评审后加,见 Step 6 之后加的那一步)
- Modify: `T/com/springclaw/service/ai/ModelAccessGuardTest.java`(2026-12-30 补:收紧 `semanticRecallRunsOncePerRequestEvenWithToolCalls` 的计数断言,见 Step 2)

**Interfaces:**
- Consumes:`ScriptedModelServer`(`toolCall`、`toolCallWithReasoning`、`answer`)。
- Produces:两条全上下文集成测试。两个类共同的类级写法:`@SpringBootTest(properties = {…})`,属性照抄 `T/com/springclaw/service/memory/MemoryWriteRecallIT` 当前的写法(2026-12-30 更正:原文写「以 Task 14 迁移后的写法为准」,而 Task 13 排在 Task 14 前面,没有「迁移后」的写法可抄),只把 `springclaw.memory.semantic-extraction.enabled=true` 换成 `false`(否则每一轮收尾后的记忆抽取也会打到假模型,打乱脚本);`ReasoningContentLedgerIT` 另加两个属性 `springclaw.persistence.db-enabled=true` 与 `springclaw.runtime.lifecycle.store=mysql`(2026-12-30 补:照抄来的属性里没有 `db-enabled`,它默认 false,`MessageEventServiceImpl` 只写本地缓存、`message_event` 根本不落库,「账本里没有标记」会在一张空表上空过——故意改坏的实测里,把标记拼进交给持久化的回答之后计数仍是 0;`RuntimeStoreConsistencyGuard` 要求 `db-enabled=true` 时 lifecycle store 必须是 mysql,所以两个要成对设);`private static final ScriptedModelServer MODEL = ScriptedModelProviders.startModel()`(`@AfterAll` 关掉);`@DynamicPropertySource` 方法体只有一行 `ScriptedModelProviders.register(registry, MODEL)`。`T/com/springclaw/testsupport/ScriptedModelProviders.java` 是本任务新建的帮手,两个测试共用:`public static final String API_KEY = "test-upgrade-key"`(不能是 `test-key`,工厂把它当作「没配密钥」;`ModelAccessTestSupport` 是包内可见的,这里引用不到)、`public static ScriptedModelServer startModel()`(调 `ScriptedModelServer.start()`,把 `IOException` 包成 `IllegalStateException`)、`public static void register(DynamicPropertyRegistry registry, ScriptedModelServer model)`(把 `primary`、`qwen`、`coding-plan`、`deepseek`、`volcengine-coding-plan` 五个供应商的 `base-url` 指向这个假模型、`api-key` 指向 `API_KEY`)。(2026-12-30 评审后更正:原文要求「本类常量 `API_KEY`」、每个类自己写启动包装与注册循环,两个新测试因此逐字重复了约 20 行,而 Task 14 马上要整理这类测试的写法。没有采用的办法:抽成抽象父类——静态字段与 `@AfterAll` 放进父类要靠继承,测试类之间反而多一层看不见的耦合。属性块不靠组合注解就共享不了,仍然各类自带。)

- [ ] **Step 1:跑 `mvn -o test -Dtest=ModelAccessGuardTest`,Expected: `semanticRecallRunsOncePerRequestEvenWithToolCalls` FAIL(2.1.1 的 `ToolCallingAdvisor` 顺序是 `HIGHEST_PRECEDENCE + 300`,而 `SemanticMemoryAdvisor.getOrder()` 返回 5,落进了工具循环里,每轮重跑一次语义召回)**
- [ ] **Step 2:`SemanticMemoryAdvisor.getOrder()` 改成 `return Advisor.DEFAULT_CHAT_MEMORY_PRECEDENCE_ORDER;`,Expected: 该用例 PASS;自检:临时改回 5 必须失败**(2026-12-30 补:同一处改动里把这条用例的计数断言收紧——`verify(memoryService, times(1)).recallBySession(anyString(), anyString(), anyInt())` 之外,再加 `verify(memoryService).recallBySession(eq("s-1"), eq("你好"), eq(8))`。原断言只给会话 ID 是 `"s-1"` 的调用计数:advisor 链若随工具调用重跑、但第二次拿到空串,测试不会变红)
- [ ] **Step 3:写 `UninvitedToolIsNotExecutedIT`**(验收标准第 6 条)。`@Import` 一个 `@TestConfiguration`,提供 `@Bean ToolCallback uninvitedProbe()` = `MethodToolCallbackProvider.builder().toolObjects(new ProbeTools()).build().getToolCallbacks()[0]`——应用里确实有这个工具,只是本次请求没挂载。两个静态内部类必须分开写:`ProbeTools` 只有一个 `@Tool` 方法 `uninvitedProbe()`(给静态计数器 `INVOCATIONS` 加一并返回 `"probe ran"`);`MountedTools` 只有一个 `@Tool` 方法 `mounted()`(返回 `"mounted ran"`),请求里挂的是它。写在同一个类里的话两个工具会被一起挂上,测试就测不到要测的东西。

```java
aToolTheModelNamesButThisRequestDidNotMountIsNotExecuted() {
    // MODEL.reset(toolCall("call-1", "uninvitedProbe", "{}"), answer("最终答案"));
    // ChatClient client = aiProviderService.activeClient().chatClient();
    // assertThatThrownBy(() -> client.prompt().user("执行未挂载的工具").tools(new MountedTools()).call().content()).isInstanceOf(IllegalStateException.class);
    // ProbeTools.INVOCATIONS.get() == 0;MODEL.requestCount() == 1
}
```

2.1.1 的行为(读源码核实):工具循环由 `ToolCallingAdvisor` 接管;模型点名了本次没挂载的工具时 `DefaultToolCallingManager` 抛 `IllegalStateException("No ToolCallback found for tool name: …")`,`ToolCallingAdvisor` 不接,直接抛给调用方。「去全局找」的兜底由 `spring.ai.tools.resolution.fallback.enabled`(默认 false)控制,它配置的是 Spring 容器里的 `ToolCallingManager` bean;项目自建的 `ChatClient` 不用那个 bean(Task 9 Step 4),所以这条路径上没有兜底可开——默认关着的开关,加上根本不接那个 bean,是两层保险。

- [ ] **Step 4:** 跑 `scripts/it.sh mvn -o verify -Dit.test=UninvitedToolIsNotExecutedIT`,Expected: PASS。自检:把测试请求临时改成把探针也挂上(`.tools(new MountedTools(), new ProbeTools())`)必须失败(探针被调用、不再抛异常);还原
- [ ] **Step 5:写 `ReasoningContentLedgerIT`**(验收标准第 11 条:模型带着思考内容调用工具之后,思考内容不出现在给用户的输出里、不回传给模型、不进账本)。在两个类共同的类级写法之上(见本任务 Interfaces):
  - `@SpringBootTest` 加 `webEnvironment = RANDOM_PORT`,端口取 `@Value("${local.server.port}")`;不用 MockMvc。
  - `@MockitoBean`:`AuthService`、`AgentDecisionService`、`ChatMessageProducer`、`AsyncChatResultStore`、`AgentRunTraceService`、`ToolProposalCleanupTask`(打桩照抄 `MemoryWriteRecallIT` 的 `setUp` 与 `stubUser`),另加 `EngineSelector`、`ToolOrchestrator`;`@Autowired ModelLedStreamEngine modelLedStreamEngine`、`JdbcTemplate`。`agentRunTraceService.record(...)` 要打桩成返回一个 `AgentRunTraceEvent`(2026-12-30 补:`SseEventBridge.sendTrace` 直接拿返回值去渲染,mock 默认返回 null 会空指针)。
  - `@BeforeEach`:`when(engineSelector.select(any(ChatContext.class), any())).thenReturn(modelLedStreamEngine)`;`when(toolOrchestrator.selectAgentTools(anyString(), anyString(), any(AgentDecision.class))).thenReturn(new Object[]{new EchoTool()})`;`MODEL.reset(toolCallWithReasoning("call-1", "echo", "{\"text\":\"hi\"}", MARKER), answer("最终答案"))`。`MARKER = "REASONING-MARKER-不得出现在任何地方"`;`EchoTool` 是本类的静态内部类,写法同 `ModelAccessTestSupport.EchoTool`。
  - 两处打桩的原因(读代码核实):`MemoryWriteRecallIT` 那条打桩的决策是 `general`,而 `ModelLedStreamEngine.supports` 恰好不要 general 决策,真的 `EngineSelector` 选不到它;`ChatServiceImpl` 只对选中的引擎调 `stream(...)`/`execute(...)`,不调 `supports`,所以让选择器直接返回真实的引擎 bean。挂哪些工具由 `ToolOrchestrator` 按库里的技能策略决定,所以把它固定成一个测试工具。这样每一轮打到假模型的请求只有引擎自己发的那几次。
  - 请求用 JDK `java.net.http.HttpClient` 发(带 `Authorization: Bearer <token>` 头,请求体同 Task 5)。流式那条:`HttpResponse<Stream<String>> r = client.send(request, HttpResponse.BodyHandlers.ofLines())`,`r.body().collect(Collectors.joining("\n"))` 一直读到服务端收尾。真实端口起不来的话,退回 MockMvc(`request().asyncStarted()` 之后再 `asyncDispatch`),并在交付记录里写明。
  - 清理照抄 `MemoryWriteRecallIT.clean()`(换成本类的用户与会话常量;2026-12-30 补:两条用例共用会话键,canonical 事件会跨用例回放,所以还要按会话与用户清 `runtime_run_event`、`runtime_run_state`,并按用户清 `llm_usage_record`)。`messageEventCount(标记)` = `jdbcTemplate.queryForObject("SELECT COUNT(*) FROM message_event WHERE user_id = ? AND (content LIKE ? OR raw_payload LIKE ?)", Long.class, 用户, "%" + 标记 + "%", "%" + 标记 + "%")`(2026-12-30 更正:原文只给了两个参数,占位符有三个);账本的断言分两步——先断言账本里有含「最终答案」的行(证明这张表确实在写),再断言不含标记;解析请求体用 `UpgradeBaseline.newMapper()`。请求计数用相对起点:`ScriptedModelServer.reset(...)` 只换脚本、不清 `requests`,两条用例又共用一个静态假模型,所以每个用例开头记下 `MODEL.requests().size()`,断言「新增请求数」(2026-12-30 补)。

```java
streamReplyKeepsReasoningOutOfLaterRequestsAndLedger()   // POST /api/chat/stream,读完整段响应:含 "最终答案"、不含 MARKER;新增请求数 == 2(工具那一轮之后确实又请求了一次);MODEL.requests() 每个请求体都不含 MARKER 与 "reasoning_content",requests().get(1).body() 解析后 messages 里有 role == "tool" 的一条;messageEventCount(MARKER) == 0;同一会话再 POST /api/chat/send(消息「第二问」):新增请求数 == 3,requests().get(2).body() 解析后 messages 里有 role == "assistant" 且 content 含 "最终答案" 的一条(上一轮回答确实回放了,「不含标记」因此不是空话),整份请求体不含 MARKER
syncReplyKeepsReasoningOutOfLaterRequestsAndLedger()     // POST /api/chat/send:$.code == 0、$.data.answer == "最终答案";新增请求数 == 2;请求体与账本的断言同上(不含「第二问」那段)
```

`.entity()` 的四处调用(设计文档 R8)2026-12-29 已核对都判了空,不用改。

- [ ] **Step 6:跑 `scripts/it.sh mvn -o verify -Dit.test=ReasoningContentLedgerIT`,Expected: PASS。自检:把 `ModelLedStreamEngine` 里交给持久化的回答临时拼上标记——`stream(...)` 里 `String answer = fullAnswer.toString();` 与 `execute(...)` 里 `String answer = TextUtils.safe(result.value());` 各改成追加 `+ "REASONING-MARKER-不得出现在任何地方"`——两条用例都必须失败(`message_event` 计数不为 0、`$.data.answer` 含标记、下一轮请求体含标记;2026-12-30 实测更正:原文写的「流式响应含标记」用这种改法触发不到——流式的内容在 `answer` 拼好之前已经逐片发给客户端了;账本那一条只有在打开了落库开关之后才会红,见本任务 Interfaces);还原**
- [ ] **Step 6 之后加的一步(2026-12-30 评审后):把假模型的启动与供应商注册抽到 `T/com/springclaw/testsupport/ScriptedModelProviders.java`**,三个成员的签名见本任务 Interfaces;`UninvitedToolIsNotExecutedIT` 与 `ReasoningContentLedgerIT` 删掉各自的 `API_KEY`、`startModel()`、`stubModelEndpoints()` 里的注册循环,改成调用帮手(两个类之间不再有逐字相同的脚手架代码;属性块,以及调用帮手的那几行——`MODEL` 字段、一行 `@DynamicPropertySource`、`@AfterAll` 关闭——留在各类里,相同是预期的。2026-12-30 措辞更正:原文写「不再有逐字相同的代码,属性块除外」,按字面不成立)。Expected:`scripts/it.sh mvn -o verify -Dit.test=UninvitedToolIsNotExecutedIT,ReasoningContentLedgerIT` 两个类都 PASS。自检:把帮手里的 `API_KEY` 临时改成 `"test-key"`,两个类都必须失败(证明两个测试走的确实是这个帮手,不是残留的旧代码);还原(`git diff` 确认还原干净)后再跑通过。这一步单独提交,说明用 `test(upgrade): 假模型的启动与供应商注册抽成共用的帮手`
- [ ] **Step 7:`BeanOutputConverter.getFormat()` 文本**:跑 `mvn -o test -Dtest=ModelWireBaselineTest`,Expected: `beanOutputConverterFormat` FAIL。把新文本与 `TR/upgrade-baseline/bean-output-converter-format.json` 对比:差异只是措辞 → 用记录模式更新基线,交付记录里贴出两份;JSON 结构(字段、类型、必填)变了 → 停下来报告用户(会改变模型可见的指令)。往返的硬断言必须一直通过(2026-12-30 实测:唯一差异是 schema 里 `int` 字段 `count` 多了 `"format" : "int32"`,字段、类型、必填都没变,判为措辞差异,已按记录模式更新。项目里 `getFormat()` 的四处用法——`ReflexionEngine`、`OparLoopEngine`、`PlanExecuteEngine`、`MultiAgentEngine`——都只把它当提示文本注入,没有把它作为接口参数发给模型的代码)
- [ ] **Step 8:三项只核对、不改代码的检查(设计文档 R8),结论写进交付记录**
  - 账本里工具调用事件的记录来源:读 `ToolRuntimeAspect`、`ToolInvocationSnapshotService`、`MessageEventToolAuditService` 写事件的位置,确认数据取自工具执行本身(入参、结果),不取自模型响应流里的内容。取了就停下来报告。
  - 工具调用上限:项目自建的 `ChatClient` 用自带的默认管理器(不读 `spring.ai.tools.*`,见 Task 9 Step 4),默认值是单工具 40 次、一轮合计 150 次(`DefaultToolCallingManager` 里的常量;旧栈默认不设上限);超限时管理器抛 `ToolCallLimitExceededException`,`ToolCallingAdvisor` 接住并结束这一轮,调用方拿到的是一条说明超限的文本回答,不是异常;对照项目自己的循环上限(`springclaw.chat.max-steps: 3`、`max-autonomous-steps`、`springclaw.memory.local-max-turns: 12`)——默认上限更高,不额外配置。核对结果不是这样就停下来报告。
  - 用量口径:2.1.1 的工具循环把多轮的用量累加(设计文档 R8 列为行为变化)——不改,作为已知变化写进 PR 描述。
- [ ] **Step 9:Commit** `fix(upgrade): 语义召回移到工具循环之外;补未挂载工具与思考内容的集成测试`

### Task 14:测试迁移与全量回归

**Files:**
- Modify: 全部 `@SpringBootTest` 类里还没转绿的(逐个:`T/` 下检索 `@SpringBootTest`;2026-12-30 数过是 14 个,Task 13 之后 16 个)
- Modify: `pom.xml`(`spring-boot-starter-test-classic` 上排除 `spring-boot-security-test`,见 Step 1)
- Modify: Task 2–7 的护栏测试(只在 Task 9 的签名改动尚未覆盖到时)
- Modify: `T/com/springclaw/testsupport/UpgradeBaseline.java`(加一个带目录参数的重载)
- Create(记录模式生成):`TR/upgrade-baseline/after-upgrade/redis-vector-record.json`

- [ ] **Step 1:逐个跑全部 `*IT` 类**(`T/` 下检索文件名以 `IT.java` 结尾的类,原有的加本计划新增的;`scripts/it.sh mvn -o verify -Dit.test=<类名>`),把失败按原因归类:(a)包名或 API 改名;(b)默认值变化(测试自身的序列化写法);(c)产品行为变化;(d)三方依赖与 Boot 4 不兼容(Redisson、XXL-JOB、飞书 SDK)。(a)(b) 直接修测试;(c) 先确认是设计文档允许的变化,不是就停下来查;(d) 按「最小必要升级」只升过不了的那一个、升到能搭配的最低版本,并在交付记录里写明。会起 Spring 上下文、但类名以 `Test` 结尾的 5 个类归 Surefire 管,逐个用 `scripts/it.sh mvn -o test -Dtest=<类名>` 跑,失败同样按上面的原因归类:`ToolInvocationProposalRepositoryTest`、`WorkspaceFencingTokenAllocatorTest`、`WorkspaceMutationLeaseConcurrencyTest`、`WorkspaceMutationLeaseRepositoryTest`、`ExternalServiceGuardTest`
  - 已知会红、处理方式已定的一个:`VectorRecallIsolationIT.oldStackVectorRecordIsRecordedForUpgrade`。2.1.1 的 `RedisVectorStore.doAdd` 在余弦距离(默认)下写入前会归一化向量(设计文档 R7;2026-12-30 读 2.1.1 的字节码确认,1.1.2 没有这一步),固定向量 `[0.2, 0.2, 0.2, 0.2]` 写进去成了 `[0.5, 0.5, 0.5, 0.5]`,与根目录那份旧栈记的基线不一致。这是设计文档写明的变化,不属于要停下来查的 (c)。处理:① 给 `UpgradeBaseline` 加重载 `assertEqualsToBaseline(String directory, String name, String actual)`,原来的两参方法转调它(目录照旧取系统属性);② 这条用例改名为 `vectorRecordIsRecorded()`,比对 `after-upgrade` 目录;③ 记录一次:`scripts/it.sh mvn -o test -Dtest=VectorRecallIsolationIT -Dspringclaw.baseline.dir=after-upgrade -Dspringclaw.baseline.record=true`,Expected: `git status --porcelain` 里只多出 `TR/upgrade-baseline/after-upgrade/redis-vector-record.json` 一个未跟踪文件,根目录基线零改动;④ 把它和根目录那份 `diff`,不同的只有 `embedding` 的四个值,多出别的差异就停下来查;⑤ 再去掉 `-Dspringclaw.baseline.record=true` 与 `-Dspringclaw.baseline.dir=after-upgrade` 跑 ③ 的命令,Expected: PASS。根目录那份不要动——Task 18 靠它取旧栈写的记录
  - 已知起不来的一类、处理方式已定(2026-12-30 Task 13 预检时发现):带 `@AutoConfigureMockMvc` 的测试类在新栈上全部 `Failed to load ApplicationContext`——`IllegalStateException: Unable to read meta-data for class org.springframework.boot.security.autoconfigure.SecurityAutoConfiguration`。根因:`spring-boot-starter-test-classic` → `spring-boot-test-classic-modules` → `spring-boot-security-test`(测试类路径上有这个 jar),它的 `META-INF/spring/org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc.imports` 列了 `spring-boot-security` 里的 4 个自动配置类;项目不用 Spring Security(测试代码没引用 `org.springframework.security` 下的类,主代码只引用 `spring-security-crypto` 的两个类),类路径上没有那个 jar。处理:在 `pom.xml` 的 `spring-boot-starter-test-classic` 依赖上排除 `org.springframework.boot:spring-boot-security-test`(只动测试类路径);先用 `scripts/it.sh mvn -o verify -Dit.test=MemoryWriteRecallIT` 确认排除后上下文起得来,再逐个跑。排除之后还起不来的,按上面的原因归类
- [ ] **Step 2:全量回归**:`scripts/it.sh mvn -o -B -ntp verify`,Expected: BUILD SUCCESS、0 失败 0 错误;`RedisShortTermMemoryStoreTest`、`ShortTermMemoryRecoveryServiceTest`、`VectorRecallIsolationIT` 在 `scripts/it.sh` 下确实执行了(不在 Skipped 里)。对照 Task 8 记下的用例数,逐条写明增删(G4)
- [ ] **Step 3:Commit** `test(upgrade): 集成测试迁到 Boot 4 与 Spring AI 2.1.1`
- [ ] **Step 4:请用户点头后推送并开 PR-1**(标题「升到 Spring Boot 4.2.1 + Spring AI 2.1.1 + Jackson 3」;正文:依赖与配置键清单、请求体差异清单(Task 10 Step 6)、失败决策基线变化的格子(Task 11 Step 6)、手写 mapper 结论表、测试增删、已知变化)。之后的 Task 16–18 往同一个 PR 追加提交;CI 由应用监控,不自行轮询

### Task 15:本地端到端冒烟(前端不改)

验收标准第 7 条。本任务不提交任何文件。

- [ ] **Step 1:在 `/tmp/sc-upgrade-e2e/` 写一个临时脚本(Python 3 标准库,OpenAI 兼容)**:只绑回环地址的一个空闲端口,监听 `POST /v1/chat/completions`(接入层给不带版本段的 base URL 补 `/v1`);非流式返回固定答案;流式返回 3 个内容片、收尾帧、`[DONE]`;请求体里带 `tool` 角色的消息时返回最终答案,否则当用户消息含「查健康」时返回一个工具调用(工具从 `M/tool/pack/` 里挑一个已挂载的只读工具,名字写进交付记录)
- [ ] **Step 2:起后端**。后端必须跑在默认的 18080 上:前端 `frontend/vite.config.ts` 把 `/api` 与 `/actuator` 的代理目标写死成 `http://localhost:18080`,而验收要求前端一行不改。起之前先确认 18080 没人监听(`lsof -nP -iTCP:18080 -sTCP:LISTEN`);有进程在听就停下来问用户,不要自行结束它。先 `mvn -o -DskipTests package`(这就是设计文档 R14 要的「先在本地用新版本完整构建一次」);再后台运行 `scripts/it.sh env SPRINGCLAW_PRIMARY_BASE_URL=http://127.0.0.1:<脚本端口> SPRINGCLAW_PRIMARY_API_KEY=stub-model-key SPRINGCLAW_QWEN_ENABLED=false SPRINGCLAW_CODING_PLAN_ENABLED=false SPRINGCLAW_DEEPSEEK_ENABLED=false SPRINGCLAW_VOLCENGINE_CODING_PLAN_ENABLED=false java -jar target/<jar 名>`(`scripts/it.sh` 负责起一次性的 MySQL / Redis / RabbitMQ 并导出连接变量;`env` 后面的变量盖掉它导出的 `SPRINGCLAW_PRIMARY_API_KEY=test-key`——那个值会被当成「没配密钥」而走本地技能兜底;其余四个供应商显式关掉,免得这台机器的环境里恰好有真实密钥时外呼;jar 名以 `target/` 下实际生成的为准,不是 `.jar.original`)。`curl http://127.0.0.1:18080/actuator/health` 返回 `{"status":"UP"}`
- [ ] **Step 3:起前端**:`frontend/` 下没有 `node_modules` 就先 `npm ci`;用预览工具起 `npm run dev`(配置写在被忽略的 `.claude/launch.json`,端口 5173)
- [ ] **Step 4:在浏览器里走通**:注册/登录 → 一次流式对话(看到逐字输出并正常收尾)→ 一次触发工具调用的对话(时间线里能看到工具调用与结果,最后拿到回答)→ 刷新后会话历史还在。每一步用截图或快照留证;浏览器控制台与后端日志无报错
- [ ] **Step 5:** 停掉前后端与一次性容器;把截图路径与结论写进交付记录(不提交截图)

### Task 16:终态检查

验收标准第 3–5 条。

- [ ] **Step 1:`mvn -o dependency:tree -Dincludes=org.springframework.ai,org.springframework.boot,io.projectreactor.netty:reactor-netty-http > /tmp/sc-upgrade/dependency-tree.txt`**:Spring AI 全部 `2.1.1`、Spring Boot 全部 `4.2.1`、`reactor-netty-http` 在;输出里没有 artifactId 恰为 `spring-boot-starter-classic`、`spring-boot-jackson2`、`spring-boot-starter-web`、`spring-boot-starter-amqp` 的行(按「artifactId:」带冒号匹配——`spring-boot-starter-webmvc`、`spring-boot-starter-webmvc-test`、`spring-boot-starter-test`、`spring-boot-starter-test-classic` 都是允许出现的)。有就不对,回到 Task 9 改
- [ ] **Step 2:全文检索**(主代码与测试):`com.fasterxml.jackson.databind`、`OpenAiApi`、`org.springframework.retry`、`JedisPooled`、`JavaTimeModule`、`TransientAiException` 全是 0 处
- [ ] **Step 3:临时在 `pom.xml` 加 `spring-boot-properties-migrator`(runtime),跑 `scripts/it.sh mvn -o verify -Dit.test=ChatControllerSpringBootCanonicalSmokeIT`,看日志里它报出的废弃或改名的键;逐个处理(确属本项目在用的就改,不是就记下),然后移除依赖。Expected: 移除后 `git diff pom.xml` 为空**
- [ ] **Step 4:`scripts/check-memory-redline-gate.sh` 通过**(架构门禁)
- [ ] **Step 5:结论写进交付记录;有提交就 Commit** `chore(upgrade): 终态检查后清掉残留`

### Task 17:持久化 JSON 新旧互读

**Files:**
- Create: `T/com/springclaw/architecture/PersistedJsonCompatibilityTest.java`
- Create(记录模式生成):`TR/upgrade-baseline/after-upgrade/` 下 11 份

**Interfaces:**
- Consumes:`UpgradeBaseline.newMapper()`、`baselineResource`、`baselineNames`;`PersistedJsonFixtures`(Task 4);Task 4 的 11 份基线(旧栈写的内容)。
- Produces:证明「新版本读得出旧版本写的」与「回滚后旧版本读得出新版本写的」(R5、Review Focus 5)。

约束:这个类要能原样拷到旧代码里编译(Step 4),所以不 import 任何升级前后名字不同的类型——mapper 取 `UpgradeBaseline.newMapper()`,RabbitMQ 转换器以 `MessageConverter` 接收,Redis 一律用 Mockito 替身,不连真实服务、不起 Spring 上下文。

- [ ] **Step 1:写 `PersistedJsonCompatibilityTest`**。两个用例共用 `readBaseline(String directory, String name)`:取 `baselineResource(directory, name)` 里的 JSON,按 Task 4 表里的基线名用生产代码自己的读路径读出来,再与 `PersistedJsonFixtures` 里的期望值比对。要读的基线名写在常量 `PERSISTED`(`List<String>`)里,就是 Task 4 表里那 11 个持久化基线名——不用 `baselineNames("")`:根目录下还有模型请求、HTTP 形状这些不是持久化内容的基线,它们没有读路径。

| 基线名 | 读路径(生产代码) | 断言 |
|---|---|---|
| `tool-proposal-list`、`memory-record-tags` | `ToolInvocationProposalEntity.decodeList(json)`、`MemoryRecordEntity.decodeList(json)` | 列表非空,元素等于期望值 |
| `run-state`、`run-event` | `MySqlRunLifecycleStore`(`JdbcTemplate` 用 Mockito 替身):`query(String, RowMapper, Object…)` 与 `query(String, ResultSetExtractor, Object…)` 的替身把一个 `getString("state_json")` / `getString("event_json")` 返回基线 JSON 的 `ResultSet` 替身交给入参里的 mapper / extractor → `findByRunId(…)`、`findEventsByRunId(…)` | `status`、`eventType` 等于期望值 |
| `async-chat-result` | `AsyncChatResultStore.find(…)`(`ObjectProvider<RedissonClient>`、`RedissonClient`、`RBucket` 用替身,`RBucket.get()` 返回基线 JSON) | `answer()`、`status()`、`userId()` 等于期望值 |
| `redis-short-term-memory` | `RedisShortTermMemoryStore.readRecent(scope, 5)`(`RScript.eval` 的替身返回 `List.of(基线 JSON)`) | 返回 1 条,`eventKey()`、`content()` 等于期望值 |
| `rabbit-message-async-request`、`rabbit-message-async-result` | `new RabbitMQConfig().rabbitMessageConverter().fromMessage(用基线里的头、`contentType` 与体还原的 `Message`)` | 对象类型与字段等于期望值 |
| `tool-audit-payload` | `UpgradeBaseline.newMapper().readTree(json)`(只有写路径,读的一方是前端或人) | 根节点是对象;`schema` == "springclaw.tool-audit.v1"、`eventType` == "tool.invoke",`toolName`、`status`、`normalizedStatus`、`phase`、`detail`、`sessionKey`、`channel`、`userId`、`requestId` 等于期望值 |
| `tool-invocation-snapshot` | 同上 | 根节点是数组(入参列表),长度等于期望值(入参的个数) |
| `workspace-tool-result` | 同上 | 根节点是对象;`schema` == "springclaw.tool-execution-result.v1",`proposalId`、`toolName`、`fencingToken` 等于期望值,`success` == true、`resultTruncated` == false,`result` 取 `canonicalJson` 后等于期望值 |

```java
readsEverythingTheOlderStackWrote()     // 对 PERSISTED 里的 11 个基线名逐个执行 readBaseline("", 名字)
readsEverythingTheNewerStackWrote()     // assumeTrue(baselineNames("after-upgrade").containsAll(PERSISTED));对 PERSISTED 里的 11 个基线名逐个执行 readBaseline("after-upgrade", 名字)
```

- [ ] **Step 2:跑 `mvn -o test -Dtest=PersistedJsonCompatibilityTest`,Expected: `readsEverythingTheOlderStackWrote` PASS(此时 `after-upgrade/` 里只有 Task 14 记的 `redis-vector-record`,11 份持久化基线还没记,第二个用例跳过)。哪份读不出,就是 Task 12 没抓到的真问题,修到读得出**
- [ ] **Step 3:记录升级后写出的内容**:跑 `mvn -o test -Dtest='PersistedJsonShapeBaselineTest,PersistedJsonCompatibilityTest' -Dspringclaw.baseline.dir=after-upgrade -Dspringclaw.baseline.record=true`,Expected: `TR/upgrade-baseline/after-upgrade/` 下新生成 11 份(Task 14 记的 `redis-vector-record.json` 已在,共 12 份),根目录那 11 份没有变化(`git status` 里不出现)。`diff -r` 两个目录:不同的只应是 Task 12 Step 3 已说明的 RabbitMQ 线格式(如有),外加只在新目录里的 `redis-vector-record.json`(Task 14 Step 1);出现别的差异回到 Task 12 查。再跑 `mvn -o test -Dtest=PersistedJsonCompatibilityTest`,Expected: 两个用例都 PASS
- [ ] **Step 4:在旧栈上验证「旧读新」**:`mkdir -p /tmp/sc-upgrade-old && git archive <PR-0 的最后一个提交> | tar -x -C /tmp/sc-upgrade-old`(只是导出一份文件,不登记任何 git 状态);把 `PersistedJsonCompatibilityTest.java` 和 `TR/upgrade-baseline/` 整个目录拷进去(不提交);在那里跑 `mvn -o test -Dtest=PersistedJsonCompatibilityTest`,Expected: 两个用例都 PASS(旧栈的 Jackson 2 与旧转换器读得出新栈写的内容)。不通过的那份,查清是哪个字段,回到 Task 12 处理
- [ ] **Step 5:删除 `/tmp/sc-upgrade-old`;Commit** `test(upgrade): 持久化 JSON 新旧版本互读`

### Task 18:向量索引兼容检查

**Files:**
- Modify: `T/com/springclaw/service/memory/VectorRecallIsolationIT.java`
- Create(只在 Step 2 不通过时):`docs/runbooks/vector-index-rebuild.md`

- [ ] **Step 1:处理第三条 `quoteInSessionKeyIsHandledWithoutFallback`——把升级修好的一半钉成绿的,没修好的一半如实留着**。跑 `scripts/it.sh mvn -o verify -Dit.test=VectorRecallIsolationIT`。背景(2026-12-30 核实,详见设计文档附录 A「现状实测」):2.1.1 的 `RedisFilterExpressionConverter.escapeTagValue` 转义 `$ ' ( ) * - [ \ ] { | }`,不含「:」,而 RediSearch 的裸标签词里「:」必须转义。所以升级后 `userId` 那次召回(`user-o'neil`)不再退回,`sessionKey` 那次(`feishu:ou_o'neil`)仍报 `Syntax error`、仍退回,第三条原样启用仍是红的。做法:
  1. 新增 `dashAndQuoteInUserIdIsHandledWithoutFallback()`:`clearInvocations(observed)`;`memoryService.recallByUser("user-o'neil", "过敏", 5)`;`verify(observed, times(1)).similaritySearch(ArgumentCaptor<SearchRequest>)`,捕获到的请求 `getFilterExpression()` 非空;`runtimeStatus().vectorFailureCount()` 为 0。Expected: PASS(旧栈上这种写法是红的——`userId` 里的「-」让过滤检索报 `Syntax error`)。
  2. 第三条临时去掉 `@Disabled` 跑一次,Expected: FAIL(`sessionKey` 那次 2 次检索、`userId` 那次 1 次,共 3 次,与断言的 2 次不符;失败原文记进交付记录)。然后继续留着 `@Disabled`,原因改成:「升级后仍红:2.1.1 的 `escapeTagValue` 转义 `$ ' ( ) * - [ \ ] { | }`,不含「:」,而 RediSearch 的裸标签词里「:」必须转义——带「:」的会话键(飞书会话键都是)的服务端过滤仍报 `JedisDataException: Syntax error`、仍退回,靠取回后的逐条比对保证隔离。修法见设计文档附录 A「现状实测」,修好后启用」。
  3. 对新增的那一条做「模拟退回」的故意改坏(凡是 `getFilterExpression() != null` 的 `similaritySearch` 都抛 `IllegalStateException`),Expected: 新增的那一条 FAIL,还原后 PASS。
  4. 类头 Javadoc 里「单引号不触发降级」那句与实测不符,按实测改掉;第四条(Task 14 已改名为 `vectorRecordIsRecorded`)里 `Map.of("key", key, "json", client.jsonGet(key))` 之前先断言 `jsonGet` 的结果非空,免得键不存在时先抛 `NullPointerException`、看不出是「与基线不一致」。
  Expected: 除第三条外全过
- [ ] **Step 2:加 `recordWrittenByOldStackIsRecalled()`**:从 `UpgradeBaseline.baselineResource("", "redis-vector-record")` 用 `UpgradeBaseline.newMapper().readValue(文本, Map.class)` 取出 `key` 与 `json`,`client.jsonSetWithEscape(key, Path2.of("$"), json 那一部分)`,再用同一个索引与前缀建 `VectorMemoryService`;断言 `recallBySession("baseline-session", "基线", 5)` 里有 `id` 等于 `baseline-doc` 的文档。跑同一个命令,Expected: PASS(两版的键、字段、建索引语句一致;旧记录里的向量没有归一化,新版本查询前会归一化,余弦距离不受影响)
- [ ] **Step 3:不通过时**:按 R7 写重建步骤到 `docs/runbooks/vector-index-rebuild.md`(以代码里实际的写入入口为准;写明重建会产生一次嵌入调用),并告知用户;不擅自重建任何索引
- [ ] **Step 4:Commit** `test(upgrade): 旧版本写入的向量记录新版本能召回`

### Task 19:Flyway 副本验证与旧版本回启(上线硬门禁)

本任务不提交代码,结论写进 PR-1 的描述与 Task 20 的回滚手册。

- [ ] **Step 1:请用户在服务器上导出两份文件**(只读操作,不含业务数据;放进本机 `/tmp/sc-upgrade-flyway/`;执行时会提示输入数据库口令,由用户自己输入,不要发出来;线上 MySQL 跑在容器里的话,在容器里执行同样的命令)。先确认 Q2 的答复里线上没有把 `SPRINGCLAW_FLYWAY_ENABLED` 设成 false——设成了就说明线上不走 Flyway,本任务改成「对比导出的表结构与项目迁移脚本的结果」,并告知用户

```bash
mysqldump -p --no-data --skip-comments --set-gtid-purged=OFF <数据库名> > /tmp/sc-schema.sql
```

```bash
mysqldump -p --no-create-info --skip-comments --set-gtid-purged=OFF <数据库名> flyway_schema_history > /tmp/flyway_history.sql
```

(第一份只有表结构;第二份只有迁移的版本、校验和、执行时间与执行迁移的数据库用户名——用户介意的话,发来前自己抹掉那一列。)

- [ ] **Step 2:起一套本任务专用的一次性基础设施**(`/tmp/sc-upgrade/compose.yml`,不提交;容器名用 `sc-upgrade-` 前缀加随机后缀,端口绑 `127.0.0.1` 的随机端口——不要用仓库里的 `docker-compose.yml`,它的容器名与本机已有的 `springclaw-*` 容器冲突):`mysql:8.0`、`redis/redis-stack-server:latest`、`rabbitmq:3-management`;把两份导出灌进 MySQL
- [ ] **Step 3:新版本启动**:`mvn -o -DskipTests package` 后用 Task 15 的假模型脚本起 jar(环境变量指向这套基础设施;`SPRINGCLAW_PRIMARY_BASE_URL` 指向脚本,`SPRINGCLAW_PRIMARY_API_KEY=stub-model-key`,其余四个供应商照 Task 15 Step 2 显式关掉);Expected: `/actuator/health` 是 `{"status":"UP"}`;启动日志里 Flyway 校验通过,`SELECT version, success FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 3` 里没有 `success = 0` 的行(这次升级不带新迁移脚本,正常情况下这张表不该多出任何行);完成一次聊天
- [ ] **Step 4:旧版本回启**:停掉新版本;`mkdir -p /tmp/sc-upgrade-old && git archive <PR-0 的最后一个提交> | tar -x -C /tmp/sc-upgrade-old`,在那里 `mvn -o -DskipTests package`;用同一套基础设施、同一个库起旧 jar。Expected: `/actuator/health` 是 UP、完成一次聊天。起不来(典型原因:旧版 Flyway 不认新版写进 schema history 的行)→ 记下确切的报错,回滚手册里写明「回滚前先恢复上线前备份的 schema history 表」(§6.6 第 1 步的备份就是为此),并把这一条明确告知用户
- [ ] **Step 5:停掉并删除这套一次性容器(带 `-v`);删除 `/tmp/sc-upgrade-old`;结论写进交付记录**

### Task 20:回滚手册与演练

**Files:**
- Create: `docs/runbooks/rollback.md`
- Create: `docker-compose.rollback.yml`
- Modify(仅当 Q3 确认 `deploy-ali.sh` 仍是实际部署方式):`deploy-ali.sh`(构建前加一步打回滚标签)

**Interfaces:**
- Produces:`docker-compose.rollback.yml` 只覆盖 app 的镜像:

```yaml
services:
  app:
    image: ${SPRINGCLAW_ROLLBACK_IMAGE:?请设置 SPRINGCLAW_ROLLBACK_IMAGE,例如 springclaw:rollback-20261230}
```

- [ ] **Step 1:写 `docs/runbooks/rollback.md`**,内容固定为五段:①上线前(备份 schema history 表的命令;给正在运行的镜像打标签:`docker tag <当前运行镜像的 ID> springclaw:rollback-<YYYYMMDD>`——标签名必须不同于部署默认生成的镜像名;确认 Task 19、Task 20 的演练做过);②回滚命令:`SPRINGCLAW_ROLLBACK_IMAGE=springclaw:rollback-<YYYYMMDD> docker compose -f docker-compose.yml -f docker-compose.rollback.yml up -d --no-deps --no-build app`,并写明两个开关的原因:`--no-build`——两个文件合并后服务同时有 `build` 和 `image`,再构建会把回滚标签覆盖成新镜像;`--no-deps`——只重建 app,不去动 MySQL、Redis、RabbitMQ 三个容器;③数据库是否要恢复 schema history 备份——按 Task 19 Step 4 的结论写;④只有镜像标签不可用时,才在服务器上按旧提交重新构建(慢,期间线上停);⑤上线后观察清单,照设计文档 §6.6:健康检查、一次同步聊天、一次流式聊天、一次带工具调用的对话、一条飞书消息、异步聊天提交与轮询、长期记忆写入与召回一次——哪一项不过就按 ② 回滚
- [ ] **Step 2:写 `docker-compose.rollback.yml`**(见上)
- [ ] **Step 3:本地演练**(沿用 Task 19 Step 2 的一次性基础设施)。**不要用仓库的 `docker-compose.yml` 在本机 `up`**:它的 `app` 依赖 mysql、redis、rabbitmq 三个服务,四个容器的名字钉死成 `springclaw-app`、`springclaw-mysql` 等(与本机上停着的同名容器冲突,那些带开发数据),宿主端口钉死 3306/6379/5672(3306 是用户自己的 MySQL,6379 是别的项目的容器),还要求工作区里有 `.env`。改用只含 `app` 的临时文件 `/tmp/sc-upgrade/compose.app-only.yml`(不提交):`services.app` 照抄仓库文件的 `app`,去掉 `build`、`depends_on`、`env_file`、`volumes`;`image` 是演练中要换的那一项;`container_name: sc-upgrade-app-<随机后缀>`;`ports` 保留 `127.0.0.1:18080:18080`;`environment` 里 `MYSQL_HOST`/`REDIS_HOST`/`RABBITMQ_HOST` 换成 `host.docker.internal`,端口、库号、用户与口令换成 Task 19 Step 2 那套基础设施的,其余 `SPRINGCLAW_*` 照 Task 15 Step 2;加 `extra_hosts: ["host.docker.internal:host-gateway"]`。假模型脚本这时要从容器里访问,不能只绑回环地址:临时让它绑 `0.0.0.0`,`SPRINGCLAW_PRIMARY_BASE_URL` 写 `http://host.docker.internal:<脚本端口>`,演练完关掉。步骤(compose 命令都带同一个 `-p sc-upgrade-drill`):
  1. 用 `git archive <PR-0 的最后一个提交>` 导出的旧代码 `docker build -t springclaw:pre-upgrade-<今天> .`;临时文件里 `image` 写它,`up -d` → 健康检查通过、完成一次聊天(这就是「升级前在线上跑着的样子」)。
  2. `docker tag springclaw:pre-upgrade-<今天> springclaw:rollback-<今天>`(手册第 ① 段的打标签)。
  3. 当前代码 `docker build -t springclaw:upgrade-<今天> .`(Dockerfile 自己在里面跑 Maven 构建,不用先在本机打包);临时文件里 `image` 换成它,`up -d` → 健康检查通过、完成一次聊天(模拟上线新版本)。
  4. 回滚:`SPRINGCLAW_ROLLBACK_IMAGE=springclaw:rollback-<今天> docker compose -p sc-upgrade-drill -f /tmp/sc-upgrade/compose.app-only.yml -f docker-compose.rollback.yml up -d --no-deps --no-build app`。断言:`docker inspect <app 容器> --format '{{.Config.Image}}'` 是 `springclaw:rollback-<今天>`、`/actuator/health` 是 UP、完成一次聊天。
  全过程截图或命令输出留证;结束时删掉这个容器和三个演练镜像
- [ ] **Step 4:若 Q3 的答复是「`deploy-ali.sh` 仍是实际部署方式」**:在它执行 `docker compose up -d --build` 之前加一步给当前运行中的 app 镜像打回滚标签(没有运行中的容器就跳过并打印一行提示)
- [ ] **Step 5:Commit** `docs(upgrade): 回滚手册、回滚用的 compose 覆盖文件`

### Part 2:收尾(产出 PR-2;前置:PR-1 已合并、Q2 已答复)

### Task 21:移除 Spring AI 自带的对话记忆路径

**Files:**
- Delete: `M/config/ai/ChatMemoryConfig.java`、`T/com/springclaw/config/ai/ChatMemoryConfigTest.java`
- Modify: `M/service/chat/impl/ConversationAdvisorSupport.java`
- Modify: `M/config/CoreCapabilityStatusLogger.java`
- Modify: `M/service/chat/impl/ChatContextFactory.java:344`(注释)
- Modify: `R/application.yml:234`
- Modify: `T/com/springclaw/architecture/ContextPropagationCharacterizationTest.java`(187、203 行的构造)
- Modify: `T/com/springclaw/service/chat/impl/ConversationAdvisorSupportCanonicalModeTest.java`
- Modify: `docs/interview-prep/面试冲刺_对标Agent岗_20分钟.md`(提到这条路径的地方)

**Interfaces:**
- Produces:

```java
public ConversationAdvisorSupport(SemanticMemoryAdvisor semanticMemoryAdvisor, @Value("${springclaw.context.snapshot.factory-enabled:false}") boolean contextSnapshotFactoryEnabled)
public ChatClient.ChatClientRequestSpec apply(ChatClient.ChatClientRequestSpec requestSpec, String conversationId, String userId)   // 签名不变;advisors = contextSnapshotFactoryEnabled ? List.of() : List.of(semanticMemoryAdvisor)
// CoreCapabilityStatusLogger:构造器去掉 chatMemoryEnabled 一个参数,其余不变
```

- [ ] **Step 1:前置检查**:Q2 的答复里线上没有把 `SPRINGCLAW_CHAT_SPRING_AI_CHAT_MEMORY_ENABLED` 设成 true(且原生账本路径没有被关)。不满足就不做本任务,回报用户
- [ ] **Step 2:先改测试**:`ConversationAdvisorSupportCanonicalModeTest` 与 `ContextPropagationCharacterizationTest` 里删掉「开关打开时挂 `MessageChatMemoryAdvisor`」的用例,保留并改写其余用例到新构造器;`ChatContextFactory` 的种子逻辑(`appendTurn` 剥信封)若没有别的测试覆盖,把 `ChatMemoryConfigTest` 里对应的断言搬成 `ChatContextFactory` 的测试。跑 `mvn -o test -Dtest='ConversationAdvisorSupportCanonicalModeTest,ContextPropagationCharacterizationTest'`,Expected: 编译失败
- [ ] **Step 3:按上面的签名改 `ConversationAdvisorSupport`;删 `ChatMemoryConfig` 与 `ChatMemoryConfigTest`;`CoreCapabilityStatusLogger` 去掉 `chatMemoryEnabled` 字段、构造参数、`if (!chatMemoryEnabled) {…}` 整段与提示文案里的 `SPRINGCLAW_CHAT_SPRING_AI_CHAT_MEMORY_ENABLED /`;`ChatContextFactory:344` 的注释去掉「与 MessageEventChatMemory.toChatMessage 语义一致」;删 `R/application.yml` 第 234 行。检索 `springclaw.chat.spring-ai-chat-memory-enabled`、`SPRINGCLAW_CHAT_SPRING_AI_CHAT_MEMORY_ENABLED`、`MessageChatMemoryAdvisor`、`MessageEventChatMemory`、`ChatMemoryConfig` 在 `src` 与 `docs/`、`README.md`、`CLAUDE.md` 下为 0 处(`docs/superpowers/` 与 `CHANGELOG.md` 是历史记录,不算)。Expected: 上面两个测试类全过**
- [ ] **Step 4:全量回归** `scripts/it.sh mvn -o -B -ntp verify`,Expected: BUILD SUCCESS;交付记录里逐条写明删掉与搬移的用例
- [ ] **Step 5:Commit** `refactor(upgrade): 移除已弃用的 Spring AI 对话记忆路径`

### Task 22:文档收尾

**Files:**
- Modify: `README.md:12-13`(两个徽章:Spring Boot 4.2、Spring AI 2.1)、`README.md:416`、`CLAUDE.md:7`、`docs/interview-prep/面试冲刺_对标Agent岗_20分钟.md:29`、`docs/interview-prep/INTERVIEW_PROJECT_BRIEF.md:5`(原文是「Spring Boot 3 + Spring AI」,没有小版本号)
- Modify: `CHANGELOG.md`(顶部新增一条,日期用合并当天)

- [ ] **Step 1:改上面六行版本表述**(「Spring Boot 3.5 + Spring AI 1.1」→「Spring Boot 4.2 + Spring AI 2.1」;`INTERVIEW_PROJECT_BRIEF.md:5` 改成「Spring Boot 4 + Spring AI 2」;面试文档里的文件数不动)
- [ ] **Step 2:`CHANGELOG.md` 新增一条**,按该文件的三段格式写:改了什么(版本、模型接入层改为项目自建的官方 SDK 客户端、超时与重试的取值、Jackson 3)、出了什么问题(执行中实际踩到的)、最后怎么解决;末尾列「已知弃用」:`new UserMessage(String)`、`new AssistantMessage(String)`、`JsonNode.asText()`(升级不受影响,阶段 B 处理)
- [ ] **Step 3:检索仓库里其余的旧版本表述**(在工作区根目录执行):`grep -rn -E "Spring Boot 3\.5|Spring AI 1\.1|spring-boot-starter-web\b|starter-amqp" --include='*.md' --include='*.yml' --include='*.xml' . | grep -v -e CHANGELOG.md -e docs/superpowers/ -e node_modules -e /target/`,Expected: 0 行(`docs/superpowers/` 下的旧设计与计划、`CHANGELOG.md` 是历史记录,记的是当时的事实,不改)
- [ ] **Step 4:Commit** `docs(upgrade): 文档与变更记录同步到新版本`
- [ ] **Step 5:请用户点头后推送并开 PR-2**(标题「移除已弃用的 Spring AI 对话记忆路径,文档同步到新版本」;正文:删掉与搬移的用例、变更记录那一条)

### Task 23:真实供应商冒烟(A7;不是 PR 的内容)

**Files:**
- Create: `T/com/springclaw/service/ai/RealProviderSmokeIT.java`

- [ ] **Step 1:写 `RealProviderSmokeIT`**(类上 `@EnabledIfEnvironmentVariable(named = "SPRINGCLAW_SMOKE_IT", matches = "true")`,默认不跑;不起 Spring 上下文;供应商配置全部从环境变量读:`SPRINGCLAW_SMOKE_<ID>_API_KEY`、`_BASE_URL`、`_MODEL`,ID 取 `PRIMARY`、`QWEN`、`CODING_PLAN`、`DEEPSEEK`、`VOLCENGINE_CODING_PLAN`;哪个有密钥就测哪个;输出与断言里只出现供应商 ID,绝不出现密钥)

```java
eachConfiguredProviderAnswersWaitsForStreamsAndCallsTools()   // 对每个供应商:非流式一次(结果非空);流式一次(拼接后非空且正常收尾);带 EchoTool 的一次工具调用(假工具被调到、拿到最终回答)
embeddingWorksOnceWhenConfigured()                            // 有 SPRINGCLAW_SMOKE_EMBEDDING_API_KEY 时:嵌入一次,维度等于 SPRINGCLAW_SMOKE_EMBEDDING_DIMENSIONS
deepSeekThinkingBehaviourIsRecorded()               // 配置了 DEEPSEEK 时:连续两轮对话(第二轮带着第一轮的回复)都返回非空内容、正常收尾;响应里有没有出现思考内容(`ReasoningPart`)记进交付记录,不断言——「不回传」由 Task 13 的假服务器测试保证
```

- [ ] **Step 2:按 Q4 的答复决定在哪跑**(本机或用户自己的终端;密钥只出现在该终端的环境变量里):`SPRINGCLAW_SMOKE_IT=true mvn -o verify -Dtest=none -Dsurefire.failIfNoSpecifiedTests=false -Dit.test=RealProviderSmokeIT`。`-Dtest=none` 是为了跳过单元测试阶段:不加的话 Surefire 会先跑那 5 个起 Spring 上下文的 `*Test` 类,`ExternalServiceGuard` 见到默认端口就拒绝启动;这个冒烟类不起上下文、不连基础设施,所以不用包 `scripts/it.sh`。结果(每个供应商哪几项通过)写进交付记录;不通过的供应商记下现象,回报用户,不在本任务里修
- [ ] **Step 3:Commit** `test(upgrade): 真实供应商冒烟(默认跳过)`

---

## 验收标准对照(设计文档 §6.5)

| 验收项 | 由哪些任务保证 |
|---|---|
| 全量回归通过,测试增删逐条说明 | Task 8、14、21;每个任务的交付记录 |
| A0 护栏全部通过,断言没被放宽 | Task 1–7(写)、10–14、18(转绿;每条「故意改坏」自检) |
| 依赖树里 Spring AI 2.1.1、Spring Boot 4.2.1 | Task 16 Step 1 |
| 不再出现 `com.fasterxml.jackson.databind`、`OpenAiApi`、`org.springframework.retry` | Task 9、Task 16 Step 2 |
| 没有 classic starter 与 Jackson 2 垫片 | Task 9、Task 16 Step 1 |
| 「点名了没挂载的工具不执行」通过并自检 | Task 13 Step 3–4 |
| 前端不改,本地跑通一次完整对话 | Task 15 |
| Flyway 在线上 schema history 副本上通过 | Task 19 |
| 新版本跑过之后旧版本仍能启动并冒烟 | Task 19 Step 4 |
| 回滚演练过一次 | Task 20 Step 3 |
| 思考内容不回传、不进账本 | Task 2、Task 10 Step 5、Task 13 Step 5–6 |
| 真实供应商冒烟通过(A7) | Task 23 |
| 线上冒烟由用户确认(A8) | 不在本计划内:用户点头后按设计文档 §6.6 上线 |

## 设计决策对照(§6.3)

| 决策 | 落在 |
|---|---|
| D1 Java 17 | 全程不换 JDK |
| D2 模块化 starter、保留 `reactor-netty-http` | Task 9 Step 1;Task 5 的 `RestClient` 基线 |
| D3 Jackson 3 | Task 9 Step 2;Task 12(手写 mapper 结论表、兜底开关) |
| D4 自建客户端、超时、不传 `toolCallingManager`、路径由 base URL 决定、掐断要报错 | Task 9 Step 4;Task 2 路径用例;Task 10 |
| D5 重试为 0 | Task 9 Step 4;Task 10 Step 5 自检 |
| D6 工具循环走 `ChatClient`,兜底默认关闭 | Task 13 Step 3–4 |
| D7 移除 Spring AI 对话记忆 | Task 21 |
| D8 向量过滤两道关卡 | Task 7、Task 18(`VectorMemoryService` 不改) |
| D9 配置键 | Task 9 Step 5;Task 5 健康检查;Task 6 重试;Task 12 的两个 Jackson 开关 |
| D10 不做可观测性、MCP、结构化输出替换 | 无对应任务 |
| D11 回滚靠镜像标签 | Task 20 |
| D12 思考内容不回放 | Task 9 Step 4;Task 13 Step 5–6;Task 23 |
| D13 MyBatis-Plus 不替换 | Task 9 Step 1;搭不上时按设计文档退路并告知用户 |

## 步骤与风险对照(设计文档 §6.2、§6.4)

| 设计文档里的步骤 | 落在 |
|---|---|
| A0 护栏先行 | Task 1–8(PR-0) |
| A1 依赖与编译 | Task 9 Step 1–3、5、7 |
| A2 模型接入层重做 | Task 9 Step 4、6;Task 10 |
| A3 Spring AI 接口与行为适配 | Task 11、Task 13 |
| A4 测试迁移 | Task 9 Step 6;Task 12;Task 14 |
| A5 回归与数据兼容验证 | Task 14–20 |
| A6 收尾 | Task 21–22(PR-2) |
| A7 真实供应商冒烟 | Task 23 |
| A8 上线 | 不在本计划内:用户点头后按 Task 20 写出的回滚手册与设计文档 §6.6 执行 |

| 风险 | 落在 |
|---|---|
| R1 供应商兼容 | Task 10 Step 6;Task 23;供应商故障切换用例(Task 2) |
| R2 流式停顿与超时 | Task 2 停顿、长流、掐断用例;Task 10;Task 11 Step 6 的 `stall`、`streamCut` 两行 |
| R3 重试策略 | Task 2 的 429 用例;Task 9 Step 4;Task 10 Step 5 第一项自检 |
| R4 Jackson 3 默认值 | Task 4;Task 12 |
| R5 持久化 JSON 新旧互读 | Task 4;Task 12;Task 17 |
| R6 Flyway 11 → 12 | Task 19 |
| R7 向量索引格式 | Task 7;Task 14(记录内容的那份基线换成新栈写的);Task 18 |
| R8 Spring AI 行为变化 | Task 13(含 Step 8 的三项核对);Task 10 Step 6;Task 14 |
| R9 思考内容回传 | Task 2;Task 9 Step 4;Task 13 Step 5–6;Task 23 |
| R10 三方依赖兼容 | Task 9 Step 7;Task 14 Step 1 的 (d) 类 |
| R11 AMQP 重试实现 | Task 6;Task 9 Step 5(`max-retries: 2`);Task 14 |
| R12 改动面大、难审阅 | 三个 PR、按主题拆提交(Task 9–13、17–18、21–22 各自一次提交) |
| R13 回滚只能重新构建 | Task 20 |
| R14 服务器上构建失败 | Task 15 Step 2 的本地完整构建;CI 在线构建 |

阶段 B(设计文档 §8)不在本计划内。
