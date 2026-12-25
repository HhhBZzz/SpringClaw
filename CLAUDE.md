# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Project Overview

OpenClaw Java is an enterprise AI Agent backend built with Spring Boot 3.5 + Spring AI 1.1. It provides multi-model chat with provider failover, dual-track memory (MySQL event stream + Redis vector store), tool/skill governance via AOP, and Feishu (Lark) integration. Java 17, single-module Maven project.

## Build & Run Commands

```bash
# Build (skip tests)
mvn clean package -DskipTests

# Run locally (no real LLM needed — falls back to local skills)
OPENCLAW_PRIMARY_API_KEY=test-key mvn spring-boot:run

# Run with Docker (MySQL + Redis + RabbitMQ + App)
OPENCLAW_PRIMARY_API_KEY=test-key docker compose up -d --build

# Health check (port 18080)
curl http://127.0.0.1:18080/actuator/health
```

## Testing

Tests are JUnit 5 + Mockito, under `src/test/java/com/springclaw/`.

- `*Test` — unit tests, run by Surefire in `mvn test`. Most use plain mocks; a few boot the full Spring Boot context.
- `*IT` — integration tests, run by Failsafe in `mvn verify` (`mvn test` skips them). They boot the full Spring Boot context against real MySQL and Redis. `MemoryProviderEvaluationHarnessManualIT` is skipped unless `SPRINGCLAW_MEMORY_PROVIDER_EVALUATION_IT=true`.

A test that boots the context must not use whatever listens on the default ports: `application.yml` falls back to `127.0.0.1:3306/6379/5672`, which on a developer machine are real services. `ExternalServiceGuard` (test code) refuses to start a context that resolves to those defaults and names the endpoints it saw. Run such tests through `scripts/it.sh`: it starts disposable MySQL / Redis / RabbitMQ containers on random `127.0.0.1` ports (random passwords for MySQL and RabbitMQ), exports the connection variables, runs the command, and removes the containers when the command finishes, fails or is interrupted (Ctrl-C, TERM, a closed terminal) — only `kill -9` leaves them behind. It needs Docker and openssl. CI (`.github/workflows/backend-tests.yml`) runs the same script on every PR and on pushes to `main`.

Two unit classes (`RedisShortTermMemoryStoreTest`, `ShortTermMemoryRecoveryServiceTest`) need a Redis as well but build their own client, which the guard cannot see. They are skipped — counted under `Skipped` in the Surefire summary — unless `REDIS_PORT` is set, so a bare `mvn test` leaves them out and `scripts/it.sh` runs them. A test that connects outside a Spring context should do the same: take the endpoint from the environment and call `ExternalServiceGuard.refuseDefaultEndpoint` before connecting.

```bash
scripts/it.sh                                                 # mvn verify: unit tests + integration tests
scripts/it.sh mvn -o verify -Dit.test=MySqlMemoryStoresIT       # one IT class (unit tests still run first)
scripts/it.sh mvn -o verify -DskipITs                          # unit tests only
mvn -o test -Dtest=ChatServiceImplModeTest                     # one unit class; use scripts/it.sh if it boots Spring
mvn -o test -Dtest="com.springclaw.service.chat.**"             # package pattern
```

No linter (Checkstyle/SpotBugs/PMD) is configured.

## Architecture

### Request Flow

1. **Controllers** (`controller/`) receive HTTP requests. Chat endpoints: `POST /api/chat/{send,stream,async}`.
2. **ChatServiceImpl** (`service/chat/impl/ChatServiceImpl.java`) is the master orchestrator. It delegates to one of two engines based on `ChatRoutingPolicyService`:
   - **SimplifiedOparEngine** — default, faster for simple queries
   - **OparLoopEngine** — full OPAR (Observe-Plan-Act-Reflect) loop for complex queries
3. **ModelCallExecutor** handles the actual LLM call with automatic provider failover via **AiProviderService** (`service/ai/`), which manages multiple providers (primary/qwen/coding-plan/deepseek).
4. Tools annotated with Spring AI `@Tool` in `tool/pack/` are dynamically injected. **ToolRuntimeAspect** (`tool/runtime/`) intercepts all tool calls via AOP for permission checking, rate limiting, and audit.

### Key Subsystems

- **Memory**: Dual-track — short-term via MySQL `message_event` table (`service/event/`), long-term via Redis Vector Store with embeddings (`service/memory/`). `ContextAssembler` (`service/context/`) builds the full conversation context including semantic recall.
- **Channel Adapters** (`strategy/channel/`): Strategy pattern — `ChannelAdapter` interface with `FeishuChannelAdapter`, `TelegramChannelAdapter`, `WechatChannelAdapter`, selected by `ChannelAdapterFactory`.
- **Skills** (`service/skill/`): Directory-based skills rooted at `skills/`. `SkillCatalogService` scans `SKILL.md` definitions. `SkillRuntimeService` executes `python` / historical `script` and `builtin` skills, while prompt-style markdown skills remain non-executable instructions. Governed by `skill_descriptor` and `skill_policy` entities.
- **Auth** (`web/auth/`): Token-based auth with `@RequireRole` annotation. `TokenAuthenticationInterceptor` + `RoleAuthorizationInterceptor`. First registered user auto-promoted to ADMIN.
- **Async Chat**: RabbitMQ-based — producer sends to queue, consumer processes, result stored in Redis with TTL. Poll via `GET /api/chat/async/{id}`.
- **System Prompt**: Loaded from `SOUL.md` at project root by `SoulPromptService`.

### Configuration

Almost everything is externalized via `application.yml` with `${OPENCLAW_*}` environment variable overrides. Key env vars:
- `OPENCLAW_PRIMARY_API_KEY` / `OPENCLAW_CODING_PLAN_API_KEY` / `OPENCLAW_DEEPSEEK_API_KEY` — LLM provider keys
- `OPENCLAW_EMBEDDING_API_KEY` + `OPENCLAW_EMBEDDING_MODEL` — embedding config
- `OPENCLAW_CHAT_AGENT_MODE` — `simplified` (default) or `opar`
- `OPENCLAW_FEISHU_*` — Feishu integration settings

Spring AI's auto-configured model beans are explicitly disabled (`spring.ai.model.chat: none`, etc.) — the project uses its own provider management via `springclaw.ai.providers.*`.

## Code Conventions

- **Constructor injection** throughout (no `@Autowired` on fields)
- **Java records** for DTOs (`ChatRequest`, `ChatResponse`, `AssembledContext`, etc.)
- **Unified API response**: All REST endpoints return `ApiResponse<T>` with `{code, message, data}`
- **Interface + Impl separation**: e.g., `ChatService` → `ChatServiceImpl`, `MemoryService` → `VectorMemoryService`
- **Lombok**: Used for `@Slf4j`, `@Data`, `@Builder`, `@RequiredArgsConstructor` etc.
- **Graceful degradation**: When the AI model is unavailable, the system falls back to local skill execution
- **Meta-guard**: `ChatResponsePolicyService` detects model identity/refusal leaks and retries automatically
