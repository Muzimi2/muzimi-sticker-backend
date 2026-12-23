# 远程访问与双地址连接安全部署说明

本文只面向本项目的 PC FastAPI 后端（`server/`）与 Android / Windows 客户端（`client/`），说明如何在不公开本机免鉴权服务的前提下，使用 **PC 回环 FastAPI + 用户自有、可选的 FRP HTTPS 中转**，并为客户端配置“本机/局域网主地址 + HTTPS 远程地址”的双地址档案。

> 安全边界：本文是部署与核对说明，不包含真实域名、IP、令牌、证书、`.env`、会话或生产数据，也不需要实际启动服务、修改 VPN 或操作中转节点。示例中的 `<...>`、`REPLACE_WITH_...` 均为安全占位符，不能直接用于生产。

## 1. 推荐拓扑

```mermaid
flowchart LR
    Local["PC 本机客户端 / USB adb reverse 的手机"] -->|"主地址：回环 HTTP + Bearer"| PCAPI["PC 上的 FastAPI 127.0.0.1:8000"]
    Phone["手机（局域网 / Tailscale）"] -->|"主地址：单独私网受保护入口 + Bearer"| Private["私网入口（防火墙限制，不公开）"]
    Private --> PCAPI
    Phone -->|"远程地址：HTTPS + Bearer"| Relay["用户自有 FRP HTTPS 入口"]
    Relay -->|"FRP 控制通道（TLS + 强认证）"| FRPC["PC 上的 frpc"]
    FRPC -->|"仅回环 127.0.0.1:8000"| PCAPI
```

关键原则：

- FastAPI 监听 `127.0.0.1:8000`（或至少不直接对公网开放），由进程内 Bearer 鉴权保护。
- `127.0.0.1` 只属于 PC 自身或 USB `adb reverse` 映射到手机上的回环；手机不能直接访问 PC 的回环地址。手机使用私网主地址时，必须有单独的受保护私网入口（例如受防火墙限制的 LAN/Tailscale 绑定或网关，仍启用 Bearer），不能把 PC 回环当作手机主地址。
- 远程入口只暴露 HTTPS，不暴露本机 `8000`、不暴露免鉴权的 `local-open` 服务。
- FRP 只是可选的中转方式；也可以使用你自有且受信任的 HTTPS 反向代理或私有网络。无论使用哪种入口，都必须满足本文的鉴权、实例标识与 TLS 要求。
- 客户端的远程地址必须是 `https://`；不会使用远程明文 HTTP，也不会跟随重定向。中转/反向代理应直接提供最终 HTTPS 地址，不要用 301/302 把客户端重定向到另一个地址。

## 2. 服务端环境变量与启动门禁

环境变量名以 `server/config.py` 与 `server/auth.py` 为准：

| 变量 | 安全占位示例 | 说明 |
| :--- | :--- | :--- |
| `BACKEND_HOST` / `BACKEND_PORT` | `127.0.0.1` / `8000` | 推荐只监听回环。非回环监听在没有任何 Bearer 令牌时会拒绝启动。 |
| `API_REMOTE_ENABLED` | `true` | 声明该实例可能通过回环隧道/远程入口访问。即使监听回环，也强制 Bearer 鉴权，禁用 `local-open`/`disabled`，并拒绝通配 CORS。 |
| `API_AUTH_MODE` | `bearer` | 远程部署使用 `bearer`。`disabled`/`local-open` 与非回环或 `API_REMOTE_ENABLED=true` 冲突，会启动失败。 |
| `API_INSTANCE_ID` | `muzimi-pc-01` | 非敏感实例标识，仅允许 `[A-Za-z0-9_-]{1,80}`，且不能与任何令牌相同；未配置时默认随机生成。客户端双地址核对时依赖它。 |
| `API_DEVICE_TOKENS` | `phone-lan=REPLACE_WITH_TOKEN_A,phone-https=REPLACE_WITH_TOKEN_B` | 逗号分隔的 `device=token`。设备名唯一（`[a-zA-Z0-9_-]{1,48}`），令牌唯一，且不能与旧版令牌重复。 |
| `API_BEARER_TOKEN` / `API_BEARER_TOKENS` | 不推荐用于多设备 | 旧版共享令牌兼容入口；所有旧版令牌在服务端都映射为同一 actor `user`。 |
| `CORS_ALLOW_ORIGINS` | 留空 | `API_REMOTE_ENABLED=true` 时禁止 `*`；原生 Android/Windows 客户端不需要 CORS。 |
| `TRUST_PROXY_HEADERS` | `true`（默认） | 由 Uvicorn 解析代理头；但任何 `Forwarded`/`Via`/`X-Real-IP`/`CF-Connecting-IP`/`X-Forwarded-*` 都会使回环请求失去 `local-open` 资格。 |

启动时 `validate_runtime_security()` 会快速失败：

- 非回环 `BACKEND_HOST` 且无令牌 → 拒绝启动。
- 显式 `API_AUTH_MODE=bearer` 但无令牌 → 拒绝启动。
- `API_REMOTE_ENABLED=true` 但无令牌，或显式 `disabled`/`local-open`，或 CORS 含 `*` → 拒绝启动。
- `API_DEVICE_TOKENS` 格式非法、设备名重复或令牌复用 → 启动失败。
- `API_INSTANCE_ID` 非法或与令牌相同 → 启动失败。

### 回环开发模式与远程模式的区别

| 场景 | 所需令牌 | 请求条件 | 用途 |
| :--- | :--- | :--- | :--- |
| 回环 `local-open` | 无 | 仅当 `BACKEND_HOST` 是回环、`API_REMOTE_ENABLED=false`、未配置任何令牌、`API_AUTH_MODE` 为默认/`local-open`/`disabled`，并且直连来源是回环、只有一个合法回环 `Host` 头、没有任何代理转发头。 | 仅限本机直接开发调试，**不得**放在 FRP/反向代理/Tailscale 后面，也不得作为双地址主地址使用。 |
| 回环 + Bearer | 有 | 所有受保护接口都要求 `Authorization: Bearer <token>`。 | 本机使用、USB `adb reverse`、以及所有 FRP HTTPS 远程部署。 |
| 非回环 + Bearer | 有 | 所有受保护接口都要求 Bearer；`/api/v1/health` 仍公开。 | 仅当明确需要私网直连时使用，并限制防火墙范围。 |

即使主地址是 `http://127.0.0.1:8000`，只要配置了远程地址，客户端也会以需要鉴权的模式探测主地址；双地址档案两端都必须是 `bearer`，不能利用 `local-open`。

### 令牌生成与设备身份

- 在本地使用受信任的密码管理器或系统凭据管理工具生成并保存高熵随机令牌，只写入未提交的 `.env` 或受保护环境；不要通过命令把密钥打印到终端、日志、文档、URL 查询参数或错误文本。
- `API_DEVICE_TOKENS` 中每个设备令牌对应一个独立 actor：`device:<name>`。该 actor 用于可续传上传隔离、预检审批绑定和审核记录署名。
- 旧版 `API_BEARER_TOKEN(S)` 都映射到同一个 actor `user`。需要跨设备隔离或审计时，优先使用 `API_DEVICE_TOKENS`。
- 同一个客户端的“主地址”和“远程地址”应分别配置不同令牌，不要把同一个令牌同时填到两端；客户端也会拒绝两端令牌相同。两端令牌对应不同 actor，因此可续传分片必须在发起传输的原地址/原令牌上续传，不能切到另一端令牌续传。

## 3. PC FastAPI 的部署要求

1. 保持 `BACKEND_HOST=127.0.0.1`，`API_REMOTE_ENABLED=true`，`API_AUTH_MODE=bearer`，为每台设备配置独立 `API_DEVICE_TOKENS`，并固定一个非敏感 `API_INSTANCE_ID`。
2. 如需局域网主地址，只绑定私网接口或在受防火墙保护的私网范围内监听；同时保留 Bearer 与 `API_REMOTE_ENABLED=true`。不要把 `8000` 端口映射到公网。
3. 不要把 `/docs`、`/redoc`、`/openapi.json` 直接暴露到公网；这些 FastAPI 文档/规范路径本身没有 Bearer 保护。应在 FRP/反向代理层屏蔽或限制来源。`/api/v1/health` 是公开存活探针，只返回 `status/service/version`，不要让它替代鉴权检查。
4. 不要把本机浏览器访问、桌面端自带的“本机后端”或任何无令牌进程暴露给中转；远程入口只能转发到已启用 Bearer 的 FastAPI 实例。
5. 远程入口若使用路径前缀，例如 `https://<studio-domain.example>/studio`，代理必须保留并转发客户端拼出的 `/studio/api/v1/...` 路径语义（把前缀剥离后交给 FastAPI），并保留原始 `Authorization` 头和相对媒体路径。客户端只接受与当前 Base URL 同源的媒体地址，且必须包含该前缀。
6. 代理必须关闭 SSE 缓冲、缓存和压缩重写，尤其是 `/api/v1/jobs/{job_id}/events`；保留 `Last-Event-ID`、`text/event-stream` 和长连接超时。客户端不跟随重定向，所以不要给已配置的 HTTPS 地址返回 301/302。
7. 为上传接口保留足够的请求体上限与超时：分片续传单块默认为 `256 KiB`（服务端可配置范围为 `16 KiB–4 MiB` 的块上限），单文件默认上限 `50 MiB`，单批默认上限 `100 MiB`；旧版 multipart 直传单文件上限也是 `50 MiB`。
8. 建议在远程入口启用最小化暴露、来源限制/速率限制、日志脱敏，并保护 FRP 控制端口与管理面板；不要将 FRP 管理面板或控制端口无限制公开。不要记录 `Authorization` 头或完整令牌。
9. 如果在 FRP 前再加额外网关或反向代理，必须显式限制公开路由（例如仅放行必要的 `/api/v1/*` 且保留鉴权，拒绝 `/docs`、`/redoc`、`/openapi.json`、管理界面与未知路径）；额外网关不得绕过或替代 FastAPI Bearer 校验，并应继续转发 `Authorization`。

## 4. 可选的用户自有 FRP HTTPS 中转

以下仅是安全部署示意，不要求也不执行任何真实操作。字段名与证书放置位置请按你实际使用的 FRP 版本和证书管理方式核对；不要把示例占位符替换成真实值后提交到 Git。

```toml
# frps.toml（中转节点；占位示意）
bindPort = 7000
vhostHTTPSPort = 443

auth.method = "token"
auth.token = "<FRP_CONTROL_SECRET>"
transport.tls.force = true
```

```toml
# frpc.toml（PC 端；占位示意）
serverAddr = "<relay-host.example>"
serverPort = 7000

auth.method = "token"
auth.token = "<FRP_CONTROL_SECRET>"
transport.tls.enable = true
transport.tls.trustedCaFile = "<FRP_TRUSTED_CA_PATH>"
transport.tls.serverName = "<relay-host.example>"

[[proxies]]
name = "muzimi-studio-https"
type = "https"
customDomains = ["<studio-domain.example>"]

[proxies.plugin]
type = "https2http"
localAddr = "127.0.0.1:8000"
crtPath = "<CERT_FULLCHAIN_PATH>"
keyPath = "<CERT_PRIVATE_KEY_PATH>"
```

安全核对清单：

- FRP 控制通道必须启用 TLS 与高强度认证令牌：frps 强制 TLS，frpc 必须通过受信任 CA 与 `serverName` 验证对端身份，不要跳过证书校验；FRP 认证令牌与 `API_DEVICE_TOKENS` 分开生成、分开保存，不使用默认或弱口令。
- 公网只开放 HTTPS 入口；不要同时开放明文 HTTP 或把 `127.0.0.1:8000` 直接交给公网。
- HTTPS 证书必须是设备信任链可验证的有效证书，域名与远程地址一致；不要依赖客户端跳过证书校验。
- `localAddr` 只能是 `127.0.0.1:8000`（或受保护的等价回环目标），不能是无鉴权的其他本地服务。
- 在代理层按第 3 节处理 SSE 不缓冲、重定向禁用、路径前缀、请求体大小和 `/docs` 屏蔽。
- 若额外增加网关或反向代理，必须按第 3 节显式限制公开路由，不能默认转发全部路径或绕过 Bearer 校验。
- 如果使用自己的反向代理终止 TLS：同样只监听 HTTPS、校验上游仅回环与对端证书、转发 `Authorization`、不缓存 API 响应、不重写媒体路径，并限制公开路由。

## 5. 客户端双地址配置与核对

客户端连接档案（`client/shared/.../profile/`）允许：

- **主地址（`baseUrl`）**：必须是回环或私网地址（RFC1918、CGNAT `100.64.0.0/10`、IPv6 ULA/link-local 等）。回环 HTTP 可直接使用；私网明文 HTTP 必须显式开启 `allowLanHttp`。示例：`http://127.0.0.1:8000`（PC 本机或 `adb reverse tcp:8000 tcp:8000`）、`http://<private-lan-ip>:8000`。
- **远程地址（`remoteUrl`）**：可选，必须使用 `https://`，必须与主地址不同源；示例：`https://<studio-domain.example>` 或 `https://<studio-domain.example>/studio`。
- 两端的令牌按 `profileId + canonicalUrl` 分别加密存储（Android Keystore / Windows DPAPI），界面不回显，改地址不沿用旧令牌；两端令牌必须不同且都有效。

### 保存/测试时的端点核对

客户端的“测试连接”和“保存档案”会执行以下检查，任一失败都不会保存为可用双地址档案：

1. 解析并规范化主地址与远程地址，拒绝用户信息、查询/片段、点段、非法端口等。
2. 探测两端 `GET /api/v1/health`：要求 `status == "ok"` 且 `service == "muzimi2-sticker-backend"`。
3. 用各自的 Bearer 令牌探测两端 `GET /api/v1/status`：要求成功且 `auth_mode == "bearer"`；双地址模式下即使主地址是回环也要求 Bearer，不接受 `local-open`。
4. 比对两端返回的 `instance_id`：必须非空且完全一致，随后把该实例标识固定到连接档案。之后连接任意一端都必须匹配该固定值；不匹配会停止连接，不覆盖原绑定。若确实更换了服务实例，需要新建/重新核实连接档案。

可以用安全占位符手工核对（请用本地受保护的变量，不要把真实令牌写进命令历史或文档）：

```bash
# 主地址示例（占位）
curl -sS http://127.0.0.1:8000/api/v1/health
curl -sS -H "Authorization: Bearer $STUDIO_PRIMARY_TOKEN" \
  http://127.0.0.1:8000/api/v1/status

# 远程地址示例（占位域名；必须为 HTTPS）
curl -sS https://<studio-domain.example>/api/v1/health
curl -sS -H "Authorization: Bearer $STUDIO_REMOTE_TOKEN" \
  https://<studio-domain.example>/api/v1/status
```

期望核对点：

- `/api/v1/health` 返回 `{"status":"ok","service":"muzimi2-sticker-backend","version":"..."}`，且远程与主地址的服务名一致。
- `/api/v1/status` 返回 200，`auth_mode` 为 `"bearer"`，`instance_id` 与两端一致且等于 `API_INSTANCE_ID`（或服务端启动时生成的固定值）。
- 缺少/错误令牌应返回 401（带 `WWW-Authenticate: Bearer`）；如果远程地址被代理误开放成无鉴权访问，属于配置错误，应立即停止暴露。
- `/api/v1/status` 只返回计数与 `bot_configured`/`llm_configured` 等布尔/聚合信息，不含任何令牌或密钥。

### 运行时的双地址路由

- 连接路由有 `AUTO`、`PRIMARY`、`REMOTE`。`AUTO` 默认先访问主地址；只有**首次只读连接加载**遇到网络类失败时，才会尝试远程地址并使用远程令牌。显式 `PRIMARY` / `REMOTE` 不会自动切换到另一端。
- 连接中途不会自动故障切换；需要用户在设置中显式“重新连接”。重新连接不会重放任何待处理请求，尤其不会重放发布、同步或上传写入。
- 一旦选中某端，后续 REST、SSE、媒体和上传请求都绑定该端及其令牌；切换路由相当于切换 Base URL，需要重新建立连接。
- 媒体 URL 必须是与当前 Base URL 同源的 `/api/v1/media/...` 或 `/api/v1/publications/.../media/...`；代理若返回跨源绝对地址、缺少路径前缀或重定向，客户端会拒绝。Bearer 只附加到同源契约请求，不进入 URL 查询参数。

## 6. 快照与 OpenAPI 核对

### 契约快照

- 仓库静态契约是 `docs/openapi.json`；当前核对结果为 **50 条路径、53 个操作、76 个 Schema 组件**。V2 的 `/transfers`、`/workflows`、`/ideas`、`/publications` 与 `/packs/{pack_id}/reconcile` 已包含在内。
- 不要手改 `docs/openapi.json`；维护者应使用 `uv run python -m server --export-openapi docs/openapi.json` 从实时应用重新导出，并运行 `tests/test_openapi_contract.py` 与客户端 `:shared:verifyApiContract` 核对。该导出命令不启动服务，也不读取真实凭据。
- OpenAPI 快照只说明接口路径/字段/鉴权标记，不证明某个远程中转配置的实际安全性。

### 审批快照（内容核对）

远端写操作在服务端使用一次性预检审批快照：

- **发布**：`POST /api/v1/drafts/{draft_key}/publish` 的 dry-run 会核对草稿状态、过期标记、目标频道、文案、媒体文件、manifest 与参数，并返回 `preflight_id`。执行时必须同时 `execute=true`、`confirm=true`，并携带该 `preflight_id`。
- **贴纸包同步**：`POST /api/v1/packs/{pack_id}/sync` 的 dry-run 会核对 manifest、活动 WebM 哈希、远端包/条目状态、同步选项等，并返回 `preflight_id`。执行时同样需要双 true 与该 `preflight_id`。
- `preflight_id` 是一次性的，默认有效期 `300` 秒，并绑定 `kind`（publish/sync）、目标、**调用者 actor** 与内容指纹。内容、选项、目标或 actor 变化，或已过期、已使用，执行都会返回 `409`，需要重新 dry-run。
- 客户端在确认前还会重新读取草稿/贴纸包并比较快照（修订号、更新时间、文案、过期状态、媒体、贴纸包条目等）；发现变化会作废确认并要求重新预检。
- 因此，若在网络不稳定时从主地址切到远程地址且两端使用不同令牌，或者换用不同设备令牌，之前 actor 生成但尚未执行的预检不能跨身份执行；必须在新连接上重新预检。
- 若写入结果不确定（超时、断线、响应异常等），服务端/客户端会进入 `uncertain` 并锁定自动重试。人工核对频道或远端贴纸包后，分别使用：
  - `POST /api/v1/publications/{publication_id}/reconcile`，请求体 `{confirm: true, published: true|false, message_ids: [...]}`；
  - `POST /api/v1/packs/{pack_id}/reconcile`，请求体 `{confirm: true, checked: true}`。
  未确认前不要重复发送；这两个接口只记录人工核对结果，不重新发送 Telegram 请求。

## 7. 测试范围与限制

仓库现有相关自动化测试（均使用临时 SQLite、假客户端或 mock，不需要真实 Telegram 凭据）：

- 服务端：`tests/test_server_auth_and_media.py`（local-open/回环/非回环 fail-fast、Bearer 与脱敏、媒体安全）、`tests/test_openapi_contract.py`（静态 OpenAPI 与实时导出兼容性）、`tests/test_transfers.py`（分片续传、actor 隔离、哈希校验）、`tests/test_server_editorial_workflow.py`（预检审批恢复、作品档案与不确定结果核对、工作流确认/重试）、`tests/test_workflow_pipeline.py`（工作流参数、未知分类确认、重试范围）、`tests/test_server_packs.py`（贴纸包同步与核对）。
- 客户端：`:shared:desktopTest` 中的 `DualAddressConnectionTest`（AUTO 回退使用远程独立令牌、实例不一致阻断、显式主路由不静默切换）、`V2ApprovalGateTest`（一次性 `preflight_id`、不确定锁定、预检过期重新预检）、`WorkflowDedupeTest`（批次去重与不确定结果不重建）、`ResumableUploadTest`（断点续传与暂停恢复）、`SseReplayTest`、`ApiContractTest`。

限制与边界：

- 自动化测试不覆盖真实 FRP 节点、真实公网 DNS/TLS 证书、运营商 NAT、防火墙、代理超时或真实 Telegram 写入；这些必须由你在受控环境按第 3–6 节逐项核对。
- 测试通过不代表任何第三方中转服务可信；不要使用不可信或共享的公共 FRP/代理。
- 客户端没有令牌跳过 TLS 校验的开关，也没有自动重试写入的机制；不要通过修改代理为明文或去掉鉴权来“解决”连接问题。

## 8. 断点恢复与工作流限制

### 可续传上传（`/api/v1/transfers`）

- 上传状态保存在 `library/_inbox/.transfers/<sha256(actor)>/<transfer_id>/`，**按 actor 隔离**：不同设备令牌看不到彼此的 transfer；无效 ID 或非本 actor 返回 `404`。旧版共享令牌都映射为 `actor=user`，彼此不隔离。
- 默认暂存有效期 `24` 小时；过期返回 `410` 并删除暂存。无效分片/大小不符/哈希不符会按接口返回 `400/404/409/413/422`；偏移不一致时服务端返回当前偏移和 `accepted: 0`，由客户端从服务端偏移继续。
- 客户端不会自动重试失败分片；网络失败后保存已确认偏移并暂停，需要用户显式继续。服务端重启不会清除磁盘上的暂存分片（仍在 TTL 内），但不会自动恢复上传会话；客户端本地待续传记录按连接档案保存，过期或 404/410 会重新创建并从零开始。
- 同一个客户端在主地址与远程地址使用不同设备令牌时，两端是不同 actor：分片必须在发起传输的原地址/原令牌上续传，不能切到另一端令牌续传（另一端返回 `404`）。只有在原地址继续才能保留已有偏移；若必须切换地址/令牌，需在新地址重新创建 transfer 并从零开始。
- `complete` 在成功写入 `complete` 状态后才幂等；它校验全部文件大小与 SHA-256 后调用与 multipart 相同的手动入库逻辑，默认分类参数相同，但**不支持**旧版直传的 `auto_convert` 自动转码衔接。若 `complete` 响应丢失，可重试 `complete`；若服务端在入库中途崩溃，可能已部分落盘/入库，需要检查本地已有结果并依赖去重逻辑，不能假设跨文件回滚。

### 工作流批次（`/api/v1/workflows`）

- 仅处理显式指定的 `sticker_ids`（正整数、去重、最多 `500` 个，必须全部存在且非重复项）；不是全库后台自动运行，也不会自动扫描未选中的贴纸。
- `upscale` 必须是 `none` 或已支持的模型；`antiflicker` 必须是已支持模式，且非 `none` 时必须配合非 `none` 的 `upscale`。GPU 相关任务仍受单卡 GPU 互斥队列限制。
- 工作流是 **本地流水线**：转换 → 规则分组/离线启发式打标（`HeuristicFallbackTagger`，不调用 VLM/AI 模型）→ 本地 manifest → 本地草稿。**不会**同步贴纸包、上传 Telegram 或发布频道；后续远端发布仍需单独走预检/双确认门禁。manifest 命名空间为 `workflow_<workflow_id>`，slug 由命名空间 + 基础 slug + 精确贴纸集合哈希确定（≤20 字符，叶子固定 `manifest.json`）：同批次同集合重试稳定，不同批次或不同集合互不覆盖；生成的 manifest 只能包含当前选中的贴纸。
- 分类采用本地可信证据，而不是“画师/角色非空即通过”：`version_method=user_confirmed`、可信来源元数据（非空且非弱来源，含 `manual_upload`）、启用的 `workflow_aliases`、启用的文件名模板、可信 SHA-256 精确匹配、已确认分类对的规范化匹配；占位值（`manual`、`general`、`unknown`、`unclassified`、`none`、`n/a`、`-`、`未分类`、`未分类系列`、`未分类_待核验`、`待确认`、`未知画师`、`未知角色`，按 NFKC/大小写/空白规范化）不通过。多个候选分类对不一致返回 `source=conflict`（`conflicting_metadata_evidence`）；近重复 dHash（Hamming ≤6）分类冲突返回 `source=conflict:near_duplicate`（`near_duplicate_metadata_conflict`）；近重复只用于发现冲突，不作为分类依据。缺证据停在 `insufficient`（`near_duplicate_present` 或 `insufficient_metadata_evidence`）。`/confirm` 要求非占位 `artist`/`character`，更新贴纸元数据并记录可复用的原始别名；确认只接受该工作流中待确认的贴纸 ID。
- 转换阶段按条归属的失败只把失败条目标为 `failed`（`stage=convert`），其余成功条目继续建包/出稿；最终状态优先为 `needs_confirmation`（仍有待确认项），否则存在失败项为 `failed`，否则 `completed`。之后 `/retry` 指定这些失败 ID 时只重跑它们，已完成条目与草稿保持不变；无逐条归属的批量失败或取消则使当前批次失败。
- `idea_id` 必须指向已存在选题（否则 `422`）；创建时把选题 `batch_id` 关联到工作流并把 `planned` 改为 `in_progress`；工作流完成且只有一个不同 `draft_key` 时，若选题 `draft_key` 为空则补上。不会自动把选题标记为 `done`。
- 同一工作流同时只允许一个活动任务；活动期间再次提交/确认/重试返回 `409`。重试只接受 `failed` 或 `needs_confirmation` 条目（未指定 `sticker_ids` 时默认全部可重试项）；`completed` 条目不能重试。工作流没有独立的删除或取消路由，取消应调用对应 `POST /api/v1/jobs/{job_id}/cancel`。
- 服务端重启时，遗留的 `queued`/`running` 工作流及其条目会被标记为 `failed`（`interrupted by server restart`），不会自动续跑；只能显式调用 `/retry` 或 `/confirm`。已产生的本地 WebM、manifest 或草稿不会事务性回滚，重试是从选中条目的转换阶段重新编排当前可处理项。
- 除工作流外，旧版五阶段 `/api/v1/pipeline/*` 任务彼此独立建任务，不会自动串成完整流程（只有 `collect/upload` 的 `auto_convert=true` 会顺带创建一个转换任务）；服务端重启同样把所有遗留的 `queued`/`running` 任务标记为 `failed`，不会自动恢复。

### 发布/同步的不确定结果与恢复

- 服务端启动恢复时，处于 `sending` 阶段的远端审批会转为 `uncertain`，`queued`/`ready` 的审批会被清除；遗留活动任务被标记为 `failed`。因此崩溃、重启或发送中途断线后，不能假定远端未执行，也不能自动重发。
- 发布返回 `status="uncertain"` / `executed=false` 时，作品档案已保存待核对记录和 `publication_id`；必须先在频道核实，再调用发布核对接口。同步任务以 `uncertain` 终态结束时，必须核实远端贴纸包，再调用贴纸包核对接口。
- 审核记录、作品档案和贴纸包状态可用来人工判断，但**不要把“SSE 重连/Last-Event-ID 重放”当作写入恢复机制**：SSE 只重放任务事件，不重放已发出的发布/同步请求；客户端任务中心也不是后台常驻服务，应用退出或断网期间不会代为继续等待或重试。
- 发布成功后作品档案保存的是审核时的文案与媒体快照（独立归档在 `library/_collections/_publications/draft/<publication_id>/`，媒体接口按哈希校验），不随之后的草稿编辑而改变；需要核对“当时发了什么”时以作品档案为准。

## 9. 参考部署记录（云主机 + SSH 反向转发方案示例）

以下为一种已验证的部署形态，仅保留通用步骤；具体主机地址、SSH 密钥与证书路径只保存在本机，不写入仓库。

- **拓扑**：手机/外网 → `https://<relay-host.example>`（云主机 nginx 443，TLS 终止）→ `127.0.0.1:<remote-bind-port>`（云主机上 sshd 的 remote forward 监听）→ SSH 隧道 → 电脑 `127.0.0.1:8000`（FastAPI，`API_REMOTE_ENABLED=true`，仅设备令牌 Bearer）。
- **为什么不用 FRP**：云主机已有其他服务占用 frps 常用端口，为避免相互影响，中转采用 OpenSSH 反向转发（仅占用 80/443 与云主机回环上的转发端口）。电脑主动外连，无需在云主机防火墙额外开放端口。
- **证书**：Let's Encrypt **IP 证书**（profile `shortlived`，6 天有效），由 acme.sh 通过 webroot 校验自动续期，证书部署在 nginx HTTPS 配置，并由定时任务执行 `nginx -t && systemctl reload nginx` 重载。手机端信任正常，无需关闭证书校验。证书、续期账户与 webroot 路径仅保存在主机本机，不入库。
- **nginx 站点**：80 端口只做 ACME 与跳转 HTTPS；443 为 `default_server`，`proxy_buffering off` 支持 SSE，`client_max_body_size 64m`，并按第 3 节屏蔽 `/docs`、`/redoc`、`/openapi.json`。
- **云主机登录钥匙**：使用专用免密 SSH 密钥，公钥只加入部署账户的 `authorized_keys`；私钥、密钥路径与主机信息保存在本机受保护位置，不入库。
- **电脑端启动**（窗口保持打开即持续运行，Ctrl+C 停止）：`client/tools/start_relay.cmd` 或 `uv run --offline --no-env-file --no-sync python -I client/tools/relay_backend.py`。它在 `library/_inbox/relay/config.json` 保存稳定的 `instance_id` 与各设备令牌，并启动 FastAPI 与 `ssh -R 127.0.0.1:<remote-bind-port>:127.0.0.1:8000`（断线自动重连）。**不要把该 config.json 提交或外发**（library 已被 Git 忽略）。
- **手机端档案**：单档案 "PC USB"：主地址 `http://127.0.0.1:8000`（USB `adb reverse tcp:8000 tcp:8000` 或本机），远程地址 `https://<relay-host.example>`，两端分别填独立设备令牌。保存时会双端核实同一 `instance_id`；**自动连接**先试主地址，网络失败才走 HTTPS；也可在卡片上手动选“仅 HTTPS”。App 冷启动回到示例模式后，到 设置 → PC USB → 自动连接。
- **令牌录入助手**：手机聚焦对应输入框后运行 `uv run --offline --no-env-file --no-sync python -I client/tools/relay_pair.py --serial <adb序列号> --device <设备名>`，令牌从 config.json 读取，不打印不落日志。
- **已验证**：外网 `https://<relay-host.example>/api/v1/health` 200；无令牌访问 `/api/v1/status` 401；携带对应设备令牌读取状态与草稿列表 200；移除 USB 转发后点“自动连接”自动回退到 HTTPS 并正常显示真实草稿与详情预览；恢复 USB 后“自动连接”走本地。已在 Android 真机上实测。
- **注意**：电脑睡眠/关机或 `relay_backend.py` 停止后，外网连接会中断；电脑恢复后重新运行 `start_relay.cmd` 即可（令牌与实例 ID 不变，手机无需重新配置）。IP 证书自动续期，失效只影响 HTTPS 入口，不影响本地后端。
