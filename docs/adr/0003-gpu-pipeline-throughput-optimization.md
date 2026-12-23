# ADR-0003：RTX 4060 三段解耦流水线、NHWC + GPU Lanczos-3 下采样与 WDDM 显存防护

- **状态**：已采纳（2026-12-22）
- **关联模块**：`convert/upscaler.py`、`convert/convert_webm.py`

## 背景

在启动 3,204 张纯正春也 `cugan_4x_d3` 全量批次后，实测初始速度仅约 `7.07–7.94 秒/张`（全量约 6.3 小时），且后台日志因 `rich.progress.Progress` 在非 TTY 下静默而长期空白。通过 `nvidia-smi` 逐 0.5 秒采样与逐阶段剖析（实图 `#483`，500×500、33 帧、带透明通道）发现两个严重瓶颈：
1. **GPU 50% 时间完全空转**（“99% 满载 3.5s → 1–3% 空转 3.5s”锯齿波）：单生产者线程串行执行 `decode_gif` + `alpha_bleed_rgb` + GPU 推理 + CPU 端 2000×2000 缩放，下游 4 个 VP9 编码线程（单张仅 1.6s）全程吃不饱。
2. **CPU 端后处理比 GPU 推理本身还慢**（`4.25s` vs `3.09s`）：`--alpha-mode lanczos` 先把 500×500 Alpha 在 CPU 放大到 `2000×2000`、合并 4 通道 RGBA，两行后又在 CPU 缩回 `512×512`。

## 决策

1. **重构为有界队列的三段解耦流水线**：
   - **Stage A（CPU 预取线程，如 2 线程）**：并行完成 `decode_gif` + 帧去重 + 精确 `alpha_bleed_rgb`（`distance_transform_edt` 摊薄后仅 `0.10–0.25s/张`，完全被 GPU 耗时掩盖，无需牺牲精度改近似距离变换）。
   - **Stage B（单常驻 GPU 线程）**：独占持有 `GpuUpscaler` 权重，仅做神经网络推理与 GPU 端下采样，消除多线程抢显存与 GPU 空转。
   - **Stage C（多线程 CPU VP9 编码）**：接收紧凑 512×512 帧，完成轻量 Alpha 直缩合并与 2-pass VP9 编码 + `ffprobe` 校验。
2. **GPU 推理配置采用 `bs=1` + FP16 + `channels_last` (NHWC) + `cudnn.benchmark=False`**：
   - 配合快速 `uint8` H2D 传输，兼顾最高稳态速度与最低显存占用（预留显存仅 ~1.09 GB，远低于 Windows WDDM 共享显存溢出红线）。
3. **GPU 端可分离 Lanczos-3 下采样 + Alpha 直缩目标尺寸**：
   - 超分后的 RGB 直接在 GPU 上通过缓存的可分离 Lanczos-3 矩阵乘法缩至 `512×512`，D2H 带宽与队列内存直降 **16 倍**（每帧 `12 MB → 0.75 MB`），CPU 后处理从 `1.74s` 压至 `0.12s`，同时相对 CPU PIL Lanczos 保持 **57.2–58.7 dB** 极高画质一致性。
   - `--alpha-mode lanczos` 彻底取消 `500 → 2000 → 512` 二次重采样，改为直接 `500 → 512`。
4. **非 TTY 周期性刷新纯文本进度日志 + 严格回归门禁**：
   - 后台非 TTY 运行时定期输出并刷新单行文本进度（完成数/总数、成功/失败、速率、均耗、ETA）。
   - 任何提速改动投产前必须通过 `uv run pytest`、`ffprobe` 100% 合规及帧级 RGB/Alpha PSNR/MAE 一致性验收。

## 方案对比与依据（RTX 4060 Laptop 8 GB，实图 `#483` 33 帧 / `#484` 28 帧）

| 配置方案 | `#483` GPU / CPU 后处理 | 峰值显存（预留 / smi 总计） | 相对 PIL Lanczos 画质 | 结论 |
| :--- | :--- | :--- | :--- | :--- |
| 旧基线（`bs=1`, NCHW, CPU 2k RGBA→512） | `2.86s` / `2.95–4.25s` | `1560 MiB` / `~2.9 GB` | 基准 | **淘汰**：CPU 拖垮吞吐，GPU 空转一半 |
| `bs=4`, NCHW（实测踩坑） | `23.6–35.3s` | `>4.3 GB`（触发 WDDM 溢出） | 极高 | **严禁**：桌面已占 ~2 GB，触发 WDDM 共享显存后慢 10 倍 |
| `bs=2`, NHWC | `2.77s` / `1.95s` | `2130 MiB` / `~3.95 GB` | ~67 dB | **淘汰**：500×500 单帧已打满 4060 SM，`bs=2` 反而慢 10–15% 且显存翻倍 |
| `bs=1`, NHWC + `cudnn.benchmark=True` | `2.34s`（稳态复测） | `1086 MiB` / `~2.87 GB` | ~67 dB | **淘汰**：稳态略慢于 `False`，且遇到 498px/非正方形图有重新调优停顿风险 |
| GPU `mode="area"` 下采样 | `2.42s` / `0.12s` | `1086 MiB` | `38.6–42.6 dB` | **淘汰**：明显发糊且没有速度优势 |
| GPU `bicubic(antialias=True)` | `2.25s` / `0.12s` | `1086 MiB` | `46.8–51.2 dB` | 轻量备选（略快 0.1s，但比 Lanczos-3 低 ~8–10 dB） |
| **`bs=1`, NHWC, `bench=False` + GPU Lanczos-3 + Alpha 直缩** | **`2.37s` / `0.12s`** | **`1086 MiB` / `~2.85 GB`** | **`57.2–58.7 dB`** | **正式定案**：预计稳态吞吐 ~2.0–2.4s/张（~3.5× 提速），显存最稳 |

## 后果与约束

- `GpuUpscaler` 须对不支持 `channels_last` 的潜在第三方模型架构做 `try/except` 安全回退，并保留对单元测试极简 `FakeUpscaler`（无 `target_size` 参数）的向后兼容。
- 退出或异常中断时必须排空有界队列并释放显存（`upscaler.close()`），防止生产者线程阻塞死锁。
- 在本机 8 GB 显存笔记本环境下，禁止盲目调大 4x 高分辨率 batch size 导致触发 WDDM 共享显存。
