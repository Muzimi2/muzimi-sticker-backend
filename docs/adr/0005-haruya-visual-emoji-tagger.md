# ADR-0005：春也纯视觉多帧 Emoji 多标签分类模型、零 API 模板标注与本地离线工作台

- **状态**：已采纳（2026-12-22）
- **关联模块**：`tagger/`、`pack/vlm.py`、`pack/tag_stickers.py`、`models/tagger/haruya_emoji_v1/`、`library/catalog.sqlite`

## 背景

ADR-0004 落地了基于云端 VLM 的贴纸打标与 `pack/` 审阅上传管线，并预留了本地轻量模型接口。但针对主力画师 `春也Haruya`（3,229 张去重动态贴纸、67 个角色），全部依赖云端付费多模态 API 既成本高又难以稳定控制 Emoji 风格与数量（业务要求严格输出 **1~2 个**贴合二次元聊天的标准 Unicode Emoji，且推理阶段必须**纯看图、零依赖采集站噪声文本字段**）。同时，本机 RTX 4060 8 GB 显存有限，训练更适合放到 Google Colab Pro（L4），推理则拉回本地纯离线运行。

## 决策

1. **零付费 API 真值冷启动：214 模板锚点扩散 + 56 类封闭词表**：
   - 复用 `collect/classify_haruya.py` 的 214 个春也标准动作种子（`CANONICAL_POSE_SEEDS`）与时空姿态匹配器，在本地交互标注工作室 `tagger/label_server.py`（端口 `8775`，含 100 步撤回/重做）完成 214 模板与 37 特例定标，自动传播至全部春也贴纸；
   - 将低频长尾类收敛合并至 **56 类封闭词表**（`locked_vocab.json`），并对初始被 `min_samples=15` 过滤的 25 张贴纸（11 个低频模板）逐张视觉复核映射入词表，实现 `春也Haruya` **3,229 / 3,229（100%）** 全覆盖；
   - Telegram 搜索词 `keywords` 由 `vocab.json` 内置的「Emoji → 中英文聊天词」静态表生成，彻底做到零文本元数据依赖。
2. **双防泄漏切分 + 在线透明底色合成 + Colab Pro L4 训练**：
   - `tagger/export_dataset.py` 对每张贴纸等距抽取 4 帧 `256×256` 无损 RGBA WebP，按 `character_name` 与 `template_id` 构建 **0 泄漏双验证集**（`train=2,504` / `val_unseen_char=513` [6 未见角色] / `val_unseen_pose=187` [6 未见模板 + 34 特例]），单包未压缩 `.tar`（693.44 MiB）上传 Google Drive 并在 Colab 本地 SSD 解压；
   - 模型架构（`tagger/model.py`）：`hf-hub:SmilingWolf/wd-convnext-tagger-v3` 共享视觉骨干（加载时先实例化原生分类头再 `reset_classifier(0)`，兼容新版 `timm` 严格权重加载）+ 4 帧位置编码 + 1 层 Temporal Transformer + Gated Attention Pooling（总计 98.10M 参数）+ Asymmetric Loss（`gamma_neg=4.0, clip=0.05`）；
   - 训练时在线将 RGBA 帧随机合成到 Telegram 深/浅/绿/中性灰聊天底色（25% 严格对齐本地推理灰底）；在 `val_unseen_char` 上按贝叶斯平滑标定 56 类独立阈值与 `second_ratio=0.35`；当所有类别均未过阈值时回退至最高原始概率类，避免默认落入最小阈值类。
3. **本地 RTX 4060 纯离线接入与三合一可视化工作台**：
   - 将 Colab 导出的 FP16 部署包（`model.safetensors` 187.2 MiB + `config.json` + `vocab.json` + `eval_report.json`）拉回 `models/tagger/haruya_emoji_v1/`；
   - 在 `pack/vlm.py` 实现 `LocalEmojiTagger(BaseVlmTagger)`（`--provider local`），优先 `HF_HUB_OFFLINE=1` 纯离线加载；
   - 构建 `tagger/infer_server.py`（端口 `8778`）三合一可视化网页：支持单图拖拽/随机测图（含 4 帧采样预览与 Top-5 概率阈值条）、春也 67 角色一键 GPU 批量打标与可视化审阅编辑（同步 `manifest.json` / `preview.html` / SQLite），以及模型评估看板。

## 方案对比与依据

| 方案 | 实测 / 预期表现 | 取舍原因 |
| :--- | :--- | :--- |
| 全部用云端大模型 API 逐张打标 3,229 张 | 语义泛化强，但费用高、词表发散且风格难统一 | 不符合“零 API 费 + 1~2 稳定封闭词表”目标，留作未知画师或新动作的补充选项 |
| 本机 RTX 4060 8 GB 本地微调 | 省去 Drive 上传，但受 WDDM 显存墙限制（可用 <5 GB），大骨干扩展受限 | 采纳 Colab Pro L4（24 GB, BF16）训练，便于后续一键切 `SigLIP` / `wd-eva02-large` 做 A/B |
| **当前方案（214 模板扩散 + Colab L4 `wd-convnext-tagger-v3` + 本地 RTX 4060 离线推理）** | `val_unseen_char`：**94.7% Top-1 / 92.4% Exact Match / 94.6% mAP**；本地芙兰朵露 113 张全量实测：**96.5% Top-1 / 95.6% Exact Match**，31.9s 跑完，峰值显存仅 **474 MiB** | **已采纳**：对春也新角色极高精度、零推理成本、零显存压力 |

## 后果与约束

- **明确能力边界**：
  - **强项（可直接全自动生产）**：`春也Haruya` 任意新角色或存量角色的已知套系动作（`val_unseen_char` Top-1 94.7%，Exact Match 92.4%）。
  - **已知短板（需人工复核或后续迭代）**：由于 v1 训练集虽有 2,504 张但底层仅涵盖 208 个固定动作模板，在完全未见的新动作/定制特例（`val_unseen_pose`）上 Top-1 为 **42.8%**（Macro-mAP 73.8%），且尚未覆盖 `EmoteLab` 等其余 6 位画师（4,843 张）。
- **后续演进路径**：
  - 下一轮重训可将已补齐的 3,229 张（含 11 个低频补标模板与原留出模板）纳入训练，并在 Colab 对比语义泛化更强的 `SigLIP` / `wd-eva02-large` 骨干；
  - 若需扩展至 `EmoteLab` 等其他画师，应先按视觉聚类压缩标注成本并跨画师混训，避免单画师模板过拟合。
- **隔离规范不变**：`models/tagger/` 与 `library/_inbox/emoji_dataset/` 均由 `.gitignore` 忽略不入 Git；网页工作台严守 `pack/AGENTS.md` 边界，不触碰任何 Telegram 发消息或个人账号接口。
