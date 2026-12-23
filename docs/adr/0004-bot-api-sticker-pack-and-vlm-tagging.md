# ADR-0004：Bot API 贴纸包自动同步、云端 VLM 多帧打标与可演化审阅工作台

- **状态**：已采纳（2026-12-22）
- **关联模块**：`AGENTS.md`、`pack/AGENTS.md`、`pack/`、`library/catalog.sqlite`

## 背景

在完成 `collect/` 与 `convert/` 批处理管线后，单批次常产出数十至数百个 Telegram 合规 `.webm` 动态贴纸。若继续全部通过 `@Stickers` 手工逐张上传、逐张挑选 Emoji 并填写搜索词，人力成本极高且后续难以批量维护更新。同时，未来计划基于人工审阅修正后的标注数据微调本地轻量视觉模型，并在全流程打通后构建统一的可视化工作台。

## 决策

1. **最小权限放开 Telegram Bot API（仅限 `pack/` 贴纸包管理）**：
   - 在根目录 `AGENTS.md` 与 `pack/AGENTS.md` 中新增受限例外：允许专用 Bot 仅调用白名单内的贴纸包管理接口（`getMe`、`getStickerSet`、`createNewStickerSet`、`addStickerToSet`、`setStickerEmojiList`、`setStickerKeywords`、`setStickerSetThumbnail`、`setStickerPositionInSet`、`deleteStickerFromSet`）。
   - 接受官方 Bot API 贴纸包短链强制带 `_by_<bot_username>` 后缀的机制，并通过规范化 Bot 用户名将其转化为频道品牌标识。
   - **三条红线不变**：继续零豁免禁止向频道 `https://t.me/muzimi2` 或任意聊天发送/转发内容（不调用任何 `send*` 接口）；继续禁止 MTProto/个人号/桌面端自动化；继续严守凭据隔离（Token 仅从环境变量 / 本地 `.env` 读取，严禁打印、入库或提交 Git）。
2. **三段解耦的 `pack/` 管线与训练数据沉淀**：
   - `pack/tag_stickers.py`：对每个 `.webm` 均匀抽取多帧（默认 4 帧）垫中性灰底拼成关键帧条，通过可插拔的云端 VLM Provider（支持 OpenAI 兼容协议与 Gemini REST API）生成 `emoji_list`（1–3 个标准 Unicode Emoji）、`keywords`（≤64 字符中英搜索词）与 `caption`。同时持久化原始 AI 预测与人工修订结果至 `manifest.json` 及 SQLite `sticker_tags` 表，并支持导出标准 JSONL 标注集，直接服务后续本地轻量模型训练。
   - `pack/review_ui.py` & `pack/review_server.py`：生成既可独立双击浏览（支持离线导出 `manifest.json`）又可通过轻量本地 HTTP API 服务实时保存、编辑、排序、剔除和分包预览的交互式网页工作台，API 契约按模块化设计以平滑演化为全工作流可视化界面。
   - `pack/upload_tg.py`：默认 `--dry-run`，需显式 `--execute` 才写入 Telegram；自动按 50 张/包切分分卷，内置 `ffprobe` 合规复检、`429 Retry-After` 退避、逐张落库（`tg_packs` / `tg_pack_items`）断点续传，以及 `--sync` 增量同步 Emoji/关键词与增删变更。

## 方案对比与依据

| 方案 | 优点 | 淘汰/取舍原因 |
| :--- | :--- | :--- |
| 继续纯 `@Stickers` 手工上传 | 短链无 `_by_<bot>` 后缀 | 百级动态贴纸逐张上传与选 Emoji 耗时巨大，且无法自动化维护关键词与增量修改 |
| MTProto / 桌面自动化操作个人号 | 无 `_by_<bot>` 后缀 | 触碰个人账号存在封号风险，违反项目安全红线 |
| 首期直接跑本地 VLM（7B 量化） | 零 API 成本 | 与 `convert/` 阶段争夺 RTX 4060 8 GB 显存，且二次元梗与文字识别精度不及云端多模态模型；先用云端积累经人工审阅的标注集再训练轻量本地模型性价比最高 |
| **当前方案（受限 Bot API + 云端 VLM + 交互审阅台）** | 零封号风险、不抢本地显卡、人机协同高精度、天然沉淀本地训练语料 | 短链带 `_by_<bot_username>` 后缀（用户已确认接受） |

## 后果与约束

- `pack/upload_tg.py` 必须通过显式接口白名单拦截非贴纸包管理 API 调用，且异常日志自动脱敏 Token。
- `library/catalog.sqlite` 新增 `sticker_tags`、`tg_packs`、`tg_pack_items` 三张台账表，继续沿用 WAL 模式与下游解耦设计（见 ADR-0001）。
- 后续接入本地轻量打标模型时，只需实现相同的 `BaseVlmTagger` Provider 接口即可无缝替换，无需改动 `manifest.json`、审阅页或上传器（**已通过 `LocalEmojiTagger` / `--provider local` 落地，详见 [ADR-0005](0005-haruya-visual-emoji-tagger.md)**）。
