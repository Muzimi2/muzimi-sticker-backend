# 本机环境与工具手册

本文档记录本机运行 `@muzimi2` 表情包制作流水线的软硬件环境、Python 依赖（含 PyTorch CUDA）、本地超分模型权重及外部媒体工具配置。

## 软硬件基础信息

| 项目 | 当前环境 | 说明 |
| :--- | :--- | :--- |
| **操作系统** | Windows（PowerShell 5.1） | 本地开发与批处理；后台脚本建议启用 `PYTHONUTF8=1` 与 `python -u` |
| **显卡（GPU）** | NVIDIA GeForce RTX 4060 Laptop GPU（8 GB 显存，驱动 `591.59`） | 支持 CUDA `12.6` + FP16，用于本地神经超分、GPU 端下采样与时域去闪烁 |
| **包与环境管理** | `uv 0.12.10` | 统一管理 Python 版本、`.venv/`、`uv.lock` 与 `pytorch-cu126` 索引 |
| **Python 版本** | `CPython 3.11.16` | 固定于 `.python-version`（约束 `>=3.11,<3.12`） |
| **音视频工具** | `FFmpeg 9.1`（`Gyan.FFmpeg` full build，含 `libvpx-vp9`） | WebM VP9 2-pass 转码与 `ffprobe` 合规门禁校验 |
| **编辑器配置** | VS Code（[settings.json](../.vscode/settings.json)） | 自动指向项目根目录 `.venv` |

## 核心 Python 依赖

所有直接依赖定义在 [pyproject.toml](../pyproject.toml)，精确版本锁定在 `uv.lock`（`torch` 已通过 `[tool.uv.sources]` 绑定至 `pytorch-cu126` 官方源，`uv sync` 可直接恢复 CUDA 版）：

| 包名 | 当前锁定版本 | 用途 |
| :--- | :--- | :--- |
| `torch` | `2.14.1+cu126` | RTX 4060 CUDA FP16/BF16 推理、GPU 端下采样、时域去闪烁（`hybrid_mc`）与本地纯视觉 Emoji 分类 |
| `spandrel` | `0.4.2` | 统一加载 Real-CUGAN / Real-ESRGAN / AnimeJaNai 等超分架构权重 |
| `timm` | `1.0.32` | 加载二次元预训练视觉骨干（`wd-convnext-tagger-v3` / `SigLIP` / `EVA02`），用于纯视觉多帧 Emoji 分类 |
| `safetensors` | `0.8.0` | 安全零拷贝加载本地部署的 FP16 分类模型权重（`model.safetensors`） |
| `emoji` | `2.16.0` | Telegram 标准 Unicode Emoji 合法性校验与词表规范化 |
| `numpy` | `2.4.6` | 帧数组处理、Tensor 桥接与图像指标计算 |
| `scipy` | `1.17.1` | 欧氏距离变换（`distance_transform_edt`），实现透明边缘 Voronoi Alpha Bleeding |
| `pillow` | `13.0.0` | GIF 全画布 RGBA 解帧、图像缩放与九宫格/对比审阅图生成 |
| `httpx` | `0.29.0` | `collect/` 阶段 API 抓取、`pack/` 云端 VLM / Bot API 请求与 HTTP 集成测试 |
| `rich` | `15.0.0` | 终端表格、进度条与环境自检输出 |
| `pytest`（`dev`） | `9.2.0` | 单元测试与路径/采集/转码/打包/视觉模型/频道草稿回归测试（当前 57 项） |

后续扩展 `pack/`、`draft/` 或抠图阶段时，继续统一通过 `uv add <pkg>` 增量添加依赖，严禁混用全局 `pip` 或 `conda`。

## 本地超分模型权重（`models/upscale/`，不入 Git）

所有神经网络权重统一存放在 `.gitignore` 忽略的 `models/upscale/` 目录，由 [upscaler.py](../convert/upscaler.py) 中的 `MODEL_SPECS` 管理并通过 `spandrel` 加载：

| 模型系列 | 权重文件 | 说明与定位 |
| :--- | :--- | :--- |
| **B 站官方 Real-CUGAN 4x** | `up4x-latest-denoise3x.pth` / `conservative` / `no-denoise` | **当前动漫主力推荐**（`cugan_4x_d3`），去 GIF 256 色抖动与线条重建均衡 |
| **B 站官方 Real-CUGAN 2x / 3x** | `up2x-latest-denoise3x.pth` 等（含 `conservative` / `denoise1x/2x/3x` / `no-denoise`） | 轻量去抖动与低清闪烁图 `hybrid_mc` 管线主力（`cugan_2x_d3`） |
| **Real-ESRGAN Anime** | `RealESRGAN_x4plus_anime_6B.pth`、`realesr-animevideov3.pth` | 4x 重型动漫重绘备选 / 轻量 4x 动漫视频模型 |
| **2x-AnimeJaNai HD V3** | `2x_AnimeJaNai_HD_V3Sharp1_Compact.pth`、`2x_AnimeJaNai_HD_V3_Compact.pth` | OpenModelDB 社区高速忠实原画 2x 模型 |

> 注：目录中残留的 `2xHFA2kReal-CUGAN.safetensors` 为早期实验归档权重，在平涂动漫描边上存在偏绿杂边，不用于生产批处理。

## 本地纯视觉 Emoji 分类模型权重（`models/tagger/`，不入 Git）

Colab Pro（NVIDIA L4）训练导出的轻量部署包统一存放在 `models/tagger/<bundle_name>/`，由 [model.py](../tagger/model.py) 加载并通过 [vlm.py](../pack/vlm.py)（`LocalEmojiTagger`，`--provider local`）调用：

| 部署包 | 核心文件 | 规格与实测开销 |
| :--- | :--- | :--- |
| **`models/tagger/haruya_emoji_v1/`** | `model.safetensors`（187.2 MiB FP16）、`config.json`、`vocab.json`（56 类）、`eval_report.json` | 骨干 `hf-hub:SmilingWolf/wd-convnext-tagger-v3` + 1 层 Temporal Transformer + Gated Attention Pooling（98.10M 参数）；默认优先 `HF_HUB_OFFLINE=1` 纯离线加载；RTX 4060 实测峰值显存 **~474 MiB**（<0.5 GB），端到端含抽帧批处理约 **0.28s/张** |

## 日常环境命令

```powershell
# 1. 恢复或同步虚拟环境（自动安装 CUDA 12.6 版 PyTorch）
uv sync

# 2. 运行本机环境自检（验证 Python / uv / Pillow / FFmpeg VP9 / GPU / 目录规范）
uv run python shared/verify_env.py

# 3. 验证 PyTorch CUDA 可用性
uv run python -c "import torch; print(torch.__version__, 'CUDA:', torch.cuda.is_available(), torch.cuda.get_device_name(0) if torch.cuda.is_available() else 'N/A')"

# 4. 安装新包（自动更新 pyproject.toml 与 uv.lock）
uv add <package-name>

# 5. 运行全套单元测试
uv run pytest
```

## 外部工具与硬件运行提示

- **FFmpeg / FFprobe**：通过 `winget install --id Gyan.FFmpeg -e` 安装，链接位于 `%LOCALAPPDATA%\Microsoft\WinGet\Links\`。若新开终端尚未生效，重新打开终端或重启 VS Code 即可识别；项目脚本（[verify_env.py](../shared/verify_env.py)、[ffmpeg.py](../shared/ffmpeg.py)）也会自动兜底扫描该目录及 `tools/ffmpeg/bin/`。
- **RTX 4060 8 GB 显存注意事项（Windows WDDM）**：桌面与浏览器通常会常驻占用 ~1.5–2 GB 显存；批处理超分时须保持单常驻 GPU 线程并控制峰值显存远低于 8 GB 物理上限，避免触发 Windows WDDM 共享显存溢出导致推理速度断崖式下跌。
- **按需扩展工具**（后续按阶段引入）：AI 抠图模型/运行时、外部素材抓取工具（`yt-dlp` / `gallery-dl`）。
