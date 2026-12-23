"""Local environment verification script for the @muzimi2 sticker pipeline."""

from __future__ import annotations

import os
import shutil
import subprocess
import sys
from pathlib import Path

from rich.console import Console
from rich.table import Table

from shared.paths import COLLECTIONS_DIR, INBOX_DIR, PROJECT_ROOT, TOOLS_DIR

console = Console()


def find_binary(name: str) -> str | None:
    """Locate an executable on PATH, WinGet Links, or project tools/."""
    found = shutil.which(name)
    if found:
        return found

    winget_links = Path(os.environ.get("LOCALAPPDATA", "")) / "Microsoft" / "WinGet" / "Links"
    for candidate in (
        winget_links / f"{name}.exe",
        TOOLS_DIR / "ffmpeg" / "bin" / f"{name}.exe",
    ):
        if candidate.is_file():
            return str(candidate)
    return None


def run_cmd(args: list[str]) -> tuple[int, str]:
    """Run a command and return (returncode, stdout_first_lines)."""
    try:
        proc = subprocess.run(
            args,
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            timeout=15,
            check=False,
        )
        output = (proc.stdout or proc.stderr).strip()
        return proc.returncode, output
    except (OSError, subprocess.SubprocessError) as exc:
        return 1, str(exc)


def main() -> int:
    table = Table(title="本机环境自检结果（@muzimi2 表情包流水线）")
    table.add_column("检查项", style="cyan", no_wrap=True)
    table.add_column("状态", no_wrap=True)
    table.add_column("详情")

    all_ok = True

    # 1. Python & .venv
    py_ver = f"{sys.version_info.major}.{sys.version_info.minor}.{sys.version_info.micro}"
    in_venv = Path(sys.prefix).resolve() == (PROJECT_ROOT / ".venv").resolve()
    py_ok = sys.version_info[:2] == (3, 11) and in_venv
    all_ok &= py_ok
    table.add_row(
        "Python / .venv",
        "[green]OK[/green]" if py_ok else "[yellow]WARN[/yellow]",
        f"Python {py_ver} ({sys.executable})",
    )

    # 2. uv
    uv_bin = find_binary("uv")
    if uv_bin:
        code, out = run_cmd([uv_bin, "--version"])
        uv_ok = code == 0
        uv_detail = out.splitlines()[0] if out else uv_bin
    else:
        uv_ok = False
        uv_detail = "未检测到 uv"
    all_ok &= uv_ok
    table.add_row("uv", "[green]OK[/green]" if uv_ok else "[red]FAIL[/red]", uv_detail)

    # 3. Core Python packages
    try:
        import PIL

        pil_ok = True
        pil_detail = f"Pillow {PIL.__version__}"
    except ImportError as exc:
        pil_ok = False
        pil_detail = str(exc)
    all_ok &= pil_ok
    table.add_row("Pillow", "[green]OK[/green]" if pil_ok else "[red]FAIL[/red]", pil_detail)

    # 4. FFmpeg & libvpx-vp9
    ffmpeg_bin = find_binary("ffmpeg")
    ffprobe_bin = find_binary("ffprobe")
    if ffmpeg_bin and ffprobe_bin:
        ver_code, ver_out = run_cmd([ffmpeg_bin, "-version"])
        enc_code, enc_out = run_cmd([ffmpeg_bin, "-hide_banner", "-encoders"])
        has_vp9 = enc_code == 0 and "libvpx-vp9" in enc_out
        ff_ok = ver_code == 0 and has_vp9
        first_line = ver_out.splitlines()[0] if ver_out else ffmpeg_bin
        ff_detail = f"{first_line} | libvpx-vp9={'已支持' if has_vp9 else '缺失'}"
    else:
        ff_ok = False
        ff_detail = "未找到 ffmpeg 或 ffprobe"
    all_ok &= ff_ok
    table.add_row("FFmpeg + VP9", "[green]OK[/green]" if ff_ok else "[red]FAIL[/red]", ff_detail)

    # 5. NVIDIA GPU
    nvidia_smi = find_binary("nvidia-smi")
    if nvidia_smi:
        gpu_code, gpu_out = run_cmd(
            [nvidia_smi, "--query-gpu=name,memory.total,driver_version", "--format=csv,noheader"]
        )
        gpu_ok = gpu_code == 0 and bool(gpu_out)
        gpu_detail = gpu_out.splitlines()[0] if gpu_ok else gpu_out
    else:
        gpu_ok = False
        gpu_detail = "未检测到 nvidia-smi（将使用 CPU/Vulkan 回退）"
    table.add_row("NVIDIA GPU", "[green]OK[/green]" if gpu_ok else "[yellow]INFO[/yellow]", gpu_detail)

    # 6. Directory layout & AGENTS.md
    required_paths = [
        PROJECT_ROOT / "AGENTS.md",
        PROJECT_ROOT / "collect" / "AGENTS.md",
        PROJECT_ROOT / "convert" / "AGENTS.md",
        PROJECT_ROOT / "pack" / "AGENTS.md",
        PROJECT_ROOT / "draft" / "AGENTS.md",
        INBOX_DIR,
        COLLECTIONS_DIR,
    ]
    missing = [str(p.relative_to(PROJECT_ROOT)) for p in required_paths if not p.exists()]
    layout_ok = not missing
    all_ok &= layout_ok
    table.add_row(
        "目录与分级规范",
        "[green]OK[/green]" if layout_ok else "[red]FAIL[/red]",
        "4 阶段目录与资产库结构完整" if layout_ok else f"缺失: {', '.join(missing)}",
    )

    console.print(table)
    return 0 if all_ok else 1


if __name__ == "__main__":
    raise SystemExit(main())
