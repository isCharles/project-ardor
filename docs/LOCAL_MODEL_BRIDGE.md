# 候选部署：本机模型桥接

Ardor 的面试纪要、确认后的复盘和简历分析复用 CompatibleLlmGateway 和 OPENAI_COMPATIBLE 的 chat/completions 协议。聊天模型选择器会为配置了本机桥接的个人账户列出 WorkBuddy、Codex 和 Qoder。本机模型用于纯文本对话，不注册业务工具，现有支持工具的模型仍走原流程。

## 启动和切换

1. 在 Windows 主机使用 Python 3.11 或更高版本运行 python scripts/model-bridge/server.py。仅监听 127.0.0.1，默认端口 18767，可通过 ARDOR_BRIDGE_PORT 调整。安全设置独立的 ARDOR_BRIDGE_TOKEN（至少 24 字符）。桥接日志只记录路由、状态与是否有用量。
2. 为 Ardor 候选后端配置 APP_MODEL_LOCAL_BRIDGE_URL。直接运行后端时设为 http://127.0.0.1:18767/v1，Docker 后端使用 http://host.docker.internal:18767/v1。候选栈使用独立端口和数据库。保持 ARDOR_ALLOW_PRIVATE_API_BASE_URLS=false。
3. 候选测试账户在模型设置里选择 OPENAI_COMPATIBLE，Base URL 填 https://ardor-local.invalid/v1，模型填 workbuddy、codex 或 qoder，API Key 填桥接专用令牌。手动填模型别名后保存。该地址是选择标识，由后端映射到部署固定地址。
4. 切回 DeepSeek 时删除个人覆盖以恢复原管理员默认配置，或重新填入你授权的 DeepSeek 地址、模型和凭据。在 Agent 页面也可以显式选已有的兼容模型。桥接没有自动回退，也没有配置到任何付费模型。

| 路由 | 桥接环境变量 | 验收状态 |
| --- | --- | --- |
| WorkBuddy | ARDOR_BRIDGE_WORKBUDDY_URL、ARDOR_BRIDGE_WORKBUDDY_KEY | 本机 mix2api 在 127.0.0.1:58721。Ardor 专用 Key 绑定国内出口，仅允许 cn/hy4flash-free。已验证真实文本、结构化面试纪要、确认后复盘和候选页面读回。 |
| Codex | ARDOR_BRIDGE_CODEX_EXE、ARDOR_BRIDGE_CODEX_HOME、ARDOR_BRIDGE_CODEX_MODEL | 第二个 CODEX_HOME 必须单独授权并保持空配置。适配器创建临时目录与临时会话，要求只读沙箱、禁止 Web 搜索及 shell。版本探测为 codex-cli 0.167.0，尚未验收授权后的真实会话及工具限制。 |
| Qoder | ARDOR_BRIDGE_QODER_ISOLATED_EXE、ARDOR_BRIDGE_QODER_MODEL | 需单独授权的 CLI 及隔离启动器。启动器需要限制工作区写入、继承配置及工具联网，只允许必要模型连接，并转发 stdin/stdout 和退出码。已定位 Qoder CLI CN 1.1.90 并核对无头 JSON 和工具限制参数。隔离启动器及真实推理待验收，保持不配置。 |

部署参数 APP_MODEL_LOCAL_BRIDGE_CHAT_MODELS 以逗号分隔启用聊天模型，默认只有 workbuddy。先完成相应账号授权和隔离验收，再启用 codex 或 qoder。桥接拒绝工具和图片输入。聊天使用 SSE 兼容封装，在上游完整生成后一次返回，不报告为原生增量流式。结构化请求可使用 response_format=json_object，桥接校验结果为 JSON 对象。Ardor 原有复盘入口继续用业务解析器检查字段。CLI 路由在断开或超时后终止进程，Windows 使用 taskkill /T。真实 CLI 的进程树清理、上游远端取消及用量均待验证。缺失的用量不写入 usage，日志标记 unknown。

## Qoder 容器候选

候选环境可用 Docker 代替宿主启动器。设置 ARDOR_BRIDGE_QODER_DOCKER_EXE、ARDOR_BRIDGE_QODER_DOCKER_IMAGE、ARDOR_BRIDGE_QODER_DOCKER_NETWORK、ARDOR_BRIDGE_QODER_DOCKER_AUTH_VOLUME、ARDOR_BRIDGE_QODER_DOCKER_PROXY 与 ARDOR_BRIDGE_QODER_MODEL。镜像入口是 Qoder CN CLI；预先准备只给 Ardor 使用的登录卷，并在同一卷中走官方登录。Docker 网络必须为 internal，推理只能通过单独的、限定 Qoder 官方服务域名的代理。使用专用候选镜像和网络，切勿接入通用代理或挂载现有工作区。每次请求创建独立非 root 容器，以只读工作区启动，工具、继承 MCP 和会话持久化均关闭。

候选探针已验证 CLI 1.1.90、非 root、只读工作区、无宿主挂载、官方 API HTTP 200、其他域名和环回地址被拒、直接出站不可达。未登录时合成调用返回 qoder_auth_required，无请求容器残留。真实推理及模型用量待登录后验收。

## 验证命令

- 本地合同测试：python -m unittest discover -s scripts/model-bridge -v
- Java 聚焦测试（在 backend 执行）：mvn -q '-Dtest=LlmConfigServiceTests,CompatibleLlmGatewayTests' test
- 真实候选业务验证：在隔离栈设置 ARDOR_ACCEPTANCE_DISPOSABLE_DB=true、ARDOR_CANDIDATE_URL 与 ARDOR_BRIDGE_TOKEN，执行 node scripts/model-bridge/recap-smoke.mjs workbuddy。其余两路更换末尾别名。脚本新建合成账户，检查文本连接、真实后端标识、纪要生成和确认后的复盘读回。随后在同一候选账户的“面试记录”打开复盘核对界面显示。只在取得候选凭据和调用授权后运行。
- 真实聊天验收：使用同一候选变量执行 node scripts/model-bridge/recap-smoke.mjs workbuddy --chat，也可将路由改为已启用并授权的 codex 或 qoder。脚本会核验模型身份、文本模型选项、回复内容、无业务工具事件及持久化运行终态。
- 已观察到临时 Docker 容器访问 http://host.docker.internal:18767/v1/chat/completions 返回桥接的 HTTP 401，证明网络可达，尚未证明真实模型调用。

2026-12-02 候选验证：独立 Docker 数据库和 Redis 已启动，前端 13092、后端 18092。通过候选前端运行复盘冒烟脚本时，实际后端使用 HTTP chunked 请求，修复后桥接明确返回 workbuddy / route_not_configured。未加载上游密钥，因此尚未进行真实生成或复盘页面验收。

2026-12-02 WorkBuddy 实际验收：桥接固定向 mix2api 请求 cn/hy4flash-free 并校验响应模型，Ardor 侧显示 workbuddy/hy4flash-free。合成记录完成纪要生成、确认、复盘生成和页面详情读回，共 1 道题。网关按 Ardor Key 记录 4 次成功请求（含诊断探针），均为 hy4-flash-free、0.00 积分。工具调用、原生流式和远端取消尚未验收。

候选聊天验收：在现有合成账户的聊天输入框选择 WorkBuddy HY4 Flash Free，收到并读回合成回复。Codex、Qoder 在菜单中标为未配置。使用非默认前端端口时，将前端的精确来源加入 ARDOR_API_ALLOWED_ORIGINS，例如 http://127.0.0.1:13092。

Codex 候选预检：专用目录尚未登录，真实适配器返回 codex_login_required。独立启动 app-server 并创建无推理的临时线程，返回 gpt-6.2-sol、readOnly、networkAccess=false，退出后子进程已清理。

共享网关恢复验证：Sera 和 Ardor 使用各自启用的受管 Key。恢复后 Ardor 扩展候选桥接实测仍返回 workbuddy/hy4flash-free。两条路由共用现有国内 WorkBuddy 出口，未启用自动付费回退。旧的停用条目不参与配置。

Codex 登录后复测：独立候选端口 13093（前端）、18093（后端）与 18768（本机桥接）。真实合成聊天返回 codex/gpt-6.2-sol，运行已持久化为 COMPLETED，桥接有实际 token 用量。账户额度探针确认能读取两个时间窗口的使用百分比和重置时间。

模型菜单按实际来源分组。Codex 分组显示来自 account/rateLimits/read 的剩余额度百分比，悬停查看重置时间。WorkBuddy 免费路由显示实测 0 积分。其他接入来源的余额与逐模型费率仍无验证过的数据接口。新增 13 个本地 SVG 及上游许可。


## 聊天目录与共享部署

聊天选择器按来源列出具体模型，通过完整模型 ID 选择模型。此前保存的简短路由别名仍可供已有调用使用。菜单打开时只读取额度，不再请求生成模型描述。

WorkBuddy 费率读取 mix2api 模型目录的 credits 倍率。当前网关版本只确认管理面板能读取余额，Ardor 的专用模型 Key 查询 /v1/balance-summary 返回 404。Codex 显示各时间窗的剩余百分比，并按 [标准速度积分费率](https://learn.chatgpt.com/docs/pricing#token-rates) 展示每百万输入、缓存输入和输出 Token 的费率。未返回的值显示未知。

Qoder 可通过官方 SDK 读取已授权账户的模型倍率与积分桶。用 docker build -f scripts/model-bridge/Dockerfile.qoder-metadata -t ardor-qoder-metadata:local scripts/model-bridge 构建辅助镜像，再设 ARDOR_BRIDGE_QODER_METADATA_IMAGE=ardor-qoder-metadata:local。此探针复用 Qoder 候选的独立授权卷、内部网络和仅获准访问官方服务的代理。它不发送提示词、不发起推理。兼容模式使用 CLI 查询模型目录，费率或积分桶缺失时保持未知。

候选后端可通过 APP_MODEL_LOCAL_BRIDGE_SHARED_TOKEN 启用普通账户共享的聊天目录。将令牌作为部署环境变量配置，同时将 APP_MODEL_LOCAL_BRIDGE_CHAT_MODELS 设为允许开放的来源。启用后主聊天默认使用 WorkBuddy HY4 Flash Free，原主模型仍可手动选择，定时自动化和后台业务继续使用原模型配置。共享部署使用服务商许可多人使用的凭据。

WorkBuddy 的免费出站凭据只用于 HY4 Flash Free。付费模型需要单独的 ARDOR_BRIDGE_WORKBUDDY_PAID_KEY 和 ARDOR_BRIDGE_WORKBUDDY_ALLOW_PAID=true。只有显式选择付费模型时才会使用付费凭据。默认免费模型失败时会直接返回错误。

扩展候选使用合成聊天验收了 Codex GPT-6.2 Sol 和 Qoder Auto。Codex 的用量和剩余额度有实际提供方数据，Qoder 此次聊天未报告 Token 用量。逐模型目录已从当前登录环境读取，非默认模型仍需按实际路由验收。

## 用户自有连接

桥接除了部署自有的路由，还接受后端签发的**按用户授权**（grant）。授权是 `base64url(payload).base64url(HMAC-SHA256)`，载荷写明用户 id、过期时间与该用户可用的供应商凭据。桥接用 `ARDOR_BRIDGE_GRANT_KEY` 校验签名，只接受签名匹配、未过期且带凭据的授权。部署令牌与按用户授权是两套凭据：部署令牌只能使用部署自有路由，按用户授权只能使用载荷中列出的来源。

按用户授权下的行为：

- Codex 走供应商公开 Responses API（`https://api.openai.com/v1`），用该用户自己的 ChatGPT 订阅令牌，请求强制 `store=false` 且 `stream=true`，成功以 `response.completed` 收尾。超额映射为 `codex_quota_exhausted`，额度不可用映射为 `codex_quota_unavailable`。响应若带 `x-codex-*` 额度头则换算成剩余窗口，否则该来源显示额度未知。
- 模型目录按该用户的授权读取：Codex 取 `GET https://api.openai.com/v1/models` 中 `visibility=list` 的条目，Qoder 取该用户 PAT 可见的模型与倍率。
- Qoder 每次请求新建独立非 root 容器，用该用户的 PAT 作为 `QODERCN_PERSONAL_ACCESS_TOKEN` 传入，不挂载共享登录卷，容器内一次性授权载荷用完即删。
- 桥接不落盘任何用户凭据，也不在日志里打印授权内容；日志只记录路由与状态。

配置：后端 `APP_MODEL_LOCAL_BRIDGE_GRANT_KEY` 与桥接 `ARDOR_BRIDGE_GRANT_KEY` 必须一致，至少 24 字符。用户接入的官方方式与部署模式适用性见 [用户自有模型接入](MODEL_CONNECTIONS.md)。

### 生产桥接的部署与守护

生产桥接跑在宿主机上（端口 18769），由计划任务 **Ardor Production Model Bridge** 守护，脚本在 `data/production-model-bridge/`（该目录不入库）：

- `Provision-ProductionBridge.ps1`：把供应商账号里的免费 WorkBuddy 路由、付费路由、以及桥接令牌与授权签名密钥写入 DPAPI 保护的文件。密钥只在本机 Windows 账户下可读。
- `Start-ProductionBridge.ps1 [-Stop]`：启动或停止桥接。桥接从上述文件读取设置，因此计划任务里不含任何明文密钥。
- `supervisor.py`：反复拉起桥接，桥接崩溃后 10 秒内恢复；桥接被杀已实测可自动恢复。

发布顺序：先升级桥接，再升级后端与前端，最后把 `APP_MODEL_LOCAL_BRIDGE_GRANT_KEY` 同时下发到两侧。后端镜像的前端代理地址 `ARDOR_BACKEND_URL` 是**构建参数**，构建前端镜像时必须带上 `http://backend:8080`，否则代理会指向容器内的 `127.0.0.1:8080`，公网接口随之 500。

回滚：用发布前的数据库备份 `backups/db-pre-deploy-*.dump` 与旧镜像标签；`data/production-model-bridge/compose.rollback.yml` 是对应的回滚编排。
