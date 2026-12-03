# 用户自有模型接入：官方接入方式核对

本文记录 CodeX（ChatGPT 订阅）与 Qoder 两条接入路的**官方方式**、它们各自适用的部署模式，以及 Ardor 已经实现到哪一步。结论先说：**公开 Web 部署要拿到 ChatGPT 订阅额度，必须先通过 OpenAI 的合作方审批**；没有审批时，可用的只有本机/自托管部署模式下的开源自注册流程。

核对时间：2026-12-03。所有端点与参数都来自官方文档，链接见各节末尾。

## 一、Codex：OpenAI「Sign in with ChatGPT」

官方文档：<https://developers.openai.com/codex/sign-in-with-chatgpt>（跳转 <https://learn.chatgpt.com/docs/sign-in-with-chatgpt>）。

### 1.1 两种客户端类别（决定部署模式）

| 类别 | client id | 回调地址 | 前置条件 | 适用部署 |
| --- | --- | --- | --- | --- |
| 商业合作方 | 注册得到的 `oaiapp_…` | 逐环境登记的精确 HTTPS 地址 | 提交申请表并获批 | 公开 Web、自托管、桌面 |
| 开源自注册 | `dynamic_agent_client` | 必须是 `http://127.0.0.1:<port>/…` 回环地址 | 无需审批、无需 client secret | 仅浏览器与服务器同机的部署 |

- 商业合作方申请表：<https://openai.com/form/sign-in-with-chatgpt-interest/>。官方文档原文为「Sign in with ChatGPT is currently offered to a select group of commercial partners」。
- 开源流程在首次授权时用 `client_id=dynamic_agent_client` 发起，供应商在回调里下发真正的 `client_id`（形如 `oaiapp_…`）。该值**只用于后续换码**，不能当 client id 使用。官方原文：`dynamic_agent_client` is the first-time registration entrypoint, not the client ID to save or use for token exchange。
- **回环回调意味着浏览器和服务器必须在同一台机器上**。公开部署的浏览器不在服务器上，回环地址到不了后端，所以公开 Web 部署必须走已获批的商业合作方 client id。
- 同一部署下浏览器需要用 `http://127.0.0.1:<port>` 访问，回环回调才会带上同域 Cookie；用 `localhost` 访问时回调不带会话，此时依靠一次性 state 识别用户。

### 1.2 端点与参数

| 用途 | 端点 |
| --- | --- |
| 授权 | `https://auth.openai.com/api/accounts/authorize` |
| 换码与刷新 | `https://auth.openai.com/api/accounts/oauth/token` |
| 身份校验 | `https://auth.openai.com/.well-known/jwks.json` |
| OpenID Connect 配置 | `https://auth.openai.com/.well-known/openid-configuration` |

授权请求参数：`client_id`、`redirect_uri`、`response_type=code`、`scope`、`resource=https://api.openai.com/v1`、`state`、`nonce`、`code_challenge_method=S256`、`code_challenge`，开源自注册另加 `agent_name_hint` 与 `ext_agent_host_id`。

scope 分两层，官方明确分开授权：

- 身份：`openid profile email`
- 订阅用量：`offline_access resource.invoke chatgpt.tokens.use.direct`

换码请求（表单）：`grant_type=authorization_code`、`client_id`（回调下发的那个）、`code`、`code_verifier`、`redirect_uri`、`resource`。**不需要 client secret**；商业合作方若签发 secret 则只放在 HTTP Basic 头里，不进表单。响应含 `access_token`、`refresh_token`、`id_token`、`expires_in`、`scope`。刷新令牌会轮换，刷新时要把 access token、过期时间、scope、refresh token 一起替换。

### 1.3 模型目录、推理与额度

- 模型目录：`GET https://api.openai.com/v1/models`，返回 `models[]`，`visibility == "list"` 的条目用于展示，展示名用 `display_name`，请求时用 `slug`。
- 推理：`POST https://api.openai.com/v1/responses`，**必须** `store: false` 且 `stream: true`，成功终态事件是 `response.completed`，文本增量事件是 `response.output_text.delta`。官方要求使用公开 Responses API，不要指向 `chatgpt.com/backend-api`。
- 额度：公开 API 路径**没有**文档化的额度查询端点。可观察到的只有失败事件 `subscription_sharing_usage_limit_exceeded` 与 `subscription_sharing_usage_unavailable`。`account/rateLimits/read` 是 CLI app-server 的方法，读取的是 ChatGPT 后端路径，官方明确 app-server 的该认证方式不适用于托管服务。响应若带 `x-codex-*` 额度头则可换算成窗口，否则一律显示未知。
- 费率：按 ChatGPT 积分费率表展示每百万 Token 的输入 / 缓存输入 / 输出费率（<https://learn.chatgpt.com/docs/pricing#token-rates>）。
- 官方对 OpenAI API Key 的定位是「按量计费」，与订阅额度是两回事，因此 Ardor 把 API Key 接入单独标注为 **OpenAI API**，Codex 订阅额度只在订阅连接上展示。

### 1.4 官方对多路线的取舍

| 路径 | 公开 Web 多租户可用 | 说明 |
| --- | --- | --- |
| 「Sign in with ChatGPT」商业合作方 | ✅ | 需审批；官方列出的合作方是有限名单 |
| 「Sign in with ChatGPT」开源自注册 | ❌ | 回调必须回环，只适用于本机 CLI 形态 |
| Codex app-server + 订阅令牌 | ✅ | 官方给出按用户令牌驱动 app-server 的写法，但仍是每个用户一个子进程 |
| OpenAI API Key | ✅ | 完全自助，但计费与额度都是账号自己的，标注为 OpenAI API |
| chatgpt.com/backend-api 私有端点 | ❌ | 官方明确不要使用 |

## 二、Qoder：个人访问令牌

Qoder **没有**面向第三方应用的 OAuth 授权流程。官方给出的机器接入方式是**个人访问令牌（PAT）**：

- 创建位置：<https://qoder.com/account/integrations>（国内版 <https://qoder.cn/account/integrations>），页面关闭后无法再次查看，请分别创建并轮换。
- 官方 Agent SDK 读取环境变量 `QODER_PERSONAL_ACCESS_TOKEN`（国际版）或 `QODERCN_PERSONAL_ACCESS_TOKEN`（国内版），对应 `accessTokenFromEnv()`。SDK 把令牌写进一次性授权载荷再启动 CLI，**该变量不会传给 CLI 子进程**，因此不能直接把令牌塞给 CLI。
- 模型目录与积分通过同一个 SDK 会话读取：`getAvailableModels()` 返回 `value` / `displayName` / `isEnabled` / `priceFactor`（模型倍率），`getUsageInfo()` 返回 `userQuota` / `addOnQuota` / `orgResourcePackage`（剩余积分桶）。
- 面向多租户 SaaS 的 Forward 模式需要组织级 Service Account、模板与环境，权限需另行开通，**本次未接入**。
- 服务条款限制转发与转售：以用户自己的 PAT 接入属于用户授权自身账号的用法；把 Qoder 作为对外转售能力需要额外书面授权。

文档：<https://docs.qoder.com/zh/cli/sdk/authentication>、<https://docs.qoder.cn/en/cli/sdk/quick-start>。

## 三、Ardor 的实现范围

「管理模型」里新增「连接 Codex」「连接 Qoder」：

- Codex 走供应商官方授权页；Qoder 只有令牌接入，因此提供明确的令牌输入框（国际版 / 国内版）。
- 连接完成后自动同步该账号的模型目录与额度；模型按来源分组展示。Codex 展示供应商返回的额度窗口与适用费率，Qoder 展示模型倍率与剩余积分。供应商没有给出价格或余额时显示未知。
- 支持断开、同步与重新授权。切换模型只影响后续请求。WorkBuddy 免费默认保留，用户手动选用其他模型时才动用对应连接的额度。

隔离与安全：

- 连接、模型可用性、用量与撤销都按 Ardor 用户隔离；凭据只在服务端用 `ApiKeyCipher` 加密保存，密文以用户 id 作为附加认证数据，换用户解不开。
- 授权事务只存 state 的 SHA-256 摘要，绑定发起会话，一次性消费；回调只凭一次性 state 识别用户，不依赖浏览器仍持有会话 Cookie。
- 后端按该用户当前的可用目录重新校验模型选择，手工构造的模型 ID 不会绕过校验。
- 后端签发短时效签名授权，桥接按其中的凭据以该用户身份调用供应商；桥接不落盘任何凭据，每个请求使用独立的临时目录与会话。

## 四、仍需供应商开通的权限

1. **OpenAI 商业合作方 client id**：公开 Web 部署的 Codex 订阅接入前置条件，需提交 <https://openai.com/form/sign-in-with-chatgpt-interest/>。未开通时公开部署只能落到「OpenAI API」或本机模式。
2. **ChatGPT 订阅用量授权**：用户须在供应商页授予 `chatgpt.tokens.use.direct`，且账号具备 OpenAI 规定的订阅档位；未授予时只可用身份信息，界面显示「未授予订阅额度」。
3. **Qoder PAT 权限范围**：由用户在各自账号的 Integrations 页面自助选择权限与有效期；Ardor 不代管。
4. **Qoder Forward 权限**：若将来要走多租户转发模式，需要 Qoder 组织授权，本次未申请。
5. **Qoder 隔离容器**：候选环境需要按 `docs/LOCAL_MODEL_BRIDGE.md` 准备只允许访问官方服务域名的代理与内部网络。

## 五、部署模式对照

| 接入方式 | 公开 Web | 自托管 / 本机 | 桌面客户端 |
| --- | --- | --- | --- |
| Codex 订阅（开源自注册） | ❌ 回环回调到不了公网 | ✅ | ✅ |
| Codex 订阅（合作方 client id） | ✅ 需先获批 | ✅ | ✅ |
| OpenAI API Key | ✅ 按量计费，标注为 OpenAI API | ✅ | ✅ |
| Qoder PAT | ✅ 需部署侧桥接与隔离容器 | ✅ | ✅ |
| 用户自有中转站 | ✅ 复用现有中转站入口 | ✅ | ✅ |

桌面客户端是连接公网服务器的瘦壳，后端、数据库与模型服务仍在服务器上，因此桌面端的支持范围与对应服务器部署模式一致。

## 六、验收状态

已完成（有测试覆盖）：

- 授权请求的完整参数、两种 client 类别分支、state 与会话绑定、一次性消费与重放拒绝。
- 凭据加密存储与跨用户解密失败。
- 两个隔离测试账号的目录、模型选择与额度凭据互不可见；手工构造请求无法借用他人额度。
- 桥接侧的授权签名校验、过期与篡改拒绝、按来源分发凭据、Codex 走 Responses API 且强制 `store:false`/`stream:true`、超额错误映射、Qoder 容器不挂载共享登录态。

已上线部署实测（`a8865392`，公网 <https://app.ischarlesyang.com>）：

- 迁移 `V99` 已应用到生产库，`user_model_connections` 表就位。
- 桥接已升级到带授权校验的版本，坏令牌被拒（`unauthorized`），令牌未落库。
- `GET /api/model-connections` 返回该用户自己的连接状态；`POST /api/model-connections/codex/start` 返回真实的 OpenAI 授权地址（含 PKCE 参数）。
- 「管理模型」对话框内的「连接 Codex / 连接 Qoder」在生产界面可见。
- 桥接由计划任务守护，进程被杀后 10 秒内自动拉起；已实测恢复。

尚未完成（需要真实凭据与供应商授权，无法在本仓库内合成）：

- 用真实 ChatGPT 账号跑完「连接 → 列出具体模型 → 手动选模并完成一条合成请求 → 查看额度 → 断开」。
- 用真实 Qoder 账号跑同一流程，含倍率与剩余积分读回。
- 公开 Web 部署下的完整走查：需要先拿到合作方 client id。
- Codex 订阅额度窗口的实测展示：公开 API 路径是否下发 `x-codex-*` 额度头需要真实调用确认，未下发时按设计显示未知。

## 七、配置项

| 环境变量 | 说明 |
| --- | --- |
| `APP_MODEL_LOCAL_BRIDGE_GRANT_KEY` | 后端与桥接共享的授权签名密钥（至少 24 字符），对应桥接的 `ARDOR_BRIDGE_GRANT_KEY` |
| `APP_MODEL_OPENAI_CLIENT_ID` | OpenAI 合作方 client id；留空时使用开源自注册流程 |
| `APP_MODEL_OPENAI_CLIENT_SECRET` | 合作方 client secret，可选，只在 HTTP Basic 头使用 |
| `APP_MODEL_OPENAI_REDIRECT_URI` | 精确的回调地址；公开部署必须与登记值完全一致 |
