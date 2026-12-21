# Keel 运行控制台

企业内部管理员使用的独立 React 应用。控制台只访问同源的 `/api/keel`，部门 Hook 的发现与调用由 Keel Server 处理。

[连接](docs/login.png) · [首次接入](docs/empty.png) · [Agent 目录](docs/agents.png) · [详情](docs/detail.png) · [手机目录](docs/list-mobile.png) · [手机详情](docs/mobile.png)

## 本地开发

使用 Node.js 22.12 或更新版本，在 `frontend/` 中运行以下命令。

```sh
npm ci
npm run dev
```

访问 [本地控制台](http://127.0.0.1:5182)。Vite 默认代理到 `http://127.0.0.1:8088`。可用 `API_ORIGIN=http://127.0.0.1:18088 npm run dev` 指向另一个 Keel Server。

登录使用服务端设置的 `KEEL_ADMIN_TOKEN`。令牌仅保存在当前页面内存中。退出或身份失效会取消在途请求、清空查询缓存。刷新页面后需要再次输入令牌。请勿将令牌写入前端环境变量或打包文件。

## 注册和试调

1. 在「Agent 目录」中[注册 Agent](docs/register.png)。只需部门 ID，名称和描述可选。仅跨 JVM 调用需要填写稳定的 Hook 服务名和端口。Keel 返回 Agent ID。
2. 进入详情页[调用验证](docs/trial.png)。输入测试用户 ID 和问题。问题长度上限跟随服务端的 `KEEL_MAX_QUERY_CHARS`。首轮先创建会话，后续复用会话，每轮生成新请求 ID。试调会写入真实记录。点击「停止」会请求取消，切换页面只断开订阅。断线后手动重试沿用原请求 ID、问题和会话。
3. 在运行事件中核对模型、工具调用和 Hook 异常。详情页只展示注册信息。系统指令、模型调用和工具都由[运行时 Hook](../README.md#2-按需实现-hook)决定。

默认网关支持流式返回时，试调区会显示[未提交的预览](docs/preview.png)。预览按顺序拼接，模型进入工具步骤、连接中断、任务取消或失败时清空。提交后显示完整正文，以「已完成」为准。自有模型、需要业务处理最终输出的 Hook 和关闭流式输出的网关仍在提交后一次展示。

没有远程地址时，Keel 按 Agent ID 查找本地 Spring 或 SPI 实现，缺省时走默认流程。远程服务每个新请求执行一次能力发现，未实现的节点直接跳过。发现失败或回调失败会终止本轮。注册成功只表示标识已分配，实际可用性以试调结果为准。

## 部门接入

[部门接入](docs/access.png)区分两个方向的凭证。

- 部门调用 Keel 使用部门服务令牌，可选授予本部门注册权限。新令牌只展示一次，轮换或撤销会使旧令牌立即失效。
- Keel 调用部门服务使用回调令牌。同一环境、部门和逻辑地址共用。跨 JVM 首次试调前，管理员需写入与部门 SDK 一致的令牌。可从 Agent 详情直接打开对应地址的凭证表单。

基座服务凭证按命名空间和别名独立写入，与当前选中的部门无关。后端需要配置主密钥，控制台不提供凭证回读。页面从最近 100 条审计中筛选操作记录，无法据此推断全部有效凭证。

## 排查一次运行

进入「运行记录 → [任务监控](docs/tasks.png)」，默认显示所有在途任务。可按 Agent 和状态筛选，切换到[执行失败](docs/failed-tasks.png)查看错误与运行事件。每页 50 条，页面在前台时每 3 秒刷新。顶部统计为全平台在途任务数，行内时长从提交开始计算。[手机端](docs/tasks-mobile.png)提供相同的查询和取消操作。

受理成功后，试调页立即显示任务 ID。在[排队中](docs/queued.png)点击「停止」即可取消等待。排队阶段取消成功的任务不会调用模型，也没有执行追踪。管理员也可在任务列表中核对任务 ID 和用户，点击「取消任务」并确认。长时间未结束的任务由业务方或管理员判断是否取消。已发出的远程操作仍可能完成，已结束任务不受影响。

[运行记录](docs/runs.png)默认展示最近 50 轮成功问答，可按范围筛选。最近会话展示至多 20 个有成功问答的会话。选择[会话查询](docs/sessions.png)，用已注册的 Agent 和完整用户 ID 查找更多会话。会话和消息均按每页 50 条读取。

打开目标轮次的[运行事件](docs/events.png)，也可以直接输入任务 ID 查看失败或取消的运行。瀑布图用圆点表示时间点，用横条表示服务端记录的耗时。首字延迟从任务入队开始计算，包含排队时间。没有预览时统计到完整回答可用为止。记忆命中表示默认策略选中了历史、事实或情景。展开事件可查看原始事件名、时间偏移和已上报的 token 用量。遇到 [异常](docs/errors.png) 可以单独筛选。事件异步写入，面板首次打开会短暂重查。未收到可靠结束时间时不展示总耗时。

## 核对记忆变更

[记忆管理](docs/memory.png)按 Agent 和用户区分范围。可从调用结果或运行记录跳转，也可在最多 200 个范围内搜索用户或 Agent。控制台管理长期事实与待确认提案，文档型记忆由部门通过 SDK 维护。

从「审核候选」进入 [新旧值对比](docs/proposal.png)，可打开来源会话核对原始问答。候选列表最多显示当前版本的 20 条记录。确认候选、保存或删除事实都会更新这个范围的记忆版本，其他旧版候选随之失效。

编辑和删除以核对时的版本提交。遇到 [版本冲突](docs/conflict.png) 时重新读取当前事实，保留编辑草稿。核对新值后才可再次提交。手机上可 [切换记忆范围](docs/memory-mobile.png) 或 [查看运行事件](docs/events-mobile.png)。

## 复跑验收

在项目根目录构建后端包，确保本机可用 JDK 17、Docker 和 Google Chrome。验收使用本地已有的两个镜像，首次使用时可先拉取。

```sh
./mvnw -DskipTests package
docker pull pgvector/pgvector:pg16
docker pull alpine:3.21
cd frontend
npm ci
npm run typecheck
npm run lint
npm test
npm run acceptance
```

`npm run acceptance` 先构建前端，再使用 Chrome 打开生产构建。它启动临时 PostgreSQL、Keel 和独立的 SDK 服务，使用随机令牌和本机端口，结束后清理。可通过 `KEEL_TEST_JAR` 指定构建包，设置 `KEEL_SHOTS` 为已有目录可导出验收截图。

自动验收覆盖令牌权限、注册后直接调用、同 JVM SPI、跨 JVM gRPC、按轮提供工具、沙箱、会话翻页、记忆确认、跨用户隔离和并发冲突。本地模拟网关用于验证流式预览与提交、非流式截断后的失败重放和上下文隔离，以及排队和运行期间的取消。测试用 Java Hook 仅在验收进程中加载。默认不调用外部模型。

手机布局示例见[部门接入](docs/access-mobile.png)和[会话查询](docs/sessions-mobile.png)。

## 部署

将 `dist/` 部署到 HTTPS 站点根目录。优先转发 API 请求，为事件流关闭代理缓冲和缓存，为其他前端路由配置回退。以下为同机 Nginx 配置。

```nginx
location ^~ /api/keel/ {
    proxy_pass http://127.0.0.1:8088;
    proxy_http_version 1.1;
    proxy_set_header Authorization $http_authorization;
    proxy_buffering off;
    proxy_cache off;
    proxy_read_timeout 600s;
}
location / { try_files $uri $uri/ /index.html; }
```
