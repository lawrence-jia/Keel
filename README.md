# Keel

Keel 是企业内部共享的 Agent 运行基座。业务后端负责用户认证、业务授权、领域检索和问题拼接。Keel 接收 **`userId + agentId + sessionId + query`**，运行固定的 ReAct 循环，管理会话、记忆和执行轨迹。不同部门独立发布 Agent，按需扩展 Hook。

[业务接入](#业务接入) · [L1 记忆数据管理层](#l1-记忆数据管理层) · [L2 记忆中心](#l2-记忆中心) · [L3 默认策略](#l3-默认策略) · [本地验证](#本地验证)

## 记忆架构

默认只需 **PostgreSQL**。每次请求由 [L2 记忆中心](keel-server/src/main/java/com/keel/memory/MemoryCenter.java) 在进程内组装检索与加工步骤，[L1 数据层](keel-server/src/main/java/com/keel/memory/MemoryData.java) 管理快照、提交与可选索引。部门可直接使用 [Java SDK](keel-client)，按需实现 Hook。Redis 和 pgvector 均默认关闭。

```mermaid
flowchart TD
    B[部门后端] -->|CreateSession / Query| R[Keel Runtime · 固定 ReAct 循环]
    R -->|运行时记忆 SPI| C[L2 记忆中心 · 检索与加工]
    C -->|默认步骤| D[L3 默认策略]
    C -->|开放 SPI · 本地或 gRPC| H[本部门可选 Hook]
    C -->|读快照 / 提交变更| S[L1 记忆数据管理层]
    S --> P[(PostgreSQL)]
    P -.-> V[pgvector · 可选扩展]
    S -.-> K[(Redis · 可选缓存)]
```

| 层次 | 负责回答的问题 | 边界 |
|---|---|---|
| L1 数据管理 | 哪些数据可读，哪个版本有效，如何安全提交？ | 处理隔离、事务、版本和索引，隐藏物理存储 |
| L2 记忆中心 | 何时检索，调用哪些处理器，结果交给谁？ | 装配并执行两条记忆流水线，统一校验结果 |
| L3 默认策略 | 默认带入哪些历史和事实，如何形成提案？ | 提供可替换的简单规则 |
| 部门实现 | 哪些信息对本业务有意义？ | 只实现所需的召回、加工或上下文 Hook |

## L1 记忆数据管理层

### 数据归属与读写

Keel 根据部门服务凭证确定调用范围，根据三个 ID 定位数据。长期记忆按 `agentId + userId` 隔离，短期历史再限定 `sessionId`。同一用户的不同 Agent 互不共享记忆。业务方无需计算内部的 `scope`、传版本号或连接基座数据库。

| 数据 | 当前存储 | 读写规则 |
|---|---|---|
| [会话与消息](keel-server/src/main/resources/runtime.sql) | `t_keel_session`、`t_keel_message` | 会话绑定用户和 Agent。正文只存一份 |
| 执行记录 | `t_keel_run` | 用 `runId` 关联消息、发布版本与终态。只有成功轮次可供召回 |
| [短期上下文](keel-server/src/main/resources/memory.sql) | `t_keel_context_turn` | 按 `run_id` 引用问答，记录召回时的版本、依赖、统计及可选提案 |
| 长期事实 | `t_keel_memory` | 每个 `scope` 保存一份 JSONB 快照。整体版本 `head` 控制并发更新，每个键的版本用于判断依赖是否有效 |

1. **读快照。** [MemoryStore](keel-server/src/main/java/com/keel/memory/MemoryStore.java) 在只读 `REPEATABLE READ` 事务内读取长期事实和会话历史。空范围按版本 0 处理，读取不建行、不加行锁。调用模型或远程 Hook 时不占用该事务。
2. **提交问答。** 回答、上下文记录与 Run 成功状态在同一个事务内提交。取消、超时或提交失败时一起回滚。普通问答不修改长期事实，不同会话可并发执行。
3. **修改事实。** 首次写入靠唯一键防止覆盖，后续按 `head = expected` 更新。并发冲突返回 `409 MEMORY_CONFLICT`。删除最后一个键也保留版本号，防止同名事实重建后旧依赖重新生效。
4. **检查依赖。** 每轮记录当时接触的默认事实版本，并继承所选历史的依赖。下次召回跳过依赖失效的整轮问答。即使本轮跳过默认事实，也检查历史依赖。

例如，会话 A 先讨论出差，随后用户新增“币种为港元”，会话 B 读取该事实生成报价。删除币种后，A 早先的对话仍可召回，B 的报价保留在原始消息里。即使 B 在删除后才提交，旧报价也不会通过默认历史再次进入模型。

失效判断以本轮接触过的事实为准，可能排除未直接引用该事实的回答。删除事实不会抹除原始消息、撤回在途回答，或过滤业务方重新提供的文本。

### 历史清理与可选存储

L1 以 PostgreSQL 的已提交记录为准。短期历史支持按会话查询、追加和清理。清理时记录会话的历史截止位置，后续只召回该位置之后的轮次，保留原始消息和跨会话事实。清理与新 Run 的受理共用会话锁。存在在途 Run 时返回冲突，空闲时可重复清理。清理也会排除该会话截止位置之前的情景来源，不追溯修改其他会话。

| 组件 | 何时引入 | 一致性与故障处理 |
|---|---|---|
| Redis | 压测确认活跃会话反复读取历史成为瓶颈时 | 缓存按会话隔离的历史窗口及依赖。提交成功后更新或失效，读取时核对整个窗口的成功 Run ID、顺序和事实版本。过期、版本不符或不可用时回源 PostgreSQL |
| pgvector | 需要按当前问题找回跨会话的相关经历时 | 在 PostgreSQL 内为情景记录关联来源 Run、内容版本和向量。先限定用户与 Agent，再按相似度取候选。过滤失效来源，向量不可用时保留精确事实和有效历史 |

**部署选项**由基座运维配置，业务请求与发布结构保持不变。

- [Redis](keel-server/src/main/java/com/keel/memory/HistoryCache.java) 启用 `KEEL_MEMORY_REDIS=true`，设置 `SPRING_DATA_REDIS_URL`。缓存按环境、用户与 Agent 范围、会话分键，有效期 10 分钟。缓存只包含可重建的问答窗口和依赖，不包含最终提示词。清理立即阻断召回，缓存副本按 TTL 到期。
- [情景检索](keel-server/src/main/java/com/keel/memory/EpisodeIndex.java) 在支持 pgvector 的 PostgreSQL 完成基础建表后执行 [episodes.sql](deploy/episodes.sql)。设置 `KEEL_MEMORY_EPISODES=true`、`KEEL_EMBEDDING_URL` 和 `KEEL_EMBEDDING_MODEL`。URL 指向可信的内部 OpenAI 兼容 embeddings 接口，启用后会传入问题及用于索引的成功问答。默认不回填旧数据。
- 情景以来源 Run 去重，记录原轮次的 `generation`、模型和向量。只检索其他会话中依赖仍有效的成功轮次。余弦距离低于 0.35 的候选最多取 3 条，问答各截取前 300 个字符，以 `episode:<runId>` 交给 `afterRecall`，不覆盖同名事实。跳过默认召回时不查询或生成情景，含未确认提案依赖的轮次不建索引。

## L2 记忆中心

### 两层 SPI

| 契约 | 定义方 → 实现方 | 入口 |
|---|---|---|
| 运行时记忆 SPI | Keel Runtime → 记忆中心 | 通过 [MemoryContextEngine](keel-api/src/main/java/com/keel/api/MemoryContextEngine.java) 的召回与提交边界。L2 接收本轮上下文和问题，返回历史、事实及内部依赖 |
| 业务扩展 SPI | 记忆中心 → 部门实现 | 复用 [SDK Hook](keel-client/src/main/java/com/keel/client) 和 [gRPC 契约](keel-api/src/main/proto/hooks.proto)。部门只接收当前阶段需要的数据，返回候选、变更或跳过决定 |

**业务方间接使用 L1。** 例如，部门可以把 `afterRecall` 收到的事实与自己的数据合并，再用 `beforeMemoryWrite` 返回提案。L2 负责校验，L1 负责持久化。部门无需实现内部 SPI、维护另一套记忆库或获得数据库凭证。

[执行引擎](keel-server/src/main/java/com/keel/HostedAgentExecutionEngine.java) 为每个 Run 调用一次 `open`。[AgentLoop](keel-runtime/src/main/java/com/keel/runtime/AgentLoop.java) 推进 ReAct，进入推理前调用 `recall`，每一步仍由 `buildContext` 整理消息。回答定稿后，`prepare` 返回随成功事务执行的本地写入动作。记忆 Hook 只由 L2 调用。

### 检索与加工两条流水线

L2 复用 Agent 的发布记录和本轮 Hook 表。每个 Run 固定 `releaseId`，根据发布配置和已发现的实现生成检索、加工两份有序步骤清单。两条流水线共用执行器，按顺序执行已选步骤，复用现有 Hook 契约校验返回动作。业务方无需提交步骤编号、Hook 清单或额外配置文件。

| 时机 | 处理步骤 | 结果 |
|---|---|---|
| 检索，进入推理前同步执行一次 | `beforeRecall` → L1 读取有效历史与可选默认事实 → 可选情景召回 → `afterRecall` 聚合或过滤 | 将历史和选中的记忆交给主循环，依赖版本只在 Keel 内部流转 |
| 加工，回答定稿后、提交前 | 接收问题、最终回答与可选提案 → `beforeMemoryWrite` 调整或丢弃提案 → 校验 → L1 随问答提交 | 记录本轮上下文和待确认提案，不自动覆盖长期事实 |
| 加工，成功提交后可选执行 | 从已提交的 Run 生成情景记录或向量，按来源 Run 和处理步骤去重，写入前复核来源版本 | 派生数据可重建，失败不改变本轮终态。失败、取消和超时的 Run 不触发提交后加工 |

**执行边界。** 业务回调在数据库事务外执行。提交前 Hook 可以修改待写内容，无法预知提交结果。已发现的回调一旦失败，本轮终止。重放已完成的请求直接返回原结果，不重复执行流水线。提交后任务使用进程内有界队列，队列满或进程退出可能丢失派生更新，后续读请求始终以 PostgreSQL 为准。

### 两条链路独立选择模式

下表是接入方式与现有 Hook 的对应关系。Default、Hybrid、Open 用于描述行为，无需在发布体中新增 `mode` 字段。

| 模式 | 检索 | 加工 |
|---|---|---|
| Default 默认 | 使用有效历史与已确认事实 | 记录成功问答，按开关保留提案 |
| Hybrid 混合 | `afterRecall` 基于默认事实合并或过滤，返回完整结果 | `beforeMemoryWrite` 保留、替换或丢弃提案 |
| Open 自定义 | `beforeRecall` 提供自有事实并跳过默认长期召回 | 由部门管理自己的长期记忆，关闭默认提案，依据成功结果自行加工 |

例如，部门可以选择自定义召回，同时沿用默认写入。三种模式都保留基座的会话隔离、原始问答和运行状态。自定义长期召回仍保留有效短期历史。当前 SDK 没有提交成功后的写入 Hook，业务方可从 `execute` 取得成功结果和 `runId`。

## L3 默认策略

[DefaultMemoryPolicy](keel-server/src/main/java/com/keel/memory/DefaultMemoryPolicy.java) 只提供基础规则，默认路径不依赖额外模型。

- **短期历史**取最近 6 个成功轮次，过滤无效依赖，在 10,000 字节预算内优先选择较新的完整问答，再按时间顺序排列。
- **长期事实**默认带入全部已确认键值，序列化后总计最多 6,000 字节。当前不做自动摘要、语义排序或自动遗忘。
- **记忆提案**默认关闭。开启 `config.enableMemoryProposals` 后，`propose_memory` 或业务 Hook 可以产生一条提案。键和值必须出现在当前问题中。提案及继承它的轮次只在原版本有效。当前确认和编辑入口位于[管理端](keel-server/src/main/java/com/keel/AdminController.java)，部门无需持有管理员凭证。

## 业务接入

### 1. 申请 Agent

业务应用引入 `com.keel:keel-client:0.1.0`，本地可先执行 `./mvnw -pl keel-client -am install`。以下 HTTP 请求使用 `Authorization: Bearer <token>`，管理令牌、部门服务令牌和回调令牌各自独立。

1. 管理员通过 `PUT /api/keel/admin/departments/{departmentId}/token?publish=true` 签发部门服务令牌，交付 `data.token`。省略 `publish=true` 时只有调用权。重复签发会轮换令牌，同路径 `DELETE` 可撤销。
2. 部门用有发布权的令牌调用 `POST /api/keel/agents`，提交 `{"departmentId":"team-a","name":"部门助手"}`，保存返回的 `data.agentId`。一个部门可注册多个 Agent，升级沿用原 ID。
3. 只使用默认记忆时直接进入[发布步骤](#3-发布-agent)。需要自定义时，在部门应用内实现选定的 Hook。

### 2. 按需扩展记忆

以下示例在默认召回后过滤一项事实。本轮使用过滤后的结果，数据库中的事实保持原样。Spring 应用只需注册一个 Bean，其他步骤沿用默认实现。

```java
import com.keel.client.AfterRecallHook;
import com.keel.hook.*;
import org.springframework.stereotype.Component;

@Component
final class FilterFacts implements AfterRecallHook {
    @Override
    public HookReply execute(ExecutionContext ctx, Facts facts) {
        return HookReply.newBuilder().setAction(Action.MODIFY)
                .setFacts(facts.toBuilder().removeValues("内部备注"))
                .build();
    }
}
```

| 需要改变的行为 | 实现接口 | 输入与返回 |
|---|---|---|
| 使用部门自己的长期记忆 | `BeforeRecallHook` | 接收 `Question`，用当前问题检索，返回 `SKIP + Facts`。即使返回空集合也跳过默认事实 |
| 增补或过滤默认事实 | `AfterRecallHook` | 接收 `Facts`，返回 `MODIFY + Facts`。返回值会替换原集合，需要保留的键应一并返回 |
| 调整提案 | `BeforeMemoryWriteHook` | 接收 `MemoryWrite`，开启提案后可返回 `MODIFY + Proposal`。返回 `SKIP + discardProposal=true` 只丢弃提案 |
| 只调整本轮模型输入 | `BuildContextHook` | 接收 `Messages`，返回 `MODIFY + Messages`，不改写原始消息 |

以上接口均可返回 `KeelHooks.proceed()` 沿用原结果。SDK 通过 `ExecutionContext` 提供三个 ID、部门、请求、Run、追踪与发布标识、当前步数和剩余时间。共享 Bean 不保存会话状态。一个服务提供多个 Agent 时，在每个实现上覆写 `agentId()` 指定归属。

#### 远程服务配置

跨 JVM 时，在部门的 Spring Boot 服务中配置以下属性。SDK 自动发现实现并启动 [HookService](keel-client/src/main/java/com/keel/client/HookService.java)。

```properties
keel.hooks.agent-id=agt_demo
keel.hooks.port=9443
keel.hooks.version=1
keel.hooks.token=${KEEL_CALLBACK_TOKEN}
keel.hooks.cert=/etc/keel/cert.pem
keel.hooks.key=/etc/keel/key.pem
```

- 部门生成独立回调令牌，例如 `openssl rand -hex 32`。管理员通过 `PUT /api/keel/admin/hook-services` 绑定 `departmentId`、`hookAddress`、`serviceVersion` 和 `token`。Keel 按环境、部门、地址和版本加密保存凭证。发布和问答均不传回调令牌。
- 使用稳定的 DNS 服务名和端口，TLS 证书须匹配服务名且受 Keel 信任。仅在 `KEEL_ENVIRONMENT=local` 时允许绑定 `127.0.0.1:端口` 明文联调。Keel 对外跨主机提供 gRPC 时配置 `KEEL_GRPC_BIND`、`KEEL_GRPC_CERT` 和 `KEEL_GRPC_KEY`。
- 普通 Java 可在 `META-INF/services/com.keel.client.AfterRecallHook` 声明带公开无参构造方法的实现类，通过 `KeelHooks.discover(agentId)` 加载，再创建 `new HookService(hooks, port, version, token, certFile, keyFile)`，退出时关闭。每个实现只选 Spring 或 Java SPI 之一。
- 同 JVM 的可信实现随基座部署，使用同一套接口和发现规则，无需监听端口。Keel 不托管或动态加载业务 JAR。

### 3. 发布 Agent

调用 `POST /api/keel/releases`，将示例中的 `agt_demo` 换成申请到的 ID。部署方式决定如何调用 Hook，记忆模式取决于业务实现。使用默认模型前须由基座配置模型服务。

| 部署方式 | 发布体示例 |
|---|---|
| 默认实现，无回调 | `{"agentId":"agt_demo","config":{"model":"default"}}` |
| 部门独立服务 | `{"agentId":"agt_demo","hookAddress":"team-a-hooks.team-a.svc:9443","serviceVersion":"1","config":{"enableMemoryProposals":true}}` |
| 同 JVM，仅管理员 | `{"agentId":"agt_demo","localHooks":true}` |

记录 `data.releaseId`，确认 `data.status = READY` 且 `data.active = true`。本地发布检查绑定与工具实现，远程发布检查配置和回调凭证，真实能力在 Run 开始时发现。可用 `GET /api/keel/releases/{releaseId}` 查询状态，通过 `POST /api/keel/releases/{releaseId}/rollback` 重新发布历史版本。

### 4. 创建会话并问答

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
| `query(...)` | 读取事件流。从 `meta` 事件的 `getResult().getRunId()` 获取运行标识，终止事件提供完整结果 |
| `clearHistory(userId, agentId, sessionId)` | 清理当前会话的短期历史。在途时返回 `ALREADY_EXISTS`。保留原始消息、长期事实与已完成请求的重放结果 |
| `cancel(runId)` | 显式取消本部门的运行。重复取消不改变终态，断开连接不会自动取消 |

[Query 协议](keel-client/src/main/proto/keel.proto) 只含四个业务字段，服务凭证和 `requestId` 通过 RPC 元数据传递。四参数调用自动生成请求 ID。需要重试时，从首次调用起使用 `execute(..., requestId)` 或 `query(..., requestId)`。相同提交复用同一 ID，在途时返回冲突，结束后重放原结果和追踪 ID。鉴权、请求拒绝和网络错误由 gRPC 返回 `StatusRuntimeException`。

### 5. 验证接入

- **短期隔离**　在原会话追问，再用同一用户与 Agent 新建会话。新会话的短期历史应为空，原会话仍能续聊。调用 `clearHistory` 后用新请求 ID 追问，确认不再带入旧历史。
- **长期共享**　开启提案后，使用支持工具调用的模型请求“请记住币种为港元”。产生提案后，由管理员在 `GET /api/keel/admin/overview` 找到对应 `scope`，通过 `GET /api/keel/admin/memory?scope=...` 查看待确认项，向 `POST /api/keel/admin/memory/confirm` 提交 `scope`、`conversationId` 和 `requestId`。确认后在新会话检查召回结果。
- **自定义过滤**　为测试用户准备“内部备注”事实，启用上面的 Hook。检查本轮传入模型的事实已移除该键，管理端原值仍在。

## 运行时与扩展

[API](keel-api) 定义消息与契约，[Runtime](keel-runtime) 推进固定循环，[Server](keel-server) 负责接入、执行和持久化。Keel 校验服务凭证与数据归属，直接用业务后端传入的 `userId` 定位数据，不校验终端用户登录态。禁止 Agent 互调和跨部门直接复用业务实现。

### Hook 的发现与调用

1. 受理请求时固定发布清单。系统提示、服务绑定、记忆提案开关和工具范围在本轮保持一致。发布或回滚只影响新请求，停用和下架仍在工具分发与提交前检查。
2. [SDK](keel-client/src/main/java/com/keel/client/KeelHooks.java) 启动时按 Agent 和接口建立索引。同 JVM 直接查找本地对象。跨 JVM 由基座对逻辑地址调用一次 `Describe`，不传用户消息。DNS 解析、实例发现与流量分配交给企业基础设施。
3. 基座为本轮建立只读 Hook 表，每到一个节点只查表，命中才调用对象或发起 `Invoke`。未实现的可选 Hook 沿用默认步骤。发现失败、缺少必需工具、调用异常或返回非法动作均终止本轮。自定义模型失败时不转发给默认模型，工具超时不自动重试。
4. 下一轮重新发现能力。同一地址和版本下增删可选实现无需重启基座，服务各副本须提供一致能力。注册和发布均无需提交 Hook 清单，无心跳和实例目录。

[HookChannels](keel-server/src/main/java/com/keel/HookChannels.java) 按服务名和端口复用 Channel。凭证、Agent、版本、追踪信息与截止时间按 RPC 设置。每分钟检查空闲通道，默认 5 分钟后可回收，支持 `KEEL_HOOK_CHANNEL_IDLE`。

### ReAct 循环与 Hook 契约

| 时机 | Hook | 行为 |
|---|---|---|
| 开始 | `onRunStart` | 为本轮追加系统指令 |
| 进入推理前 | `beforeRecall`、`afterRecall` | 提供、补充或过滤长期事实 |
| 每步准备 | `buildContext` | 整理消息、应用 Skill |
| 模型调用 | `beforeLLM`、`afterLLM` | 调整输入、提供自有模型结果或修改输出 |
| 工具调用 | `beforeTool`、`executeTool`、`afterTool` | 调整请求、执行部门工具、整理结果 |
| 提交前 | `finalizeAnswer`、`beforeMemoryWrite` | 整理回答、调整或丢弃提案。v1 保留 `onRunFinish` 字段兼容旧 SDK |

[动作契约](keel-runtime/src/main/java/com/keel/runtime/HookContract.java) 中，`CONTINUE` 沿用当前输入，`MODIFY` 替换阶段数据，`SKIP` 提供替代结果或跳过提案。开始、召回、上下文和模型阶段还可返回 `TERMINATE` 与回答，直接进入收尾。需要补充信息时把追问作为正常回答提交，用户回复后在同一会话发起新 Run。

- **模型**　`beforeLLM` 返回 `SKIP + ModelResult` 可跳过当步默认模型，两种输出都经过 `afterLLM`。默认适配器仅在实际调用前按 `KEEL_MAX_INPUT_BYTES`（默认 64,000）裁剪完整历史轮次。单次 Hook 输入、输出各限 4 MiB。
- **工具**　在发布体的 `tools` 中声明 `name`、`description`、`inputSchema`，实现 [ExecuteToolHook](keel-client/src/main/java/com/keel/client/ExecuteToolHook.java) 的 `name()` 和 `execute(...)`，返回 `SKIP + toolResult`。工具名限定在本 Agent 的发布版本内。基座校验工具范围与参数，改写后重新校验，保留调用 ID 和隔离要求。同一 Run 拒绝重复的调用 ID。
- **运行环境**　会话不绑定实例、线程或容器。普通问答由预热线程池承接，仅隔离脚本按需申请沙箱，用后释放。只有管理员可启用 `config.sandboxShell`，沙箱不可用时禁止降级到宿主机。

### 执行与回收

同一会话只允许一个在途 Run。[RunContext](keel-runtime/src/main/java/com/keel/runtime/RunContext.java) 统一传递截止时间和取消状态。

- **入队**时若线程和队列均已满，Keel 返回 `RESOURCE_EXHAUSTED`，撤销本次创建的 Run 和消息记录。容量恢复后可用原 `requestId` 重试。已经执行并结束的请求只返回原结果。
- **取消**会向工作线程、在途 RPC 和沙箱传播。会话可继续发起新一轮。远端工具有独立的事务，已发出的操作仍可能完成。需要原子性的多步写入由业务方封装为一个工具，并负责幂等或补偿。

每个 Run 从 `RUNNING` 进入 `SUCCESS`、`FAILED`、`CANCELLED` 或 `TIMEOUT` 之一。进程异常退出后，任意实例可在截止时间到期时回收遗留 Run。通过 SDK 的 `cancel(runId)` 或兼容的 `POST /api/keel/agent/stop?taskId=...` 取消运行，跨实例取消由执行方定期检查数据库状态。允许丢失未提交的中间结果，不重放中断的循环。

### 链路监督

- **运行事件**只在 Run 开始与结束、模型、工具、记忆提交和 Hook 失败时异步写入摘要。`beforeLLM` 抛错记录为 `HOOK_FAILED`，不会据此推断模型调用失败。队列满或写入失败时允许丢失事件，不影响会话提交。事件不包含正文、工具参数或凭证。
- **OpenTelemetry** 为 Run、推理步骤、默认模型、工具和 Hook 调用创建 Span。远程回调通过 gRPC 元数据传递 W3C Trace Context，SDK 在执行 Hook 期间恢复追踪上下文。业务自有模型的耗时计入 `beforeLLM`。
- **会话记录**来自已提交的问答。管理端注册概览只返回会话摘要，`GET /api/keel/admin/sessions/{conversationId}/messages` 返回最近 20 轮成功问答。系统提示、工具调用和中间结果只参与本轮推理，Keel 不再保存整段推理快照。旧库中的 `t_keel_session_messages` 停止读写，历史数据不会自动删除。

## 从旧版升级

新库启动时自动建表。已有库先备份，等待在途 Run 结束并停止旧进程。以下脚本均只执行一次，按原版本选择起点。

1. 仍使用 SDK 实例注册方案时，先执行 [服务绑定升级脚本](deploy/upgrade-hooks.sql)，后续按稳定服务名重新发布旧远程绑定。已有 DNS 逻辑地址可沿用。
2. 使用旧记忆表 `t_keel_memory_change` 的库执行 [记忆与工具升级脚本](deploy/upgrade-memory.sql)，再启动新版 Keel。脚本保留原始消息、运行、凭证、长期事实和发布记录，去掉旧请求 ID 的内部前缀，移除重复的问答副本及旧授权表。曾改写或删除过事实的范围无法可靠还原旧依赖，保留原始对话，从新轮次重建短期上下文。
3. 启动时自动为会话添加 `context_cutoff`，默认保留已有历史。自定义内部 `MemoryContextEngine` 需将旧 `load/commit` 迁移到 `open` 返回的 `RunMemory`。仅实现业务 Hook 的应用无需改动。使用 `clearHistory` 需同步升级 SDK 与服务端。
4. 旧版含非空 `mcpCode` 的发布和同 JVM 绑定会停用。前者须审核工具范围后按通用工具重新发布，后者由管理员核实本地实现后重新发布。新 SDK 的结构化结果和取消 RPC 需要新版服务端。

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
