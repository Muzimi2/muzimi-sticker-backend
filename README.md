# Telegram 表情包自动化制作与审核后端（@muzimi2）

面向 Telegram 表情包分享频道 [t.me/muzimi2](https://t.me/muzimi2) 的 **纯后端服务（Pure Backend Service）+ CLI** 自动化生产、审阅修订与 Bot 辅助发布流水线。

- **纯后端 API（`server/`）**：基于 FastAPI 提供 `/api/v1` REST API、**SSE 异步任务进度流**、**HTTP Range（206）媒体流式播放**、完整 **A2 审阅/退回/AI 与手动文案修订/自定义预览重绘**闭环，可直接对接 Android App 或任意移动端/桌面客户端（附 OpenAPI 3.1 规范：[docs/openapi.json](docs/openapi.json) 与客户端接入指南：[docs/api.md](docs/api.md)）。
- **V2 API 与客户端**：新增可续传分片上传 `/api/v1/transfers`、显式贴纸批次 `/api/v1/workflows`、选题 `/api/v1/ideas`、永久发布档案与人工核对 `/api/v1/publications`、一次性预检 `preflight_id` 与贴纸包同步核对 `/api/v1/packs/{pack_id}/reconcile`；仓库内 `client/` 提供 Android / Windows KMP 客户端，支持主地址 + 远程 HTTPS 双地址档案与独立设备令牌。当前静态 OpenAPI 共 **50 条路径 / 53 个操作 / 76 个 Schema**；安全远程部署与核对见 [docs/remote-access.md](docs/remote-access.md)。
- **CLI 100% 兼容**：全部 4 个生产阶段均保留独立 CLI 入口，便于本机批处理、断点续跑与调试。
- **人工审批发布红线**：所有远端 Telegram 写操作（贴纸包上传/同步、频道发帖）默认走 **Dry-Run 预览**，CLI 必须显式 `--execute`、API 必须同时显式传入 `execute=true` 与 `confirm=true` 并携带一次性预检编号才会执行；结果不确定时锁定自动重试并需人工核对；严禁提交或泄露 `.env` 凭据。

## 系统架构与模块总览

```mermaid
flowchart LR
    Client["Android / 外部客户端"] -->|"Bearer Auth · REST / SSE / Range 206"| API["FastAPI 纯后端 (server/)"]
    CLI["本机 CLI (uv run)"] --> Pipe["4 阶段生产引擎 (collect / convert / pack+tagger / draft)"]
    API --> Jobs["JobManager (CPU/IO 池 + RTX 4060 单卡 GPU 互斥锁)"]
    API --> Review["审阅修订服务 (copy_reviser / preview_grid / pack_service)"]
    Jobs --> Pipe
    Review --> DB[("SQLite WAL 台账 library/catalog.sqlite")]
    Pipe --> DB
    Pipe --> Media[("资产库 library/ (raw / webm / pack / draft)")]
    API -->|"受控 Bot API (需 execute=true + confirm=true)"| TG["Telegram Bot API (@muzimi2)"]
```

| 模块 / 阶段 | 目录 | 状态 | 核心能力与产出 |
| :--- | :--- | :--- | :--- |
| **纯后端服务与审阅 API** | `server/` | 已落地 | FastAPI REST + SSE 异步任务队列、GIF/图片/ZIP 直传与 V2 可续传分片上传（`/api/v1/transfers`）、本地批次工作流（`/api/v1/workflows`）、选题与发布档案（`/api/v1/ideas`、`/api/v1/publications`）、RTX 4060 单卡 GPU 互斥锁、HTTP Range 206 媒体流、A2 审阅/退回/AI 文案修订/预览重绘、Fail-Fast Bearer 鉴权、设备令牌与双确认/一次性预检发布门禁 |
| **1. 资源搜集与清洗** | `collect/` | 已落地 | 东方表情包元数据抓取 + **用户直传 GIF/WebP/PNG/JPG/APNG 与 ZIP 包入库**（`manual_ingest.py`）、并发下载、SHA-256 / dHash 去重、春也多信号版本分类与 CSV 台账汇总 |
| **2. 超分与 WebM 压制** | `convert/` | 已落地 | GPU 神经超分（官方 Real-CUGAN）、运动补偿时域去闪烁（`hybrid_mc`）、Voronoi Alpha Bleeding、2-pass VP9 闭环压制与 7 项 `ffprobe` 门禁、三段解耦加速流水线 |
| **3. 打标、建包与同步** | `pack/` + `tagger/` | 已落地 | 纯视觉打标模型（`haruya_emoji_v1`）、人工模板真值对齐、核心版本两两组合（1–2 版/包）+ 主题整包顺延不拆散的自动编包、Emoji 情绪置顶排序、Bot API 断点同步（含远端标题与排序对齐）与 CSV 索引 |
| **4. 预览图与审核发布** | `draft/` | 已落地 | 单包无畸变分层动态/静态预览网格（`≤20` 格，支持置顶/排除指定贴纸）、结构化频道文案 `post_draft.md`、默认 `--dry-run` 校验与确认后 `--execute` 通过 Bot 发布至 `@muzimi2` 及 `channel_posts` 归档 |

## 目录结构

```text
Telegram stikers/
├── .env.example              # 环境变量配置模板（零真实密钥，复制为 .env 后填写）
├── .gitignore                # 严格忽略 .env、library/、models/、*.sqlite 等大文件与敏感文件
├── .python-version           # 固定 Python 3.11
├── AGENTS.md                 # 根协作宪章（极简总纲：TG 禁令、全局契约、渐进路由）
├── README.md                 # 本文件：项目总览、纯后端启动、目录说明与常用命令
├── pyproject.toml            # uv Python 3.11 项目配置（含 PyTorch CUDA 12.6 源与 FastAPI 依赖）
├── uv.lock                   # 精确依赖锁文件
├── server/                   # 纯后端 HTTP/SSE 服务（面向 Android / 外部客户端）
│   ├── __main__.py           # 入口：启动 Uvicorn 服务或 --export-openapi docs/openapi.json
│   ├── app.py                # FastAPI 应用工厂（lifespan 恢复、CORS、脱敏异常处理、路由装配）
│   ├── config.py             # BackendSettings（含非回环地址强校验 Bearer Token 门禁）
│   ├── auth.py               # 常量时间 Bearer 鉴权 + 远端写操作双确认门禁
│   ├── db.py                 # SQLite WAL 写串行化 + jobs / job_events / review_events / draft_revisions
│   ├── schemas.py            # Pydantic v2 请求/响应 DTO（驱动 OpenAPI 3.1）
│   ├── jobs.py               # 持久化异步任务队列（CPU/IO 池 + GPU 单卡互斥 + SSE 实时推送与断线重放）
│   ├── media.py              # LIBRARY_ROOT 安全路径防穿越校验 + HTTP Range (206) 流式传输
│   ├── copy_reviser.py       # AI 文案修订（Gemini / OpenAI-compat / 离线兜底）+ Telegram HTML 校验
│   ├── workflow.py           # V2 本地批次工作流（转换→离线分组→manifest→本地草稿，不写 Telegram）
│   ├── services/             # pipeline / review / pack / publication / transfer / template / analytics 业务编排
│   └── routers/              # health / jobs / drafts / packs / media / analytics / transfers / editorial 路由
├── client/                   # Android / Windows KMP 客户端（双地址连接、审核台、任务中心、可续传上传）
├── docs/
│   ├── api.md                # Android / 客户端 REST + SSE + HTTP Range 完整接入指南（含 V2）
│   ├── remote-access.md      # PC FastAPI + 可选 FRP HTTPS 中转、设备令牌、双地址与核对限制
│   ├── openapi.json          # 导出的 OpenAPI 3.1 静态契约（50 路径 / 53 操作 / 76 Schema）
│   ├── environment.md        # 本机软硬件环境、依赖清单、模型权重与工具手册
│   ├── emoji_tagger_plan.md  # 春也纯视觉多帧 Emoji 分类模型技术方案与实测记录
│   └── adr/                  # 架构决策记录（技术选型与避坑拍板档案）
├── shared/                   # Layer 0 公共底座（零反向依赖，含 AGENTS.md）
│   ├── paths.py              # 资产路径契约与 Windows 安全路径清洗
│   ├── catalog.py            # SQLite 全局台账、忙等待重试与去重逻辑
│   ├── env.py                # 本地 .env 安全加载与日志凭据脱敏
│   ├── ffmpeg.py             # FFmpeg/FFprobe 定位与 Telegram 7 项合规校验门禁
│   ├── keyframes.py          # WebM 透明帧均匀采样、4 帧关键帧条与静态封面生成
│   ├── tg_client.py          # 受限 Telegram Bot API 客户端（贴纸包管理 + 频道发帖）
│   ├── emoji.py              # Telegram Unicode Emoji 与搜索关键词规范化
│   └── verify_env.py         # 一键环境自检脚本
├── collect/                  # 阶段 1：采集、用户直传入库（manual_ingest.py）、去重与分类（含 AGENTS.md）
├── convert/                  # 阶段 2：超分、去闪烁与 VP9 WebM 转换（含 AGENTS.md）
├── pack/                     # 阶段 3：全自动编包、打标接入与受限 Bot API 同步（含 AGENTS.md）
├── tagger/                   # 阶段 3 视觉打标引擎：词表、模板真值、数据集导出与离线推理模型
├── draft/                    # 阶段 4：单包预览网格、频道文案草稿与受限 Bot 发帖（含 AGENTS.md）
├── .agents/skills/           # Agent 按需工作流技能手册（渐进式披露）
├── tests/                    # pytest 单元测试与后端全链路回归测试
├── models/                   # 本地 AI 模型权重（不入 Git：upscale/ 与 tagger/）
└── library/                  # 表情包资产总库与台账（不入 Git）
    ├── catalog.sqlite        # 全局 SQLite 台账（业务表 + 后端任务/审阅/选题/发布档案/工作流/统计表）
    ├── _inbox/               # 临时收件箱、下载暂存与训练数据集（媒体 API 禁止访问）
    ├── _collections/         # 跨角色混搭合集
    └── <作品>/<子作品>/<角色>/<画师>/[<版本>/]
        ├── raw/              # 清洗去重后的原始素材（只读保护）
        ├── webm/             # 100% 合规 ≤256 KiB 成品 WebM
        ├── pack/             # manifest.json（轻量声明）
        └── draft/            # preview_grid.mp4 / .png + post_draft.md
```

## 快速上手

所有命令统一通过 `uv run` 在 `.venv/`（Python 3.11）中运行，严禁混用全局 `pip` 或 `conda`。

### 1. 环境初始化与配置文件准备

```powershell
# 1. 同步虚拟环境（自动安装 CUDA 12.6 版 PyTorch、FastAPI 及全部依赖）
uv sync

# 2. 复制环境变量模板并按需填写（.env 已被 .gitignore 忽略，切勿提交到 Git）
Copy-Item .env.example .env

# 3. 一键环境自检（Python / uv / Pillow / FFmpeg VP9 / RTX 4060 GPU / 目录规范）
uv run python shared/verify_env.py

# 4. 运行单元测试
uv run pytest
```

### 2. 启动纯后端 API 服务（面向 Android / 外部客户端）

```powershell
# 启动 FastAPI + Uvicorn 服务（默认监听 127.0.0.1:8000）
uv run python -m server

# 导出静态 OpenAPI 3.1 契约文件（供 Android Retrofit / OpenAPI Generator 生成客户端代码）
uv run python -m server --export-openapi docs/openapi.json
```

服务启动后可访问：
- 交互式 Swagger 文档：`http://127.0.0.1:8000/docs`
- 实时 OpenAPI 3.1 JSON：`http://127.0.0.1:8000/openapi.json`（当前 **50 条路径 / 53 个操作 / 76 个 Schema**，含 `POST /api/v1/pipeline/collect/upload` 直传 GIF/图片/ZIP 与 `auto_convert=true` 衔接阶段 2 转码、只读模板预览 `POST /api/v1/drafts/{draft_key}/template-preview`、扩展 B 运营统计 `/api/v1/analytics/*`，以及 V2 `/api/v1/transfers`、`/api/v1/workflows`、`/api/v1/ideas`、`/api/v1/publications` 与 `/api/v1/packs/{pack_id}/reconcile`）
- 完整客户端接入与审阅流指南：[docs/api.md](docs/api.md)
- 双地址远程访问与 FRP HTTPS 安全部署说明：[docs/remote-access.md](docs/remote-access.md)

### 安全与发布红线说明

- **非回环地址强制鉴权（Fail-Fast）**：默认 `BACKEND_HOST=127.0.0.1` 在无令牌时仅允许直连回环的 `local-open` 开发模式（带代理转发头或非回环 Host 即拒绝免鉴权）；若配置为 `0.0.0.0`、局域网 IP 或 Tailscale IP，则必须配置 `API_BEARER_TOKEN` / `API_BEARER_TOKENS` 或 `API_DEVICE_TOKENS`。远程/FRP 部署必须设置 `API_REMOTE_ENABLED=true`、`API_AUTH_MODE=bearer` 与固定非敏感 `API_INSTANCE_ID`，此时即使监听回环也强制 Bearer，且禁止 `local-open` 与通配 CORS。
- **设备令牌与双地址核对**：`API_DEVICE_TOKENS` 使用逗号分隔的 `device=token`（设备名与令牌均唯一，不复用旧版令牌），每个设备映射独立 actor `device:<name>`；旧版共享令牌均映射 `user`。客户端双地址档案分别保存主地址/远程 HTTPS 地址的令牌，保存或连接测试时核对两端 `/api/v1/health` 与 `/api/v1/status` 的 `instance_id` 一致并固定；详见 [docs/remote-access.md](docs/remote-access.md)。
- **凭据严格隔离**：`.env`、`.env.*`（除 `!.env.example`）、`*.session`、`library/`、`models/`、`*.sqlite*` 均被 `.gitignore` 严格忽略；服务端状态接口与异常日志自动脱敏，绝不输出任何 Token 或 API Key。不要把 FastAPI `/docs`、`/redoc`、`/openapi.json` 直接公开；不要让 `local-open` 或本机免鉴权服务置于 FRP/反代之后。
- **双确认 + 一次性预检人工发布门禁**：`POST /api/v1/drafts/{draft_key}/publish` 与 `POST /api/v1/packs/{pack_id}/sync` 默认均为 Dry-Run（`execute=false`），有效 dry-run 返回一次性 `preflight_id`（300 秒内绑定 actor 与内容快照）；仅当同时显式传入 `execute=true`、`confirm=true` 及同一 `preflight_id` 时才调用 Telegram Bot 写接口。结果超时/断线等不确定时进入 `uncertain` 并锁定自动重试，需人工核对后调用 `/api/v1/publications/{publication_id}/reconcile` 或 `/api/v1/packs/{pack_id}/reconcile`；若贴纸包内容被编辑，关联草稿会自动标记 `is_stale=true` 防止误发旧预览。
- **工作流与断点恢复边界**：`/api/v1/workflows` 仅处理显式选择的贴纸（最多 500）、只做本地转换/离线启发式分组/manifest/草稿，不写 Telegram；未知分类条目需 `/confirm`，仅失败或待确认项可 `/retry`。服务端重启会将遗留任务与工作流标记 `failed`，不会自动续跑；V2 分片上传按 actor 隔离并 24 小时过期，主/远程地址使用不同令牌时对应不同 actor，分片必须在原地址/原令牌续传，切换后只能从零重传。详见 [docs/api.md](docs/api.md) 与 [docs/remote-access.md](docs/remote-access.md)。
- **RTX 4060 显存保护**：涉及 GPU 超分或本地视觉打标的异步任务自动进入单 Worker GPU 互斥队列，避免并发争抢 8 GB 显存导致 Windows WDDM 溢出。
- **运营统计边界（扩展 B）**：`/api/v1/analytics/*` 仅接收用户自有脱敏聚合快照，不自动抓取、不读任意文件、不保存身份明细；缺失指标保持 `null`，冲突重复拒绝，事务去重并保留历史。建议只读且区分规则与显式请求的可选 AI，不修改排序、封面或发布状态。

---

## CLI 常用命令（100% 向下兼容）

### 阶段 1：资源采集与台账汇总（`collect/`）

```powershell
# 查看采集状态并导出 CSV 索引
uv run python -m collect.touhou_crawler report --csv-out library/touhou_catalog.csv

# 按台账重新整理归档到对应 raw/ 目录（自动跳过重复并清理空目录）
uv run python -m collect.touhou_crawler organize --prune-empty
```

### 阶段 2：超分与 WebM 批量转换（`convert/`）

```powershell
# 试跑前先 dry-run 查看匹配数量与版本分布
uv run python -m convert.convert_webm --artist 春也Haruya --exclude-version 仿春也画风_ヤマザナドゥ --upscale cugan_4x_d3 --dry-run

# 抽样 12 张试跑
uv run python -m convert.convert_webm --artist 春也Haruya --sample 12 --upscale cugan_4x_d3

# 正式批处理：纯正春也（B 站官方 Real-CUGAN 4x 强降噪，支持随时中断与断点续跑）
uv run python -u -m convert.convert_webm --artist 春也Haruya --exclude-version 仿春也画风_ヤマザナドゥ --upscale cugan_4x_d3 --alpha-mode lanczos --workers 4

# 正式批处理：低清闪烁素材（Real-CUGAN 2x + 运动补偿时域去闪烁 hybrid_mc）
uv run python -u -m convert.convert_webm --artist 春也Haruya --version 仿春也画风_ヤマザナドゥ --upscale cugan_2x_d3 --antiflicker hybrid_mc --workers 4

# 仅重跑历史失败项
uv run python -u -m convert.convert_webm --artist 春也Haruya --upscale cugan_4x_d3 --retry-failed
```

### 阶段 3：打标真值对齐、全自动批量编包、只读总览与 Bot API 同步（`pack/` & `tagger/`）

```powershell
# 1. 将春也存量人工模板真值同步对齐回 catalog.sqlite
uv run python -m pack.batch_pack restore-haruya-gt

# 2. 全自动规划并生成轻量 manifest.json（按 角色×形态×版本 分包）
uv run python -m pack.batch_pack plan --artist 春也Haruya --character 芙兰朵露·斯卡蕾特
uv run python -m pack.batch_pack plan --artist 春也Haruya --auto-tag --provider local

# 3. 批量干跑校验（检查标题/短链撞名/Emoji/关键词与 ffprobe 红线，不调用写接口）
uv run python -m pack.batch_pack sync --artist 春也Haruya --character 芙兰朵露·斯卡蕾特 --dry-run

# 4. 确认干跑表无误后，显式 --execute 断点续传上传至 Telegram（默认动态首图封面）
uv run python -m pack.batch_pack sync --artist 春也Haruya --character 芙兰朵露·斯卡蕾特 --execute

# 5. 导出全部贴纸包 CSV 索引（链接、状态、张数）
uv run python -m pack.batch_pack overview --csv-out library/tg_packs_index.csv
```

### 阶段 4：预览网格、频道文案与 Bot 发布（`draft/`）

```powershell
# 1. 为已规划/已上传的贴纸包生成动态 MP4 + 静态 PNG 预览网格与 post_draft.md
uv run python -m draft.publish build --artist 春也Haruya --character 芙兰朵露·斯卡蕾特

# 2. 干跑校验待发草稿（零外部写接口调用）
uv run python -m draft.publish send --artist 春也Haruya --character 芙兰朵露·斯卡蕾特 --dry-run

# 3. 人工审阅确认后，显式 --execute 发布至 @muzimi2 并归档至 channel_posts
uv run python -m draft.publish send --artist 春也Haruya --character 芙兰朵露·斯卡蕾特 --execute
```

## Telegram 视频贴纸规格速查

`convert/` 阶段所有写入 `webm/` 的成品均经过 `ffprobe -c:v libvpx-vp9` 强制校验，必须同时满足：

- **容器与编码**：`.webm` + `VP9`（`libvpx-vp9`），无音轨（`-an`）
- **像素格式**：带透明像素自动编码为 `yuva420p`（`alpha_mode=1`），纯不透明底自动编码为 `yuv420p`
- **分辨率**：一边精确 `512 px`，另一边 `≤ 512 px` 且为偶数（Custom Emoji 为 `100×100 px`）
- **时长与帧率**：时长 `≤ 3.0 秒`，恒定帧率（CFR）且 `avg_frame_rate` / `r_frame_rate ≤ 30 fps`
- **文件体积**：严格 `≤ 256 KiB`（`262,144` 字节）

## 相关文档

- 纯后端 API 接入与 Android 审阅流指南：[docs/api.md](docs/api.md)
- 远程访问、FRP HTTPS 中转、设备令牌与双地址核对：[docs/remote-access.md](docs/remote-access.md)
- 导出的 OpenAPI 3.1 静态规范：[docs/openapi.json](docs/openapi.json)
- 环境变量模板（安全无密钥）：[.env.example](.env.example)
- 本机环境、依赖与模型权重手册：[docs/environment.md](docs/environment.md)
- 春也纯视觉多帧 Emoji 分类模型方案与实测：[docs/emoji_tagger_plan.md](docs/emoji_tagger_plan.md)
- 架构决策记录（ADR 拍板档案）：[docs/adr/README.md](docs/adr/README.md)（含 [ADR-0004](docs/adr/0004-bot-api-sticker-pack-and-vlm-tagging.md)、[ADR-0005](docs/adr/0005-haruya-visual-emoji-tagger.md)、[ADR-0006](docs/adr/0006-pack-business-architecture.md)）
- 根协作总纲（极简常驻）：[AGENTS.md](AGENTS.md)
- 分阶段硬红线：[shared/AGENTS.md](shared/AGENTS.md) · [collect/AGENTS.md](collect/AGENTS.md) · [convert/AGENTS.md](convert/AGENTS.md) · [pack/AGENTS.md](pack/AGENTS.md) · [draft/AGENTS.md](draft/AGENTS.md)
- Agent 按需技能手册：[.agents/skills/sticker-collect/SKILL.md](.agents/skills/sticker-collect/SKILL.md) · [.agents/skills/sticker-convert-webm/SKILL.md](.agents/skills/sticker-convert-webm/SKILL.md) · [.agents/skills/sticker-upscale-lab/SKILL.md](.agents/skills/sticker-upscale-lab/SKILL.md) · [.agents/skills/gpu-pipeline-tuning/SKILL.md](.agents/skills/gpu-pipeline-tuning/SKILL.md) · [.agents/skills/sticker-pack/SKILL.md](.agents/skills/sticker-pack/SKILL.md) · [.agents/skills/sticker-draft/SKILL.md](.agents/skills/sticker-draft/SKILL.md)
