# 春也（Haruya）纯视觉多帧 Emoji 多标签分类模型：端到端技术方案与实测记录

- **当前状态**：**已落地验收（2026-12-22）**——Step 1（标注工作室与 3,229 全覆盖真值）、Step 2（Colab Pro L4 训练与导出）、Step 3（`--provider local` 离线推理）及三合一可视化网页工作台（`tagger/infer_server.py`）均已上线并通过 62 项单元测试。

本文档沉淀 `@muzimi2` 项目中「纯视觉动态贴纸 Emoji 自动预测小模型」的技术架构、零 API 费真值标注方案、Colab Pro 训练实测与本地 RTX 4060 推理部署记录。

---

## 1. 任务边界与硬约束

| 维度 | 最终确认规格 |
| :--- | :--- |
| **适用范围** | 当前聚焦 `春也Haruya` 全部去重素材（`3,229` 张，`67` 个角色，全部已有 `.webm` 与 `.gif`） |
| **任务定义** | 纯视觉多帧图像多标签分类：输入单张动态贴纸等距抽取的 **N=4 帧**画面，直接预测 **1~2 个**最贴切的 Telegram 标准 Unicode Emoji |
| **零文本依赖** | 训练标签必须是干净的人工校验 Emoji 封闭词表；**严禁使用**采集站原有的 `action_desc`/`emotion`/`scene_tags`；推理阶段纯看图、零文本元数据依赖 |
| **训练与推理分工** | 数据打包上传 Google Drive → **Google Colab Pro（L4 优先，兼容 T4/A100）** GPU 训练 → 导出轻量 **PyTorch `.safetensors` 权重 + `vocab.json`** → 拉回本地 **RTX 4060**（复用现有 `torch+cu126`）高速推理 |
| **Telegram 搜索词策略** | 由锁定词表内置的「Emoji → 中英文聊天搜索词」静态映射表自动生成 `keywords`（零文本元数据依赖，审阅页可人工微调） |

---

## 2. Emoji 封闭词表 & 零 API 费真值标注方案（Step 1）

### 2.1 为什么不需要付费云端大模型？

通过盘点 `library/catalog.sqlite` 与 `collect/classify_haruya.py`：
- 春也 `3,229` 张去重素材中，**98.8%（3,192 张）** 归属 `15` 个标准模板套系（`A版`/`B版`/`C版`/`升级DLC01`/`DLC02`/`DLC03` 及 `9` 个主题包），对应 **`214` 个标准动作模板（`CANONICAL_POSE_SEEDS`）**；
- 其余仅 `37` 张为 `仿春也画风_ヤマザナドゥ`（25 张）与 `其他或单张定制`（12 张）。

因此采用 **「模板锚点定标 → 跨角色时空姿态自动传播 → 按模板聚类批量复核特例」** 三段式零成本真值流水线：

1. **阶段 A：214 模板锚点定标（约 15~25 分钟）**
   - 在本地交互式网页（`tagger/label_server.py`）中，按套系浏览这 `214` 个标准动作模板（每卡直接循环播放 `.webm` 动图，并附带同模板其他角色缩略图佐证动作共性）；
   - 页面内嵌 **67 个去重合并近义词的精选二次元/春也高频 Emoji 分组面板**（情绪 / 动作手势 / 状态特效 / 饮食游戏节日道具），一键点选 **1~2 个 Emoji**，内置 100 步后端撤回/重做（`Ctrl+Z`/`Ctrl+Y`），同时支持按需少量增补自定义 Emoji；
   - 每一次点击实时原子保存至 `library/_inbox/emoji_dataset/haruya_annotations.json`。
2. **阶段 B：跨角色时空姿态传播（全自动，<5 秒）**
   - 直接复用 `collect/classify_haruya.py` 的色度无关 3D 时空运动 + 边缘/剪影/亮度姿态残差 + 帧数节律匹配引擎（`classify_haruya_rows`），获取每张春也贴纸的最佳匹配模板 `matched_pose_seed` 与匹配置信度 `raw_score`；
   - 一键将 214 个模板的 Emoji 继承到对应的全部 `3,192` 张贴纸（已手动覆写过的单张贴纸严格保留，不被覆盖）。
3. **阶段 C：按模板聚类批量复核 + 词表收敛锁定**
   - 切到「聚类复核」视图：按模板簇平铺展示该动作下的所有角色动图，并**按匹配度从低到高排序**——任何“匹配错位”、“举牌文字不同”、“个别定制换了表情”的特例会自动浮在最前面，一键单张改标或排除；
   - 单独提供「定制 / 低置信度特例队列」（37 张定制/仿春也 + 置信度偏低的样本）逐张过目定标；
   - 点击「词表收敛与导出」：自动统计全部有效贴纸中各 Emoji 的正样本数，提示把极低频（如 `<15` 张）偶发词合并至近义主词，生成最终锁定词表 `locked_vocab.json`，并将干净真值写入 `catalog.sqlite` 的 `sticker_tags` 表（`tagger_provider='haruya_template_human'`，`reviewed=1`）。

### 2.2 防泄漏「双验证集」切分设计

针对单一画师（春也，67 角色）的两种过拟合风险——**背角色脸**与**死记固定模板**，构建双验证集：

| 切分集 | 实际规模（v1 训练包） | 切分规则 | 核心评估目的 |
| :--- | :--- | :--- | :--- |
| **`train`** | **2,504 张**（60 角色，56/56 类全覆盖，`min_train_class_count=6`） | 剩余角色 × 训练模板 | 模型主训练数据 |
| **`val_unseen_char`**（主验证集） | **513 张**（6 个未见角色：`八云紫`、`十六夜咲夜`、`大妖精`、`幻月`、`梦月`、`芙兰朵露·斯卡蕾特`） | 按 `character_name` 整组留出，角色 0 泄漏 | **核心指标 / 早停 / 阈值标定**：检验“春也新角色来了，纯看图准不准” |
| **`val_unseen_pose`**（泛化体检集） | **187 张**（6 个未见模板：`B版#05/#07/#12`、`DLC02#01`、`升级DLC01#02`、`快餐主题#07` + 34 张仿春也/定制） | 按 `template_id` 整组留出，模板 0 泄漏 | **泛化体检**：检验模型对未见动作与定制贴纸的语义泛化上限 |

> 注：v1 训练打包时 `min_samples=15` 锁定 **56 类**有效词表（初始导出 3,204 张，过滤 25 张仅含低频长尾 Emoji 的贴纸）；后续已对该 25 张（11 个低频模板）逐张视觉复核并全部映射回 56 类锁定词表，当前 `haruya_clean_labels.jsonl` 与 `catalog.sqlite` 已实现春也 **3,229 / 3,229（100%）** 全覆盖，下一轮重训可直接纳入全部 3,229 张。

---

## 3. 多帧轻量模型架构与 Colab Pro 训练策略（Step 2）

### 3.1 输入表征与透明背景数据增强

- **帧抽取**：每张贴纸等距抽取 **4 帧**（与 `pack/keyframes.py` 对齐），在本地预处理阶段直接导出 **`256×256` RGBA 无损 WebP** 帧（保留完整 Alpha 通道），打包为单个未压缩 `haruya_emoji_dataset.tar`（实测 **693.44 MiB**，12,819 成员）上传 Google Drive；Colab 启动时 16.9 秒一次性解压至本地高速 SSD（`/content/dataset/`），彻底规避 Drive FUSE 小文件随机读瓶颈。
- **在线随机聊天底色合成（核心增强）**：
  - 训练时动态将 RGBA 帧合成到多样背景上：
    - `25%` 固定中性灰 `(210, 214, 220)`（与 `pack/keyframes.py` 推理时生成的拼图底色完全同分布，消除训推域差异）；
    - `25%` Telegram 浅色系（纯白 / 米白 / 淡灰）；
    - `25%` Telegram 深色系（`#0E1621` / `#17212B` / `#1E1E1E`）；
    - `25%` Telegram 气泡绿 / 淡蓝 / 随机柔和纯色及微弱高斯底噪。
  - **几何与时序增强（保持动作和方向语义不被破坏）**：
    - 轻量随机缩放/平移（`scale 0.88~1.05`，`translate ±5%`）与极小角度旋转（`±6°`）；
    - 谨慎水平翻转（仅在确认词表不含强左右方向性 Emoji 时启用，默认开启对所有 4 帧同步翻转）；
    - 轻量亮度/对比度/饱和度抖动（不对色相做剧烈偏移，防止把脸红/发青/蓝汗等情绪线索搅乱）；
    - 随机帧时间微扰（从源帧序列轻微抖动起止点或单帧随机丢弃 DropFrame `p=0.1`）。

### 3.2 模型架构：二次元预训练骨干 + 轻量时序融合

```text
4 帧 RGB 输入 (B, 4, 3, 256, 256)
  │
  ▼  reshape → (B*4, 3, 256, 256)
[共享视觉骨干 Backbone (timm)]
  ├─ 主力默认：SmilingWolf/wd-convnext-tagger-v3 (~50M, Danbooru 千万级二次元表情/动作预训练)
  ├─ 备选 A/B 1：google/siglip2-base-patch16-224 (~86M, 强图文语义泛化)
  └─ 备选 A/B 2：SmilingWolf/wd-eva02-large-tagger-v3 (~304M, L4/A100 高上限备选)
  │
  ▼  全局池化帧特征 (B, 4, D)
[帧序位置编码 + 轻量时序融合头]
  ├─ 可学习 4 帧 Positional Embedding
  ├─ 1 层轻量 Temporal Transformer Encoder (4 heads, Pre-LN, Dropout=0.2) 捕捉起承转合动作变化
  ├─ Gated Attention Pooling（自适应加权最能体现情绪/动作高潮的关键帧）
  └─ 与 Mean+Max 帧特征残差拼接 → LayerNorm → Dropout(0.3) → Linear(C)
  │
  ▼
多标签 Logits (B, C)  ──► Sigmoid 概率 ──► 1~2 Emoji 标定解码器
```

- **为什么选 `wd-convnext-tagger-v3` 作为第一版主力？**
  - 已在千万级 Danbooru 动漫图上预训练过海量精细表情/动作/道具特征（`blush`, `tears`, `angry`, `smug`, `sweatdrop`, `middle_finger`, `heart_hands`, `holding_cup`, `wink`, `chibi` 等），完整模型共 **98.10M** 参数（`feat_dim=1024`），加载预训练头采用先建原生分类头再 `reset_classifier(0)` 避免新版 `timm` 严格匹配 `head.fc` 报错；
  - 纯卷积架构原生支持 `256×256` 分辨率，**Colab Pro NVIDIA L4（24 GB, BF16）实测 25 epochs 耗时约 38 分钟**（Stage 1 约 39s/ep，Stage 2 约 95s/ep，Ep 12 达最佳收敛）；
  - 导出 FP16 权重 `model.safetensors` 为 **187.2 MiB**，拉回本地 RTX 4060 纯离线（`HF_HUB_OFFLINE=1`）峰值显存仅 **474 MiB**，单张含抽帧批处理约 0.28s。

### 3.4 首版（v1）Colab Pro L4 与本地 RTX 4060 实测成绩

完整指标存档于 `models/tagger/haruya_emoji_v1/eval_report.json`（最佳权重 `Ep 12`，`global_threshold=0.75`，`second_ratio=0.35`）：

| 评测维度 | 样本规模 | Top-1 命中 | Top-3 命中 | Macro-mAP | Micro-F1 | Macro-F1 | Exact Match（全对） | 平均 Emoji 数 |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| **Colab `val_unseen_char`**（6 未见角色） | 513 | **94.7%** | **95.7%** | **94.6%** | **94.8%** | **94.4%** | **92.4%** | 1.40 |
| **Colab `val_unseen_pose`**（6 未见模板 + 34 特例） | 187 | 42.8% | 60.4% | **73.8%** | 49.5% | 56.5% | 28.9% | 1.27 |
| **本地 RTX 4060 全量端到端（芙兰朵露·斯卡蕾特，未见角色）** | 113 | **96.5%** | — | — | **96.9%** | — | **95.6%** | — |

> **关键发现与后续优化方向**：v1 在「春也新角色 + 已知动作」上已达到生产可用精度（Top-1 94.7%~96.5%），但对「从未见过的新动作模板 / 定制特例」泛化仍有明显上限（Top-1 42.8%）；且在所有类均未过标定阈值时已修复解码器逻辑（优先取最高原始概率而非最小阈值类）。后续若要显著拉高未见动作与跨画师泛化，可在 Colab 切 `SigLIP` / `wd-eva02-large` 做 A/B 对比，并逐步引入其他画师聚类标注。

### 3.3 损失函数、训练技巧与 1~2 Emoji 阈值标定

- **多标签长尾不平衡损失**：采用 **Asymmetric Loss (ASL)**（`gamma_neg=4.0, gamma_pos=0.0, clip=0.05`）替代普通 BCE——强力压制“每个样本只有 1~2 个正类、其余 ~60 个全是负类”导致的梯度淹没与全预测低分问题，同时兼容类别频率长尾分布。
- **两阶段微调（防破坏二次元先验）**：
  - Stage 1（3 epochs）：冻结 Backbone，仅训练时序融合头与分类头（`lr=1e-3`）；
  - Stage 2（20~25 epochs）：解冻全网，分层学习率（Backbone `lr=5e-5`，Head `lr=5e-4`，AdamW + Cosine Annealing + EMA 权重平滑 + `amp.autocast(bf16/fp16)`）。
- **1~2 Emoji 标定推理规则（在 `val_unseen_char` 上寻优）**：
  - 为每个类别 $c$ 在验证集上网格搜索最优 F1 阈值 $\tau_c \in [0.25, 0.75]$（并对低频类做向全局阈值 $\tau_{\text{global}}$ 的平滑收缩，防止过拟合验证集）；
  - 推理输出规则（严格保证 **1~2 个 Emoji**）：
    1. **保底第 1 个（Top-1）**：始终取概率最高（或相对阈值余量 $p_c - \tau_c$ 最大）的 Emoji，杜绝空输出；
    2. **条件输出第 2 个（Top-2）**：若次高 Emoji 满足 $p_{c_2} \ge \tau_{c_2}$ 且 $p_{c_2} \ge \alpha \cdot p_{c_1}$（例如 $\alpha=0.55$，由验证集上 Micro-F1 / Exact-Match 联合寻优决定），则一并输出；否则只输出 1 个。
- **核心评估指标**：`Top-1 Hit Rate`（预测第 1 个命中真值集合的比例）、`mAP`（Macro/Micro）、`Subset Exact Match`、`Micro-F1 / Macro-F1`（在 `val_unseen_char` 与 `val_unseen_pose` 上双表汇报）。

---

## 4. 端到端工程目录与分步落地计划

严格遵守根目录 `AGENTS.md` 的代码与媒体隔离规范（代码入 Git；媒体/数据集缓存放 `library/_inbox/`；模型权重放 `models/tagger/`，均不入 Git）：

```text
tagger/                              # 表情包纯视觉分类标注、打包、训练与可视化工作台（入 Git）
├── __init__.py
├── vocab.py                         # 67 候选 Emoji 分组面板、56 类锁定词表与中英关键词静态映射
├── haruya_templates.py              # 复用 collect/classify_haruya.py 姿态匹配，构建 214 模板映射与传播
├── label_server.py                  # Step 1：本地「214 模板定标 + 按模板聚类复核」标注工作室（端口 8775）
├── export_dataset.py                # Step 2：RGBA 4帧抽帧 + 双验证集划分 + 单包 tar 导出
├── model.py                         # Step 2/3：多帧 Backbone + Temporal Attention 模型定义（训练/推理共享）
├── colab_train_haruya_emoji.ipynb   # Step 2：一键运行 Colab Pro 训练 Notebook（断点续训到 Drive + 导出）
└── infer_server.py                  # Step 3+：三合一本地可视化网页（拖图测标 + 67 角色批量打标审阅 + 评估看板，端口 8778）

pack/vlm.py                          # Step 3：已接入 LocalEmojiTagger(BaseVlmTagger)，支持 --provider local
tests/test_tagger_step1.py           # 标注与词表回归测试（7 项）
tests/test_tagger_pipeline.py        # 切分、模型、ASL、Notebook 与 LocalEmojiTagger 测试（6 项）
tests/test_infer_server.py           # 可视化推理工作室 HTTP 接口与并发安全测试（7 项）
models/tagger/haruya_emoji_v1/       # 不入 Git：model.safetensors (187.2 MiB) + config.json + vocab.json + eval_report.json
library/_inbox/emoji_dataset/        # 不入 Git：haruya_annotations.json、haruya_clean_labels.jsonl、locked_vocab.json、haruya_emoji_dataset.tar 等
```

### 执行里程碑（已全部完成）

- **Step 1（已完成）**：落地 `tagger/vocab.py`、`tagger/haruya_templates.py`、`tagger/label_server.py`（端口 `8775`，含 100 步撤回/重做），完成 214 模板视觉预标、人工定标微调与 25 张漏标补齐，实现春也 **3,229 / 3,229（100%）** 56 类词表全覆盖。
- **Step 2（已完成）**：落地 `tagger/export_dataset.py`、`tagger/model.py` 与 `tagger/colab_train_haruya_emoji.ipynb`，生成 0 泄漏双验证集单包（693.44 MiB）并在 Colab Pro L4 完成 25 轮训练、逐类阈值标定与 FP16 部署包导出。
- **Step 3（已完成）**：将 `haruya_emoji_v1` 拉回本地 `models/tagger/haruya_emoji_v1/`，打通 `pack/vlm.py`（`--provider local`），在 RTX 4060 上完成芙兰朵露 113 张端到端离线验证，并上线三合一本地可视化网页工作台 `tagger/infer_server.py`（端口 `8778`）。
