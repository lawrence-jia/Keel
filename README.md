# Keel

Keel 是企业内部共享的 Agent 运行基座。业务后端负责用户认证、业务授权、领域检索和问题拼接。Keel 接收 **`userId + agentId + sessionId + query`**，运行固定的 ReAct 循环，管理会话、记忆和执行轨迹。每个 Agent 注册一次，之后每轮通过 Hook 决定业务行为。

[业务接入](#业务接入) · [管理控制台](frontend/README.md) · [记忆基础设施](#记忆基础设施) · [默认策略](#默认策略) · [本地验证](#本地验证)

## 业务接入

**注册获取 `agentId` → 创建会话获取 `sessionId` → 发送问题。** `userId` 取自企业登录态。同一会话后续只需发送问题和三个 ID。使用默认模型时，业务方无需部署任何 Hook 服务。

### 1. 注册即接入

Keel 只记录 Agent 归属、标识、可选的展示信息和稳定回调地址。无生命周期开关，不保存业务提示词、工具清单、模型选择或能力快照。每次新的请求都会重新发现实现。注册成功即可创建会话，无需其他激活步骤。

1. 平台管理员在「部门接入」签发服务令牌，或调用 `PUT /api/keel/admin/departments/{departmentId}/token?register=true`。省略注册权限时由管理员代为注册。重复签发立即轮换，同路径 `DELETE` 可撤销。HTTP 使用 `Authorization: Bearer <token>`。
2. 管理员或持本部门注册权限的服务调用 `POST /api/keel/agents`。只需 `departmentId`。`name`、`description` 用于展示，`hookAddress` 仅跨 JVM 时填写。保存返回的 `data.agentId`。一个部门可注册多个 Agent。
3. 业务后端引入 `com.keel:keel-client:0.1.0`（本地可先运行 `./mvnw -pl keel-client -am install`）。使用默认能力可直接[创建会话](#3-创建会话并问答)。需要自定义时实现下述接口。注册不探测服务，不要求预先部署业务进程。

```sh
curl -X POST "$KEEL_HTTP/api/keel/agents" \
  -H "Authorization: Bearer $SERVICE_TOKEN" -H 'Content-Type: application/json' \
  -d '{"departmentId":"finance","name":"财务助手","hookAddress":"finance-hooks.finance.svc:9443"}'
```

### 2. 按需实现 Hook

每个请求先按 Agent ID 找到本地实现，或通过已登记的逻辑地址进行一次 gRPC 能力发现。远程地址优先，未登记地址时找不到本地实现就走基座默认流程。未实现的节点直接继续，已实现的节点可根据当前问题、执行上下文和业务数据返回不同结果。

**动态指令与工具**

```java
import com.keel.client.KeelHooks;
import com.keel.client.OnRunStartHook;
import com.keel.hook.*;
import org.springframework.stereotype.Component;

@Component
class FinanceStart implements OnRunStartHook {
    public HookReply execute(ExecutionContext ctx, Question question) {
        if (!question.getQuery().contains("记住")) return KeelHooks.proceed();
        return KeelHooks.start("仅提取用户明确要求记住的偏好。",
                KeelHooks.builtin("propose_memory"));
    }
}
```

`KeelHooks.start(instruction, tools...)` 的返回值只对当前 Run 生效。传空字符串可仅提供工具。通过 `KeelHooks.builtin("sandbox_shell")` 请求隔离脚本，或用 `KeelHooks.tool(name, description, schemaJson)` 描述部门工具并实现同名 `ExecuteToolHook`。只有本轮明确提供的工具能被模型调用。沙箱按实际调用创建，基座保留参数检查、运行上限和容器隔离。

**独立工具并行**

普通 `KeelHooks.tool(...)` 默认串行。只有业务确认同名、不同参数和不同工具的调用都彼此独立，且实现能安全并发执行时，才在 `onRunStart` 中声明并行。

```java
return KeelHooks.start("核对库存和运费",
        KeelHooks.parallelTool("stock", "查询库存", stockSchema),
        KeelHooks.parallelTool("shipping", "查询运费", shippingSchema));
```

同一模型回复中的调用先全部授权并按顺序执行 `beforeTool`。仅连续且改写前后均声明为独立的部门工具可以并行执行 `executeTool`。普通工具和内置工具会等待前一组完成。结果、`afterTool`、下一步模型输入和历史均保持调用顺序。任一调用失败或用户取消时，基座会尝试中断其余调用，不提交本轮。已发出的远程操作仍可能完成。每个实例使用独立工具线程池，`KEEL_TOOL_PARALLELISM` 默认 8，必须为正数。

**自定义记忆**

只需筛选已有事实时，直接在 `afterRecall` 处理输入即可。需要自定义召回时，通过 [MemoryAccess](keel-client/src/main/java/com/keel/client/MemoryAccess.java) 读取当前 Run 对应的记忆。下面的实现只把已确认的语言偏好交给模型。

```java
import com.keel.client.BeforeRecallHook;
import com.keel.client.MemoryAccess;
import com.keel.hook.*;
import org.springframework.stereotype.Component;

@Component
record RecallLanguage(MemoryAccess memory) implements BeforeRecallHook {
    @Override
    public HookReply execute(ExecutionContext ctx, Question question) {
        var page = memory.readMemory(ctx);
        var selected = Facts.newBuilder();
        if (page.containsFacts("语言")) selected.putValues("语言", page.getFactsOrThrow("语言"));
        return HookReply.newBuilder().setAction(Action.SKIP).setFacts(selected).build();
    }
}
```

**同 JVM** 直接注入基座提供的 `MemoryAccess`，仅在当前 Hook 内使用原始 `ctx`。**跨 JVM** 将已有的 `KeelClient` 注册为 Spring Bean 或通过构造方法传入。客户端用部门服务令牌回读 Keel，复用原有 Channel。回调令牌只用于 Keel 调用部门服务。

`readMemory(ctx)` 只取事实与版本。需要历史、条目或情景时使用 `readMemory(ctx, options)`。基座核对 Run、会话和数据归属，并在 Run 上记下首次读取的范围版本，支持不同实例处理回读。若同一 Run 再次读取时版本发生变化，读取会失败。由于业务代码可以任意组合结果，这类回答及继承它的历史按整份快照失效。使用默认召回时按键检查依赖。

| 需要改变的行为 | 实现接口 | 输入与返回 |
|---|---|---|
| 使用部门自己的长期记忆 | `BeforeRecallHook` | 接收 `Question`，用当前问题检索，返回 `SKIP + Facts`。即使返回空集合也跳过默认事实 |
| 增补或过滤默认事实 | `AfterRecallHook` | 接收 `Facts`，返回 `MODIFY + Facts`。返回值会替换原集合，需要保留的键应一并返回 |
| 调整提案 | `BeforeMemoryWriteHook` | 接收 `MemoryWrite`，可返回 `MODIFY + Proposal`。返回 `SKIP + discardProposal=true` 只丢弃提案 |
| 只调整本轮模型输入 | `BuildContextHook` | 接收 `Messages`，返回 `MODIFY + Messages`，不改写原始消息 |

以上接口均可返回 `KeelHooks.proceed()` 沿用原结果。SDK 通过 `ExecutionContext` 提供三个 ID、部门、请求、Run、追踪标识、当前步数和剩余时间。共享 Bean 不保存会话状态。一个服务提供多个 Agent 时，在每个实现上覆写 `agentId()` 指定归属。

#### 远程服务配置

跨 JVM 时，在部门的 Spring Boot 服务中配置以下属性。SDK 自动发现实现并启动 [HookService](keel-client/src/main/java/com/keel/client/HookService.java)。

```properties
keel.hooks.agent-id=agt_demo
keel.hooks.port=9443
keel.hooks.token=${KEEL_CALLBACK_TOKEN}
keel.hooks.cert=/etc/keel/cert.pem
keel.hooks.key=/etc/keel/key.pem
```

- 部门生成独立回调令牌，例如 `openssl rand -hex 32`。管理员通过 `PUT /api/keel/admin/hook-services` 绑定 `departmentId`、`hookAddress` 和 `token`。Keel 按环境、部门和地址加密保存凭证。注册和问答均不传回调令牌。
- 使用稳定的 DNS 服务名和端口，TLS 证书须匹配服务名且受 Keel 信任。仅在 `KEEL_ENVIRONMENT=local` 时允许绑定 `127.0.0.1:端口` 明文联调。Keel 对外跨主机提供 gRPC 时配置 `KEEL_GRPC_BIND`、`KEEL_GRPC_CERT` 和 `KEEL_GRPC_KEY`。
- 普通 Java 可在 `META-INF/services/com.keel.client.BeforeRecallHook` 声明带公开无参构造方法的实现类，通过 `KeelHooks.discover(agentId)` 加载，再创建 `new HookService(hooks, port, token, certFile, keyFile)`，退出时关闭。每个实现只选 Spring 或 Java SPI 之一。
- 同 JVM 的可信实现随基座部署，使用同一套接口和发现规则，无需监听端口。Keel 不托管或动态加载业务 JAR。

### 3. 创建会话并问答

业务后端从企业登录态获取 `userId`。首轮调用 `CreateSession` 取得 `sessionId`，同一会话后续各轮复用它。创建会话不触发推理。

```java
// 本机开发示例。应用内复用 client，退出时关闭。
var client = KeelClient.local(9095, serviceToken);
String sessionId = client.createSession(userId, agentId);
String answer = client.ask(userId, agentId, sessionId, "给我一个三步学习计划");
var result = client.execute(userId, agentId, sessionId, "把第二步展开");
System.out.println(result.getStatus() + " " + result.getTraceId());
```

| [SDK 方法](keel-client/src/main/java/com/keel/client/KeelClient.java) | 调用语义 |
|---|---|
| `ask(...)` | 成功返回回答，其他终态抛出 `KeelClient.RunException`，用 `result()` 读取详情 |
| `execute(...)` | 返回 `RunResult`，包含 `runId`、`traceId`、状态、回答、错误码与错误信息 |
| `query(...)` | 读取事件流。新请求从 `accepted` 事件的 `getResult().getRunId()` 取得运行标识，`meta` 补充追踪 ID，终止事件提供完整结果 |
| `clearHistory(userId, agentId, sessionId)` | 清理当前会话的短期历史。在途时返回 `ALREADY_EXISTS`。保留原始消息、长期事实与已完成请求的重放结果 |
| `cancel(runId)` | 显式取消本部门的运行。重复取消不改变终态，断开连接不会自动取消 |

[Query 协议](keel-client/src/main/proto/keel.proto) 只含四个业务字段，服务凭证和 `requestId` 通过 RPC 元数据传递。四参数调用自动生成请求 ID。需要重试时，从首次调用起使用 `execute(..., requestId)` 或 `query(..., requestId)`。相同提交复用同一 ID，在途时返回冲突，结束后重放原结果和追踪 ID。鉴权、请求拒绝和网络错误由 gRPC 返回 `StatusRuntimeException`。

### 逐段显示与提交确认

HTTP SSE 和 SDK 的 `query` 共用事件协议。默认网关请求 `stream=true` 和 `stream_options.include_usage=true`。只支持普通 JSON 的网关可设 `KEEL_MODEL_STREAM=false`。如果网关忽略流式参数并直接返回 JSON，Keel 会读取这次响应，不会重新发起推理。

1. 受理事务提交后，`accepted` 立即提供 `runId`（SSE 中也叫 `taskId`），此时已可调用 `cancel(runId)`。工作线程开始执行后，`meta` 提供同一标识和 `traceId`。排队时取消会直接收到 `cancel`，没有执行追踪。拒绝受理时不发送 `accepted`。
2. `preview` 的 `delta` 是未提交的增量正文，按本次订阅的 `sequence` 去重。收到新的 `progress` 时清除上一步预览。预览不含推理字段和工具参数。存在 `afterLLM`、`finalizeAnswer` 或 `beforeMemoryWrite` 时，等业务处理完成再展示。自有模型 Hook 仍返回完整结果。
3. 默认网关的文本回答应以 `stop` 结束，工具请求应以 `tool_calls` 结束。流式还须收到 `[DONE]`。无论流式还是普通 JSON，`length`、`content_filter` 等异常结束原因都会使本轮以 `INCOMPLETE_OUTPUT` 失败，残缺回答不会进入后续上下文。兼容省略 `finish_reason` 的旧 JSON 网关，这类网关若静默截断，Keel 无法仅凭正文识别。
4. 成功提交后，`message` 一次发送完整正文，覆盖预览。以 `finish` 和 `SUCCESS` 确认成功。收到 `error`、`cancel` 或订阅中断时丢弃预览。断开连接不会取消任务。用原请求 ID 重放已结束的运行时从 `meta` 开始，不重复发送 `accepted` 或 `preview`。

接入方应按事件名处理，避免假定首条事件必为 `meta`。只需要最终结果时，`execute` 和 `ask` 的返回约定不变。

### 可选的记忆读写

业务后端可以在问答之外使用同一个客户端，凭部门服务令牌查询和维护本部门 Agent 的记忆。三个 ID 必须匹配已创建的会话。下例假设业务方已确认新的语言偏好。

```java
var options = com.keel.protocol.MemoryRead.newBuilder().setHistoryLimit(10).build();
var page = client.readMemory(userId, agentId, sessionId, options);
var updated = client.putFact(userId, agentId, sessionId, page.getRevision(), "语言", "中文");
```

- **查询**　`MemoryRead` 默认只取事实。业务方通过 `historyLimit` 控制历史轮数，通过 `page.getNextBefore()` 和 `setBefore(...)` 翻页。指定非空 `query` 和正数 `topK` 可取得其他会话的情景候选，筛选阈值由调用方决定。Keel 不替业务方设置轮数、召回数量或查询文本长度上限，仍受 RPC 消息大小和存储字段结构约束。
- **编辑**　`putFact` 新增或替换一个键，`deleteFact(userId, agentId, sessionId, revision, key)` 删除一个键。两者直接提交已确认事实，跨会话生效。版本冲突时 gRPC 返回 `ABORTED`，重新读取后再决定是否修改。Hook 中需要随问答提交的内容请走提案途径。
- **消息**　每轮保留原有问答字段，同时提供 `sequence` 和 `messages`。每页历史还受 3 MiB 预算限制，提前翻页时保持工具调用和结果成对。`omitted` 表示内容未保存。
- **条目**　用 `MemoryRead.items` 指定种类、键、全文关键词或语义查询。通过 `putItem` 和 `deleteItem` 写入，创建时使用版本 0，更新时传入查询返回的条目版本。冲突后重新读取，避免覆盖其他会话的修改。

下面示例在首轮成功后保存一份独立文档，并按关键词检索。沿用上面的 `client` 和三个 ID，导入 `com.keel.protocol.*`。

```java
var note = MemoryItem.newBuilder().setKind(ItemKind.DOCUMENT)
        .setKey("plan").setValue("{\"topic\":\"学习计划\"}")
        .setSourceRunId(result.getRunId()).build();
var saved = client.putItem(userId, agentId, sessionId, note).getItems(0);
var search = ItemQuery.newBuilder().setKind(ItemKind.DOCUMENT).setText("学习").setLimit(5);
var notes = client.readMemory(userId, agentId, sessionId, MemoryRead.newBuilder().setItems(search).build());
```

- `sourceRunId` 可省略。指定时必须是当前会话内仍可见的成功 Run。用 `addDependencies(saved.getVersion())` 声明派生条目依赖，最多包含 64 个版本（含间接依赖）。文档上限为 16 KiB，事实值最多 500 个字符。
- `ItemQuery` 可按 `kind` 和 `key` 过滤。`text` 使用 PostgreSQL 的 `simple` 全文检索，含汉字时按连续片段匹配。`limit` 由业务方决定，省略时沿用 SDK 的默认页大小。下一页传 `setBefore(notes.getNextItemBefore())`，返回 0 表示结束。
- 将 `setText(...)` 换为 `setSemantic(...)` 可按余弦距离取最近的条目。业务 Hook 可以对同一份 `MemoryRead` 调用 `MemoryAccess.readMemory(ctx, options)`。哪些结果进入模型由 Hook 决定。

一次 `readMemory` 的事实、历史、条目和情景共用 4 MiB 的 Protobuf 响应预算。历史最多使用 3 MiB，同时请求情景检索且已启用时，条目会为情景预留 256 KiB。返回数量可能少于请求值，依据游标判断是否还有数据。每种查询独立翻页，已读完的部分可在下次请求中关闭。

| 查询内容 | 本页非零游标 | 下页传入 |
| --- | --- | --- |
| 历史 | `page.getNextBefore()` | `MemoryRead.Builder.setBefore` |
| 普通条目或全文 | `page.getNextItemBefore()` | `ItemQuery.Builder.setBefore` |
| 语义条目 | `page.getNextSemanticOffset()` | `ItemQuery.Builder.setSemanticOffset` |
| 情景 | `page.getNextEpisodeOffset()` | `MemoryRead.Builder.setEpisodeOffset` |

向量检索按距离及版本或轮次稳定排序。续查应保持查询条件相同。后台补建或数据更新可能改变排序，需要一致结果时按版本或 Run ID 去重。

### 接入验证

- **直接调用**　配置好默认模型后，只提交 `departmentId` 注册，创建会话并发送问题，确认回答成功。注册和创建会话不检查模型可用性。
- **按轮切换**　在同一会话先询问普通问题，再发送包含“记住”的请求。按上面的 `FinanceStart` 示例，只有第二轮提供 `propose_memory`。再次询问普通问题时，该工具不再出现在模型输入中。
- **短期隔离**　在原会话追问，再用同一用户与 Agent 新建会话。新会话的短期历史应为空，原会话仍能续聊。调用 `clearHistory` 后用新请求 ID 追问，确认不再带入旧历史。
- **长期共享**　本轮提供 `propose_memory` 后，使用支持工具调用的模型请求“请记住币种为港元”。产生提案后，由管理员在 `GET /api/keel/admin/overview` 找到对应 `scope`，通过 `GET /api/keel/admin/memory?scope=...` 查看待确认项，向 `POST /api/keel/admin/memory/confirm` 提交 `scope`、`conversationId` 和 `requestId`。确认后在新会话检查召回结果。
- **自定义过滤**　准备“语言”和“内部备注”两个事实，启用上面的 Hook。检查模型只收到“语言”，原始事实保持不变。

## 运行时与扩展

[API](keel-api) 定义消息与契约，[Runtime](keel-runtime) 推进固定循环，[Server](keel-server) 负责接入、执行和持久化。Keel 校验服务凭证与数据归属，直接用业务后端传入的 `userId` 定位数据，不校验终端用户登录态。禁止 Agent 互调和跨部门直接复用业务实现。

### Hook 的发现与调用

1. [SDK](keel-client/src/main/java/com/keel/client/KeelHooks.java) 通过 Spring Bean 或 Java SPI 建立进程内索引。没有远程地址时，按 `agentId` 直接查表。
2. 跨 JVM 时通过 DNS 逻辑地址调用一次 `Describe`，只发现接口及可用工具名，不发送问题。服务发现、实例选择和部署由企业设施管理。[Channel](keel-server/src/main/java/com/keel/HookChannels.java) 按地址复用，鉴权、Agent 和追踪信息逐次传递。
3. 每个节点先检查本轮能力表，命中才执行本地对象或 `Invoke`。`onRunStart` 根据请求决定本轮指令和可调用工具。未实现的节点不发 RPC。远程服务不可达、凭证错误、返回非法动作或工具无对应实现时本轮失败，避免意外切换模型或执行工具。
4. 不维护心跳、实例目录或跨请求能力缓存。新增远程业务实现无需重启 Keel。同一服务的副本应提供一致能力。已完成请求的幂等重放不会重复发现或执行。

### ReAct 循环与 Hook 契约

| 时机 | Hook | 行为 |
|---|---|---|
| 开始 | `onRunStart` | 提供本轮系统指令和工具 |
| 进入推理前 | `beforeRecall`、`afterRecall` | 提供、补充或过滤长期事实 |
| 每步准备 | `buildContext` | 整理消息、应用 Skill |
| 模型调用 | `beforeLLM`、`afterLLM` | 调整输入、提供自有模型结果或修改输出 |
| 工具调用 | `beforeTool`、`executeTool`、`afterTool` | 调整请求、执行部门工具、整理结果 |
| 提交前 | `finalizeAnswer`、`beforeMemoryWrite` | 整理回答、调整或丢弃提案。v1 保留 `onRunFinish` 字段兼容旧 SDK |

[动作契约](keel-runtime/src/main/java/com/keel/runtime/HookContract.java) 中，`CONTINUE` 沿用当前输入，`MODIFY` 替换阶段数据，`SKIP` 提供替代结果或跳过提案。开始、召回、上下文和模型阶段还可返回 `TERMINATE` 与回答，直接进入收尾。需要补充信息时把追问作为正常回答提交，用户回复后在同一会话发起新 Run。

- **模型**　`beforeLLM` 返回 `SKIP + ModelResult` 可跳过当步默认模型，两种输出都经过 `afterLLM`。默认适配器仅在实际调用前按 `KEEL_MAX_INPUT_BYTES`（默认 262,144 字节）裁剪完整历史轮次。单次 Hook 输入、输出各限 4 MiB。
- **工具**　在 `onRunStart` 中返回名称、描述与参数结构，实现 [ExecuteToolHook](keel-client/src/main/java/com/keel/client/ExecuteToolHook.java) 的 `name()` 和 `execute(...)`，返回 `SKIP + toolResult`。工具名仅在本轮有效。基座校验工具范围与参数，改写后重新校验，保留调用 ID 和隔离要求。调用 ID 在同一 Run 内必须唯一，UTF-8 编码最多 256 字节。
- **运行环境**　会话不绑定实例、线程或容器。普通问答由预热线程池承接，仅隔离脚本按需申请沙箱，用后释放。沙箱不可用时禁止降级到宿主机。

### 容量与超时

服务端读取[环境变量](keel-server/src/main/resources/application.properties)，重启进程生效。除明确允许 0 的选项外，各容量必须为正。模型网关另有上下文和输出限制时，以能同时满足双方限制的值为准。

| 环境变量 | 默认值 | 作用范围 |
| --- | ---: | --- |
| `KEEL_POOL_CORE` | 16 | 每个实例预热并保留的运行线程数，不能超过最大线程数 |
| `KEEL_POOL_MAX` | 32 | 每个实例同时执行的 Run 上限，额外线程空闲 60 秒后释放 |
| `KEEL_POOL_QUEUE` | 32 | 每个实例等待执行的 Run 数量上限 |
| `KEEL_MAX_QUERY_CHARS` | 16,000 | 一次提问，按 Java 字符串长度计，补充平面字符占两位 |
| `KEEL_HISTORY_BYTES` | 163,840 | 默认召回的完整历史问答，仍取最近 6 轮 |
| `KEEL_MAX_INPUT_BYTES` | 262,144 | 默认模型的 messages 和 tools 序列化后的 UTF-8 字节数。先移除完整的旧轮次，当前轮仍超限则拒绝 |
| `KEEL_CONTEXT_TOKENS` | 0 | 0 仅按字节约束。启用时填模型的上下文总预算，须大于输出预算 |
| `KEEL_TOKEN_ENCODING` | 留空 | 启用 Token 预算时按模型名匹配 JTokkit 分词器。网关别名可显式指定对应编码，如 `o200k_base` 或 `cl100k_base` |
| `KEEL_MAX_OUTPUT_TOKENS` | 16,384 | 默认模型每次调用发送的 `max_tokens`，部分模型的推理也消耗此预算 |
| `KEEL_MAX_ANSWER_CHARS` | 32,000 | 所有路径在提交前校验最终正文，按 Java 字符串长度计 |

例如总预算 32,768、输出预算 8,192 时，输入最多 24,576 Token，同时受字节上限约束。计数包含序列化后的消息、工具定义和调用结果，按完整旧轮次裁剪。网关对话模板可能引入额外开销，配置时应留余量。使用其他分词器或需复现网关模板时，可在 Server 注入线程安全的 [ModelTokenCounter](keel-server/src/main/java/com/keel/ModelTokenCounter.java) Bean。自定义计数优先，启用预算但无匹配分词器时启动失败。

默认模型可选 `KEEL_REASONING_EFFORT`，留空时省略该字段。仅在网关明确支持时设置，例如 `none`。由 `beforeLLM` 提供的模型自行设置输入、输出和调用策略，仍受取消状态、消息大小和最终正文上限约束。

HTTP SSE 和 Java SDK Query 默认不设置运行时限。可用 `new KeelClient(channel, token, Duration.ofSeconds(30))` 设置客户端等待时间。零表示无限等待，负值无效。客户端超时只会结束订阅，需要停止执行时通过 `cancel(runId)` 显式取消。会话创建、记忆读写等独立 RPC 继续使用各自的客户端超时。

### 执行与回收

同一会话只允许一个在途 Run。[RunContext](keel-runtime/src/main/java/com/keel/runtime/RunContext.java) 传递取消状态，`remainingMs` 返回 `Long.MAX_VALUE` 表示无整轮时限。

Keel 不规定业务 Agent 的推理步数和运行时长。模型返回最终回答或 Hook 主动结束时 Run 完成，业务方可以在自己的循环策略中决定何时停止。Keel 通过取消状态和工具执行保护处理运行失控。

- **入队**时优先使用空闲线程。线程繁忙时先扩容到上限，再由有界队列等待。线程和队列均已满时返回 HTTP 429 或 gRPC `RESOURCE_EXHAUSTED`，撤销本次创建的 Run 和消息记录。容量恢复后可用原 `requestId` 重试。已经执行并结束的请求只返回原结果。
- **调优**时按实例数和下游网关的并发额度设置 `KEEL_POOL_MAX`，结合排队耗时、队列深度、拒绝率和端到端 P95 调整预热线程数和队列容量。
- **取消**会向工作线程、在途 RPC 和沙箱传播。等待执行的任务和工具会释放队列名额，会话可继续发起新一轮。Docker 清理命令每条最多等待 5 秒。远端工具有独立的事务，已发出的操作仍可能完成。需要原子性的多步写入由业务方封装为一个工具，并负责幂等或补偿。

基座不自动回收遗留 Run。业务方可通过 SDK 的 `cancel(runId)` 或 `POST /api/keel/agent/stop?taskId=...` 取消运行。管理员也可在「运行记录 → 任务监控」中按状态和 Agent 排查并手动取消。跨实例取消由执行方定期检查数据库状态。允许丢失未提交的中间结果，不重放中断的循环。

### 链路监督

- **运行事件**异步记录开始与结束、排队、记忆命中、首次输出、模型、工具、记忆提交和 Hook 失败摘要。`beforeLLM` 抛错记录为 `HOOK_FAILED`，不会据此推断模型调用失败。队列满或写入失败时允许丢失事件，不影响会话提交。事件不包含正文、工具参数或凭证。
- **指标**　`keel_queue_wait` 记录从提交到执行线程接手的毫秒数，`keel_queue_depth` 记录当前实例队列长度。`keel_first_output` 记录从入队到首次可输出正文的毫秒数，按 `delivery=preview|final` 区分。默认召回选中历史、事实或情景之一即算命中。`keel_memory_hit_ratio` 为本实例启动以来的命中比例，取值 0 到 1。跨实例或按时间窗口统计时，使用 `keel_memory_recalls` 中 `result=hit` 的增量除以全部增量。
- **OpenTelemetry** 为 Run、推理步骤、默认模型、工具和 Hook 调用创建 Span。远程回调通过 gRPC 元数据传递 W3C Trace Context，SDK 在执行 Hook 期间恢复追踪上下文。业务自有模型的耗时计入 `beforeLLM`。
- **会话记录**来自已提交的问答。管理端注册概览只返回会话摘要，`GET /api/keel/admin/sessions/{conversationId}/messages` 返回最近 20 轮成功问答。管理端的会话记录不返回工具内容。业务方可通过 SDK 读取短期工具消息，正文受存储开关限制。旧库中的 `t_keel_session_messages` 停止读写，历史数据不会自动删除。

## 记忆基础设施

Keel 只运行一套 [ReAct 循环](keel-runtime/src/main/java/com/keel/runtime/AgentLoop.java)。召回、模型输入整理和记忆提案沿用同一套 Hook。基座提供默认策略，部门可以在 Hook 中直接查询 [记忆数据](keel-server/src/main/java/com/keel/memory/MemoryData.java)，自行提取、排序、压缩或过滤。

```mermaid
flowchart TD
    B[业务后端] -->|CreateSession / Query| R[ReAct 主循环]
    R --> D[默认策略]
    R -->|本地或 gRPC| H[业务 Hook]
    D --> M[记忆数据访问]
    H -->|MemoryAccess| M
    B -->|SDK 查询与维护| M
    M --> P[(PostgreSQL)]
    M -.-> K[(Redis 可选)]
    P -.-> V[pgvector 可选]
```

### 存储与隔离

默认只需 **PostgreSQL**。部门凭服务令牌访问所属 Agent。长期数据按 `agentId + userId` 隔离，短期消息再限定 `sessionId`。三个存储模块共用一次问答的执行上下文，部门无需数据库凭证，也无需计算内部 `scope`。

| 模块 | 基座负责 | 业务 Hook 可决定 |
|---|---|---|
| [ShortTermStore](keel-server/src/main/java/com/keel/memory/ShortTermStore.java) | 按完整轮次追加消息、滑动窗口、游标分页、过期和清空 | 选哪些历史、如何压缩 |
| [LongTermStore](keel-server/src/main/java/com/keel/memory/LongTermStore.java) | 保存事实和文档、记录来源、版本比较写入、失效关联数据 | 从哪些消息提取什么、何时确认 |
| [IndexStore](keel-server/src/main/java/com/keel/memory/IndexStore.java) | 按键、全文和可选向量检索，过滤失效版本 | 组合候选、排序和注入模型 |

**一次问答如何落库**

1. 受理时锁定会话。同一会话只允许一个在途 Run，不同会话可并发。短事务内按同一快照读取事实和历史，随后在事务外执行 Hook、模型及工具。
2. 成功时原子提交回答、Run 终态和一条 `t_keel_context_turn`。`generation` 是有序、允许跳号的轮次游标。用户与助手正文引用 [原始消息](keel-server/src/main/resources/runtime.sql)，中间工具调用和结果按调用 ID 成对保存。默认只留名称和 ID。显式启用 `KEEL_MEMORY_TOOL_CONTENT=true` 后，每轮最多保存 32 KiB 的完整工具交换，超出预算只保留元数据。保存的是 `afterTool` 处理后的结果，启用前需评估敏感数据。短期消息不保存系统提示和隐式推理。
3. 取消或失败不产生可召回轮次。`clearHistory` 推进会话截止位置，`KEEL_MEMORY_HISTORY_TTL` 控制新轮次的可见期（默认 `0s` 永久，可设 `30d`）。两者同时限制短期读取和跨会话情景检索，保留原始消息、已确认记忆和幂等重放。清空和显式编辑要求目标会话空闲，否则返回 `ALREADY_EXISTS`。

**长期数据如何更新**

[记忆表](keel-server/src/main/resources/memory.sql) 以 `scope + kind + key` 定位条目。`FACT` 保存文本事实，`DOCUMENT` 保存 JSON 文档，普通文本可用 JSON 字符串。文档仅在显式查询时返回。`t_keel_memory.head` 为范围内的修改分配单调版本，`t_keel_memory_item` 只更新受影响的条目。旧版事实接口比较整体版本，条目接口比较该键的版本，两个不同键可以基于同一份旧快照分别写入。

条目可注明来源 Run 和依赖的有效条目版本。来源用于追溯，依赖用于失效。改写或删除时，同一事务清除依赖旧版本的派生条目，历史和索引在读取时排除失效版本。删除后重建分配新版本。业务 Hook 读取记忆的轮次保守地依赖整份快照。

### 默认策略

[默认规则](keel-server/src/main/java/com/keel/memory/DefaultMemoryPolicy.java) 随主循环执行。进入推理前调用 `beforeRecall`，随后读取历史与默认事实，最后调用 `afterRecall`。每步仍可通过 `buildContext` 整理输入。回答定稿后，`beforeMemoryWrite` 可调整提案。已完成请求重放时不重复调用 Hook。

- 最近 6 个成功轮次中过滤失效依赖，在 `KEEL_HISTORY_BYTES` 预算内优先选择较新的完整问答，再按时间顺序排列。跳过默认事实时仍会检查历史依赖。
- 默认带入全部已确认事实，序列化上限 6,000 字节。开启情景检索后，最多补充 3 条余弦距离小于 0.35 的其他会话经历，使用 `episode:<runId>` 作为键，保留同名事实。
- 默认不生成记忆提案。业务可在本轮提供 `propose_memory` 工具，或通过 `beforeMemoryWrite` 直接提出候选。键和值必须逐字出现在当前问题中。提案只随成功问答保存，管理员确认后才写入长期事实。部门主动编辑事实使用下文的独立 SDK 方法。

### 可选存储

- [Redis](keel-server/src/main/java/com/keel/memory/HistoryCache.java)　设置 `KEEL_MEMORY_REDIS=true` 和 `SPRING_DATA_REDIS_URL`。缓存按环境、用户与 Agent 范围、会话分键，10 分钟后过期。命中时核对事实版本和可见 Run 列表。缓存过期、失效或不可用时回源 PostgreSQL。
- [pgvector](deploy/episodes.sql)　在初始化基础表后执行脚本，设置 `KEEL_EMBEDDING_URL` 和 `KEEL_EMBEDDING_MODEL`。只使用可信的内部 OpenAI 兼容 embeddings 接口。两个开关独立，默认均关闭。
  - `KEEL_MEMORY_EPISODES=true` 允许发送检索问题和可索引的成功问答。跳过默认召回、依赖待确认提案或整份快照的轮次不新建情景索引。工具消息不参与向量化。
  - `KEEL_MEMORY_ITEM_VECTORS=true` 允许发送语义查询和**所有现存及新增**的长期条目，包括文档。启用前核对数据范围。
- 精确和全文查询直接读取 PostgreSQL 当前数据。[向量索引](keel-server/src/main/java/com/keel/memory/VectorIndex.java) 在提交后异步生成，查询核对范围、版本和模型。后台分批清理失效情景、补齐漏写和模型切换后的索引。向量不可用时语义候选为空，原始数据仍可查询。切换模型请更新模型名，所有实例保持一致。

## 从旧版升级

新库自动建表。已有库先备份，等待在途 Run 结束并停服。基于此前版本的安装执行一次 [注册表迁移](deploy/upgrade-registration.sql)。脚本保留 Agent ID、部门、当前远程地址、会话、记忆和审计，移除旧的发布表和状态字段。旧注册权限按原管理权限迁移。升级后所有登记的 Agent 均可被所属部门调用。请在切换前核对部门访问范围，更新远程 SDK，并在恢复流量前按部门与地址重新写入回调凭证。业务提示词、工具选择移至 Hook。

更早的安装如仍有实例注册表、`t_keel_memory_change`、`t_keel_memory.facts`，按实际起点先依次执行 [服务绑定](deploy/upgrade-hooks.sql)、[记忆结构](deploy/upgrade-memory.sql)、[记忆条目](deploy/upgrade-memory-items.sql) 迁移。已有向量库先关闭两个向量开关，基础表初始化后重跑 [向量脚本](deploy/episodes.sql)。

## 本地验证

使用 JDK 17 和 Docker Compose。集成测试使用临时 PostgreSQL schema 和测试模型，无需外部模型密钥。

```sh
docker compose up -d --wait postgres
./mvnw clean verify

# 可选，验证真实容器沙箱
docker pull alpine:3.21
./mvnw clean verify -Dkeel.docker.tests=true

# 可选，验证旧库迁移和向量补建。测试会自动创建并销毁独立数据库容器
docker pull pgvector/pgvector:pg16
./mvnw clean verify -Dkeel.vector.tests=true
```

本地启动前设置 `KEEL_ADMIN_TOKEN` 和 `KEEL_MASTER_KEY`。首次可分别用 `openssl rand -hex 32` 和 `openssl rand -base64 32` 生成，已有加密凭证的环境须复用原主密钥。使用默认模型时配置 `KEEL_MODEL_URL`、`KEEL_MODEL` 和 `KEEL_MODEL_KEY`。

```sh
java -jar keel-server/target/keel-server-0.1.0.jar
```

默认 HTTP 监听 `127.0.0.1:8088`，gRPC 监听 `127.0.0.1:9095`。可访问[健康检查](http://127.0.0.1:8088/api/keel/health)。如需查看追踪和指标，先执行 `docker compose --profile observe up -d --wait`，启动 Server 前设置 `KEEL_OTLP_URL=http://127.0.0.1:14318`，再打开 [Grafana](http://127.0.0.1:13000)。
