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
| 取消语义 | 合作式取消:控制信号注册表 + kernel 步前检查;不做线程强杀 |
| 状态机 | CANCELLED 终态;RUNNING/WAITING_CONFIRMATION/VERIFYING → CANCELLED;事件 `run.cancelled`(payload 含 reason) |
| 终态投影守卫 | resultReturned 先查当前状态,已终态(含 CANCELLED)则跳过 completed/degraded 投影——取消与正常完成的竞态由状态机不变量吸收 |
| 信号注册表 | RunControlHub:进程内 ConcurrentHashMap(单实例边界,与 InMemory lifecycle store 同边界);cancel 标记 + steering 队列 + 流式 Disposable 钩子 |
| steering 语义 | 步边界 drain → 账本 appendUser(逐条)+ `steering.applied` observation;legacy 文本路径不生效(登记边界) |
| 长调用中断 | v1 不中断在途模型调用(步边界生效);单发流式引擎用 Disposable 钩子即时断流 |
| API | `POST /api/chat/runs/{runId}/cancel`(body 可带 reason)+ `POST /api/chat/runs/{runId}/steer`(body.message);requireUserContext + run.userId 归属校验(ADMIN 放行) |
| 持久化 | 取消时的部分回答照常 persist(assistantAnswer observation 终态后可追加,已验证);RunState 以 CANCELLED 终态 + run.cancelled 事件承载语义 |

## 3. 设计

### 3.1 RunControlHub(`runtime/control/`)

```
RunControlHub {
    cancel(runId, reason)          // 幂等;标记 + 触发已注册的 dispose 钩子
    boolean isCancelled(runId)
    steer(runId, message)          // 排队(上限 8 条,防刷)
    List<String> drainSteering(runId)
    registerStream(runId, Disposable) / clear(runId)   // 流结束/终态清理
}
```

### 3.2 状态机与事件

- RunStatus: + CANCELLED(terminal);allowedTargets: RUNNING/WAITING_CONFIRMATION/
  VERIFYING → 含 CANCELLED。
- RunEventType: + RUN_CANCELLED("run.cancelled")、STEERING_APPLIED("steering.applied")。
- RunCoordinator.cancelled(runId, reason, at): terminal 路径,Failure("CANCELLED", reason,
  false);桥接 DefaultRunLifecycleBridge/RunLifecycleObserver 增 delegate。
- RunCoordinator.statusOf(runId): 状态查询(null 缺席)——resultReturned 守卫用。

### 3.3 kernel 步前检查(AgentLoopKernel)

每步(压缩检查之前):
1. `isCancelled` → 当前 step scope 标记 outcome "cancelled",返回
   `LoopOutcome(cancelled=true, endReason="CANCELLED")`。
2. drain steering → 逐条 `ledger.appendUser("[用户补充] " + msg)`(native 路径)+
   steering.applied observation。

LoopOutcome 增 `cancelled` 布尔(仅 kernel 构造,3 处)。

### 3.4 引擎终态映射

kernel 引擎(Autonomous/Opar/ReAct/Reflexion/PlanExecute)runLoop 后:
`if (outcome.cancelled())` → 统一走 `RunCancelledSupport.cancelledResult(ctx, steps 摘要)`
(答案文案:"任务已取消…已完成部分如下"),后续 persist/SSE 走引擎原有收尾
(persist 正常发生;状态机已被 cancel 置 CANCELLED,投影守卫兜底)。
MultiAgent(非 kernel):worker 循环间 isCancelled 检查,同映射。

### 3.5 API 与 SSE

- Controller: cancel → hub.cancel + observer.cancelled(runId, reason)(状态机迁移;
  run 已终态时幂等返回当前状态);steer → hub.steer。
- 归属校验: run.userId == context.username() 或 hasAnyRole("ADMIN"),否则 403。
- SSE: 引擎观察到取消后发 "已取消" trace + status,emitter 正常 complete;
  控制端点立即返回(不等待引擎线程)。

### 3.6 ChatServiceImpl 流式注册

stream() 获得引擎 Disposable 后 `hub.registerStream(runId, disposable)`;
终态清理挂 persist/reportResult 后 clear(防泄漏,Map 上限兜底)。

## 4. 边界(登记)

- 在途模型调用不被中断(下一步边界生效;最长一个模型调用的延迟)。
- steering 仅 native 账本路径生效(legacy 文本 prompt 无法无创吸收)。
- RunControlHub 进程内——多实例部署需 Redis 化(与 lifecycle.store 同演进)。
- WAITING_CONFIRMATION 取消时 PENDING proposal 不主动作废(既有 ToolProposalCleanupTask
  会兜底清理 stuck 提案)。

## 5. 测试计划

- RunControlHubTest: 幂等取消/steer 上限/drain/钩子触发。
- 状态机: CANCELLED 迁移合法性 + 终态不可再迁。
- kernel: 步前取消短路 + steering 入账(native)+ legacy no-op。
- resultReturned 守卫: 终态后跳过投影。
- Controller: cancel/steer 鉴权(归属不符 403、ADMIN 放行)。

## 6. 实施批次

1. P1 状态机+事件+Coordinator+Hub;P2 kernel+steering;P3 引擎映射+API+SSE;
   P4 流式钩子;P5 测试+附录。

## 附录 A: 实施结果

(完成后回填)
