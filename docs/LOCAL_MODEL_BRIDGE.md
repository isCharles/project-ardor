# 候选部署：本机模型桥接

Ardor 的面试纪要、确认后的复盘和简历分析复用 CompatibleLlmGateway 和 OPENAI_COMPATIBLE 的 chat/completions 协议。Agent 的 LangChain4j 路径仍需要工具能力，尚未验收的本机路由会在进入 Agent 循环前被拒绝。三个别名只控制当前测试账户的个人配置。

## 启动和切换

1. 在 Windows 主机使用 Python 3.11 或更高版本运行 python scripts/model-bridge/server.py。仅监听 127.0.0.1，默认端口 18767，可通过 ARDOR_BRIDGE_PORT 调整。安全设置独立的 ARDOR_BRIDGE_TOKEN（至少 24 字符）。桥接日志只记录路由、状态与是否有用量。
2. 为 Ardor 候选后端配置 APP_MODEL_LOCAL_BRIDGE_URL。直接运行后端时设为 http://127.0.0.1:18767/v1，Docker 后端使用 http://host.docker.internal:18767/v1。候选栈使用独立端口和数据库。保持 ARDOR_ALLOW_PRIVATE_API_BASE_URLS=false。
3. 候选测试账户在模型设置里选择 OPENAI_COMPATIBLE，Base URL 填 https://ardor-local.invalid/v1，模型填 workbuddy、codex 或 qoder，API Key 填桥接专用令牌。手动填模型别名后保存。该地址是选择标识，由后端映射到部署固定地址。
4. 切回 DeepSeek 时删除个人覆盖以恢复原管理员默认配置，或重新填入你授权的 DeepSeek 地址、模型和凭据。在 Agent 页面也可以显式选已有的兼容模型。桥接没有自动回退，也没有配置到任何付费模型。

| 路由 | 桥接环境变量 | 验收状态 |
| --- | --- | --- |
| WorkBuddy | ARDOR_BRIDGE_WORKBUDDY_URL、ARDOR_BRIDGE_WORKBUDDY_KEY | 本机 mix2api/2.8.9 在 127.0.0.1:58721。未认证模型列表返回 401。需独立授权 Key 和只允许 hy4flash-free 的网关映射，尚未取得实际模型结果。 |
| Codex | ARDOR_BRIDGE_CODEX_EXE、ARDOR_BRIDGE_CODEX_HOME、ARDOR_BRIDGE_CODEX_MODEL | 第二个 CODEX_HOME 必须单独授权并保持空配置。适配器创建临时目录与临时会话，要求只读沙箱、禁止 Web 搜索及 shell。版本探测为 codex-cli 0.167.0，尚未验收授权后的真实会话及工具限制。 |
| Qoder | ARDOR_BRIDGE_QODER_ISOLATED_EXE、ARDOR_BRIDGE_QODER_MODEL | 需单独授权的 CLI 及隔离启动器。启动器需要限制工作区写入、继承配置及工具联网，只允许必要模型连接，并转发 stdin/stdout 和退出码。当前仅确认桌面 Launcher，未取得可验收的 CLI/隔离启动器，保持不配置。 |

桥接端对带 tools 的请求和 stream=true 返回 400。结构化请求可使用 response_format=json_object，桥接校验结果为 JSON 对象。Ardor 原有复盘入口继续用业务解析器检查字段。CLI 路由在断开或超时后终止进程，Windows 使用 taskkill /T。真实 CLI 的进程树清理、上游远端取消及用量均待验证。缺失的用量不写入 usage，日志标记 unknown。

## 验证命令

- 本地合同测试：python -m unittest discover -s scripts/model-bridge -v
- Java 聚焦测试（在 backend 执行）：mvn -q '-Dtest=LlmConfigServiceTests,CompatibleLlmGatewayTests' test
- 真实候选业务验证：在隔离栈设置 ARDOR_ACCEPTANCE_DISPOSABLE_DB=true、ARDOR_CANDIDATE_URL 与 ARDOR_BRIDGE_TOKEN，执行 node scripts/model-bridge/recap-smoke.mjs workbuddy。其余两路更换末尾别名。脚本新建合成账户，检查文本连接、真实后端标识、纪要生成和确认后的复盘读回。随后在同一候选账户的“面试记录”打开复盘核对界面显示。只在取得候选凭据和调用授权后运行。
- 已观察到临时 Docker 容器访问 http://host.docker.internal:18767/v1/chat/completions 返回桥接的 HTTP 401，证明网络可达，尚未证明真实模型调用。

2026-12-02 候选验证：独立 Docker 数据库和 Redis 已启动，前端 13092、后端 18092。通过候选前端运行复盘冒烟脚本时，实际后端使用 HTTP chunked 请求，修复后桥接明确返回 workbuddy / route_not_configured。未加载上游密钥，因此尚未进行真实生成或复盘页面验收。
