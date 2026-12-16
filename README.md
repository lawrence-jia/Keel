# Conductor

Conductor 是企业内部共享的 Agent 运行基座。部门通过管理接口申请稳定的 `agentId`，配置 Agent，按需发布自定义 Java 模块。基座统一承接调用流量，管理身份、权限、会话、记忆和执行过程。

**业务应用在调用前完成资源授权、数据筛选和输入拼接。每轮只向基座提交三个 ID 和一条最终 query。**

```java
client.query(userId, agentId, sessionId, query);
```

> **实现状态**　本文描述选定的 Koupleless 目标架构。仓库已有 Java 17、Spring Boot 3.5.7、HTTP/SSE 问答、执行引擎和持久化能力。Koupleless 集成、平台分配 Agent ID、模块发布管理和调用 SDK 尚待实现。下文的管理 API、状态、Java 接口和响应均为设计示例，不能直接用当前服务联调。

## 业务方接入路线

| 阶段 | 业务方操作 | 完成标志 |
| --- | --- | --- |
| 申请 | 使用企业身份在管理控制台或管理 API 创建 Agent | 拿到平台分配的 `agentId`，状态为 `CREATED` |
| 定义 | 配置默认能力，或实现自定义 Java 扩展并打包 | 获得可发布的配置版本或模块制品 |
| 提交发布 | 指定目标环境、版本和 Agent 绑定关系 | 拿到 `releaseId`，可以跟踪本次发布 |
| 注册 | 基座解析配置，或安装模块并发现 Agent Bean | 目标实例已校验并登记可执行对象，尚未接流量 |
| 上线 | 基座检查就绪状态，切换路由 | 对应发布为 `READY`，目标版本可接收授权请求 |
| 调用 | 应用构造最终 query，使用原 `agentId` 发起多轮请求 | 收到本轮结果，可继续会话 |

只使用默认能力时，申请、配置和首次发布可以在控制台一次完成，业务方无需编写 Java 代码。需要替换任意能力时，再为同一个 `agentId` 发布模块。所有 Agent 使用相同的调用接口和执行循环。

## 基座架构

```mermaid
flowchart TB
    Dev[部门开发者或 CI] -->|申请与发布| Admin[Conductor 管理接口]
    Dev -->|上传模块| Repo[(制品仓库)]
    Admin -->|记录归属、版本和目标环境| DB[(Conductor 数据库)]
    Admin -->|下发发布任务| Loader
    Repo -->|按摘要获取制品| Loader
    App[上层业务应用] -->|三个 ID 和 query| Entry
    subgraph JVM [Conductor 实例 · 同一 JVM]
        Entry[调用入口与权限校验] --> Registry[本地 Agent 注册表]
        Registry --> Runtime[Agent 执行引擎]
        Loader[Koupleless 模块管理] --> A[模块 A · 独立 Spring 容器]
        Loader --> B[模块 B · 独立 Spring 容器]
        A -->|发现并绑定| Registry
        B -->|发现并绑定| Registry
        Runtime -->|调用已绑定的 Java 接口| A
        Runtime -->|调用已绑定的 Java 接口| B
        Runtime --> Default[默认记忆、上下文、模型与工具能力]
    end
    Runtime -->|会话、消息与任务| DB
    Default -->|记忆与快照| DB
    Runtime -->|进度与结果| App
```

[Koupleless](https://github.com/koupleless/koupleless) 管理模块装载、启动和卸载。每个业务模块有独立的 ClassLoader 和 SpringContext。Conductor 管理 Agent 身份、发布记录、Bean 绑定、流量切换和运行数据。一个基座实例可以装载多个部门模块，一个模块可以提供多个 Agent。

| 通信场景 | 方式 | 传递的信息 |
| --- | --- | --- |
| 申请与授权 | 控制台或 HTTPS 管理 API | 可信操作者身份、所属部门、名称、描述和授权关系 |
| 提交发布 | CI 或控制台调用管理 API | 环境、配置版本或制品引用、摘要、Agent 与模块内入口的绑定 |
| 部署模块 | 发布系统调用 Koupleless 部署能力 | Ark Biz JAR、模块名称和版本、目标实例 |
| 注册与执行 | 同 JVM 生命周期通知、跨模块服务发现和 Java 方法调用 | 模块名、版本、Bean 名及共享接口引用 |
| 业务调用 | 目标为 Client SDK / gRPC，保留 HTTP/SSE 适配 | 四个业务参数。凭证、幂等标识和追踪信息由传输层处理 |

业务应用可独立部署。只有需要在基座中运行的扩展代码才打成模块。模块与基座共享 JVM 资源，类加载隔离无法阻止失控线程或内存耗尽。平台只加载经过授权和校验的内部制品，外部客户通过上层业务应用访问。

## 1. 申请稳定的 agentId

部门开发者使用企业身份登录控制台，选择有创建权限的部门，填写名称和描述。控制台与自动化脚本使用同一个管理接口。

```http
POST /api/conductor/agents
Authorization: Bearer <developer-token>
Content-Type: application/json

{
  "departmentId": "team-17",
  "name": "写作助手",
  "description": "根据业务方提供的内容生成和修改文本"
}
```

Conductor 校验操作者在该部门的创建权限，生成全局唯一 ID，持久化 Agent 归属和创建记录，返回以下结果。

```json
{
  "agentId": "agt_8f3a2c91",
  "status": "CREATED"
}
```

业务方将返回的 ID 保存到应用配置和发布配置中，后续也可从控制台查回。展示名称、Bean 名、模块名和版本都可以调整，`agentId` 在升级和回滚时保持稳定。持有 ID 不代表具有发布权或调用权。

## 2. 定义 Agent

### 使用基座默认能力

业务方填写系统提示词并选择有权使用的模型。发布配置时，基座为该 ID 构建默认 Agent 实例，完成与模块相同的注册和就绪检查。以下为首次发布的示例。

```http
POST /api/conductor/releases
Authorization: Bearer <publisher-token>
Content-Type: application/json

{
  "environment": "test",
  "agentId": "agt_8f3a2c91",
  "config": {
    "systemPrompt": "依据给定事实起草简洁、准确的文本。",
    "model": "default"
  }
}
```

### 按需提供 Java 扩展

需要自定义行为时，业务方创建 Koupleless 模块，依赖由基座提供的 `conductor-api`。共享接口和跨模块传递的数据类型由基座统一加载，模块构建时排除重复副本。部门内部的实现类和私有依赖留在模块内。

下面沿用已申请的写作助手，只替换推理上下文。模块声明稳定的 Bean 名，平台 ID 由发布配置绑定，代码中无需硬编码。

```java
@Component("writingAgent")
public final class WritingAgent extends AbstractAgent {
    @Override
    public String systemPrompt() {
        return "依据给定事实起草简洁、准确的文本。";
    }

    @Override
    public List<AgentMessage> context(AgentTurnContext ctx, List<AgentMessage> messages) {
        var view = new ArrayList<>(messages);
        view.add(0, AgentMessage.system("保留原文中的日期和数字。"));
        return view;
    }
}
```

| 能力 | 默认行为 | 业务方可替换的部分 |
| --- | --- | --- |
| Memory | 召回已确认事实，保存待确认候选 | `memory()` 中的召回和提议策略 |
| Context | 根据历史、事实和本轮消息生成推理输入 | `context()` 筛选、重排或压缩本次输入 |
| Messages | 基座保存消息并检查版本 | 生命周期钩子通过 `MessageOperations` 受控操作消息 |
| Tools、MCP、Skill | 使用已配置和获授权的能力 | `tools()`、`mcpSubscriptions()`、`skills()` |
| 模型与单步行为 | 由基座执行模型和工具循环 | `model()`、`nextStep()`、`afterModel()` |

扩展只影响对应 Agent。基座始终校验调用者身份、资源授权、数据归属和运行限制。Agent Bean 可并发复用，用户会话数据通过本轮上下文和基座存储访问，避免保存在实例字段里。

## 3. 构建并提交发布

业务方按 [Koupleless 模块开发指南](https://koupleless.io/docs/quick-start/module_dev/) 配置模块启动类、模块名、版本和构建插件。在模块工程执行以下命令。

```sh
mvn clean package
```

构建产物示例为 `target/writing-module-1.1.0-ark-biz.jar`。CI 将产物上传到内部制品仓库，记录不可变的制品地址和 SHA-256 摘要，再向 Conductor 提交发布单。

```http
POST /api/conductor/releases
Authorization: Bearer <publisher-token>
Content-Type: application/json

{
  "environment": "test",
  "moduleName": "writing-module",
  "moduleVersion": "1.1.0",
  "artifact": "repo://team-17/writing-module/1.1.0/writing-module-1.1.0-ark-biz.jar",
  "sha256": "<构建产物的完整 SHA-256 摘要>",
  "bindings": [
    { "agentId": "agt_8f3a2c91", "beanName": "writingAgent" }
  ]
}
```

同一模块提供多个 Agent 时，为每个 Agent 分别申请 ID，在 `bindings` 中逐项声明。基座按模块名、版本和 Bean 名查找实现，只注册清单内的入口。发布者必须有权更新全部目标 ID，不能通过重名 Bean 接管其他部门的 Agent。

平台校验发布权限、环境、制品来源、摘要、模块元数据和共享 API 兼容性后，创建发布记录。两种发布方式均返回独立的 `releaseId`，以下以模块升级为例。

```json
{
  "releaseId": "rel_102",
  "status": "DEPLOYING"
}
```

本地开发时，已配置的 Koupleless 基座可以使用 [arkctl 部署命令](https://koupleless.io/docs/tutorials/build_and_deploy/)验证模块装载。

```sh
arkctl deploy target/writing-module-1.1.0-ark-biz.jar
```

该命令只验证模块部署。完成 Agent 注册还需要有效绑定、授权与就绪检查。生产发布由平台跟踪目标实例和版本，避免直接安装绕过发布记录。

## 4. 自动注册与发布验收

```mermaid
sequenceDiagram
    participant D as 部门或 CI
    participant C as Conductor 管理接口
    participant K as Koupleless
    participant R as 实例注册表
    participant T as 调用路由
    D->>C: 申请 Agent
    C-->>D: agentId · CREATED
    D->>C: 提交制品、版本和绑定清单
    C-->>D: releaseId · DEPLOYING
    C->>K: 在目标实例安装模块
    K-->>R: 模块启动完成
    R->>R: 发现 Bean、校验契约、登记候选实例
    R-->>C: 上报版本及就绪检查结果
    alt 满足发布条件
        C->>T: 启用已就绪的新版本实例
        T-->>C: 路由生效
        C-->>D: 查询发布结果 · READY
    else 安装或检查失败
        C-->>D: 查询失败原因 · FAILED
    end
```

1. **安装模块**。Koupleless 初始化模块的类加载器和 Spring 容器。Conductor 在模块启动完成后处理该版本的绑定清单。
2. **发现实现**。基座通过跨模块服务发现机制（如 `SpringServiceFinder`）按模块及版本查找共享 Agent 接口的实现，再按 Bean 名匹配。缺失、歧义、接口不兼容或归属冲突都应阻止上线。
3. **登记实例**。数据库保存期望版本和发布记录。每个 JVM 的本地注册表保存 `agentId + releaseId` 对应的 Java 实例引用。新版本先作为候选登记，不覆盖正在服务的版本。
4. **校验并接流量**。检查必需配置、模型和工具授权，执行最小探测。单机确认本机可用后启用路由，多实例只将请求发给目标版本已就绪的节点。切换成功后发布状态更新为 `READY`。

**业务方以发布结果和实际可调用性验收。** 查询 `GET /api/conductor/releases/rel_102`，确认目标环境、Agent ID 和生效版本均符合预期，再用已获授权的测试身份发起一次请求。

```json
{
  "releaseId": "rel_102",
  "environment": "test",
  "status": "READY",
  "moduleVersion": "1.1.0",
  "agentIds": ["agt_8f3a2c91"],
  "readyInstances": 2,
  "targetInstances": 2
}
```

`CREATED` 表示身份已分配。`DEPLOYING`、`READY` 和 `FAILED` 描述某一次发布。首次发布失败时该 Agent 暂不可调用。升级失败时已有可用版本继续服务，业务方按 `releaseId` 查看失败实例、阶段及原因。

## 5. 调用 Agent

调用方在 SDK 初始化时配置基座地址和应用凭证。代用户调用时，基座校验可信用户身份与应用委托范围。每轮调用只传以下四项。

| 参数 | 来源 | 用途 |
| --- | --- | --- |
| `userId` | 业务应用或企业身份系统 | 标识最终用户，必须与可信身份匹配 |
| `agentId` | Conductor 创建 Agent 时返回 | 查找有权访问的 Agent 和当前生效版本 |
| `sessionId` | 业务方 | 决定哪些轮次共享会话历史，基座无需理解其业务含义 |
| `query` | 业务方准备的最终文本 | 可以是用户原话，也可以包含已筛选的参考资料和约束 |

```java
String agentId = "agt_8f3a2c91";  // 实际从应用配置读取
String facts = "接口联调完成，下周一开始试运行。";
String query = "请用两句话说明本周进展。参考资料：" + facts;

client.query("u-17", agentId, "draft-8", query);
client.query("u-17", agentId, "draft-8", "改成一句话。");
client.query("u-17", agentId, "draft-9", "写一份新员工欢迎信。");
```

前两轮共享历史，第三轮开启独立会话。基座不解析资料的业务结构，也无需根据会话 ID 向上层反查资源。业务方负责把结果交给用户，并决定原始输入、引用和会话标题如何展示。

SDK 为每次逻辑提交生成 `requestId`，网络重试复用同一标识。基座生成 `taskId` 用于取消和恢复。两者属于执行控制信息，不增加业务方法的参数。

### 一轮请求如何执行

1. 入口确认身份、Agent 访问权和目标版本，从就绪节点的注册表取得实例。本轮固定使用该版本。
2. 基座校验会话归属与请求幂等性，加载近期消息和已确认记忆。上一轮结束后，业务方无需保持连接或重新发送完整历史。
3. 执行引擎调用 Agent 的上下文、模型和工具策略。未覆盖的能力沿用基座默认实现。业务方预先准备的 query 直接作为本轮输入。
4. 基座保存执行消息、记忆候选、回答和任务终态，将进度与结果返回调用方。涉及外部写操作的工具需自行保证重试安全。

## 数据、权限与版本边界

| 数据 | 归属与生命周期 |
| --- | --- |
| 业务资源、原始输入、产品会话属性 | 业务应用管理，进入 query 前完成授权和筛选 |
| Agent 身份、归属、授权和发布记录 | 基座数据库持久化，升级或回滚不变更 Agent ID |
| 模块 JAR | 制品仓库按版本及摘要保存，基座重启时按生效发布记录重新装载 |
| Agent Bean 和运行中的调用 | JVM 内保存。节点重启后重新发现并通过就绪检查才可接流量 |
| 长期记忆 | 默认按 `userId + agentId` 隔离，可跨会话召回，候选经确认后生效 |
| 消息与会话上下文 | 按 `userId + agentId + sessionId` 恢复，不跨会话复用历史 |
| 模型输入 | 每次推理临时生成，裁剪不改变原始消息 |

**最终 query 会进入消息历史。** 上层应用应在提交前移除不允许留存的资料。关闭长期记忆提议仍会保存本轮消息。部门通过受控 API 操作消息和记忆，无需基座数据库账号。

创建、发布和使用 Agent 分别授权。平台校验身份、工具授权、数据范围和资源上限，部门负责业务对象权限。配置默认能力或替换 Java 策略均不能绕过平台检查。

### 升级、回滚和下线

- **升级**时为原 `agentId` 创建新发布，候选版本通过检查后切换新请求。等待旧版在途请求结束，再解除注册表引用、释放线程与资源、卸载旧模块。
- **回滚**时选取上一份可信配置或制品，重新执行安装、校验与路由切换。已提交的业务操作和持久化消息不随代码回滚。
- **下线**时先停止接收新请求，再处理在途任务。一个模块承载多个 Agent 时，确认其他 Agent 都不再引用该版本后才能卸载。数据保留与删除按独立规则处理。

## 当前实现与迁移验收

当前仓库可在 JDK 17 下通过 `./mvnw clean verify` 验证已有代码。以下实现可作为迁移基础。

| 代码入口 | 当前行为 |
| --- | --- |
| [HTTP 入口](conductor-server/src/main/java/com/conductor/AgentController.java) · [请求服务](conductor-server/src/main/java/com/conductor/AgentStreamService.java) | `POST /api/conductor/agent/ask` 从凭证解析用户，接收 `agentId`、`question` 和调用方生成的 `requestId`。首轮返回 `conversationId`，续聊时回传。整段输入去除首尾空白后长度上限为 4000 |
| [执行引擎](conductor-server/src/main/java/com/conductor/HostedAgentExecutionEngine.java) · [输入预算](conductor-server/src/main/java/com/conductor/ModelInput.java) | 默认工具步数为 4。推理前按 UTF-8 字节检查消息及工具定义，默认上限 64000 字节，优先移除较早的完整轮次 |
| [记忆引擎](conductor-server/src/main/java/com/conductor/memory/DefaultMemoryEngine.java) · [记忆存储](conductor-server/src/main/java/com/conductor/memory/MemoryStore.java) | 默认预选最近 6 轮、最多 10000 字节的历史，支持事实确认和版本检查 |
| [运行表](conductor-server/src/main/resources/runtime.sql) · [记忆表](conductor-server/src/main/resources/memory.sql) · [配置](conductor-server/src/main/resources/application.properties) | 基座独立数据源。默认使用本地 H2，可配置 PostgreSQL |

当前同一会话已有运行任务时，新提交返回 409。活动连接、取消和进度快照依赖当前 JVM。多实例下需要明确任务归属、跨实例续传与故障接管，不能仅靠共享数据库实现。

迁移应优先验证以下场景。

1. 在当前 JDK 和 Spring Boot 版本上验证 Koupleless 启动、跨模块接口类型一致性、服务发现、卸载及重新装载。
2. 申请一个 ID，发布默认配置，再用同一 ID 绑定模块。验证越权发布、错误摘要和缺失 Bean 均无法接流量。
3. 同一模块发布两个 Agent，验证调用权限、记忆范围和会话隔离。单独下线一个 Agent 后，另一个仍可调用。
4. 并发请求期间升级和回滚，验证旧请求完成、新请求按版本路由、失败发布不影响当前版本。重启实例后检查绑定能否恢复。
5. 在目标数据库和模型上验证跨实例任务恢复、取消、重试与资源释放，记录并发吞吐、首响应延迟和拒绝率。
