# Run 取消与转向(cancel + steering)设计

- 日期: 2026-11-09
- 状态: approved
- 来源: 上下文管理对照分析的第二优先项——主流 harness 收敛的 steering/取消能力,
  SpringClaw 的挂起机制(WAITING_CONFIRMATION)已建好一半,本设计补上另一半
- 前置: 原生消息账本(spec 2026-11-09-native-message-ledger,PR #63)——steering 消息
  以 user 消息入账,直接骑账本的 append-only 纪律

## 1. 问题

1. **无取消**: RunStatus 九态无 CANCELLED;唯一"停止"是流式 Disposable 断连。
   用户无法中止跑偏的 run,WAITING_CONFIRMATION 的挂起只能批准/拒绝,不能放弃。
   前端 taskProcess.ts 已建模 `cancelled` phase——后端事实源缺席。
2. **无转向**: run 进行中用户无法追加指令纠偏;信息只能等 run 结束后下一轮才可见。
   账本改革后,转向消息天然是"步边界追加的 user 消息"。

## 2. 目标与设计决策

| 决策点 | 选择 |
|---|---|
| 取消语义 | 合作式取消:控制信号注册表 + 固定检查点;不做线程强杀 |
| 状态机 | CANCELLED 终态;RUNNING/WAITING_CONFIRMATION/VERIFYING → CANCELLED。尚未起跑的 run(CREATED/CONTEXT_READY/DECIDED)受理时不迁移,由引擎分发前的检查点统一迁移 |
| 取消原因 | 受理端点把原因写进 canonical(Failure("CANCELLED", reason));之后的幂等重入不覆盖 |
| 终态投影守卫 | resultReturned/failed 先查当前状态,已终态则跳过投影;投影期间被并发迁入终态时重查后跳过,不算执行失败 |
| turn 收口 | 取消迁移生效即发 `turn.completed(outcome=CANCELLED)`;其后的 resultReturned/failed 不再重复收口——流被 dispose 断开的取消同样有完整的 turn。cancelled / resultReturned / failed 三条收口路径在同一把 run 级锁内整段执行,取消与完成/失败并发时 turn 只收口一次 |
| 信号注册表 | RunControlHub:进程内 ConcurrentHashMap(单实例边界,与 InMemory lifecycle store 同边界);取消标记 + steering 队列 + 单发流式 Disposable 钩子 |
| steering 语义 | 仅原生账本路径。kernel 循环入口开放受理,步边界 drain → 账本 appendUser(逐条)+ `steering.applied`;循环收口与受理互斥,已受理却没赶上步边界的消息发 `steering.dropped` |
| 长调用中断 | v1 不中断在途模型调用(下一个检查点生效);单发流式引擎经 Disposable 即时断流 |
| 取消后 | 不再发起新的模型调用;已完成部分以取消结果照常 persist |
| API | `POST /api/chat/runs/{runId}/cancel`(body 可带 reason)+ `POST /api/chat/runs/{runId}/steer`(body.message);run.userId 归属校验(ADMIN 放行);错误走 BusinessException(HTTP 200 + 业务码) |

## 3. 设计

### 3.1 RunControlHub(`runtime/control/`)

```
RunControlHub {
    boolean cancel(runId, reason)                 // 幂等;置位后断开已登记的在途流
    boolean isCancelled(runId) / String cancelReason(runId)
    void openSteering(runId)                      // kernel 循环入口(仅原生账本路径)
    boolean acceptsSteering(runId)
    boolean steer(runId, message)                 // 入队;队列上限 8 条(先进先出)
    List<String> drainSteering(runId)             // kernel 步前取走全部
    List<String> closeSteering(runId)             // 循环收口:关闭受理并交还未消费的消息
    void registerStream(runId, streamRef, onCancelled)
    void clear(runId) / int activeCount()
}
```

不变量:

- **受理即会被消费**:steer 与 closeSteering 在同一条目的监视器内完成。入队成功 ⇒ 该消息
  要么被某个步边界 drain,要么由 closeSteering 交还并留痕为 `steering.dropped`
  (原因 `loop_exited` 或 `run_cancelled`)。不会返回一个永远不会被消费的 `queued=true`。
- **一次登记至多断流一次**:「取走登记 + 判活 + dispose」在监视器内完成;收尾回调在
  监视器外执行,不持锁做 I/O。
- **条目生命周期**:`persist`(终态或挂起)开头、流式取消回调、挂起态取消迁移成功后、
  SSE `onCompletion` 回收。没有「Map 上限兜底」——条目只在这些确定的收尾点回收。
- **受理的取消不会被回收丢掉**:打标记与 SSE 结束时的兜底回收在同一把键锁内互斥,
  回收只带走没有已受理取消的条目。

### 3.2 状态机与事件

- RunStatus: + CANCELLED(terminal);allowedTargets: RUNNING/WAITING_CONFIRMATION/
  VERIFYING → 含 CANCELLED。
- RunEventType: + RUN_CANCELLED("run.cancelled")、STEERING_APPLIED("steering.applied")、
  STEERING_DROPPED("steering.dropped",payload 含 messages 与 reason)。
- RunCoordinator.cancelled(runId, reason, at): terminal 路径,
  Failure("CANCELLED", reason 或"用户取消", false);run 已终态时 require() 抛
  IllegalStateException。
- RunLifecycleObserver.cancelled(runId, reason, at):迁移成功即 turnCompleted(CANCELLED)
  并返回 true;迁移未生效(已终态)返回 false。
- RunLifecycleObserver.currentStatus(runId):状态查询(缺席或查询失败返回 null)——终态守卫用。
- 终态互斥:cancelled / resultReturned / failed 都是「读状态 → 收口 turn → 提交终态」,三条路径在
  按 runId 分条(64 条)的锁内整段执行。取消(控制端点线程)与完成/失败(引擎线程)并发时先进入者
  决定终态与唯一的 turn 收口,后到者读到终态即让路——不会以 CANCELLED、COMPLETE 两种顺序各收口
  一次,失败投影也不会撞上已取消的 run 而抛异常。事件顺序不变。

### 3.3 kernel 步前检查与 steering(AgentLoopKernel)

每步开始前(账本压缩之前):

1. `isCancelled` → 返回 `LoopOutcome(cancelled=true, endReason="CANCELLED")`,不开新的 step。
2. drain steering → 逐条 `ledger.appendUser("[用户补充] " + message)` + `steering.applied`。

循环入口(native 账本路径)调用 `openSteering`;`finally` 中调用 `closeSteering`,
未被消费的消息发 `steering.dropped`。kernel 直接注入 RunControlHub;
独立构造(测试/无控制信号)传 null,此时取消检查与 steering 均不生效。

### 3.4 取消检查点

取消是合作式的,在以下固定位置被观察:

| 检查点 | 位置 | 进入取消结果的 stage |
|---|---|---|
| 执行前 | `ChatServiceImpl.executeSelected` / `executeStream` 在引擎分发之前 | 「执行前」;原因取 Hub 记下的受理原因 |
| 步边界 | kernel 每步开始前;MultiAgent 在分解后、join 后 | 「步边界」 |
| 回答整理前 | 引擎返回后、为整理最终回答再起模型调用之前(`cancelBeforeReflecting`) | 「回答整理前」 |
| 流式在途 | 单发流式引擎:dispose 断流 → 收尾回调 | — |
| 异步 pickup | `ChatMessageConsumer` 取到消息时 run 已是 CANCELLED(重投或前次投递期间被取消) | 不执行,直接投影取消结果 |

约定:

- 「执行前」检查点对所有引擎统一生效,不依赖引擎自查——未起跑的 run 在此迁移,
  受理时记下的原因一并落进终态。
- 「回答整理前」只在还需要一次模型调用时生效:引擎已产出回答(reflect 非空)或模型
  本就未启用时不改写结果。
- 在途模型调用不被打断。kernel 引擎在下一个步边界生效;只发一次模型调用的引擎跑完
  当前执行,在「回答整理前」被截断。

### 3.5 引擎终态映射(RunCancelledSupport)

kernel 引擎(Autonomous/Opar/ReAct/Reflexion/PlanExecute)在 runLoop 返回
`outcome.cancelled()` 时、MultiAgent 在两处检查点命中时,统一调用
`RunCancelledSupport.cancelledResult(ctx, stage, 已完成步骤摘要)`:

- 结果:`plan = "RUN_CANCELLED: 用户取消(stage)。"`,`modelEnabled=false`,
  回答为"任务已取消。以下是取消前已完成的部分:…"(没有已执行步骤时如实说明)。
- 已完成步骤摘要按引擎取各自的进度:ReAct / Opar 为行动轨迹,Autonomous 为步骤概要,PlanExecute
  为已执行的计划步数,MultiAgent 为已分解 / 已执行的子任务数,Reflexion 为已完成的尝试次数 +
  最近一次回答 + 累积反思。
- 同一次调用内幂等地再次断言取消(`observer.cancelled`):控制端点已迁移时静默返回 false。
- 之后的 persist / 会话锁 / SSE 收尾走各引擎原有代码。

收尾 trace(`sendCompletionTraces`):已取消时只发「已取消 / control / **skipped**」,
不发引擎 success 与「完成」。status 复用 `skipped`——前端只把 success/failed/skipped
识别为终态,新值会让 trace 一直转圈。

### 3.6 API 与错误码

| 端点 | 请求 | 成功响应 | 拒绝(业务码) |
|---|---|---|---|
| `POST /api/chat/runs/{runId}/cancel` | `{reason?}` | `{runId, status, cancelled}` | 未登录 40111(鉴权拦截器);run 缺席 40074;归属不符 40073(ADMIN 放行) |
| `POST /api/chat/runs/{runId}/steer` | `{message}` | `{runId, queued}` | 40111/40074/40073 同上;状态或受理不满足 40075 |

BusinessException 经 GlobalExceptionHandler 返回 HTTP 200 + 业务码(不是 403/404)。

cancel 语义(`RunControlService.cancel`):

1. run 已终态 → 幂等返回当前状态(`cancelled` 仅在状态为 CANCELLED 时为 true)。
2. WAITING_CONFIRMATION → 作废待确认的授权单(见 3.8)。
3. `hub.cancel` → 置位(原因留在 Hub,供「执行前」检查点使用)。
4. 已起跑(RUNNING/WAITING_CONFIRMATION/VERIFYING)→ 立即迁移 CANCELLED;
   挂起态迁移成功后由控制侧清理 Hub 条目(没有引擎收尾 persist)。
5. 未起跑 → 不迁移,返回 `cancelled=true`、`status` 仍为原状态;引擎分发前迁移。

steer 语义(`RunControlService.steer`):仅 RUNNING 且 `hub.steer` 入队成功才返回
`queued=true`。空白或超过 4000 字符、非 RUNNING、该 run 没有循环在消费
(非原生账本路径或引擎不是多步循环)一律 40075。控制端点不等待引擎线程。

### 3.7 流式断流与回收(ChatServiceImpl)

- Streamable 引擎:`registerStreamControl` 在调用 `stream()` **之前**把
  `disposableRef` 登记到 Hub;取消时 dispose 断流,随后发 status「任务已取消」、
  trace「已取消 / skipped」、释放会话锁、complete emitter。
- **补投递**:取消若落在「分发前检查之后、流订阅之前」的窗口,登记时引用还是空的,
  断流与收尾都不会发生——`stream()` 返回后(streamReflectAnswer 在 `disposableRef.set`
  之后)按取消标记重新登记一次。
- **兜底回收**:`emitter.onCompletion` 调 `reclaimIfNotCancelled`,覆盖 SSE 超时/客户端断开等
  不经过 persist 的收尾路径。带已受理取消的条目不回收:客户端断开时引擎线程仍在执行,
  回收会让它下一个检查点看不到取消而继续跑完,生命周期却已是 CANCELLED。
- kernel 引擎的 `stream()` 同步跑完才返回(不产生在途流),登记无副作用。

### 3.8 挂起态取消

WAITING_CONFIRMATION 的 run 被取消时,作废 `pendingProposalId` 指向的授权单:

- 工具授权单(落库):`ToolInvocationProposalService.cancelPending`,PENDING → CANCELLED
  (CAS version),不发 ToolProposalRejectedEvent——终态由 run.cancelled 投影,而非"用户拒绝"。
- 内存型确认单:`AgentActionProposalService.cancelPendingForRun`,同样 PENDING → CANCELLED
  并留 `confirmation.cancelled` trace。
- 并发兜底:确认与取消同时发生、授权单已进入 EXECUTING 时,`DefaultToolGateway.resume`
  在执行前以 canonical 状态判断,run 已 CANCELLED 则不执行工具并把授权单标 FAILED。

### 3.9 异步链路

`AsyncChatResultStore.markCompleted` / `markFailed` 在 run 为 CANCELLED 时输出
`status: "CANCELLED"` 载荷(不再因 `requireCanonical` 被拒),`errorMessage` 为
canonical 里的取消原因(缺省"任务已取消");`markCompleted` 保留取消前已完成的部分回答。

## 4. 边界(登记)

1. 在途模型调用不被打断——取消在下一个检查点生效,最长延迟一次模型调用。
2. MultiAgent worker 并行段(CompletableFuture 并行)不中断在途 worker——检查点在
   分解后、join 后。
3. steering 仅原生账本路径——legacy 文本 prompt 无法无创吸收,端点直接拒绝(40075)。
4. RunControlHub 进程内——多实例部署需 Redis 化(与 lifecycle.store 同演进)。
5. 取消落在最后一个步边界之后(引擎已在收尾):回答照常保留,SSE 照常结束,
   canonical 为 CANCELLED。
6. SSE 超时(30 分钟)与客户端断开本身不取消 run(既有行为);断开前已受理的取消不受影响,
   引擎在下一个检查点观察到。onCompletion 只回收没有已受理取消的条目;此时已排队、
   尚未被步边界消费的 steering 消息会丢失,且不留 `steering.dropped`。
7. 对「没有引擎在跑的陈旧 RUNNING run」(如重启后遗留)取消,会在 Hub 留下一个小条目
   直到进程重启。
8. 取消结果的落库分两种情况。引擎**返回**了取消结果时(kernel 引擎的步边界取消、「执行前」与
   「回答整理前」检查点、异步链路),取消结果连同已完成部分照常 persist 并进入会话历史。
   **单发流式引擎(Basic / ModelLed)与回答整理流在途取消**时只断流并发收尾事件,已经流到
   客户端的片段不落库、不产生 `assistant.answer`——会话历史里这一轮只有用户消息;对比之下,
   模型侧中途出错时同样的片段会带「生成中断」提示保留。要不要像出错时一样保留用户取消前的
   片段,是产品取舍,尚未决定。
9. 前端本批次未接线:没有 cancel/steer 入口,CANCELLED 的展示沿用既有状态渲染;
   trace 的取消终态以 `skipped` 呈现,不会出现一直转圈的步骤。
10. 中途控制需要先拿到 runId:`/stream` 的 meta 事件与 `/async` 的受理响应会带上;
    同步 `/send` 的调用方要到响应返回才知道 runId,只能事后取消(幂等返回当前状态)。

## 5. 测试

| 测试类 | 覆盖 |
|---|---|
| RunControlHubTest(13) | 幂等取消、同一次登记至多断流一次、登记与订阅的先后竞态(三组)、回调异常不破坏取消、steer 上限/先进先出、仅消费中的循环受理、steer 与循环收口竞态(200 轮双线程)、SSE 结束回收保留已受理取消、取消与回收竞态(500 轮双线程) |
| RunCancellationContractTest(19) | 状态机:三个执行态可取消、CANCELLED 不可再迁、终态要求 failure + finishedAt;控制服务(真实协调器 + 内存库):执行中/挂起/未起跑/终态取消、原因保留、挂起态作废两类确认单、turn 只收口一次、作废失败不阻断取消、归属校验与业务码、steer 拒绝条件、steering 事件携带原文 |
| AgentLoopKernelCancelSteeringTest(7) | 步前取消短路、steering 步边界入账、legacy 路径不开放受理、没赶上步边界的 `steering.dropped`、取消后排队消息不应用、循环异常仍收口 |
| ChatServiceImplRunCancellationTest(10) | 执行链路:分发前取消(保留受理原因)、回答整理前截断、已产出回答不被改写、取消后引擎失败仍为 CANCELLED、取消与完成投影竞态(经变异验证)、流式分发前取消、步边界取消、在途流断流、订阅窗口补投递、取消受理后客户端断开仍被观察 |
| AutonomousLoopEngineStepBoundaryTest(+2) | 引擎把 `LoopOutcome.cancelled()` 映射成取消结果:execute 与 stream(无成功收尾 trace) |
| RunLifecycleObserverIntegrationTest(+3) | 取消与完成/失败并发只收口一次:取消落在状态读取之后、turn 收口之后、失败路径的状态读取之后 |
| ReflexionEngineTest(+2) | 步边界取消带出已完成的尝试(次数、最近一次回答、累积反思);首次尝试前取消仍为占位语 |
| ChatControllerRunControlTest(5) | 端点:登录态、透传原因/身份/ADMIN、归属与状态错误保留业务码 |
| 既有测试类(+6) | 内存型确认单被取消作废后不能再建任务;异步结果:完成/失败两条路径都投影 CANCELLED;排队期间取消的消息不执行;persist 在终态与挂起时清理 Hub;gateway 执行前守卫 |

## 6. 提交结构

分支 `feat/run-cancellation`,堆叠于 feat/native-context-ledger 之上:
spec → 实现(主代码 + 测试)→ 验证记录 → 评审修复(客户端断开不丢已受理的取消 →
终态互斥 → Reflexion 取消进度)→ 验证记录。

## 附录 A: 实施结果

### 落地清单

| 件 | 内容 |
|---|---|
| 状态机 | RunStatus.CANCELLED(终态;RUNNING/WAITING_CONFIRMATION/VERIFYING→CANCELLED);事件 run.cancelled / steering.applied / steering.dropped |
| RunCoordinator / Observer | cancelled + statusOf + steeringApplied / steeringDropped;cancelled 迁移成功即收口 turn;cancelled / resultReturned / failed 在同一把 run 级锁内收口 |
| RunControlHub | 进程内信号注册表:幂等取消、steer 队列(上限 8)、受理与收口互斥、流式断流钩子(至多一次)、SSE 结束时保留已受理取消的兜底回收 |
| kernel | 步前取消短路(LoopOutcome.cancelled)+ steering drain;循环入口开放受理、finally 收口 |
| 引擎映射 | RunCancelledSupport;Autonomous/Opar/ReAct/Reflexion/PlanExecute 接 outcome.cancelled();MultiAgent 分解后/join 后两处检查点;各引擎带出已完成的进度(见 3.5) |
| ChatServiceImpl | 「执行前」「回答整理前」检查点;流式登记、补投递、onCompletion 兜底回收(不丢已受理的取消) |
| API | cancel / steer 端点 + RunControlService(归属校验、迁移时机、挂起态作废授权单) |
| 投影守卫 | resultReturned / failed 终态守卫 + 投影期间竞态重查 |
| 授权单 | cancelPending(工具授权单)+ cancelPendingForRun(内存型确认单)+ gateway 执行前守卫 |
| 异步 | CANCELLED 载荷;重投的已取消消息不重复执行 |

### 验证

- 单元/集成回归(隔离的 MySQL 3307 / Redis 6380 / RabbitMQ 5673):`mvn -o clean test`(代码
  最终提交 2b8f7bea)1278 个用例,0 失败 0 错误;其中新增 67 个(5 个新测试类 54 个 + 既有
  测试类 13 个)。
  含 `@SpringBootTest` 的用例在此环境全部通过——多构造器 bean 的注入构造器均已标注
  `@Autowired`(变基带入 feat/native-context-ledger@23f27c66)。
- 评审修复(2026-12-25,对照当前代码逐条核实后处理):
  - turn 重复收口:取消与完成/失败各自「读状态 → 收口 turn → 提交终态」且互不排斥。修复前
    三个并发用例分别得到两次收口(`CANCELLED`、`COMPLETE` 两种顺序)与逃逸的
    `IllegalStateException: terminal run state is immutable: CANCELLED`;加 run 级终态互斥后
    只收口一次(3.2)。
  - Reflexion 步边界取消:原先传空进度摘要,结果写「（尚无已执行步骤）」;现在带出已完成的
    尝试次数、最近一次回答与累积反思。
  - 未处理、登记为边界 8:单发流式在途取消不保留已流出的片段(产品取舍)。
- 修复后复跑端到端(真实应用 + 假模型桩,代码提交 2b8f7bea):49 项全过;取消受理后断开
  (正常断开、强制中断)均无后续模型调用,`turn.completed` 各只有一条;只断开不取消的 run
  照常 COMPLETED。
- 端到端(真实应用 + 假模型桩 + MySQL lifecycle store,49 项检查全过):
  - steer:ReAct 第 1 步在途时两条 steer 均受理,下一步模型请求含两条 `[用户补充] …`(先进先出),
    `STEERING_APPLIED` 落库一次,run 正常 COMPLETED;空白/超长/完成后转向均 40075。
  - cancel:第 1 步在途时取消,端点 0.07 s 返回 `{status: CANCELLED, cancelled: true}`;
    流以「已取消 / skipped」结束并给出已完成部分,此后无模型调用;库中状态 CANCELLED、
    原因保留,`RUN_CANCELLED` 与 `turn.completed(CANCELLED)` 各一条,重复取消不新增事件。
  - 客户端断开(2026-12-25 更正):取消受理后立即断开 SSE(正常断开与强制中断各两轮)。
    修复前引擎仍发出第 2 步模型请求并写入最终回答,状态却是 CANCELLED——onCompletion
    无条件回收了 Hub 条目;修复后无模型调用,事件序列与保持连接时一致。只断开不取消的
    run 照常跑完(既有行为,未改)。
  - 在途流式:取消后流立即关闭(自然结束需约 20 s),模型侧观察到客户端断开。
  - 异步:排队期间取消(状态 CREATED)→ 载荷 CANCELLED 且带原因;单次模型调用期间取消 →
    载荷 CANCELLED 并保留已产出的回答。
  - 归属与鉴权:未登录 40111、run 缺席 40074、非归属 40073、ADMIN 可取消他人 run;
    不受控的流照常 COMPLETED(回归)。
