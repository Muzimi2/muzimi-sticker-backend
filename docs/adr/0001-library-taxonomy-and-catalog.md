# ADR-0001：资产多级分类目录、同级产物映射与 SQLite 双表台账设计

- **状态**：已采纳（2026-12-22）
- **关联模块**：`shared/paths.py`、`shared/catalog.py`、`collect/`、`convert/db.py`

## 背景

项目最初规划采用固定 3 层资产目录 `library/<分类>/<角色>/<版本>/{raw,webm,pack,draft}`。在实际接入东方 Project 全量表情包（8,140 条记录、60+ 角色、多位画师、其中仅「春也Haruya」细分为 17+ 个模板版本而其余画师无版本层级）后，固定 3 层无法清晰区分「大类 / 作品 / 子作品 / 角色 / 画师 / 可选版本」，同时需要支持跨阶段断点续跑、换模型重转与实验产物隔离。

## 决策

1. **多级分类目录 + 可选版本层**（`shared.paths.get_classified_paths()`）：
   - 统一采用 `library/<work_major>/<work>/<work_minor>/<character>/<artist>/[<version>/]{raw,webm,pack,draft}`（如无版本维度则省略 `<version>` 层）；跨角色合集仍归入 `library/_collections/<collection_name>/{raw,webm,pack,draft}`。
   - 所有路径段统一经 `sanitize_path_segment()` 清洗 Windows 非法字符，保留可读 Unicode 中文名，文件名采用 `{sticker_id:05d}_{action_desc[:32]}_{sha256[:8]}.gif`。
2. **下游采用同级相对映射**（`convert.db.derive_webm_output_path()`）：
   - 转换/打包/草稿阶段不硬编码目录深度，直接将任意 `.../raw/<stem>.*` 映射到同级 `.../webm/<stem>.webm`（及后续同级 `pack/`、`draft/`），天然兼容任意深度的分类树与 `_collections/`。
3. **SQLite 双表解耦与模型感知断点续跑**（`library/catalog.sqlite`）：
   - `stickers` 表负责采集元数据、原始尺寸/帧率、SHA-256/dHash 与确定性去重（同哈希最小 `sticker_id` 为主记录，重复项移出 `raw/` 记为 `duplicate_skipped`）。
   - `conversions` 表独立记录转码产物、规格参数、错误日志与 `upscale_model` 标记（如 `""`、`cugan_4x_d3`、`cugan_2x_d3+hybrid_mc`）；重跑时仅当 `status='done'`、文件存在且 `upscale_model` 一致才跳过，切换模型可自动升级旧成品。
4. **实验与临时产物隔离**：
   - 所有下载暂存、重复备份、模型 A/B 基准实验与诊断拼图统一写入 `library/_inbox/`，严禁污染正式 `raw/` 或 `webm/`。

## 方案对比与依据

| 方案 | 优点 | 淘汰/取舍原因 |
| :--- | :--- | :--- |
| 坚持固定 3 层路径 | 路径短 | 东方多作/多画师并存时命名极易冲突，被迫把作品+画师硬拼进 `<角色>` 目录名 |
| 在 `stickers` 单表不断加转换列 | 少一张表 | 与采集重刷（`upsert_metadata_records`）耦合，且不利于未来扩展多阶段台账 |
| **当前方案（多级树 + 同级映射 + 双表）** | 人类浏览清晰、下游零深度耦合、采集与转码状态解耦 | 需注意 Windows 路径总长度与非法字符清洗（已由 `sanitize_path_segment` 兜底） |

## 后果与约束

- `shared/paths.py` 中保留 `get_version_paths()` 以兼容旧测试，但新采集与归档统一走 `get_classified_paths()`。
- 所有读写 `library/catalog.sqlite` 的脚本须启用 WAL 模式与重试逻辑，避免并发锁冲突。
- `library/` 整体不入 Git，仅通过 `.gitkeep` 维持骨架。
