# Keel

Keel 是企业内部共享的 Agent 运行基座。业务后端完成用户认证、业务授权、检索和问题拼接，每轮只提交 **`userId + agentId + sessionId + query`**。Keel 承接请求，运行固定的 ReAct 循环，管理会话、记忆和执行轨迹。部门按需实现 Hook，复用其余默认能力。

[Java SDK](keel-client) 负责发现业务实现和暴露服务。[API](keel-api) 定义消息与动作，[Runtime](keel-runtime) 推进循环，[Server](keel-server) 负责接入、调度和持久化。

## 业务接入

业务后端引入 `com.keel:keel-client:0.1.0`。本地可先执行 `./mvnw -pl keel-client -am install`。以下 HTTP 路径均以 `/api/keel` 开头，使用 `Authorization: Bearer <token>`。管理员和部门服务各用自己的凭证。

1. 管理员调用 `PUT /api/keel/admin/departments/{departmentId}/token?publish=true` 签发部门服务令牌，取回 `data.token` 后交给业务后端。省略 `publish=true` 时仅允许调用。重复签发会轮换令牌，同路径 `DELETE` 可撤销。
2. 部门调用 `POST /api/keel/agents` **申请 Agent**，提交 `departmentId` 和名称，取得 `agentId`。一个部门可申请多个 Agent，升级时沿用原 ID。
3. 按需**实现 Hook**。只用默认能力时跳过此步。同 JVM 时在应用内关联 Agent 与实现，跨 JVM 时由 SDK 暴露 gRPC 服务。
4. 调用 `POST /api/keel/releases` **发布 Agent**，提交 `agentId`、版本、模型配置和允许使用的工具。跨 JVM 时还要绑定稳定的 gRPC 服务名或地址。取得 `releaseId`，状态为 `READY` 且版本已生效后即可调用。注册和发布均不提交 Hook 清单。发布记录保存调用目标和策略，具体实现留到运行时发现。
5. 业务后端从企业登录态取得 `userId`，在首轮问答前调用 `CreateSession(userId, agentId)` **创建会话**，后续各轮复用返回的 `sessionId`。创建会话不启动循环。
6. 业务后端调用 `Query` **发起问答**，消费返回的事件流。每个新问题创建独立的 Run，同一会话按轮次串行执行。

发布体按部署方式三选一。远程模式请先[配置回调](#远程服务配置)。`READY` 表示配置生效，远端能力在执行时检查。

| 模式 | 最小发布体 |
|---|---|
| 默认 | `{"agentId":"agt_demo","config":{"model":"default"}}` |
| 同 JVM | `{"agentId":"agt_demo","localHooks":true}` |
| 跨 JVM | `{"agentId":"agt_demo","hookAddress":"finance.internal:9443","serviceVersion":"1"}` |

```java
// 开发环境示例，client 由应用创建一次并在关闭时释放。
var client = KeelClient.local(9095, serviceToken);
String sessionId = client.createSession(userId, agentId);
client.query(userId, agentId, sessionId, "帮我查一下报销进度")
      .forEachRemaining(e -> System.out.println(e.getDataJson()));
// 第一轮已结束，用户补充单号后开启新的 Run。
client.query(userId, agentId, sessionId, "单号是 E1024")
      .forEachRemaining(e -> System.out.println(e.getDataJson()));
```

[Query 协议](keel-client/src/main/proto/keel.proto)只有上述四个业务字段。SDK 通过 RPC 元数据传递服务凭证和 `requestId`。重试同一次提交时复用 `requestId`，用户补充信息时生成新值。

## Hook 的发现与调用

**先发现，后调用。** 业务方只实现需要的接口。SDK 从业务应用中收集实现，Keel 为当前 Run 构建一张只读的 Hook 表。循环每到一个节点只查本地表，命中才调用，未命中就沿用默认行为。

| 部署方式 | 实现在哪里 | 发现时机 | 命中后的调用 |
|---|---|---|---|
| 全部默认 | 无业务实现 | 无需发现 | 运行基座默认逻辑 |
| 同 JVM | 与 ReAct 循环位于同一 Java 进程 | 应用启动时收集，Run 开始时按 Agent 选取 | 直接调用 Java 对象 |
| 跨 JVM | 部门独立部署的服务 | 服务启动时收集，Keel 每个 Run 调用一次 `Describe` | 远程代理发起一次 `Invoke` |

同一台机器上的两个 Java 进程也走跨 JVM 路径。两种方式共享接口、输入与返回动作，主循环只依赖解析后的 Hook 表。

```mermaid
flowchart TD
    F[Run 开始时由 HookFinder 发现实现]
    F -->|同 JVM| L[按 Agent 取本地实现]
    F -->|跨 JVM| R[调用一次 Describe]
    R --> P[HookProxyFactory 生成远程代理]
    L --> T[本次 Run 的 Hook 表]
    P --> T
    T --> H{到达节点并查表}
    H -->|未命中| D[执行默认逻辑]
    H -->|命中| I[HookInvoker 调用对象或代理]
    I --> V[校验返回动作]
    V --> N[推进 ReAct 循环]
    D --> N
```

### 同 JVM 通过 Spring 或 Java SPI 发现

1. 应用在构建时引入共享接口和业务实现，启动时由 SDK **发现实现**。Spring 应用按接口类型查找 Bean。普通 Java 应用可在 `META-INF/services/<接口全限定名>` 声明实现类，由 `ServiceLoader` 使用应用的 ClassLoader 加载。Keel 不接收、托管或动态加载部门 JAR。
2. SDK 按 `agentId` 和 Hook 类型**建立本地索引**。同一 Agent 的同一节点有多个实现时，启动即报告冲突。`executeTool` 还按工具名区分实现。不同 Agent 的同名 Hook 互不影响。
3. `HookFinder` 从索引取出当前 Agent 的实现。`HookInvoker` 在工作线程中**直接调用**该对象，传入本轮 `ExecutionContext` 和阶段输入。循环内无需扫描、反射查找或 RPC。共享 Bean 不保存本轮消息等可变状态。

本地实现随 Keel 应用一起部署。由 Spring 扫描或显式导入实现类，配置 `keel.hooks.agent-id` 指定默认 Agent。一个应用提供多个 Agent 时，在各自的 Hook 上覆写 `agentId()`。以下示例使用业务方已有的 `FinanceModel`，同一实现也可放到独立的业务进程中。

```java
@Component
record FinanceModelHook(FinanceModel model) implements BeforeLLMHook {
    @Override
    public HookReply execute(ExecutionContext ctx, ModelInput input) {
        return KeelHooks.model(model.infer(ctx, input)); // SKIP + ModelResult
    }
}
```

普通 Java 应用可将实现类全名写入 `META-INF/services/com.keel.client.BeforeLLMHook`。SPI 实现须提供公开的无参构造方法。每个实现只选一种加载方式，避免重复绑定。入口见 [KeelHooks](keel-client/src/main/java/com/keel/client/KeelHooks.java)。

### 跨 JVM 通过 gRPC 发现和调用

1. **业务服务启动时**，SDK 在业务进程内按相同规则收集 Hook，自动暴露 [`Hooks.Describe` 和 `Hooks.Invoke`](keel-api/src/main/proto/hooks.proto)，处理序列化和服务间鉴权。业务方无需编写 gRPC 服务或上报实例。服务寻址和负载均衡交给部署环境，Keel 不维护实例目录、租约或心跳。
2. **Run 开始时**，Keel 固定本轮发布版本，向绑定的服务发起一次 `Describe`。SDK 返回协议版本、实现的 Hook 和工具名。若一个服务承载多个 Agent，发现请求通过 RPC 元数据指定目标 `agentId`，SDK 只返回该 Agent 的能力。发现过程不传递用户消息，也不执行业务 Hook。
3. `HookFinder` 校验契约和所需工具后，`HookProxyFactory` 仅为已实现的节点**创建代理**，写入本轮 Hook 表。发现结果不写入发布记录，下一轮重新发现。路由到同一服务版本的副本须提供一致的能力。
4. **节点命中时**，`HookInvoker` 调用代理。代理将执行上下文和阶段输入封装为 `HookRequest`，通过 `Invoke` 发给 SDK。SDK 按 Agent 和节点分发给业务实现，返回 `HookReply`。Keel 校验结果并决定下一步。
5. **Run 结束时**，Keel 释放本轮代理和上下文。业务方在原服务绑定下增删可选 Hook 后，新 Run 自动获取变化，无需重新发布 Agent 或重启 Keel。

例如，业务方只实现了 `beforeLLM`，一次 Run 经过三次推理。跨 JVM 共发起 **1 次 `Describe` 和 3 次 `Invoke`**，其余节点不产生 Hook RPC。同 JVM 的 Hook RPC 总数为零。

**只有明确缺少可选实现时，才跳过该 Hook。** 发现失败、契约不兼容、必需的工具缺失、调用失败或返回非法动作时，本轮终止并记录原因。自定义模型失败时禁止自动转发给默认模型。工具执行超时后不自动重试，避免重复产生副作用。

### 远程服务配置

业务方在 Spring Boot 后端配置以下属性，SDK 自动启动 [HookService](keel-client/src/main/java/com/keel/client/HookService.java)。同 JVM 模式只需配置 Agent 归属，不设置监听端口。

```properties
keel.hooks.agent-id=agt_demo
keel.hooks.port=9443
keel.hooks.version=1
keel.hooks.token=${KEEL_CALLBACK_TOKEN}
keel.hooks.cert=/etc/keel/cert.pem
keel.hooks.key=/etc/keel/key.pem
```

- 业务服务生成独立的回调令牌（如 `openssl rand -hex 32`）。管理员用 `PUT /api/keel/admin/hook-services` 提交 `departmentId`、`hookAddress`、`serviceVersion` 和 `token`。Keel 按环境、部门、地址和版本加密保存回调凭证。令牌不进入发布体或 Query。
- 本机开发可省略证书与私钥，地址须为 `127.0.0.1:端口`。其他地址使用 TLS，Keel 须信任业务服务证书。Keel 自身跨主机提供 Query 时也要配置 `KEEL_GRPC_BIND`、`KEEL_GRPC_CERT` 和 `KEEL_GRPC_KEY`。
- 普通 Java 服务可通过 `KeelHooks.discover(agentId)` 加载 SPI，再创建 `new HookService(hooks, port, version, token, certFile, keyFile)`。应用退出时关闭该服务。

## ReAct 循环与 Hook 契约

每个 Run 持有独立的 `ExecutionContext`，包含三个业务 ID、`requestId`、`runId`、`traceId`、发布版本、步数和剩余时间。Hook 只读取执行标识和本阶段输入。Keel 控制步数、工具分发、隔离策略和最终提交。

| 执行阶段 | Hook | 业务方可以做什么 |
|---|---|---|
| 开始 | `onRunStart` | 为本轮追加系统指令 |
| 记忆召回 | `beforeRecall` / `afterRecall` | 提供长期记忆或过滤召回结果，保留会话历史 |
| 每步准备 | `buildContext` | 整理消息、应用 Skill |
| 模型调用 | `beforeLLM` / `afterLLM` | 调整输入、提供自有模型结果或修改输出 |
| 工具调用 | `beforeTool` / `executeTool` / `afterTool` | 调整请求、执行部门工具或 MCP、整理结果 |
| 收尾 | `onRunFinish` / `beforeMemoryWrite` | 整理最终回答，提交或丢弃长期记忆提案 |

`CONTINUE` 沿用当前输入，`MODIFY` 替换阶段数据，`SKIP` 按契约提供替代结果或跳过写入提案。开始、召回、上下文和模型阶段还可返回 `TERMINATE` 与回答，提前进入收尾。动作和返回值必须匹配当前阶段。

- **调用模型时**，`beforeLLM` 返回 `SKIP + ModelResult` 时跳过当步默认模型。自有模型和默认模型的输出都经过 `afterLLM` 和校验。没有工具请求时，循环进入收尾。
- **执行工具前**，Keel 校验工具范围和参数。`beforeTool` 改写请求后保留调用 ID 并重新校验，不能降低隔离要求。同一 Run 内拒绝重复的工具调用 ID。基座分发默认工具，部门工具必须由 `executeTool` 返回 `SKIP + toolResult`。`afterTool` 处理后的结果按调用 ID 追加到消息，下一步从 `buildContext` 开始。
- **需要用户补充信息时**，把追问作为正常回答写入会话，本轮以 `SUCCESS` 结束。业务端处理输入或人工审批，再用原 `sessionId` 发起新 Query。Keel 不保留待恢复的执行位置。

发布部门工具时在 `tools` 中声明 `name`、`description`、`inputSchema`，实现 [ExecuteToolHook](keel-client/src/main/java/com/keel/client/ExecuteToolHook.java) 的 `name()` 和 `execute(...)`。带 `mcpCode` 的工具还需管理员通过 `PUT /api/keel/admin/agents/{agentId}/governance` 设置 `grantedMcps`。只有管理员可发布启用 `config.sandboxShell` 的版本。

## 运行边界

### 身份与数据隔离

业务后端负责终端用户的身份认证、Agent 访问权限和业务数据授权。Keel 直接使用业务后端传入的 `userId` 定位数据，不查询用户目录或校验登录态。服务间鉴权和发布权限独立处理。禁止 Agent 互调和跨部门直接复用业务实现。

| PostgreSQL 中的数据 | 定位方式 |
|---|---|
| Agent 配置、服务绑定与工具范围 | `agentId` 定位当前发布版本 |
| 长期记忆 | `agentId + userId`，同一 Agent 下跨会话复用 |
| 短期上下文与消息 | `agentId + userId + sessionId`，只读取完整组合对应的会话 |
| 运行记录与关键事件 | `runId` 定位一次执行，`traceId` 关联跨服务链路 |

### 执行与回收

会话不绑定基座实例、线程或容器。预热线程池承接 Run，线程和队列均饱和时快速拒绝。普通问答和远程 Hook 无需容器。仅在执行需隔离的脚本时申请沙箱，用后释放，沙箱不可用时禁止降级到宿主机。取消或超时向在途 RPC 和沙箱操作传播。

每个 Run 从 `RUNNING` 进入 `SUCCESS`、`FAILED`、`CANCELLED` 或 `TIMEOUT` 之一。进程异常退出后，任意实例可在截止时间到期时回收遗留 Run。通过 `POST /api/keel/agent/stop?taskId=...` 取消运行，跨实例取消由执行方定期检查数据库状态。允许丢失未提交的中间结果，不重放中断的循环。

### 链路监督

Keel 仅在 Run 开始与结束、模型调用、工具执行和记忆写入等关键节点持久化摘要，记录阶段、耗时、结果状态及适用的模型来源、Token 用量或工具名。排队、召回、上下文构建和普通 Hook 的耗时与结果通过 OpenTelemetry 追踪。事件队列有界，异步批量写入。队列满或写入失败时可能丢失轨迹，不影响会话提交。轨迹不记录消息正文、工具原始参数或凭证。

## 从旧版升级

先停止旧进程，在原 PostgreSQL 库执行一次 [升级脚本](deploy/upgrade-hooks.sql)，再启动新基座。脚本保留会话、记忆和历史发布记录，将未结束的旧任务标为失败。默认模式可继续使用，旧远程绑定需要按新地址重新发布。业务方需更新 SDK，换用部门服务令牌。新数据库无需运行该脚本。

## 本地验证

使用 JDK 17 和 Docker Compose。集成测试使用临时 PostgreSQL schema 和测试模型，无需外部模型密钥。

```sh
docker compose up -d --wait postgres
./mvnw clean verify

# 可选，验证真实容器沙箱
docker pull alpine:3.21
./mvnw clean verify -Dkeel.docker.tests=true
```

本地启动前设置 `KEEL_ADMIN_TOKEN` 和 `KEEL_MASTER_KEY`。首次可分别用 `openssl rand -hex 32` 和 `openssl rand -base64 32` 生成，已有加密凭证的环境须复用原主密钥。使用默认模型时配置 `KEEL_MODEL_URL`、`KEEL_MODEL` 和 `KEEL_MODEL_KEY`。

```sh
java -jar keel-server/target/keel-server-0.1.0.jar
```

默认 HTTP 监听 `127.0.0.1:8088`，gRPC 监听 `127.0.0.1:9095`。可访问[健康检查](http://127.0.0.1:8088/api/keel/health)。如需查看追踪和指标，先执行 `docker compose --profile observe up -d --wait`，启动 Server 前设置 `KEEL_OTLP_URL=http://127.0.0.1:14318`，再打开 [Grafana](http://127.0.0.1:13000)。
