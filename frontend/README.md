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

## 首次使用

1. 在「Agent 目录」点「注册 Agent」，填入名称和部门 ID。详细页会展示 Keel 分配的 Agent ID。
2. 点「发布首个版本」。本地验证可直接选默认配置。按需开启记忆提案和脚本沙箱，核对[发布确认](docs/confirm.png)中的实际绑定。
3. 从[发布结果](docs/releases.png)进入[调用验证](docs/trial.png)。输入测试用户 ID 和问题。首轮先创建会话，后续问题复用该会话，每轮分配新请求 ID。验证会在当前环境写入真实记录。
4. 核对答案，打开会话、记忆或运行事件。点击「停止」会请求后端取消，切换页面只会断开当前订阅。若连接中断，手动重试沿用原请求 ID、问题和会话。

## 部门接入与发布

[部门接入](docs/access.png)将两种调用方向分开。部门服务令牌供业务端调用 Keel。签发时可以同时授予本部门的注册和发布权限。新令牌只显示一次，轮换或撤销会让旧令牌立即失效。远程回调令牌供 Keel 调用部门服务，同一环境、部门、地址和版本共用。两类令牌独立管理。

管理员还可以按命名空间和别名写入基座服务凭证，操作与当前选中的部门无关。后端需要配置主密钥。控制台不提供凭证回读。页面从最近 100 条审计中筛选操作记录，无法据此推断全部有效凭证。

| [接入方式](docs/publish.png) | 发布时检查 | 验证要点 |
| --- | --- | --- |
| 默认配置 | 基座模型配置是否齐全 | 需要[实际调用](docs/default-model.png)才能确认网关和模型可用 |
| 同 JVM | 按 Agent ID 匹配已部署的本地实现和工具 | 注册后将实现通过 Spring 或 SPI 部署到基座进程，再发布 |
| 远程 Hook | 服务逻辑地址、版本和回调凭证 | 运行时由 Keel 通过 gRPC 发现能力并检查工具契约 |

[工具清单](docs/tools.png)展示当前版本声明的部门工具和已开启的基座工具。部门工具声明使用 JSON 数组，每项提供 `name`、`description` 和 `inputSchema`。参数限对象下的字符串、数字、整数或布尔值，不允许额外属性。切回默认配置时解除部门工具和 Hook 绑定。

[发布失败](docs/failed.png)时保留当前页面的草稿和原绑定。Agent 详情中的版本记录来自最近 100 条审计，其他记录可按发布 ID 查询。回滚会生成新发布。发布、回滚和下线前，控制台会重新读取绑定，发现变化则停止提交。这项检查无法代替服务端的原子条件更新。

## 排查一次运行

[运行记录](docs/runs.png)默认展示最近 50 轮成功问答，可按范围筛选。最近会话展示至多 20 个有成功问答的会话。选择[会话查询](docs/sessions.png)，用已启用且已发布的 Agent 和完整用户 ID 查找更多会话。会话和消息均按每页 50 条读取。停用或下线后可在最近会话中回看最近 20 轮成功问答。

打开目标轮次的[运行事件](docs/events.png)，也可以直接输入任务 ID 查看失败或取消的运行。瀑布图用圆点表示时间点，用横条表示服务端记录的耗时。展开事件可查看原始事件名、时间偏移和已上报的 token 用量。遇到 [异常](docs/errors.png) 可以单独筛选。事件异步写入，面板首次打开会短暂重查。未收到可靠结束时间时不展示总耗时。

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

自动验收覆盖令牌权限、发布失败、同 JVM SPI、跨 JVM gRPC、部门工具、沙箱、事件流、取消、会话翻页、记忆确认和跨用户隔离、并发冲突、回滚及下线。测试用 Java Hook 仅在验收进程中加载，不进入浏览器构建。验收默认不使用外部模型。需要验证真实网关时，在已配置模型的隔离环境按首次使用步骤运行默认配置。

手机布局示例见[部门接入](docs/access-mobile.png)、[发布配置](docs/publish-mobile.png)和[会话查询](docs/sessions-mobile.png)。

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
