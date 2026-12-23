"""Unit and integration tests for the WebM (VP9) conversion pipeline."""

from __future__ import annotations

from pathlib import Path

from PIL import Image, ImageDraw
import pytest

from convert.db import (
    connect_convert_db,
    derive_webm_output_path,
    record_conversion_failure,
    record_conversion_success,
)
from shared.ffmpeg import TELEGRAM_MAX_BYTES, validate_telegram_webm
from convert.gif_frames import (
    choose_native_cfr_fps,
    compute_target_size,
    decode_gif,
    resample_frame_indices,
)
from convert.vp9_encoder import convert_gif_to_webm


def test_compute_target_size() -> None:
    assert compute_target_size(500, 500) == (512, 512)
    assert compute_target_size(498, 498) == (512, 512)
    w, h = compute_target_size(300, 140)
    assert w == 512 and h <= 512 and h % 2 == 0
    w2, h2 = compute_target_size(140, 300)
    assert h2 == 512 and w2 <= 512 and w2 % 2 == 0
    assert compute_target_size(500, 500, custom_emoji=True) == (100, 100)


def test_timeline_resampling_haruya_patterns() -> None:
    # 1. Uniform 40ms (25 fps) x 48 frames = 1.92s
    durs_40 = [40] * 48
    fps_40 = choose_native_cfr_fps(durs_40, accelerated=False)
    assert fps_40 == 25
    idxs, dur_s, accel = resample_frame_indices(durs_40, fps_40)
    assert not accel
    assert len(idxs) == 48
    assert pytest.approx(dur_s, abs=1e-6) == 1.92

    # 2. Mixed 30ms/60ms (33 frames = 1.20s) -> 30 fps CFR
    durs_mix = [30, 30, 60] * 10 + [30, 30, 60]  # 33 frames, 1320ms
    fps_mix = choose_native_cfr_fps(durs_mix, accelerated=False)
    assert fps_mix == 30
    idxs_m, dur_m, accel_m = resample_frame_indices(durs_mix, fps_mix)
    assert not accel_m
    assert dur_m <= 3.0
    assert len(idxs_m) == round(sum(durs_mix) / 1000.0 * 30)

    # 3. Christmas >3.0s (96 frames x 40ms = 3.84s) -> accelerated <= 3.0s
    durs_xmas = [40] * 96
    fps_xmas = choose_native_cfr_fps(durs_xmas, accelerated=True)
    assert fps_xmas <= 30
    idxs_x, dur_x, accel_x = resample_frame_indices(durs_xmas, fps_xmas)
    assert accel_x is True
    assert 2.85 <= dur_x <= 3.0
    assert idxs_x[0] == 0 and idxs_x[-1] == 95

    # 4. High FPS >30 (20ms = 50 fps) -> capped at 30 fps
    durs_50 = [20] * 40  # 0.8s
    fps_50 = choose_native_cfr_fps(durs_50, accelerated=False)
    assert fps_50 == 30
    idxs_50, dur_50, accel_50 = resample_frame_indices(durs_50, fps_50)
    assert not accel_50
    assert pytest.approx(dur_50, abs=0.05) == 0.8


def test_derive_webm_output_path(tmp_path: Path) -> None:
    raw = tmp_path / "春也Haruya" / "A版" / "raw" / "00001_竖中指_18166058.gif"
    out = derive_webm_output_path(raw)
    assert out == tmp_path / "春也Haruya" / "A版" / "webm" / "00001_竖中指_18166058.webm"


def _make_synthetic_gif(
    path: Path,
    *,
    transparent: bool,
    n_frames: int = 12,
    duration_ms: int = 40,
    size: tuple[int, int] = (500, 500),
) -> None:
    frames: list[Image.Image] = []
    w, h = size
    for i in range(n_frames):
        bg = (0, 0, 0, 0) if transparent else (240, 240, 250, 255)
        img = Image.new("RGBA", (w, h), bg)
        draw = ImageDraw.Draw(img)
        x = int(w * 0.12) + i * max(2, w // 42)
        y = int(h * 0.24)
        d = int(min(w, h) * 0.44)
        draw.ellipse((x, y, x + d, y + d), fill=(220, 70, 120, 255), outline=(40, 30, 50, 255), width=max(2, w // 80))
        frames.append(img)
    frames[0].save(
        path,
        save_all=True,
        append_images=frames[1:],
        duration=duration_ms,
        loop=0,
        disposal=2,
    )


def test_end_to_end_transparent_and_opaque_webm(tmp_path: Path) -> None:
    # Transparent GIF -> yuva420p WebM
    gif_alpha = tmp_path / "raw" / "alpha_test.gif"
    gif_alpha.parent.mkdir(parents=True, exist_ok=True)
    _make_synthetic_gif(gif_alpha, transparent=True, n_frames=16, duration_ms=40)
    out_alpha = derive_webm_output_path(gif_alpha)

    res_a = convert_gif_to_webm(gif_alpha, out_alpha, cpu_used=4)
    assert out_alpha.is_file()
    assert res_a.has_alpha is True
    assert res_a.file_size <= TELEGRAM_MAX_BYTES
    ok_a, errs_a, probe_a = validate_telegram_webm(out_alpha, expect_alpha=True)
    assert ok_a, errs_a
    assert probe_a.pix_fmt == "yuva420p"
    assert probe_a.alpha_mode == "1"
    assert (probe_a.width, probe_a.height) == (512, 512)
    assert probe_a.audio_streams == 0
    assert probe_a.duration_s <= 3.0
    assert probe_a.avg_fps <= 30.0 and probe_a.r_fps <= 30.0

    # Opaque GIF -> yuv420p WebM
    gif_opaque = tmp_path / "raw" / "opaque_test.gif"
    _make_synthetic_gif(gif_opaque, transparent=False, n_frames=10, duration_ms=50)
    out_opaque = derive_webm_output_path(gif_opaque)

    res_o = convert_gif_to_webm(gif_opaque, out_opaque, cpu_used=4)
    assert out_opaque.is_file()
    assert res_o.has_alpha is False
    ok_o, errs_o, probe_o = validate_telegram_webm(out_opaque, expect_alpha=False)
    assert ok_o, errs_o
    assert probe_o.pix_fmt == "yuv420p"

    # Ledger persistence test on isolated temp DB
    db_path = tmp_path / "test_catalog.sqlite"
    conn = connect_convert_db(db_path)
    record_conversion_success(conn, 101, res_a)
    record_conversion_failure(conn, 102, gif_opaque, out_opaque, "simulated error")
    conn.commit()
    rows = {r["sticker_id"]: dict(r) for r in conn.execute("SELECT * FROM conversions").fetchall()}
    assert rows[101]["status"] == "done"
    assert rows[101]["pix_fmt"] == "yuva420p"
    assert rows[102]["status"] == "failed"
    assert "simulated" in rows[102]["error_msg"]
    conn.close()


def test_decode_gif_handles_single_frame(tmp_path: Path) -> None:
    p = tmp_path / "single.gif"
    img = Image.new("RGBA", (300, 300), (0, 0, 0, 0))
    ImageDraw.Draw(img).rectangle((50, 50, 250, 250), fill=(50, 150, 250, 255))
    img.save(p)
    dec = decode_gif(p)
    assert len(dec.frames) == 1
    assert dec.has_alpha is True


def test_alpha_bleed_rgb_extends_foreground_into_transparent() -> None:
    import numpy as np
    from convert.upscaler import alpha_bleed_rgb

    rgba = np.zeros((16, 16, 4), dtype=np.uint8)
    rgba[6:10, 6:10] = [200, 80, 40, 255]
    bled = alpha_bleed_rgb(rgba)
    assert bled.shape == (16, 16, 3)
    # Every transparent pixel should inherit the nearest opaque foreground color, never black (0,0,0)
    assert (bled == np.array([200, 80, 40], dtype=np.uint8)).all()


def _seed_test_sticker(
    conn,
    sticker_id: int,
    raw_path: Path,
    *,
    width: int = 128,
    height: int = 128,
    n_frames: int = 6,
    version: str = "A版",
) -> None:
    conn.execute(
        """
        INSERT INTO stickers (
            sticker_id, work_major, work, work_minor,
            character_name, artist_name, version, action_desc,
            gif_url, local_path, file_size, is_duplicate,
            width, height, n_frames, durations_json, status
        ) VALUES (?, '游戏', '东方Project', '东方红魔乡(th06)', ?, '春也Haruya', ?, '测试动作',
                  'https://example.test/a.gif', ?, ?, 0, ?, ?, ?, ?, 'done')
        """,
        (
            sticker_id,
            f"角色{sticker_id}",
            version,
            str(raw_path),
            raw_path.stat().st_size if raw_path.exists() else 0,
            width,
            height,
            n_frames,
            f"[{','.join(['40'] * n_frames)}]",
        ),
    )


def test_cli_upscale_choices_and_alpha_mode() -> None:
    from convert.convert_webm import _build_parser
    from convert.upscaler import MODEL_SPECS

    parser = _build_parser()
    args_default = parser.parse_args([])
    assert args_default.upscale == "none"
    assert args_default.alpha_mode == "lanczos"

    for key in ("none", *MODEL_SPECS.keys()):
        parsed = parser.parse_args(["--upscale", key, "--alpha-mode", "nn"])
        assert parsed.upscale == key
        assert parsed.alpha_mode == "nn"


def test_model_aware_resume_skip_logic(tmp_path: Path) -> None:
    from convert.convert_webm import should_skip_converted

    out_path = tmp_path / "sticker.webm"
    out_path.write_bytes(b"fake-webm")

    # Old Lanczos conversion (upscale_model='')
    row_lanczos = {"conv_status": "done", "conv_upscale_model": ""}
    assert should_skip_converted(row_lanczos, out_path, requested_model="", force=False) is True
    assert should_skip_converted(row_lanczos, out_path, requested_model="cugan_4x_d3", force=False) is False
    assert should_skip_converted(row_lanczos, out_path, requested_model="", force=True) is False

    # Already upgraded to cugan_4x_d3
    row_cugan = {"conv_status": "done", "conv_upscale_model": "cugan_4x_d3"}
    assert should_skip_converted(row_cugan, out_path, requested_model="cugan_4x_d3", force=False) is True
    assert should_skip_converted(row_cugan, out_path, requested_model="anime_6b", force=False) is False
    assert should_skip_converted(row_cugan, out_path, requested_model="", force=False) is False
    assert should_skip_converted(row_cugan, out_path, requested_model="cugan_4x_d3", force=True) is False

    # Missing output file or failed status must never be skipped
    missing_path = tmp_path / "missing.webm"
    assert should_skip_converted(row_cugan, missing_path, requested_model="cugan_4x_d3", force=False) is False
    assert (
        should_skip_converted({"conv_status": "failed", "conv_upscale_model": "cugan_4x_d3"}, out_path, requested_model="cugan_4x_d3")
        is False
    )


def test_producer_consumer_upscale_and_resume_upgrade(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    import threading
    import numpy as np

    import convert.convert_webm as cw
    from convert.db import query_conversion_targets

    db_path = tmp_path / "catalog.sqlite"
    raw_dir = tmp_path / "pack" / "raw"
    raw_dir.mkdir(parents=True, exist_ok=True)

    gif_paths = [
        raw_dir / "00001_alpha.gif",
        raw_dir / "00002_opaque.gif",
        raw_dir / "00003_alpha.gif",
    ]
    _make_synthetic_gif(gif_paths[0], transparent=True, n_frames=6, duration_ms=40, size=(128, 128))
    _make_synthetic_gif(gif_paths[1], transparent=False, n_frames=6, duration_ms=40, size=(128, 128))
    _make_synthetic_gif(gif_paths[2], transparent=True, n_frames=6, duration_ms=40, size=(128, 128))

    conn = connect_convert_db(db_path)
    for idx, gp in enumerate(gif_paths, start=1):
        _seed_test_sticker(conn, idx, gp, width=128, height=128, n_frames=6)
    conn.commit()
    conn.close()

    # Step 1: Initial Lanczos (--upscale none) pass
    rc1 = cw.main(["--db", str(db_path), "--artist", "", "--upscale", "none", "--workers", "2", "--cpu-used", "4"])
    assert rc1 == 0

    conn = connect_convert_db(db_path)
    targets1 = query_conversion_targets(conn)
    assert all(t["conv_status"] == "done" and t["conv_upscaled"] == 0 and t["conv_upscale_model"] == "" for t in targets1)
    conn.close()

    # Step 2: Upgrade to --upscale cugan_4x_d3 WITHOUT --force using mocked GpuUpscaler
    init_calls: list[Path] = []
    close_calls: list[int] = []
    gpu_thread_ids: set[int] = set()
    upscaled_batches = 0

    class FakeUpscaler:
        def __init__(self, weight_path: Path) -> None:
            init_calls.append(weight_path)
            gpu_thread_ids.add(threading.get_ident())

        def upscale_rgb_batch(self, rgb_arrays: list[np.ndarray]) -> list[np.ndarray]:
            nonlocal upscaled_batches
            gpu_thread_ids.add(threading.get_ident())
            upscaled_batches += 1
            # Fast 2x nearest-neighbor mock upscale (output shape 256x256 -> downsampled to 512x512 by upscale_decoded_gif)
            return [np.repeat(np.repeat(arr, 2, axis=0), 2, axis=1) for arr in rgb_arrays]

        def close(self) -> None:
            close_calls.append(1)

    monkeypatch.setattr(cw, "GpuUpscaler", FakeUpscaler)

    rc2 = cw.main(
        [
            "--db",
            str(db_path),
            "--artist",
            "",
            "--upscale",
            "cugan_4x_d3",
            "--alpha-mode",
            "lanczos",
            "--workers",
            "2",
            "--cpu-used",
            "4",
        ]
    )
    assert rc2 == 0
    # Model loaded exactly once on a single resident GPU thread and released cleanly
    assert len(init_calls) == 1
    assert init_calls[0].name == "up4x-latest-denoise3x.pth"
    assert len(gpu_thread_ids) == 1
    assert len(close_calls) == 1
    assert upscaled_batches == 3

    conn = connect_convert_db(db_path)
    targets2 = query_conversion_targets(conn)
    assert len(targets2) == 3
    for t in targets2:
        assert t["conv_status"] == "done"
        assert t["conv_upscaled"] == 1
        assert t["conv_upscale_model"] == "cugan_4x_d3"
        out_p = Path(t["conv_output_path"])
        assert out_p.is_file()
        ok, errs, _probe = validate_telegram_webm(out_p, expect_alpha=(t["sticker_id"] != 2))
        assert ok, errs
    conn.close()

    # Step 3: Re-running with same --upscale cugan_4x_d3 skips everything without loading GPU model
    init_calls.clear()
    close_calls.clear()
    rc3 = cw.main(
        [
            "--db",
            str(db_path),
            "--artist",
            "",
            "--upscale",
            "cugan_4x_d3",
            "--workers",
            "2",
            "--cpu-used",
            "4",
        ]
    )
    assert rc3 == 0
    assert len(init_calls) == 0
    assert len(close_calls) == 0


def test_upscaled_pipeline_error_isolation_and_fatal_propagation(tmp_path: Path) -> None:
    import numpy as np

    from convert.convert_webm import _iter_upscaled_results
    from shared.ffmpeg import find_binary

    raw_dir = tmp_path / "raw"
    raw_dir.mkdir(parents=True, exist_ok=True)
    good_gif = raw_dir / "good.gif"
    bad_gif = raw_dir / "missing.gif"
    _make_synthetic_gif(good_gif, transparent=True, n_frames=4, duration_ms=40, size=(128, 128))

    closed = 0

    class FakeUpscaler:
        def __init__(self, _weight_path: Path) -> None:
            pass

        def upscale_rgb_batch(self, rgb_arrays: list[np.ndarray]) -> list[np.ndarray]:
            return [arr.copy() for arr in rgb_arrays]

        def close(self) -> None:
            nonlocal closed
            closed += 1

    pending = [
        ({"sticker_id": 1}, good_gif, derive_webm_output_path(good_gif)),
        ({"sticker_id": 2}, bad_gif, derive_webm_output_path(bad_gif)),
    ]
    outcomes = list(
        _iter_upscaled_results(
            pending,
            weight_path=tmp_path / "dummy.pth",
            alpha_mode="lanczos",
            workers=2,
            custom_emoji=False,
            cpu_used=4,
            ffmpeg_bin=find_binary("ffmpeg"),
            ffprobe_bin=find_binary("ffprobe"),
            upscaler_factory=FakeUpscaler,
            queue_maxsize=2,
        )
    )
    by_id = {int(row["sticker_id"]): (res, err) for row, _, _, res, err in outcomes}
    assert by_id[1][0] is not None and by_id[1][1] == ""
    assert by_id[2][0] is None and "GPU upscale failed" in by_id[2][1]
    assert closed == 1

    # Fatal upscaler initialization error must propagate cleanly without deadlocking
    def _failing_factory(_weight_path: Path):
        raise FileNotFoundError("missing model weight")

    with pytest.raises(FileNotFoundError, match="missing model weight"):
        list(
            _iter_upscaled_results(
                [({"sticker_id": 1}, good_gif, derive_webm_output_path(good_gif))],
                weight_path=tmp_path / "missing.pth",
                alpha_mode="lanczos",
                workers=2,
                custom_emoji=False,
                cpu_used=4,
                ffmpeg_bin=find_binary("ffmpeg"),
                ffprobe_bin=find_binary("ffprobe"),
                upscaler_factory=_failing_factory,
                queue_maxsize=2,
            )
        )


def test_antiflicker_cli_validation_and_model_tag(capsys: pytest.CaptureFixture[str]) -> None:
    import convert.convert_webm as cw
    from convert.antiflicker import ANTIFLICKER_MODES, format_upscale_model_tag

    assert ANTIFLICKER_MODES == ("none", "hybrid_mc")
    assert format_upscale_model_tag("none", "none") == ""
    assert format_upscale_model_tag("none", "hybrid_mc") == ""
    assert format_upscale_model_tag("cugan_4x_d3", "none") == "cugan_4x_d3"
    assert format_upscale_model_tag("cugan_2x_d3", "hybrid_mc") == "cugan_2x_d3+hybrid_mc"
    with pytest.raises(ValueError, match="Unsupported antiflicker mode"):
        format_upscale_model_tag("cugan_2x_d3", "invalid_mode")

    parser = cw._build_parser()
    assert parser.parse_args([]).antiflicker == "none"
    parsed = parser.parse_args(["--upscale", "cugan_2x_d3", "--antiflicker", "hybrid_mc"])
    assert parsed.upscale == "cugan_2x_d3"
    assert parsed.antiflicker == "hybrid_mc"

    # --antiflicker hybrid_mc with --upscale none must fail cleanly at CLI validation
    with pytest.raises(SystemExit) as exc_info:
        cw.main(["--upscale", "none", "--antiflicker", "hybrid_mc"])
    assert exc_info.value.code == 2
    assert "--antiflicker hybrid_mc requires --upscale" in capsys.readouterr().err


def test_antiflicker_model_aware_resume_and_pipeline(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    import threading
    import numpy as np
    import torch

    import convert.convert_webm as cw
    from convert.antiflicker import format_upscale_model_tag
    from convert.db import query_conversion_targets

    # Resume logic check for +hybrid_mc tags
    dummy_out = tmp_path / "dummy.webm"
    dummy_out.write_bytes(b"ok")
    tag_mc = format_upscale_model_tag("cugan_2x_d3", "hybrid_mc")
    assert cw.should_skip_converted({"conv_status": "done", "conv_upscale_model": ""}, dummy_out, requested_model=tag_mc) is False
    assert (
        cw.should_skip_converted({"conv_status": "done", "conv_upscale_model": "cugan_2x_d3"}, dummy_out, requested_model=tag_mc)
        is False
    )
    assert cw.should_skip_converted({"conv_status": "done", "conv_upscale_model": tag_mc}, dummy_out, requested_model=tag_mc) is True

    # End-to-end producer-consumer execution with --antiflicker hybrid_mc and mocked CPU FakeUpscaler
    db_path = tmp_path / "catalog.sqlite"
    raw_dir = tmp_path / "imitation" / "raw"
    raw_dir.mkdir(parents=True, exist_ok=True)
    gif_opaque = raw_dir / "01474_test.gif"
    gif_alpha = raw_dir / "01475_alpha.gif"
    _make_synthetic_gif(gif_opaque, transparent=False, n_frames=5, duration_ms=40, size=(64, 64))
    _make_synthetic_gif(gif_alpha, transparent=True, n_frames=5, duration_ms=40, size=(64, 64))

    conn = connect_convert_db(db_path)
    _seed_test_sticker(conn, 1474, gif_opaque, width=64, height=64, n_frames=5, version="仿春也画风_ヤマザナドゥ")
    _seed_test_sticker(conn, 1475, gif_alpha, width=64, height=64, n_frames=5, version="仿春也画风_ヤマザナドゥ")
    conn.commit()
    conn.close()

    init_paths: list[Path] = []
    close_count = 0
    gpu_threads: set[int] = set()
    hybrid_calls: list[int] = []

    class FakeCpuUpscaler:
        def __init__(self, weight_path: Path) -> None:
            self.device = torch.device("cpu")
            init_paths.append(weight_path)
            gpu_threads.add(threading.get_ident())

        def upscale_rgb_batch(self, rgb_arrays: list[np.ndarray]) -> list[np.ndarray]:
            gpu_threads.add(threading.get_ident())
            return [np.repeat(np.repeat(arr, 2, axis=0), 2, axis=1) for arr in rgb_arrays]

        def close(self) -> None:
            nonlocal close_count
            close_count += 1

    orig_apply = cw.apply_hybrid_mc_upscale

    def _spy_apply(decoded, upscaler, *, target_size=512, alpha_mode="lanczos"):
        gpu_threads.add(threading.get_ident())
        hybrid_calls.append(target_size)
        out = orig_apply(decoded, upscaler, target_size=target_size, alpha_mode=alpha_mode)
        assert (out.width, out.height) == (target_size, target_size)
        return out

    monkeypatch.setattr(cw, "GpuUpscaler", FakeCpuUpscaler)
    monkeypatch.setattr(cw, "apply_hybrid_mc_upscale", _spy_apply)

    rc = cw.main(
        [
            "--db",
            str(db_path),
            "--artist",
            "",
            "--upscale",
            "cugan_2x_d3",
            "--antiflicker",
            "hybrid_mc",
            "--workers",
            "2",
            "--cpu-used",
            "4",
        ]
    )
    assert rc == 0
    assert len(init_paths) == 1 and init_paths[0].name == "up2x-latest-denoise3x.pth"
    assert close_count == 1
    assert len(gpu_threads) == 1
    assert hybrid_calls == [512, 512]

    conn = connect_convert_db(db_path)
    rows = query_conversion_targets(conn)
    assert len(rows) == 2
    for r in rows:
        assert r["conv_status"] == "done"
        assert r["conv_upscaled"] == 1
        assert r["conv_upscale_model"] == "cugan_2x_d3+hybrid_mc"
        out_p = Path(r["conv_output_path"])
        ok, errs, probe = validate_telegram_webm(out_p, expect_alpha=(r["sticker_id"] == 1475))
        assert ok, errs
        assert (probe.width, probe.height) == (512, 512)
    conn.close()

    # Re-running with the same --upscale + --antiflicker skips everything without loading the model
    init_paths.clear()
    hybrid_calls.clear()
    rc_skip = cw.main(
        [
            "--db",
            str(db_path),
            "--artist",
            "",
            "--upscale",
            "cugan_2x_d3",
            "--antiflicker",
            "hybrid_mc",
            "--workers",
            "2",
            "--cpu-used",
            "4",
        ]
    )
    assert rc_skip == 0
    assert len(init_paths) == 0
    assert len(hybrid_calls) == 0


def test_decoupled_3stage_pipeline_and_early_abort(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    import threading
    import numpy as np

    import convert.convert_webm as cw
    from shared.ffmpeg import find_binary

    raw_dir = tmp_path / "raw"
    raw_dir.mkdir(parents=True, exist_ok=True)
    items: list[cw.ConversionItem] = []
    for i in range(1, 5):
        gp = raw_dir / f"0000{i}_item.gif"
        _make_synthetic_gif(gp, transparent=(i % 2 == 1), n_frames=5, duration_ms=40, size=(128, 128))
        items.append(({"sticker_id": i}, gp, derive_webm_output_path(gp)))

    prefetch_threads: set[str] = set()
    gpu_thread_ids: set[int] = set()
    gpu_thread_names: set[str] = set()
    consumer_threads: set[str] = set()
    received_target_sizes: list[tuple[int, int] | None] = []
    closed = 0

    orig_prepare = cw.prepare_gif_for_upscale
    orig_finalize = cw.finalize_upscaled_gif

    def _spy_prepare(decoded, *, custom_emoji: bool = False):
        prefetch_threads.add(threading.current_thread().name)
        return orig_prepare(decoded, custom_emoji=custom_emoji)

    def _spy_finalize(payload):
        consumer_threads.add(threading.current_thread().name)
        return orig_finalize(payload)

    monkeypatch.setattr(cw, "prepare_gif_for_upscale", _spy_prepare)
    monkeypatch.setattr(cw, "finalize_upscaled_gif", _spy_finalize)

    class TargetSizeFakeUpscaler:
        def __init__(self, _weight_path: Path) -> None:
            gpu_thread_ids.add(threading.get_ident())
            gpu_thread_names.add(threading.current_thread().name)

        def upscale_rgb_batch(
            self,
            rgb_arrays: list[np.ndarray],
            *,
            target_size: tuple[int, int] | None = None,
        ) -> list[np.ndarray]:
            gpu_thread_ids.add(threading.get_ident())
            gpu_thread_names.add(threading.current_thread().name)
            received_target_sizes.append(target_size)
            assert target_size is not None
            tw, th = target_size
            return [
                np.asarray(Image.fromarray(arr, mode="RGB").resize((tw, th), Image.Resampling.LANCZOS), dtype=np.uint8)
                for arr in rgb_arrays
            ]

        def close(self) -> None:
            nonlocal closed
            gpu_thread_ids.add(threading.get_ident())
            closed += 1

    outcomes = list(
        cw._iter_upscaled_results(
            items,
            weight_path=tmp_path / "dummy.pth",
            alpha_mode="lanczos",
            workers=2,
            custom_emoji=False,
            cpu_used=4,
            ffmpeg_bin=find_binary("ffmpeg"),
            ffprobe_bin=find_binary("ffprobe"),
            upscaler_factory=TargetSizeFakeUpscaler,
            queue_maxsize=2,
            prefetch_workers=2,
            prefetch_maxsize=2,
        )
    )
    assert len(outcomes) == 4
    assert all(res is not None and err == "" for _, _, _, res, err in outcomes)
    assert closed == 1
    assert len(gpu_thread_ids) == 1
    assert gpu_thread_names == {"gpu-upscaler"}
    assert prefetch_threads and all(name.startswith("cpu-prefetch-") for name in prefetch_threads)
    assert consumer_threads and all(name.startswith("vp9-worker-") for name in consumer_threads)
    assert received_target_sizes == [(512, 512)] * 4

    for row, _, out_p, _res, _err in outcomes:
        ok, errs, probe = validate_telegram_webm(out_p, expect_alpha=(int(row["sticker_id"]) % 2 == 1))
        assert ok, errs
        assert (probe.width, probe.height) == (512, 512)

    # Early consumer abort must drain queues without deadlocking and still close upscaler
    closed = 0
    it = cw._iter_upscaled_results(
        items,
        weight_path=tmp_path / "dummy.pth",
        alpha_mode="lanczos",
        workers=2,
        custom_emoji=False,
        cpu_used=4,
        ffmpeg_bin=find_binary("ffmpeg"),
        ffprobe_bin=find_binary("ffprobe"),
        upscaler_factory=TargetSizeFakeUpscaler,
        queue_maxsize=1,
        prefetch_workers=2,
        prefetch_maxsize=1,
    )
    first = next(it)
    assert first[3] is not None and first[4] == ""
    it.close()
    assert closed == 1


def test_error_isolation_prefetch_and_gpu_stages(tmp_path: Path) -> None:
    import numpy as np

    from convert.convert_webm import _iter_upscaled_results
    from shared.ffmpeg import find_binary

    raw_dir = tmp_path / "raw"
    raw_dir.mkdir(parents=True, exist_ok=True)
    good1 = raw_dir / "00001_good.gif"
    missing = raw_dir / "00002_missing.gif"
    corrupt = raw_dir / "00003_corrupt.gif"
    gpu_bad = raw_dir / "00004_gpu_fail.gif"
    good2 = raw_dir / "00005_good.gif"

    _make_synthetic_gif(good1, transparent=True, n_frames=4, duration_ms=40, size=(128, 128))
    corrupt.write_bytes(b"NOT_A_VALID_GIF_HEADER_123456")
    # Distinct size (120x120) so GPU mock deterministically fails only on gpu_bad regardless of prefetch order
    _make_synthetic_gif(gpu_bad, transparent=True, n_frames=4, duration_ms=40, size=(120, 120))
    _make_synthetic_gif(good2, transparent=False, n_frames=4, duration_ms=40, size=(128, 128))

    closed = 0

    class FlakyGpuUpscaler:
        def __init__(self, _weight_path: Path) -> None:
            pass

        def upscale_rgb_batch(
            self,
            rgb_arrays: list[np.ndarray],
            *,
            target_size: tuple[int, int] | None = None,
        ) -> list[np.ndarray]:
            if rgb_arrays and rgb_arrays[0].shape[:2] == (120, 120):
                raise RuntimeError("simulated GPU kernel failure")
            if target_size is not None:
                tw, th = target_size
                return [
                    np.asarray(Image.fromarray(arr, mode="RGB").resize((tw, th), Image.Resampling.LANCZOS), dtype=np.uint8)
                    for arr in rgb_arrays
                ]
            return [arr.copy() for arr in rgb_arrays]

        def close(self) -> None:
            nonlocal closed
            closed += 1

    pending = [
        ({"sticker_id": 1}, good1, derive_webm_output_path(good1)),
        ({"sticker_id": 2}, missing, derive_webm_output_path(missing)),
        ({"sticker_id": 3}, corrupt, derive_webm_output_path(corrupt)),
        ({"sticker_id": 4}, gpu_bad, derive_webm_output_path(gpu_bad)),
        ({"sticker_id": 5}, good2, derive_webm_output_path(good2)),
    ]
    outcomes = list(
        _iter_upscaled_results(
            pending,
            weight_path=tmp_path / "dummy.pth",
            alpha_mode="lanczos",
            workers=2,
            custom_emoji=False,
            cpu_used=4,
            ffmpeg_bin=find_binary("ffmpeg"),
            ffprobe_bin=find_binary("ffprobe"),
            upscaler_factory=FlakyGpuUpscaler,
            queue_maxsize=2,
            prefetch_workers=2,
            prefetch_maxsize=2,
        )
    )
    by_id = {int(row["sticker_id"]): (res, err) for row, _, _, res, err in outcomes}
    assert set(by_id.keys()) == {1, 2, 3, 4, 5}
    assert by_id[1][0] is not None and by_id[1][1] == ""
    assert by_id[5][0] is not None and by_id[5][1] == ""
    assert by_id[2][0] is None and "GPU upscale failed" in by_id[2][1]
    assert by_id[3][0] is None and "GPU upscale failed" in by_id[3][1]
    assert by_id[4][0] is None and "simulated GPU kernel failure" in by_id[4][1]
    assert closed == 1


def test_gpu_lanczos3_and_direct_alpha_path_parity(tmp_path: Path) -> None:
    import math
    import numpy as np
    import torch

    from convert.upscaler import (
        GpuUpscaler,
        _build_lanczos3_matrix,
        _supports_target_size,
        finalize_upscaled_gif,
        prepare_gif_for_upscale,
        run_gpu_upscale_prepared,
        upscale_decoded_gif,
    )

    # 1. Verify separable Lanczos-3 matrix parity against PIL Image.Resampling.LANCZOS (square 4x + non-square)
    rng = np.random.default_rng(42)
    cases = [
        ((512, 512), (128, 128), 0.25, 54.0),  # 4x downscale (matches 2000->512)
        ((280, 600), (512, 240), 0.60, 42.0),  # mild non-square downscale on white noise (PIL clamps between passes)
    ]
    for (h_in, w_in), (tw, th), max_mae, min_psnr in cases:
        img_np = rng.integers(0, 256, size=(h_in, w_in, 3), dtype=np.uint8)
        pil_ref = np.asarray(Image.fromarray(img_np, mode="RGB").resize((tw, th), Image.Resampling.LANCZOS), dtype=np.float64)

        # Exercise GpuUpscaler._resize_tensor_lanczos3 directly on CPU without loading weights
        dummy_up = object.__new__(GpuUpscaler)
        dummy_up.device = torch.device("cpu")
        dummy_up._lanczos_cache = {}
        t_in = torch.from_numpy(img_np).permute(2, 0, 1).unsqueeze(0).float().div_(255.0)
        t_out = dummy_up._resize_tensor_lanczos3(t_in, (tw, th))
        gpu_np = t_out.mul(255.0).round().byte().squeeze(0).permute(1, 2, 0).numpy().astype(np.float64)

        mae = float(np.mean(np.abs(gpu_np - pil_ref)))
        mse = float(np.mean((gpu_np - pil_ref) ** 2))
        psnr = float("inf") if mse == 0.0 else 10.0 * math.log10((255.0 ** 2) / mse)
        assert mae < max_mae, f"Lanczos-3 MAE too high: {mae}"
        assert psnr > min_psnr, f"Lanczos-3 PSNR too low: {psnr} dB"

    # Matrix row-normalization sanity check
    mat = _build_lanczos3_matrix(500, 128, torch.device("cpu"))
    assert mat.shape == (128, 500)
    assert torch.allclose(mat.sum(dim=1), torch.ones(128), atol=1e-5)

    # 2. Direct-alpha + target_size path parity vs legacy FakeUpscaler (no target_size) across alpha modes & sizes
    gif_path = tmp_path / "parity.gif"
    _make_synthetic_gif(gif_path, transparent=True, n_frames=4, duration_ms=40, size=(300, 140))
    dec = decode_gif(gif_path)

    class LegacyUpscaler:
        def upscale_rgb_batch(self, rgb_arrays: list[np.ndarray]) -> list[np.ndarray]:
            return [np.repeat(np.repeat(a, 2, axis=0), 2, axis=1) for a in rgb_arrays]

    class GpuResizeUpscaler:
        def __init__(self) -> None:
            self._helper = object.__new__(GpuUpscaler)
            self._helper.device = torch.device("cpu")
            self._helper._lanczos_cache = {}

        def upscale_rgb_batch(
            self,
            rgb_arrays: list[np.ndarray],
            *,
            target_size: tuple[int, int] | None = None,
        ) -> list[np.ndarray]:
            up = [np.repeat(np.repeat(a, 2, axis=0), 2, axis=1) for a in rgb_arrays]
            if target_size is None:
                return up
            out: list[np.ndarray] = []
            for arr in up:
                t = torch.from_numpy(arr).permute(2, 0, 1).unsqueeze(0).float().div_(255.0)
                r = self._helper._resize_tensor_lanczos3(t, target_size)
                out.append(r.mul(255.0).round().byte().squeeze(0).permute(1, 2, 0).numpy())
            return out

    assert _supports_target_size(LegacyUpscaler()) is False
    assert _supports_target_size(GpuResizeUpscaler()) is True

    expected_dim = compute_target_size(300, 140)
    for alpha_mode in ("lanczos", "nn"):
        out_legacy, uniq_l = upscale_decoded_gif(dec, LegacyUpscaler(), alpha_mode=alpha_mode)
        out_gpu, uniq_g = upscale_decoded_gif(dec, GpuResizeUpscaler(), alpha_mode=alpha_mode)
        assert uniq_l == uniq_g == len(dec.frames)
        assert (out_legacy.width, out_legacy.height) == (out_gpu.width, out_gpu.height) == expected_dim
        assert out_legacy.has_alpha is True and out_gpu.has_alpha is True
        for f_l, f_g in zip(out_legacy.frames, out_gpu.frames):
            a_l = np.asarray(f_l, dtype=np.float64)
            a_g = np.asarray(f_g, dtype=np.float64)
            rgb_mae = float(np.mean(np.abs(a_l[:, :, :3] - a_g[:, :, :3])))
            alpha_mae = float(np.mean(np.abs(a_l[:, :, 3] - a_g[:, :, 3])))
            assert rgb_mae < 0.5
            assert alpha_mae < 0.5

    # Opaque + custom_emoji=True via explicit 3-stage helpers
    gif_opaque = tmp_path / "opaque.gif"
    _make_synthetic_gif(gif_opaque, transparent=False, n_frames=3, duration_ms=50, size=(128, 128))
    dec_o = decode_gif(gif_opaque)
    prep = prepare_gif_for_upscale(dec_o, custom_emoji=True)
    assert prep.unique_alphas is None
    assert (prep.target_w, prep.target_h) == (100, 100)
    payload = run_gpu_upscale_prepared(prep, GpuResizeUpscaler(), alpha_mode="lanczos")
    assert payload.up_rgbs[0].shape == (100, 100, 3)
    final_dec = finalize_upscaled_gif(payload)
    assert (final_dec.width, final_dec.height) == (100, 100)
    assert final_dec.has_alpha is False
    assert final_dec.frames[0].mode == "RGB"


def test_non_tty_progress_logging(tmp_path: Path, monkeypatch: pytest.MonkeyPatch, capsys: pytest.CaptureFixture[str]) -> None:
    import convert.convert_webm as cw

    # Unit check for formatter
    line = cw._format_progress_line(20, 100, succeeded=19, failed=1, elapsed_s=50.0)
    assert line.startswith("[progress] 20/100 (20.0%) | ok=19 fail=1 |")
    assert "rate=24.0/min" in line
    assert "avg=2.50s/img" in line
    assert "ETA=0h 03m" in line

    # Integration check with main() when console.is_terminal is False
    db_path = tmp_path / "catalog.sqlite"
    raw_dir = tmp_path / "pack" / "raw"
    raw_dir.mkdir(parents=True, exist_ok=True)
    gp = raw_dir / "00001_prog.gif"
    _make_synthetic_gif(gp, transparent=True, n_frames=4, duration_ms=40, size=(128, 128))

    conn = connect_convert_db(db_path)
    _seed_test_sticker(conn, 1, gp, width=128, height=128, n_frames=4)
    conn.commit()
    conn.close()

    from rich.console import Console

    monkeypatch.setattr(cw, "console", Console(force_terminal=False))
    rc = cw.main(["--db", str(db_path), "--artist", "", "--upscale", "none", "--workers", "1", "--cpu-used", "4"])
    assert rc == 0
    stdout = capsys.readouterr().out
    progress_lines = [ln for ln in stdout.splitlines() if ln.startswith("[progress]")]
    assert len(progress_lines) >= 1
    assert "[progress] 1/1 (100.0%) | ok=1 fail=0 |" in progress_lines[-1]
    assert "rate=" in progress_lines[-1] and "avg=" in progress_lines[-1] and "ETA=" in progress_lines[-1]
