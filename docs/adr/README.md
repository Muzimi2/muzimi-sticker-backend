# 架构决策记录（ADR）索引

本目录用于沉淀本项目已经过实测验证并拍板的**重大技术与架构决策**（Architecture Decision Records）。

与 `AGENTS.md`（常驻总纲/红线）和 `.agents/skills/`（按需操作手册）的分工不同，ADR 平时不占用系统提示词上下文，仅用于回答 **“当初为什么这么定、淘汰了哪些方案、有哪些踩坑数据依据”**，避免日后自己或新会话重踩旧坑。

## 决策列表

| 编号 | 标题 | 状态 | 关联 Skill / 目录 |
| :--- | :--- | :--- | :--- |
| [ADR-0001](0001-library-taxonomy-and-catalog.md) | 资产多级分类目录、同级产物映射与 SQLite 双表台账设计 | 已采纳 | `sticker-collect`、`sticker-convert-webm`、`shared/` |
| [ADR-0002](0002-upscale-and-antiflicker-strategy.md) | 画质优先的官方 Real-CUGAN 超分选型与低清图 `hybrid_mc` 时域去闪烁方案 | 已采纳 | `sticker-upscale-lab`、`convert/` |
| [ADR-0003](0003-gpu-pipeline-throughput-optimization.md) | RTX 4060 三段解耦流水线、NHWC + GPU Lanczos-3 下采样与 WDDM 显存防护 | 已采纳 | `gpu-pipeline-tuning`、`convert/` |
| [ADR-0004](0004-bot-api-sticker-pack-and-vlm-tagging.md) | Bot API 贴纸包自动同步、云端 VLM 多帧打标与可演化审阅工作台 | 已采纳 | `pack/`、`shared/` |
| [ADR-0005](0005-haruya-visual-emoji-tagger.md) | 春也纯视觉多帧 Emoji 多标签分类模型、零 API 模板标注与本地离线工作台 | 已采纳 | `sticker-pack`、`tagger/`、`pack/`、`models/tagger/` |
| [ADR-0006](0006-pack-business-architecture.md) | 阶段 3 一体化（打标 + 自动编包 + 批量同步）与贴纸包业务架构 | 已采纳 | `sticker-pack`、`pack/`、`tagger/` |

## 新增 ADR 约定

1. 仅在出现**跨阶段、可替代方案权衡或踩坑实测结论**时新增编号文件 `NNNN-kebab-case-title.md`。
2. 固定包含四节：**背景 → 决策 → 方案对比与依据 → 后果与约束**。
3. 若未来推翻旧决策，不直接删除原文件，而是将原文件状态改为 `已取代（见 ADR-XXXX）` 并新建后续 ADR。
