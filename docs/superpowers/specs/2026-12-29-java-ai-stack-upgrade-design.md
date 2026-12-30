# Java AI 技术栈升级设计(先换底座,再逐项采用现成件)

- 日期: 2026-12-29
- 状态: 已批准(2026-12-29,用户原话「批准设计」);§7 的待确认事项仍开放,按各自标注的时点补齐。
  写实施计划时读源码核实后补入的勘误与结论已就地写进正文,各处都标了日期与「勘误/补充/核实」
- 来源: 用户于 2026-12-29 选定方案 B——「换底座 + 用现成件替换重复造的轮子」;
  前置调研的已核实事实见附录 A
- 篇幅说明: 本文完整设计**阶段 A(底座升级)**;**阶段 B(现成件采用)**只定规则、候选清单
  和顺序,每一项轮到时另写短设计

## 1. 问题

必须动的两个原因:

1. **安全**。项目用的 Spring AI 1.1.2 在 14 条已公布漏洞的受影响范围内
   (CVE-2026-59318,以及 Spring AI 2.1.0 公告里列出的 13 条)。1.1 线的修复版只提供给
   企业支持客户,开源修复版在 2.0.1 / 2.0.3 / 2.1.0。逐条看过的 4 条公告都写明受影响
   范围含 1.1.0–1.1.9。对项目的实际影响已按代码判断(见 §4「安全现状」),不是紧急事故,
   但项目正带着没有补丁的已知问题运行。
2. **支持期**。Spring Boot 3.5.x 与 Spring AI 1.1.x 的开源支持已于 2026-06-30 结束,
   Boot 4.0.x 于 2026-12-31 结束。目标是 **Spring Boot 4.2.x + Spring AI 2.1.x**,
   两者的开源支持都到 2027-12-31。

用户的目标:换成最新好用的;老旧的技术栈可以直接重做,不必迁移;不重复造轮子。

## 2. 现状(2026-12-29 盘点)

- 底座:Java 17 / Spring Boot 3.5.7 / Spring AI 1.1.2 / Jackson 2 /
  `mybatis-plus-spring-boot3-starter` 3.5.7 / Flyway 11.7.2(按本机依赖缓存推断)。
- Spring AI 在项目里只是一层:调模型、`@Tool` 注解、`ChatClient` 与 Advisor、消息类型、
  Redis 向量库,共 47 个主代码文件。
- 约 3 万行是自研 agent 骨架:`service/chat`(10 个引擎)、`service/agent`、
  `service/context`(消息账本)、`service/memory` 与 `runtime/memory`(长期记忆)、
  `tool`(工具与权限审计)、渠道适配。它们是产品本体,不是「老旧技术栈」。
- 所有模型调用都走 `ChatClient`,主代码里没有绕开它直接调 `ChatModel` 的地方,
  也没有直接用 `ToolCallingChatOptions` 的地方。
- 线上模型供应商全部是 OpenAI 兼容接口(中转、DashScope 兼容模式、DashScope coding、
  DeepSeek、火山 Ark coding),嵌入也在 DashScope 兼容模式上。

## 3. 目标 / 非目标 / 反目标

### 目标

- **G1** 升到 Spring Boot 4.2.1 + Spring AI 2.1.1,拿到全部漏洞修复和到 2027-12-31 的
  开源支持。
- **G2** 对外行为不变:HTTP API、前端、飞书等渠道、已存数据(MySQL、Redis、工作区文件)
  升级后照常可用。
- **G3** 自研骨架不动:引擎、内核、消息账本、事件日志、Run 控制、工具治理、长期记忆。
- **G4** 全量回归通过。测试不无故减少,每一处增删在 PR 里逐条说明。
- **G5** 分步落地,每步可独立合并、可单独回退。
- **G6** 为阶段 B 铺路:底座与 Spring AI Alibaba 2.1.x 一致(Boot 4.2 + Spring AI 2.1),
  之后它的部件可以逐个取用。

### 非目标

- 不换 Java 版本(留在 17)。
- 不替换引擎层,不引入 AgentScope Java 或 Spring AI Alibaba 的引擎。
- 不做产品新功能,不改 API 形状,不顺手重构。
- 不在本阶段接 MCP、不加链路追踪后端、不替换结构化输出(属于阶段 B)。

### 反目标(做了就算失败)

- 为过编译引入的过渡手段(Jackson 2 垫片、classic starter)长期留在主干。
- 悄悄改变模型可见行为(温度、重试、超时、思考内容回传)而没有测试固定下来。
- 在升级过程中改动记忆或上下文的契约:canonical memory contracts、scope 规则、
  生命周期状态、ContextSnapshot 所有权。这类改动必须回架构门禁。
- 丢数据,或要求清库、改写线上数据(向量索引重建除外,见 R7)。

## 4. 约束

**产品与架构**

- 产品愿景是教学、LLM 过程透明、全过程可视化、范式可切换。这些都靠自研骨架实现,
  所以换栈只换底座,不换骨架。
- 架构所有权约束(原文):「Claude must not change canonical memory contracts, scope
  rules, lifecycle states, or ContextSnapshot ownership without returning the change
  to the architecture gate.」
- 事件日志只追加;Model-visible ⟺ logged。

**环境**

- 本机只有 JDK 17 与 Maven 3.8.8;CI 用 temurin 17;测试统一经 `scripts/it.sh`。
- 线上是单实例 Docker 部署(阿里 ECS 2C2G + Cloudflare Tunnel),没有新旧版本并存的窗口。
- 线上按仓库里的 `deploy-ali.sh` 部署:在服务器上执行 `docker compose up -d --build`
  现场构建(脚本自注:2C2G 上较慢、会吃满 swap;内存不足时的退路是本地构建后
  `docker save` / `docker load`)。`docker-compose.yml` 里 app 只有 `build:` 没有
  `image:`,所以默认流程不产生镜像标签;配置通过 `.env` 提供。
- 升级后的首次构建需要联网下载新依赖,`-o` 离线开关要等依赖拉齐后再用。

**安全现状(按代码判断,未做攻击实测)**

- CVE-2026-59318(工具兜底解析):项目自己没有注册任何能被兜底解析到的 bean,
  这条够不着项目。
- CVE-2026-59361(Redis 向量库过滤条件注入):项目用了同样的写法,只转义单引号
  (`VectorMemoryService.escapeFilter`)。但结果取回后还有第二道关卡:逐条按用户或会话
  精确比对,对不上就丢弃。按代码看内容不会跨用户泄漏。升级后 2.1.1 的转义清单同样
  不含「:」(附录 A「现状实测」),隔离仍靠第二道关卡,D8 因此不拆它。
- 其余 12 条涉及的组件(文档与 PDF 读取、Typesense、Bedrock、Coherence、Redis 语义缓存、
  Redis 对话记忆仓库)项目没有用到;其中 2 条(过滤条件解析、提示词写日志)没有逐条查清。
- 结论:不紧急,但不该拖。

## 5. 方案对比

| 方案 | 做什么 | 取舍 | 结论 |
|---|---|---|---|
| **A 只换底座** | 升到 Boot 4.2 + Spring AI 2.1,自研骨架原样保留 | 解决安全与支持期;工作量集中在机械迁移;不新增任何能力 | 是 B 的第一步 |
| **B 换底座 + 现成件** | 先做完 A,再逐项接现成件 | 比 A 多几次小改动,每项单独 PR、可回退;接进来的东西要过项目自己的权限与审计 | **选定** |
| **C 用 agent 框架重建引擎层** | 把引擎与编排交给 Spring AI Alibaba 或 AgentScope Java | 相当于重做半个产品。Spring AI Alibaba 2.x 正式版 11 月底才发出第一个,三天内连发三版并改过存档格式;AgentScope Java 的新核心能力(可续跑执行)还在测试版,且两个测试版之间删过整块功能。产品卖点正是靠自研骨架实现的 | 不采用 |
| **D 把模型接入层换成 LangChain4j** | 用另一个模型客户端库替换 Spring AI | 没有能力收益,纯属返工 | 不采用 |

**选 B 的理由**:用户要的是「最新好用」和「不重复造轮子」。A 只解决前者;B 在 A 之上
加东西,随时可以停在 A。另外 Spring AI Alibaba 就跑在 A 的目标底座上,所以无论以后
用不用它,A 都是必经之路,不会白做。

## 6. 阶段 A 设计:底座升级

### 6.1 目标版本

| 组件 | 现版 | 目标 | 依据与备注 |
|---|---|---|---|
| Java | 17 | 17 | Boot 4.2.1 官方构建配置里最低就是 17 |
| Spring Boot | 3.5.7 | 4.2.1 | 开源支持到 2027-12-31 |
| Spring AI | 1.1.2 | 2.1.1 | 要求 Boot 4.2;含全部 14 条漏洞的修复 |
| Jackson | 2.19.2 | 3.1.9 | Boot 4.2.1 托管;Jackson 2(2.21.9)仍被托管,供 openai-java 与 Redisson 继续使用 |
| MyBatis-Plus | `…-spring-boot3-starter` 3.5.7 | `mybatis-plus-spring-boot4-starter` 3.5.19 | Maven Central 上存在;与 4.2.1 的搭配未验证 |
| Flyway | 11.7.2 | 12.11.0 | 随 Boot 托管;跨了一个大版本 |
| Jedis | 随 Boot 托管 | 8.0.2 | 随 Boot 托管;`JedisPooled` 类已删除,`EmbeddingConfig` 改用 `RedisClient` |
| spring-retry | 随 Spring AI 传递 | 移除 | 新版模型构建器不再接收 `RetryTemplate` |
| Redisson / XXL-JOB / 飞书 SDK | 3.32.0 / 2.4.1 / 2.5.3 | 最小必要升级 | 先试不升能否通过;要升才升。Central 最新为 4.9.0 / 3.5.0 / 2.11.0 |
| Dockerfile、CI | temurin 17 | 不变 | 上线前给正在运行的镜像打回滚标签,见 D11 |

### 6.2 步骤

每步的产出是一个可独立合并的 PR 或一次可独立执行的验证,顺序即依赖。

**A0 护栏先行(升级前,在当前版本上做)。** 先盘点已有覆盖,只补缺口,不铺新套件:

1. 模型接入层行为:连接超时、流式中途停顿被切断、长回答不被整体超时切断、
   429 后重试、供应商故障切换、base URL 拼接出的实际请求路径。另加三个现状里就有的
   薄弱点(见附录 A「现状实测」):流被掐断、响应体不是 JSON 的 200、429 但文案里没有
   关键词。需要一个可编排应答的假模型服务器,`StubModelServer` 是按提示词内容应答的,
   不够用。
2. 落库、落 Redis、落文件的 JSON 形状(审计负载、工具调用快照与提案、异步聊天结果、
   工作区工具结果)。
3. 关键 HTTP 接口的响应形状(同步聊天、异步轮询、健康检查、会话历史)。
4. 向量召回隔离:会话键或用户名里带单引号等特殊字符时,只召回本会话、本用户的内容,
   不整体失败。
5. 异步消息:一条总是失败的消息共处理 3 次后进死信队列(R11)。

护栏在旧版本上写好并通过。升级后再跑,对最关键的几条做一次「故意改坏、必须失败、
还原」的自检。

**A1 依赖与编译。** 改 `pom.xml`(parent、starter 改名、Spring AI BOM、MyBatis-Plus、
移除 spring-retry),完成 Jackson 2 → 3 的迁移(见 D3),让全库编译通过。

**A2 模型接入层重做。** `AiProviderRuntimeFactory` 与 `EmbeddingConfig` 改到 2.x 的
构建方式(见 D4、D5)。这是整个升级里最需要先验证的一步。

**A3 Spring AI 接口与行为适配。** `ChatClient` 的 Advisor 链与工具循环、
`BeanOutputConverter`、`ChatResponse`、Message Parts、工具入参校验、调用上限
(见 D6、D7、D9)。

**A4 测试迁移。** 13 个 `@SpringBootTest` 类、测试 starter、MockMvc、
`StubModelServer` 对新底层客户端的兼容。

**A5 回归与数据兼容验证。** 全量回归;Flyway 在线上 schema history 副本上验证,
并确认新版本跑过之后旧版本仍能启动(上线硬门禁);Redis 向量索引兼容性;
持久化 JSON 新旧互读;回滚演练一次。

**A6 收尾。** 移除弃用的 Spring AI 对话记忆路径(见 D7);去掉过渡手段(见 D2、D3)。

**A7 真实供应商冒烟。** 需要真实密钥,做成可选的集成测试(带开关,默认跳过)。
每个启用的供应商至少一次非流式、一次流式、一次工具调用;嵌入一次;DeepSeek 的思考
内容单独看。

**A8 上线。** 用户点头后部署,按 §6.6 执行。

PR 划分建议:PR-0 护栏(A0);PR-1 升级主体(A1–A5,内部按依赖 / Jackson / 模型接入 /
Spring AI 适配 / 测试拆成可单独审阅的提交);PR-2 收尾(A6)。A7、A8 不是 PR。

### 6.3 设计决策(已定)

- **D1 Java 留在 17。** 升 21 是可选的后续,需要装新 JDK,届时单独问。
- **D2 starter 的终态是模块化。** 应用侧用 `spring-boot-starter-webmvc`、
  `-aspectj`、`-rabbitmq`、`-flyway`、`-validation`、`-data-redis`、`-websocket`、
  `-actuator`;测试侧暂用 `spring-boot-starter-test-classic`。RabbitMQ 留在 AMQP 0.9,
  `spring.rabbitmq.*` 配置不变。允许 builder 先用 classic starter 把编译和测试跑通,
  再换成模块化,但 classic starter 不得留在终态。
  - 补充(2026-12-29 读 Framework 7.1.1 的 jar 核实):`reactor-netty-http` 的显式依赖保留。
    `RestClient` 选底层实现的顺序仍是 HttpComponents → Jetty → Reactor Netty → JDK
    HttpClient → Simple;留着它,项目里默认 `RestClient` 的底层实现升级前后不变。`pom.xml`
    里那段注释要改写(它不再是为 Spring AI 的流式调用服务的)。
- **D3 Jackson 直接上 3,不用 `spring-boot-jackson2` 垫片。** 注解包名不变;
  `com.fasterxml.jackson.databind` → `tools.jackson.databind`;`ObjectMapper` → `JsonMapper`。
  手写的 20 处 `new ObjectMapper(...)` 是默认值变化的主要风险点,逐个核对。第三方库
  自带的 Jackson 2 与之共存,不用处理。
  - 补充(2026-12-29 读 3.1.9 的 jar 核实):`JsonMapper` 指 Boot 4 自动配置出的 bean 类型,
    全名 `tools.jackson.databind.json.JsonMapper`。项目里的注入点和字段保持 `ObjectMapper`
    这个类型名、只把包名换成 `tools.jackson.databind`,拿到的 bean 实例就是 `JsonMapper`。
    `tools.jackson.databind.ObjectMapper` 已不可变,实例上的 `copy()`、`configure(..)`、
    `registerModule(..)` 都没有了,要配置只能走 `JsonMapper.builder()`;`JavaTimeModule`
    不再存在(java.time 支持已内置)。日期与枚举的开关挪到
    `tools.jackson.databind.cfg.DateTimeFeature` 和 `EnumFeature`。
  - 验收标准里「不再出现 `com.fasterxml.jackson.databind`」指项目源码与测试;openai-java
    与 Redisson 自带的 Jackson 2 仍会在依赖树里(Boot 4.2.1 同时托管 3.1.9 与 2.21.9)。
  - 项目里受影响的写法(2026-12-29 全文检索):实例级配置 5 处(`MySqlRunLifecycleStore`、
    `RuntimeEvaluationHistoryService`、`ToolInvocationSnapshotService` 各 1 处,契约测试
    `RunEventContractTest`、`RunStateContractTest` 各 1 处);捕获 `JsonProcessingException`
    6 处(其中 `TokenCacheUsageExtractor` 是与 `RuntimeException` 的多 catch;Jackson 3 的异常
    本身就是运行时异常,这一处要并成一个);全限定写法 5 处。项目用到的 `JsonNode` 方法
    (`asText`、`asBoolean`、`asInt`、`asLong`、`path`、`has`、`at`、`putObject`、`putArray` 等)
    在 3.1.9 里都还在,被删掉的 `fields()`、`fieldNames()`、`elements()` 项目没有用到。
    `new ObjectMapper()` 仍可编译。Spring AI 的 `UserMessage(String)`、`AssistantMessage(String)`
    与 `JsonNode.asText()` 等被标了弃用,升级不受影响,记入已知弃用。
- **D4 模型接入统一用 2.x 的构建方式。** 聊天模型与嵌入模型都通过 builder 装配,不再有
  `OpenAiApi`。
  - **超时(2026-12-29 写实施计划时勘误,见附录 A「超时」)。** 2.1.1 的默认装配给
    **每次请求**套一份 SDK 的 `Timeout`,其中「整次请求」一项默认 60 秒,流式读取
    响应体也计入;逐请求的值会盖掉 `httpClientBuilderCustomizer` 在客户端上设的
    超时,所以靠 customizer 配不出「流式不限时」。做法:项目自己用 `ClientOptions`
    构造 `OpenAIClient` / `OpenAIClientAsync`,超时设为「连接 = 读 = 写 =
    `request-timeout-seconds`,整次请求 = 不限时」,经
    `OpenAiChatModel.builder().openAiClient(..).openAiClientAsync(..)` 传入,
    `OpenAiChatOptions.timeout` 留空。效果与今天一致:连接、读空闲、写各有上限;
    流式长回答不被整体超时切断;中途停顿超过阈值被切断(由 A0 固定现状)。
    嵌入客户端同样由项目自建(2026-12-29 勘误:项目设了 `spring.ai.model.embedding: none`,
    Spring AI 的默认装配本来就不生效,原先「与 Spring AI 默认装配」的写法不成立)。与聊天
    共用同一套 `Timeout`,所以嵌入请求的读空闲也有了 `request-timeout-seconds` 上限
    (今天是没设上限)。装配用
    `OpenAiEmbeddingModel.builder().openAiClient(..).options(..).metadataMode(NONE)`。
  - 补充(2026-12-29 读 SDK 4.101.0 与 2.1.1 的源码核实):`Timeout` 的四项分别对应 OkHttp 的
    连接、读、写、整次调用超时,`Duration.ZERO` 即不限时;单次请求不另设超时时,沿用的就是
    `ClientOptions` 上的那份。`OpenAIClient` / `OpenAIClientAsync` 有 `close()` 但不是
    `AutoCloseable`;同步、异步两个客户端各有一份连接池和线程池,应用关闭时都要关。
  - 补充(2026-12-29 读源码核实):流被掐断(没发 `[DONE]`、没有 `finish_reason`)时,SDK 与
    Spring AI 2.1.1 都把它当作正常结束——SDK 只在收到 `[DONE]` 时标记「协议层完成」,Spring AI
    的 HTTP 客户端没有实现这个完整性监听。所以「半截被当成完整回答」这个既有缺陷不会随升级
    消失,要在接入层补「没见到结束原因就以错误结束」的判断,由 A0 的护栏测试固定。
  - `OpenAiChatModel.Builder.toolCallingManager` 自 2.0 起已弃用(将移除),不传;
    `ToolCallingManager` 依赖随之从 `AiProviderRuntimeFactory`、`AiProviderRuntime`、
    `AiProviderService` 三个类里去掉。
  - 新底层不支持自定义接口路径。地址只由 base URL 决定:URL 末尾没有版本段就补
    `/v1`,这与今天 `resolveApiPaths` 的效果等价。
  - `completionsPath`、`embeddingsPath` 两个配置项删除。如果 `embeddings-path`
    被配成非默认值,启动时直接报错,不静默忽略。
- **D5 重试改用新底层自带的。** 去掉 `RetryTemplate` 的注入与传递,用新底层自带的
  重试,叠加项目已有的供应商故障切换。数值定为 **0**(2026-12-29 读 2.1.1 源码后勘误并
  定值):今天的库层就是不重试(`spring.ai.retry.max-attempts: 1`,同模型重试默认 0 次),
  切换全部由故障切换负责;新底层的默认值是 SDK 2 次、Spring AI 3 次,不显式设 0 的话,
  同一个供应商遇到限流会先连打三四次再切换。客户端是项目自建的,所以这个值设在客户端
  的 `ClientOptions.maxRetries` 上;`OpenAiChatOptions.maxRetries` 只在让框架代建客户端
  时才起作用。
- **D6 工具调用仍全部走 `ChatClient`。** 2.x 里工具循环由自动注册的
  `ToolCallingAdvisor` 接管,「点名了没挂载的工具就去全局找」的兜底默认关闭。
  补一条回归测试:模型点名了本次没挂载的工具,不执行。
- **D7 Spring AI 自带的对话记忆(`ChatMemory` / `MessageChatMemoryAdvisor`)。**
  2.1 已标记弃用、3.0 移除。A3 只做最小适配让它继续可用;A6 把这条路径整体移除
  (`ChatMemoryConfig`、`ConversationAdvisorSupport` 里的对应分支、开关
  `springclaw.chat.spring-ai-chat-memory-enabled`)。账本的种子逻辑不依赖它:
  `ChatContextFactory` 直接用 `ConversationHistoryDeriver`。原生账本路径在配置里
  默认开启(`springclaw.context.snapshot.factory-enabled` 默认 true);它开启时
  `ConversationAdvisorSupport` 不挂任何 Advisor,这条旧路径整体旁路。
  移除的前置条件见 §7 Q2。
- **D8 向量库过滤保留两道关卡。** 项目自己的转义与取回后的逐条精确比对都保留;
  第二道关卡不因升级而拆:2.1.1 的转换器补上了 RediSearch 层的转义,但清单里没有「:」,
  带「:」的会话键升级后过滤仍然失败(附录 A「现状实测」)。
  - 补充(2026-12-29 核对 2.1.1 源码):RediSearch 那一层的字符转义由 2.1.1 的
    `RedisFilterExpressionConverter` 完成(1.1.2 没有这一步)。
  - 更正(2026-12-30 读两版字节码):原先写的「项目的转义只负责表达式语法层,两层各管
    一层」只对新栈成立。1.1.2 的解析器只去掉外层引号、不还原 `\'`,转换器又原样透传,
    所以旧栈上项目 `escapeFilter` 写的 `\'` 实际同时充当了 Redis 层的转义。2.1.1 的
    解析器先把 `\'` 还原成 `'`,转换器再重新转义。对项目实际用的两条过滤条件,新栈发出去的
    查询与旧栈逐字相同(会话键那条),或只多了对「-」的转义(用户 ID 那条);两条都不至于
    「不报错却查不到」。
    2.1.1 对没在 `metadataFields` 里声明的过滤字段直接报错(1.1.2 当作 TAG 处理);
    项目只按 `sessionKey`、`userId` 过滤,两者都已声明。旧栈上的实际后果见附录 A「现状实测」
    里「向量召回的服务端过滤」一条(2026-12-30 由护栏测试测得)。
- **D9 配置键。** `spring.ai.model.*: none` 在 2.1.1 里名字不变。
  `spring.ai.openai.chat.options.*` 去掉 `.options` 一段(旧名字暂时仍被识别)。
  - 补充(2026-12-29 对照 4.2.1 的配置元数据与迁移指南核实),以下几条一并改掉:
    - `spring.ai.model.decision` 是 2.1.1 新增的模型家族开关,默认开启,同样设为 `none`。
    - `spring.ai.vectorstore.type` 显式设为 `none`。2026-12-29 对比两版源码发现:1.1.2 的
      `RedisVectorStoreAutoConfiguration` 带「应用里已有 `JedisConnectionFactory` bean 才生效」
      的条件,2.1.1 去掉了它,变成依赖在就生效,并且它的 bean 方法要求 `EmbeddingModel` 与
      `JedisConnectionFactory`。项目默认关闭嵌入(没有 `EmbeddingModel` bean),向量库一直是在
      `EmbeddingConfig` 里自己建的;不关掉这项自动装配,默认配置下启动会失败。
    - `spring.rabbitmq.listener.simple.retry.max-attempts: 3` 改为 `max-retries: 2`
      (新键不含首次,语义仍是共处理 3 次)。
    - `server.error.include-message` 与 `include-stacktrace` 移到 `spring.web.error.*` 下
      (精确键是 `spring.web.error.include-message`、`spring.web.error.include-stacktrace`;
      只在 `application-prod.yml` 里出现)。
    - 健康探针组(liveness/readiness)在 Boot 4 默认开启,`/actuator/health` 的响应会多出
      一个 `groups` 字段;显式设 `management.endpoint.health.probes.enabled: false`,
      保持健康检查响应形状不变。
    - `spring.jackson.deserialization.fail-on-trailing-tokens` 与 `fail-on-null-for-primitives`
      这两项在 Jackson 3 里默认打开,而它们正是解析模型输出和第三方响应时「值后面还有别的
      文字」「字段为 null」两种输入的处理方式。是否显式设回 `false`,以 A0 的 JSON 形状基线和
      全量回归为准:出现了由它们引起的差异才加,按 R4 的兜底条款在 PR 里写明原因。
- **D10 可观测性、MCP、结构化输出、Spring AI Alibaba 的部件都不在阶段 A。**
- **D11 回滚靠镜像标签,不靠重新构建。** 上线前先给正在运行的镜像打一个回滚标签
  (例如 `springclaw:rollback-<日期>`,名字要不同于部署默认生成的镜像名),并准备一份
  compose 覆盖文件,把 app 的 `image` 指向它。回滚时带这份覆盖文件启动,**并且不带
  `--build`**:两个文件合并后服务同时有 `build` 和 `image`,再构建会把回滚标签
  覆盖成新镜像(2026-12-29 已用最小 compose 工程实测)。不在服务器上按旧提交重新
  构建(单实例,重建期间线上是停的,且 2C2G 上构建本身有失败风险)。Dockerfile 与
  CI 不变。具体命令在 A5 写成回滚手册并演练一次。
- **D12 思考内容:阶段 A 保持现状,不引入新行为。** 现状是主聊天链路明确不支持思考:
  `AiProviderService.unsupportedChatModelMessage` 拒绝 reasoner 类模型;
  `AiProviderRuntime.buildChatClient` 对 DeepSeek 的 V4 模型强制
  `thinking: disabled`,代码注释写明原因是当前工具链路不保存 `reasoning_content`。
  2.1.1 会把 `reasoning_content` 变成 `ReasoningPart` 并在后续请求里回放。阶段 A
  在接入层统一关闭回放(`OpenAiChatOptions.replayReasoningContent` 设为 false),
  思考内容不进上下文、不进账本,并以假服务器测试固定。把思考内容纳入过程展示
  是一项新能力,另议(见 §8.2 B5)。
- **D13 MyBatis-Plus 不替换。** 阶段 A 不动持久层。如果
  `mybatis-plus-spring-boot4-starter` 3.5.19 与 Boot 4.2.1 搭不上,退路是把 Boot
  降到它能搭配的最新版本线,并随之选对应的 Spring AI(2.0.x 配 Boot 4.0 / 4.1,
  2.1.x 配 Boot 4.2)。这样漏洞修复不受影响,只是支持期变短,届时告知用户。
  换掉 MyBatis-Plus 不在选项之内,需要时另提。

### 6.4 风险与对策

| # | 风险 | 程度 | 对策 |
|---|---|---|---|
| R1 | 供应商兼容:全部走 OpenAI 兼容接口,新底层换成了官方 SDK,对非官方端点的行为未知 | 高 | 假服务器做协议测试;A7 每个真实供应商冒烟;上线后先观察;供应商故障切换兜底 |
| R2 | 流式停顿与超时行为变化(Reactor Netty 换成 OkHttp) | 中 | A0 固定现状;A2 复刻;假服务器模拟中途停顿。现状实测见附录 A「现状实测」:流被掐断被当成完整回答、流式读超时不算传输故障,两者都是既有缺陷;前者升级后仍存在(见 D4),在 A2 补上判断 |
| R3 | 重试策略变化 | 中 | A0 固定 429 场景;A2 定数值 |
| R4 | Jackson 3 的若干默认值与 Jackson 2 不同 | 中 | A0 的 JSON 形状快照;逐个核对手写 mapper;官方对齐开关只作兜底,用了要在 PR 里写明原因。2026-12-29 按代码与 jar 核实的适用范围:项目没有自定义 `toString()` 的枚举(`RunEventType` 用的是 `@JsonValue`),落库的记录里没有 `Duration` 字段;`Instant` 字段很多(Run 状态、Run 事件等),注入的 JSON 对象升级前后都把时间写成字符串(Boot 3.5.7 的自动配置把「时间写成数字」「时长写成数字」预设为关,Jackson 3 的默认值也是关)。会变的是三处:非 creator 属性(典型的 getter/setter bean)的输出顺序改为字母序(属性全由 creator 提供的类——`record`、带 `@JsonCreator` 且参数就是全部属性的类——仍按声明序;既有 creator 又有别的 getter/setter 属性的类,creator 属性在前按声明序、其余按字母序;`Map` 保持插入序——2026-12-30 实测更正,原写「对象属性的输出顺序改为字母序」,同日按重审意见补全;读回不受影响;靠文本算哈希的工具调用快照 `argsHash` 由 A0 的基线固定,升级后字面量没变),以及「值后面还有内容」「字段为 null 却转成原始类型」两项解析开关(见 D9) |
| R5 | 持久化 JSON 新旧互读:MySQL 审计/快照/提案/生命周期,Redis 短期记忆与异步结果,工作区文件 | 中 | A5 互读测试;写清每一处格式是否变化 |
| R6 | Flyway 11 → 12,线上已有 schema history | 中 | A5 在副本上验证。这是上线的硬门禁:新版本跑过之后旧版本起不来,就不上线。上线前备份 schema history 表 |
| R7 | Redis 向量索引的键或索引格式可能不兼容 | 中 | 向量是从 MySQL 事实源派生的索引;不兼容就重建,提供重建步骤,并告知会产生一次嵌入调用。2026-12-29 对比两版源码:记录的键、字段、建索引语句一致,新版本只是在写入和查询前多了一步向量归一化;预期不需要重建,由真实 Redis 上的集成测试确认。归一化的一个连带后果(2026-12-30 读 2.1.1 字节码确认:`doAdd` 在余弦距离下写入前归一化,`normalize` 新建数组、不就地修改入参):护栏测试里比对向量记录内容的那一条,在新栈上会与旧栈记的基线不一致(固定向量写进去被归一化),计划 Task 14 把它改为比对 `after-upgrade/` 下的基线;新旧记录的向量一个归一化过、一个没有,余弦相似度不受影响,混存不影响召回 |
| R8 | Spring AI 行为变化:工具调用上限、工具定义显式带 `strict: false`、工具循环的用量改为累加、默认温度取消、Message Parts、报错类型与文案(SDK 自己的异常类型,读超时的文案是 `timeout`)。勘误:原先列的「工具入参校验默认开启」只针对 MCP server 端,项目不托管 MCP server,不受影响 | 中 | 各供应商已显式配置温度;接入层按类型识别限流与网关错误并补文案识别;其余靠全量回归与工具用例;核对账本里工具调用的记录来源不依赖模型流 |
| R9 | 思考内容回传行为变化(DeepSeek 及其它供应商) | 中 | 按 D12 统一关闭回放并用假服务器测试固定;A7 仍对真实供应商冒烟确认 |
| R10 | 三方依赖与 Boot 4 的兼容(MyBatis-Plus、Redisson、XXL-JOB、飞书 SDK) | 中 | 最小必要升级,逐个验证;MyBatis-Plus 搭不上时按 D13 降 Boot 版本 |
| R11 | Spring AMQP 重试实现变化,项目配了监听器重试 | 中 | `max-attempts: 3` 改 `max-retries: 2`(D9);用一条真实 RabbitMQ 的集成测试固定「一条总失败的消息共处理 3 次后进死信队列」 |
| R12 | 升级主体改动面大,难以审阅 | 中 | 护栏先行;PR-1 内部按主题拆提交 |
| R13 | 默认部署流程不产生镜像标签,回滚只能重新构建,期间线上停 | 中 | 按 D11 上线前打回滚标签并演练 |
| R14 | 在 2C2G 服务器上用新版本依赖现场构建,可能内存不足或超时 | 中 | 先在本地或 CI 用新版本完整构建一次;服务器构建失败时走脚本自带的本地构建退路 |

### 6.5 验收标准

- [ ] `scripts/it.sh mvn -o -B -ntp verify` 全部通过;测试的增删逐条说明。
- [ ] A0 的护栏测试全部通过,断言没有被放宽。
- [ ] 依赖树里 Spring AI 是 2.1.1、Spring Boot 是 4.2.1。
- [ ] 主代码与测试里不再出现 `com.fasterxml.jackson.databind`、`OpenAiApi`、
  `org.springframework.retry`(全文检索为 0)。
- [ ] `pom.xml` 里没有 classic starter(测试侧的 `spring-boot-starter-test-classic` 除外)
  和 Jackson 2 垫片。
- [ ] 新增的回归测试「点名了没挂载的工具不执行」通过,并做过故意改坏的自检。
- [ ] 前端一行不改,本地起后端跑通一次完整对话(流式 + 工具调用)。
- [ ] Flyway 在线上 schema history 副本上校验通过。
- [ ] 新版本跑过之后旧版本仍能启动并通过冒烟(在副本上验证);不通过则不上线。
- [ ] 回滚演练过一次:用回滚标签启动旧版本,完成一次聊天。
- [ ] 思考内容测试通过:假服务器返回 `reasoning_content` 时,后续请求不回传,账本里没有。
- [ ] 真实供应商冒烟通过(A7)。
- [ ] 线上冒烟由用户确认。

### 6.6 上线与回滚(A8)

上线前:

1. 备份数据库里的 schema history 表。
2. 给正在运行的镜像打回滚标签,准备 compose 覆盖文件(D11)。
3. 确认回滚演练做过(A5)。

上线后观察:健康检查;一次同步聊天;一次流式聊天;一次带工具调用的对话;一条飞书
消息;异步聊天提交与轮询;长期记忆写入与召回一次。

回滚:带覆盖文件、不带 `--build` 启动旧版本(命令见 A5 写出的回滚手册)。
只有镜像标签不可用时,才退到在服务器上按旧提交重新构建(慢,期间线上停)。
数据库是否需要恢复 schema history 备份,以 A5 的结论为准,写进回滚手册。

### 6.7 留给 builder 的

- starter 是否先走 classic 再换模块化,以及模块化 starter 的具体集合。
- 超时与重试的具体数值(受 D4、D5 的约束)。
- Jackson 迁移的逐文件顺序与测试修补。
- 测试类的逐个适配。
- Redisson、XXL-JOB、飞书 SDK 是否升级、升到哪版(受「最小必要」约束)。
- Flyway 验证与向量索引重建的具体做法。

## 7. 需要用户确认的事项

- **Q1 分支与顺序。** 已验证过的长期记忆改动(本地提交 `3c8a45e9`)还没推送。建议先把它
  推送并合进主干,再从主干新开一个工作区做升级。理由:升级要动全库的 JSON 代码,
  与那份改动有重叠,不先合会冲突。这一步涉及推送与合并,需要用户点头。
- **Q2 线上开关的实际取值(不涉及密钥)。** 这些值决定 A5 的互读范围、A7 的冒烟
  范围,以及 A6 能不能做。在服务器的部署目录执行下面这条命令,把输出发来即可;
  没出现的名字就是默认值:

  ```bash
  grep -E '^SPRINGCLAW_(CHAT_SPRING_AI_CHAT_MEMORY_ENABLED|CONTEXT_SNAPSHOT_FACTORY_ENABLED|EMBEDDING_ENABLED|EMBEDDING_PATH|MEMORY_CORE_ENABLED|MEMORY_SEMANTIC_EXTRACTION_ENABLED|RUNTIME_LIFECYCLE_STORE|RUNTIME_CONVERSATION_HISTORY_SOURCE|FLYWAY_ENABLED|XXL_JOB_ENABLED|PRIMARY_ENABLED|QWEN_ENABLED|CODING_PLAN_ENABLED|DEEPSEEK_ENABLED|VOLCENGINE_CODING_PLAN_ENABLED)=' .env
  ```

  配置文件里的默认值:原生账本路径开启;Spring AI 对话记忆、嵌入、长期记忆核心、
  语义提取默认关闭;生命周期存储默认为内存;Flyway 默认开启。
- **Q3 上线节奏与部署方式。** 仓库里的 `deploy-ali.sh` 现在还是线上的实际部署方式吗?
  有没有可以先行验证的预发环境?A8 由谁、在什么时间做?
- **Q4 真实密钥冒烟怎么跑。** A7 需要真实密钥。在本机跑还是由用户在自己的终端跑
  (只需要回答在哪跑,不要把密钥发出来)。

## 8. 阶段 B 规则(本阶段只定规则)

### 8.1 采用规则

每一项都要同时满足:

1. 现成件必须替掉项目里手写的某块代码(能指出是哪些文件),或者补上项目没有、
   而用户要的能力。否则不引入。
2. 先在新底座上做一次限时试跑(一次性的,不进主干),拿到数据再决定。
3. 一项一个 PR,可单独回退,不与其他项捆绑。
4. 不绕过项目自己的工具权限与审计管线、事件日志、消息账本。触碰记忆或上下文契约的
   改动回架构门禁。
5. 替换前后有对照测试:要么行为等价,要么给出明确的差异清单。

### 8.2 候选清单与初定顺序

每一项轮到时另写短设计。

| 顺序 | 候选 | 现成件来源 | 说明 |
|---|---|---|---|
| B1 | 结构化输出 | Spring AI 2.1 自带的转换与校验 | 对照 4 个引擎里 `BeanOutputConverter` 的用法和项目自己的 `StrictJsonParser`,替得掉才替 |
| B2 | MCP 客户端 | `spring-ai-starter-mcp-client` | 把外部 MCP server 的工具接进项目;涉及权限模型,需要单独讨论 |
| B3 | 模型调用可观测性 | Spring AI 的 Micrometer 指标、`spring-boot-starter-opentelemetry` | 先确认线上有没有能落地的前端,没有就只暴露指标或暂缓 |
| B4 | Spring AI Alibaba 的部件 | 流程引擎、工具审批、带编号的事件流 | 先试跑,再决定用不用、换哪一块 |
| B5 | 思考内容的过程展示(可选,未定) | Spring AI 2.1 的 `ReasoningPart` | 与「过程透明」的愿景一致,但属于新能力;阶段 A 先按 D12 关闭回放 |

### 8.3 明确不替换

引擎与内核、消息账本与事件日志、长期记忆、工具治理、渠道适配。

## 附录 A:已核实的外部事实(2026-12-29)

来源为官方公告、官方仓库对应 tag 的源码与文档、Maven Central 的 POM。

**安全与支持期**

- CVE-2026-59318:受影响 Spring AI 2.0.0、1.1.0–1.1.8、1.0.0–1.0.9;修复版 2.0.1(开源),
  1.1.9 与 1.0.10 仅企业支持。2.0.1 起兜底解析默认关闭。来源: spring.io/security/cve-2026-59318
- Spring AI 2.1.0 GA 公告列出 13 条 CVE(2.0.3 在 2.0.x 线同样修复)。逐条看过的 4 条
  (59361、59337、59338、59345):受影响 2.0.0–2.0.2、1.1.0–1.1.9、1.0.0–1.0.10;
  修复版 2.0.3(开源),1.1.10 仅企业支持。来源: spring.io 的 GA 公告与各漏洞页
- 开源支持截止:Boot 3.5.x 与 Spring AI 1.1.x 为 2026-06-30;Boot 4.0.x 为 2026-12-31;
  Boot 4.2.x 与 Spring AI 2.1.x 为 2027-12-31。来源: spring.io generations API

**Spring Boot 4**

- `spring-boot-starter-parent` 4.2.1 的 `java.version` 是 17。
- 4.2.1 BOM 含 `spring-boot-starter-webmvc`、`-aspectj`、`-flyway`、`-rabbitmq`、
  `-validation`、`-data-redis`、`-websocket`、`-actuator`、`-test-classic`、`-classic`、
  `-opentelemetry`。
- 4.2 起 RabbitMQ 支持改名:留在 AMQP 0.9 要从 `spring-boot-starter-amqp` 换成
  `spring-boot-starter-rabbitmq`,类从 `org.springframework.boot.amqp` 移到
  `org.springframework.boot.rabbitmq`,`spring.rabbitmq.*` 不变。
- 4.2 起 `server.forward-headers-strategy` 弃用(项目没有配置这项)。
- 4.2.1 的包位置(读 jar 与迁移指南核实):`HealthEndpoint` 在
  `org.springframework.boot.health.actuate.endpoint`,它的 `health()` 返回类型变成同包的
  `HealthDescriptor`;返回的根对象是 `SystemHealthDescriptor`,上面仍有 `getStatus()` 与
  `getComponents()`,`SystemHealthToolPack` 的反射调用不受影响。`@AutoConfigureMockMvc` 在
  `org.springframework.boot.webmvc.test.autoconfigure`,所在模块要靠
  `spring-boot-starter-webmvc-test` 或 `spring-boot-starter-test-classic` 带入;
  `spring-boot-starter-amqp` 在 4.2 指的是 AMQP 1.0,RabbitMQ 要用
  `spring-boot-starter-rabbitmq`。Flyway 的自动配置在 `spring-boot-flyway` 模块,
  `spring-boot-starter-flyway` 会带入。`spring-boot-starter-webmvc` 自带 Jackson 3。
- 4.2.1 的 `RabbitProperties.Retry` 只有 `maxRetries`,没有 `maxAttempts`;
  `server.error.*` 在元数据里标为「已弃用,级别 error」,替代键是 `spring.web.error.*`。
- Spring AMQP 4.2.1 把 `Jackson2JsonMessageConverter` 标为弃用,Jackson 3 的对应物是
  `JacksonJsonMessageConverter`;两者线格式是否一致要靠测试确认。
- 测试栈(2026-12-29 对照 JUnit 6.0.0 / 6.1.0 官方发行说明与项目测试):JUnit 5 → 6 的
  破坏性变更(移除的平台模块与弃用 API、`@Nested` 顺序、`@CsvSource` 换解析器、参数化
  测试显示名等)项目测试都没有碰到,预期不用改测试代码。项目测试资源里配置了
  `mock-maker-subclass`(用子类方式造模拟对象),不能模拟 final 类。
- `@SpringBootTest` 从 4.0 起不再自带 MockMvc,要加 `@AutoConfigureMockMvc`(项目用到
  MockMvc 的 3 个测试里,两个完整上下文测试已有,一个是 `standaloneSetup`,不受影响)。
- (2026-12-30 实测补记)`spring-boot-starter-test-classic` 会带入 `spring-boot-security-test`;
  它的 `META-INF/spring/org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc.imports`
  列了 `spring-boot-security` 里的 4 个自动配置类,类路径上没有那个 jar 时,带
  `@AutoConfigureMockMvc` 的上下文起不来(`Unable to read meta-data for class
  org.springframework.boot.security.autoconfigure.SecurityAutoConfiguration`)。项目不用
  Spring Security,处理是在这个 starter 上排除 `spring-boot-security-test`(只动测试类路径;
  见计划 Task 14 Step 1)。
- Jedis 新旧两版的客户端类不同(读两版 jar 核实):旧栈经 Spring AI 的 Redis 向量库带入的是
  Jedis 6,只有 `JedisPooled`;8.0.2 删了 `JedisPooled`,用 `RedisClient`。同一段建客户端的
  代码在两个栈上编译不过,真实 Redis 上的测试要按栈各写一份。
- 4.2.1 的 `spring-boot-autoconfigure` jar 里,
  `SpringBootApplication`、`EnableAutoConfiguration` 与
  `org.springframework.boot.autoconfigure.condition.*` 的包位置都没变;
  `RedisProperties` 改为 `org.springframework.boot.data.redis.autoconfigure.DataRedisProperties`。
- 4.0 迁移指南:Jackson 3 成为默认(`com.fasterxml.jackson` → `tools.jackson`,注解包不变);
  Jackson 2 的依赖管理保留;`@MockBean` / `@SpyBean` 移除;`@SpringBootTest` 不再自动提供
  MockMvc;Spring AMQP 重试改由 Spring Framework 提供;classic starter 是官方的过渡手段,
  建议最终移除。

**Spring AI 2.x**

- 2.1 构建在 Boot 4.2 上,官方要求两者一起升。
- 2.1.1 的 OpenAI 模块没有 `OpenAiApi`,底层是官方 `openai-java` SDK,HTTP 用 OkHttp。
  `OpenAiChatModel.Builder` 只有 `openAiClient`、`openAiClientAsync`、`options`、
  `toolCallingManager`(自 2.0 弃用,将移除)、`observationRegistry`、`meterRegistry`、
  `httpClientBuilderCustomizer(s)`;没有 `retryTemplate`。
  base URL 原样使用,接口路径由 SDK 固定;模块内没有 `completionsPath` / `embeddingsPath`。
- **超时(2026-12-29 读源码核实,更正 D4 的最初写法)。** SDK 的 `Timeout` 有四项:
  `connect`(默认 1 分钟)、`read`、`write`(默认都等于 `request`)、`request`(整次请求,
  默认 10 分钟;`Duration.ZERO` 表示不限时)。Spring AI 给每次请求都套一份 `Timeout`:
  `OpenAiChatOptions.timeout` 非空就用它(只设 `request`,读、写跟着变),为空则沿用
  客户端上的那份(`ClientOptions.timeout`)。流式读取响应体计入 `request`。做不到的两处
  (2026-12-29 读 SDK 源码核实,更正本条原先「客户端级超时对实际请求无效」的写法):
  `ClientOptions.builder().timeout(Duration)` 只设「整次请求」一项(读、写跟着它变,连接
  仍是默认 1 分钟),表达不了「读空闲有上限、整次不限时」;`httpClientBuilderCustomizer`
  改的是底层 OkHttp 客户端自己的超时,而每次请求都会用 `ClientOptions` 上的那份盖掉它,
  所以靠 customizer 配不出「流式不限时」。
  所以要「流式不限时 + 读空闲超时」,只能自建客户端并把 `request` 设为 `Duration.ZERO`。
- **报错类型(读源码核实)。** HTTP 错误抛 SDK 自己的异常:`RateLimitException`(429)、
  `InternalServerException`(5xx)、`UnauthorizedException`(401)等,共同父类是
  `OpenAIServiceException`(有 `statusCode()`),文案形如 `429: <message>`(固定是
  「状态码: 上游 message」,没有 `http ` 前缀)。IO 错误都是 SDK 的异常,原因挂在 `cause` 上
  (2026-12-29 两次核对:独立评审指出第一版写错,再逐行读 SDK 与 Spring AI 源码更正):
  同步请求的连接失败、等响应头时读超时,被 Spring AI 的 `SpringAiOpenAiHttpClient.execute`
  包成 `OpenAIIoException("Request failed", 原因)`;流式请求包成
  `OpenAIIoException("Stream failed", 原因)`;读响应体途中出错,或状态码 200 但响应体不是
  JSON,抛 `OpenAIInvalidDataException("Error reading response", 原因)`。读超时与整次超时的
  根文案都是 `timeout`。项目现在靠文案里的 `http 429`、`Read timed out` 判断是否切换供应商,
  升级后要改成按类型识别并补文案。SDK 给的信息只有「Request failed」「Stream failed」两句,
  分不清是超时还是连不上,所以接入层转发这类错误时把原因拼进信息——取 cause 链上第一个带文案的 cause,不取最底层(2026-12-30 实测:OkHttp 上读超时的异常链有两种形状,最底层有时是掩盖了超时性质的 `SocketException(Socket closed)`;详见计划 Task 10 规则 2;实现见计划 Task 10)。
- **Jedis 8.0.2(Boot 4.2.1 托管)删掉了 `JedisPooled`。** 项目唯一用到它的
  `EmbeddingConfig` 要改用 `RedisClient.builder()...build()`;2.1.1 的
  `RedisVectorStore.builder(RedisClient, EmbeddingModel)` 第一个参数的类型随之从
  `JedisPooled` 变成 `RedisClient`;`MetadataField` 仍是 `RedisVectorStore` 的嵌套 record
  (静态工厂 `tag` / `numeric` / `text` 名字不变。勘误,设计批准后核对两版源码:此处曾写成
  「改为独立的 record」)。
- 禁用模型自动配置的属性仍是 `spring.ai.model.chat` / `spring.ai.model.embedding`。
- 2.0 起:`ChatModel` 不再内部执行工具;`ChatClient` 自动注册 `ToolCallingAdvisor`;
  「点名了没挂载的工具就去全局找」的兜底默认关闭;工具调用有上限(每工具 40 次、每轮
  共 150 次);配置属性的 `.options` 一段去掉(旧名暂留);默认温度取消;
  `BeanOutputConverter.postProcessSchema` 移除。勘误:2.0 升级说明里的「工具入参
  服务端校验默认开启」只针对 MCP server 端(`McpServer`),与 `ChatClient` 的工具
  调用无关,项目不托管 MCP server。
- 2.1 起:Message Parts;`ChatMemory` 与 `MessageChatMemoryAdvisor` 弃用(3.0 移除),
  运行时行为不变;OpenAI 聊天模块把 `reasoning_content` 作为 `ReasoningPart` 并在后续
  请求里回放。
- (2026-12-30 实测补记)2.1.1 的 `BeanOutputConverter.getFormat()` 给模型看的 schema 里,
  `int` 字段多了 `"format" : "int32"`;字段、类型、必填都没变。`convert()` 不是 schema
  校验器(多出的属性照样接受、缺必填字段得到 null),这一点与 1.1.2 一致。项目只把
  `getFormat()` 当提示文本注入四个引擎,没有把它作为接口参数发给模型的代码。
- `OpenAiChatOptions` 有 `replayReasoningContent` 选项及对应的 builder 方法。
- `ChatClient.tools(Object...)` 与 `CallAdvisor`、`StreamAdvisor` 及对应的 Chain 接口
  在 2.1.1 里仍然存在。
- 2.1.1 新增模型家族开关 `spring.ai.model.decision`,`OpenAiDecisionAutoConfiguration`
  默认开启。
- 工具循环的顺序(读 2.1.1 源码):`ChatClient` 自动注册的 `ToolCallingAdvisor` 顺序是
  `Ordered.HIGHEST_PRECEDENCE + 300`,每轮工具调用都会经过排在它内侧的 Advisor。
  项目的 `SemanticMemoryAdvisor` 顺序值是 5,落在内侧,升级后每轮工具调用都会重跑一次
  语义召回。应改成 `Advisor.DEFAULT_CHAT_MEMORY_PRECEDENCE_ORDER`
  (`HIGHEST_PRECEDENCE + 200`),让它每次请求只跑一次。
- 工具兜底解析的开关是 `spring.ai.tools.resolution.fallback.enabled`,默认 `false`(读 2.1.1 源码
  核实:`DefaultToolCallingManager.Builder.resolutionFallbackEnabled`,自 2.0.1)。按属性
  说明,关闭时本次请求挂载的工具就是可执行的全部;工具调用的报错默认转成工具结果回给
  模型(`spring.ai.tools.throw-exception-on-error` 默认 `false`)。勘误(设计批准后
  核对源码):属性名此前写成了 `spring.ai.tools.fallback.enabled`,少了 `resolution` 一段。
  另一条同时核实的事实:这个开关和 `spring.ai.tools.*` 下的其它配置只作用于 Spring 容器
  里的 `ToolCallingManager` bean;项目自建的 `ChatClient`(`ChatClient.builder(chatModel)`)
  不用那个 bean,自带一个默认管理器(解析器为空、兜底关闭、观测为 `NOOP`、每工具 40 次/
  每轮 150 次)。所以 D6 的「点名了没挂载的工具不执行」在这条路径上有两层保证;上限也
  不随 `spring.ai.tools.limits.*` 变化(要改只能在 `ChatClient.builder(...)` 的 5 参重载里
  传入自建的 `ToolCallingAdvisor.Builder`);本次升级沿用默认上限(R8)。
- `OpenAiChatModel.Builder.build()`:不传客户端时由 `OpenAiSetup` 代建。它把同一个时长
  同时交给底层 OkHttp 客户端和 `ClientOptions.builder().timeout(Duration)`,而后者只设
  「整次请求」一项(读、写跟着它变,连接仍是默认 1 分钟);`buildRequestOptions` 只把
  `OpenAiChatOptions.timeout`(非空时)带到每次请求上,不带 `maxRetries`。
- `spring-ai-retry` 在 2.1.1 的 `spring-ai-autoconfigure-retry` 里是 optional 依赖,
  不在传递依赖里;`spring.ai.retry.*` 这组配置键没有它时不生效。
- SDK 异常(`com.openai.errors`):`OpenAIException` 是共同父类,下分
  `OpenAIServiceException`(HTTP 错误,有 `statusCode()`;429 是 `RateLimitException`,
  5xx 是 `InternalServerException`)、`OpenAIIoException`(IO 错误)、
  `OpenAIInvalidDataException`(响应体不合法)、`OpenAIRetryableException`。
- 用量:2.1.1 把接口返回的用量转成 `DefaultUsage`,缓存命中的 token 数放在
  `getCacheReadInputTokens()` 上,原对象放在 `getNativeUsage()` 里。项目用量抽取器靠反射
  读公开取值方法,升级后能读到(读源码判断,由护栏测试 `cachedPromptTokensAreReported` 确认)。
  旧栈读不到(见下面「现状实测」),所以这是升级带来的一处行为变化:缓存命中的 token 数
  从「一直为空」变成「有数」。

**现状实测(2026-12-29,在旧栈 1.1.2 上测得;护栏测试 `ModelAccessGuardTest` 留在仓库里,其余是一次性探针、未保留。同日按护栏测试与复测更正过三处)**

- 供应商把流中途掐断(没发结束标记、没有 `finish_reason`):旧栈把流当作正常结束,
  已收到的半截内容被当成完整回答。
- 流式过程中停顿超过读超时:旧栈抛 `WebClientResponseException`(原因是
  `ReadTimeoutException`),但 `ModelTransportGuardService.isTransportFailure` 判为
  「不是传输故障」,与 `AiProviderRuntimeFactory` 里的注释所说相反。
- 供应商返回 200 但响应体不是 JSON:旧栈算传输故障。冷却到哪一级看谁在标记(见下面
  「冷却分两级」):经 `ModelCallExecutor` 调用且切换到下一个供应商成功时,只冷却出错的模型。
- 供应商返回 429:旧栈抛的是 `NonTransientAiException`,要靠响应体文案里出现
  `rate limit`、`too many requests` 等关键词才算传输故障;文案里没有这些词时不会切换供应商。
- 供应商返回 503:抛 `TransientAiException`,算传输故障并冷却。返回 401:不算,也不冷却。
- 超时设为 2 秒时,一串 10 帧、总时长约 5 秒的流能完整收到,不会被整体超时切断
  (实测 5034 毫秒)。
- 端口没人监听(连接被拒绝):立即报错,不等到读超时(同步调用抛 `ResourceAccessException`、
  流式抛 `WebClientRequestException`,根因都是 `ConnectException`;复测预热后 2–8 毫秒),
  算传输故障。此前探针记的「等到读超时才报错,约 2006 毫秒;冷却该模型但不冷却整个
  供应商」未能复现,已作废。
- 冷却分两级(复测,依据 `ModelTransportGuardService` 与 `ModelCallExecutor`):出错的模型
  (`markModelFailure`)和整个供应商(`markProviderFailure`)。`ModelCallExecutor` 遇到失败
  只标记模型,切换到下一个供应商成功就结束;所有候选都失败后才标记供应商。把失败直接
  交给 `markFailure` 时,读超时类(根因文案含 `read timed out`、`SocketTimeoutException`
  或连接提前关闭)按连续次数达到阈值(默认 2)才冷却,其余传输故障立即冷却整个供应商
  (连接被拒绝属于后者)。
- 用量里的缓存命中 token 数:旧栈读不到。`TokenCacheUsageExtractor` 只认 `getX`/`isX`
  风格的取值方法,而 `OpenAiApi.Usage` 是 record(访问器是 `cachedTokens()` 这类),
  真实链路上 `hitTokens` 恒为 null(响应里其实带着 `cached_tokens`)。这是升级前就有的
  产品缺陷,不在本次升级范围内修;升级后能否读到由护栏测试确认。
- 向量召回的服务端过滤(2026-12-30 由护栏测试 `VectorRecallIsolationIT` 测得,补充 D8):
  旧栈 1.1.2 的 `RedisFilterExpressionConverter` 把 TAG 过滤值原样拼进查询,不做 RediSearch
  层的转义。项目实际的键——飞书会话键带「:」、用户 ID 常带「-」——带过滤条件的检索每次都抛
  `JedisDataException: Syntax error`,被 `VectorMemoryService` 吞掉后退回「不带过滤条件的
  检索 + 在内存里按元数据过滤」,不计数、不打日志。隔离靠第二道关卡(取回后的逐条比对)
  守住了,结果不串;代价是每次召回多付一次失败的检索和一次不带过滤的 KNN,而且候选条数
  先被封顶(`topK`×2,最多 40 条)再筛,按代码推断(未实测)库里记录多时会漏掉本会话的记录。
  键里只有单引号、不含「:」「-」时旧栈的过滤检索能成功。这是升级前就有的产品缺陷,本次
  升级不修。
  升级后的预期(2026-12-30 核实:读 2.1.1 的字节码,并在一次性的 `redis/redis-stack-server:latest`
  容器里实测,Redis 7.4.7;2.1.1 当时仍是 Maven 上的最新正式版):2.1.1 的
  `RedisFilterExpressionConverter.escapeTagValue` 给 `$ ' ( ) * - [ \ ] { | }` 这 12 个字符
  加 `\`,不含「:」;而 RediSearch 的标签子句 `@字段:{…}` 里,裸词中的「:」必须转义。所以:
  - 按 `userId` 过滤(`user-o'neil`):新栈发出 `@userId:{user\-o\'neil}`,通过。升级修好了这一半。
  - 按 `sessionKey` 过滤(`feishu:ou_o'neil`):新栈发出 `@sessionKey:{feishu:ou_o\'neil}`,
    与旧栈逐字相同,Redis 仍报 `Syntax error at offset 20 near feishu`,仍退回。飞书会话键
    都带「:」,这一半升级修不好。
  在过滤值里预先把「:」写成 `\:` 行不通:`escapeTagValue` 会把反斜杠翻倍(实测仍报错);
  `RedisVectorStore` 里的转换器是私有字段,没有替换入口。可行的修法(未实施,不在本次
  升级范围,要不要修由用户定;实测可用):RediSearch 的标签子句接受整串加引号的写法,
  `@sessionKey:{"feishu:ou_o'neil"}` 语法通过、精确匹配、不会误匹配前缀相同的值,引号里
  不需要转义「:」。落到项目里是改 `VectorMemoryService.escapeFilter`,给值包一层双引号
  (并转义值里的 `\`、`"`、`'`);按两版字节码推断新旧两栈都适用,落地时由护栏测试确认。
  修好之前,护栏测试如实记录现状(计划 Task 18 Step 1)。
- base URL 拼接出的实际请求路径:末尾没有版本段时补 `/v1`;以 `/v3` 这类版本段结尾时
  原样拼接;末尾带 `/` 且以 `/v1` 结尾时会拼出 `/v1/v1/`(接入层在拼接前先去掉末尾的
  `/`,所以配置成这样也不会触发)。
- 模型调用层的三个数值:库层重试 1 次(即不重试)、同模型重试默认 0 次、供应商故障切换
  默认最多 2 次。

**框架现状**

- Spring AI Alibaba 2.1.0.1(2026-11-29)构建在 Spring AI 2.1.0 + Boot 4.2.0 上,
  `java.version` 17。它自带的跨会话记忆约一千行:命名空间键值存储加模型可调用的查询
  工具,以及带版本的偏好存储;记忆的写入由应用负责。
- AgentScope Java 2.0.5(2026-11-14)是维护版;可续跑执行等新能力在 2.1.0-beta2;
  其根 POM 不依赖 Spring AI,`java.version` 17。

**Maven Central**

- `mybatis-plus-spring-boot4-starter` 3.5.19(发布于 2026-11-30,依赖
  `spring-boot-starter-jdbc` 与 `spring-boot-autoconfigure`);`spring-retry` 2.0.13;
  `redisson` 4.9.0;`xxl-job-core` 3.5.0;`oapi-sdk` 2.11.0。

## 附录 B:项目牵动面盘点(主代码文件数 / 测试文件数)

- `ObjectMapper`:35 / 37;`TypeReference`:11 / 6;`JsonNode`:4 / 4;
  `JsonProcessingException`:5 / 0;`JsonProperty`:1 / 0;`JavaTimeModule`:1 / 2。
  手写 `new ObjectMapper(...)`:主代码 20 处(分布在 16 个文件,2026-12-29 全文检索复核);注入 `ObjectMapper` 的文件:主代码 22。
  没有自定义 Redis 序列化器,没有 MyBatis 的 JSON 类型处理器。
- 直接引用 `org.springframework.boot.autoconfigure.*`:主代码 17 个文件
  (`ConditionalOnProperty` 14、`ConditionalOnBean` 5、`ConditionalOnMissingBean` 4、
  `SpringBootApplication` 1、`RedisProperties` 1);其中只有 `RedisProperties` 那个文件
  需要改包名。测试 1 个文件(`EnableAutoConfiguration`,不用改)。
- `ChatMemory` / `MessageChatMemoryAdvisor`:`ChatMemoryConfig`、
  `ConversationAdvisorSupport`、`CoreCapabilityStatusLogger` 里的一处注释;
  `ChatContextFactory` 里有一处注释提到 `MessageEventChatMemory`。
- `ToolCallingManager`:`AiProviderRuntimeFactory`、`AiProviderRuntime`、`AiProviderService`
  (2.1.1 的构建器已弃用这个参数,三处依赖直接去掉)。
- `RetryTemplate`:同上 3 个文件。
- `JedisPooled`:只有 `EmbeddingConfig`(Jedis 8 已删除该类)。
- `OpenAiApi`:`AiProviderRuntimeFactory`、`AiProviderRuntime`、`EmbeddingConfig`;
  另有记录接口路径的 `AiProviderPaths` 与 `AiProviderService` 里的 `RequestPaths`。
- `@SpringBootTest`:13 个测试类;`MockMvc`:3 个;`@AutoConfigureMockMvc`:2 个。
- `@MockBean` / `@SpyBean`:0。
- 持久化 JSON 的落点:`ToolRuntimeAspect`、`AgentRunTraceService`、
  `ToolExecutionResultSerializer`、`MessageEventToolAuditService`、
  `ToolInvocationSnapshotService`、`ToolInvocationProposalEntity`、
  `AgentActionProposalService`、`MySqlRunLifecycleStore`、`RedisShortTermMemoryStore`、
  `AsyncChatResultStore`、`RuntimeEvaluationHistoryService` 等。
- 配置:RabbitMQ 监听器配了 `acknowledge-mode: auto` 与重试。

## 附录 C:未核实事项(实现时确认)

- `mybatis-plus-spring-boot4-starter` 与 Boot 4.2.1 的实际搭配(搭不上时按 D13)。
- 在 2C2G 服务器上用新版本依赖现场构建能否成功(内存与耗时)。
- Redisson、XXL-JOB、飞书 SDK 在 Boot 4 下是否必须升级(三者对 Boot 都没有硬依赖,
  结论是先不升;运行时是否有问题要等升级后验证)。
- 模块化 starter 的传递依赖是否覆盖当前用到的全部自动配置(各 starter 的直接依赖已对照
  4.2.1 在 Maven Central 上的 POM;是否覆盖全部自动配置要等升级后启动上下文验证)。
- Jackson 3 相对 Jackson 2 的默认值差异(已核实主要项:未知属性、null 转原始类型、
  值后的多余内容、日期与时长、枚举、键序;对项目的适用范围见 R4 与 D3)。
- `StubModelServer` 对新底层客户端是否兼容(读 SDK 4.101.0 源码:模型类用 Jackson 2
  反序列化,字段缺省为「缺失」、取值方法返回 `Optional`,缺字段不在反序列化时报错;
  `StubModelServer` 的应答带全了 `id`、`object`、`created`、`model`、`choices`、`usage`,
  预期兼容;未做运行验证)。
- 真实供应商对「关闭思考回放」的实际行为(阶段 A 统一关闭回放,此项只影响 A7 冒烟的预期)。
- Flyway 12 相对 11 的破坏性变更(官方列出的条目不涉及 MySQL、`classpath:db/migration`、
  baseline、默认表名;旧版本读新版本写过的历史表会怎样仍未查到,要靠 A5 的副本验证)。
- Redis 向量库新旧键与索引格式是否兼容(对比两版源码已确认一致,预期不需重建;运行
  验证靠真实 Redis 上的集成测试)。
- 线上各开关的实际取值(§7 Q2)。
