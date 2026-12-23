"""Verification tests for async JobManager, GPU mutex serialization, 5-stage pipeline endpoints, cancellation, crash recovery, and SSE replay."""

from __future__ import annotations

import json
from pathlib import Path
import threading
import time
from typing import Any

from fastapi.testclient import TestClient
import pytest

from server.app import create_app
from server.config import BackendSettings
from server.db import (
    connect_backend_db,
    create_job_row,
    init_backend_db,
    update_job_row,
    write_tx,
)
from server.jobs import JobCancelledError, JobManager


def _make_settings(tmp_path: Path) -> BackendSettings:
    lib_root = tmp_path / "library"
    lib_root.mkdir(parents=True, exist_ok=True)
    return BackendSettings(
        backend_host="127.0.0.1",
        backend_port=8000,
        api_auth_mode="",
        api_bearer_token="",
        api_bearer_tokens="",
        library_root=lib_root,
        catalog_db=lib_root / "catalog.sqlite",
        tg_channel_id="@muzimi2",
        llm_copy_provider="",
        llm_copy_api_key="",
        vlm_provider="",
        vlm_api_key="",
    )


def _wait_for_job(client: TestClient, job_id: str, timeout_s: float = 10.0) -> dict[str, Any]:
    deadline = time.monotonic() + timeout_s
    while time.monotonic() < deadline:
        resp = client.get(f"/api/v1/jobs/{job_id}")
        assert resp.status_code == 200
        data = resp.json()
        if data["status"] in ("succeeded", "failed", "cancelled"):
            return data
        time.sleep(0.03)
    raise AssertionError(f"Job {job_id} did not finish within {timeout_s}s")


def _parse_sse_frames(body: str) -> list[dict[str, Any]]:
    frames: list[dict[str, Any]] = []
    for block in body.strip().split("\n\n"):
        lines = [ln for ln in block.splitlines() if ln and not ln.startswith(":")]
        if not lines:
            continue
        frame: dict[str, Any] = {}
        for ln in lines:
            if ln.startswith("id: "):
                frame["id"] = int(ln[4:].strip())
            elif ln.startswith("event: "):
                frame["event"] = ln[7:].strip()
            elif ln.startswith("data: "):
                frame["data"] = json.loads(ln[6:])
        if frame:
            frames.append(frame)
    return frames


def test_all_five_pipeline_trigger_endpoints(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    """Verify all 5 stage trigger routes enqueue (202) and complete cleanly via mocked handlers."""
    settings = _make_settings(tmp_path)
    init_backend_db(settings.catalog_db)

    # Seed one packable sticker so Stage 3a (tag) invokes run_tagging_pipeline
    webm_file = settings.library_root / "东方Project" / "灵梦" / "春也Haruya" / "A版" / "webm" / "001.webm"
    webm_file.parent.mkdir(parents=True, exist_ok=True)
    webm_file.write_bytes(b"WEBM")
    with write_tx(settings.catalog_db) as conn:
        conn.execute(
            """
            INSERT INTO stickers (
                sticker_id, source_site, work_major, work, work_minor, character_name, artist_name, version, gif_url, is_duplicate, status
            ) VALUES (101, 'test', '游戏', '东方Project', '东方红魔乡', '博丽灵梦', '春也Haruya', 'A版', 'https://example.invalid/101.gif', 0, 'organized')
            """
        )
        conn.execute(
            """
            INSERT INTO conversions (sticker_id, input_path, output_path, status)
            VALUES (101, ?, ?, 'done')
            """,
            (str(webm_file), str(webm_file)),
        )

    import collect.classify_haruya as classify_haruya
    import collect.touhou_crawler as touhou_crawler
    import convert.convert_webm as convert_webm
    import draft.publish as draft_publish
    import pack.batch_pack as batch_pack
    import pack.tag_stickers as tag_stickers
    import pack.vlm as pack_vlm

    monkeypatch.setattr(
        touhou_crawler,
        "fetch_metadata",
        lambda **kw: (kw["progress_cb"](1, 1, "fetched"), {"ok": True, "fetched": 5})[1],
    )
    monkeypatch.setattr(
        touhou_crawler,
        "download_stickers",
        lambda **kw: (kw["progress_cb"](1, 1, "downloaded"), {"ok": True, "downloaded": 3})[1],
    )
    monkeypatch.setattr(
        touhou_crawler,
        "organize_stickers",
        lambda **kw: (kw["progress_cb"](1, 1, "organized"), {"ok": True, "organized": 3})[1],
    )
    monkeypatch.setattr(
        classify_haruya,
        "classify_haruya_catalog",
        lambda **kw: [{"sticker_id": 101, "version": "A版"}],
    )
    monkeypatch.setattr(
        convert_webm,
        "run_conversion_batch",
        lambda **kw: (
            kw["progress_cb"](1, 1, f"converted upscale={kw['upscale']}"),
            {"ok": True, "succeeded": 1, "upscale_model": kw["upscale"]},
        )[1],
    )
    monkeypatch.setattr(pack_vlm, "create_tagger_from_env", lambda **kw: object())
    monkeypatch.setattr(
        tag_stickers,
        "run_tagging_pipeline",
        lambda targets, **kw: (
            kw["pack_dir"] / "manifest.json",
            {"total": len(targets), "tagged": len(targets), "skipped": 0, "failed": 0},
        ),
    )
    monkeypatch.setattr(
        batch_pack,
        "restore_haruya_ground_truth",
        lambda **kw: {"updated": 1, "matched": 1},
    )
    monkeypatch.setattr(
        batch_pack,
        "plan_batch_packs",
        lambda **kw: {"stats": {"packs": 2, "stickers": 10}, "packs": [{"slug": "p1"}, {"slug": "p2"}]},
    )
    monkeypatch.setattr(
        draft_publish,
        "build_channel_drafts",
        lambda **kw: (kw["progress_cb"](1, 1, "built"), {"ok": True, "drafts_built": 1})[1],
    )

    app = create_app(settings)
    with TestClient(app, base_url="http://127.0.0.1", client=("127.0.0.1", 50000)) as client:
        # 1. Stage 1: Collect (all 4 actions)
        for action, expected_key in (
            ("fetch-metadata", "fetched"),
            ("download", "downloaded"),
            ("organize", "organized"),
            ("classify-haruya", "classified"),
        ):
            r = client.post(f"/api/v1/pipeline/collect/{action}", json={"dry_run": True})
            assert r.status_code == 202
            body = r.json()
            assert body["stage"] == "collect"
            assert body["action"] == action
            assert body["requires_gpu"] is False
            done = _wait_for_job(client, body["job_id"])
            assert done["status"] == "succeeded", done
            assert expected_key in done["result"]

        # 2. Stage 2: Convert (CPU vs GPU flag)
        r_conv_cpu = client.post("/api/v1/pipeline/convert", json={"upscale": "none", "dry_run": True})
        assert r_conv_cpu.status_code == 202
        assert r_conv_cpu.json()["requires_gpu"] is False
        assert _wait_for_job(client, r_conv_cpu.json()["job_id"])["status"] == "succeeded"

        r_conv_gpu = client.post("/api/v1/pipeline/convert", json={"upscale": "cugan_4x_d3"})
        assert r_conv_gpu.status_code == 202
        assert r_conv_gpu.json()["requires_gpu"] is True
        done_gpu = _wait_for_job(client, r_conv_gpu.json()["job_id"])
        assert done_gpu["status"] == "succeeded"
        assert done_gpu["result"]["upscale_model"] == "cugan_4x_d3"

        # 3. Stage 3a: Tag & restore-haruya-gt
        r_tag = client.post("/api/v1/pipeline/tag", json={"action": "tag", "provider": "local"})
        assert r_tag.status_code == 202
        assert r_tag.json()["requires_gpu"] is True
        done_tag = _wait_for_job(client, r_tag.json()["job_id"])
        assert done_tag["status"] == "succeeded"
        assert done_tag["result"]["tagged"] == 1

        r_gt = client.post("/api/v1/pipeline/tag", json={"action": "restore-haruya-gt"})
        assert r_gt.status_code == 202
        assert r_gt.json()["requires_gpu"] is False
        done_gt = _wait_for_job(client, r_gt.json()["job_id"])
        assert done_gt["status"] == "succeeded"
        assert done_gt["result"]["updated"] == 1

        # 4. Stage 3b: Pack plan
        r_pack = client.post(
            "/api/v1/pipeline/pack/plan",
            json={"auto_tag": True, "provider": "local", "dry_run": True},
        )
        assert r_pack.status_code == 202
        assert r_pack.json()["requires_gpu"] is True
        done_pack = _wait_for_job(client, r_pack.json()["job_id"])
        assert done_pack["status"] == "succeeded"
        assert done_pack["result"]["pack_count"] == 2

        # 5. Stage 4: Draft build
        r_draft = client.post("/api/v1/pipeline/draft/build", json={"mode": "per-pack", "dry_run": True})
        assert r_draft.status_code == 202
        assert r_draft.json()["requires_gpu"] is False
        done_draft = _wait_for_job(client, r_draft.json()["job_id"])
        assert done_draft["status"] == "succeeded"
        assert done_draft["result"]["drafts_built"] == 1

        # List jobs filtering
        r_list = client.get("/api/v1/jobs?stage=collect&status=succeeded")
        assert r_list.status_code == 200
        assert r_list.json()["total"] == 4
        assert client.get("/api/v1/jobs/does_not_exist").status_code == 404


def test_gpu_mutex_serializes_concurrent_gpu_jobs(tmp_path: Path) -> None:
    """Two requires_gpu=True jobs MUST execute strictly sequentially with zero overlap."""
    db_path = tmp_path / "catalog.sqlite"
    init_backend_db(db_path)

    lock = threading.Lock()
    active_gpu = 0
    max_concurrent_gpu = 0
    intervals: dict[str, tuple[float, float]] = {}
    gpu1_started = threading.Event()
    cpu_ran_during_gpu1 = threading.Event()

    def gpu_handler(params: dict[str, Any], progress_cb, cancel_event: threading.Event) -> dict[str, Any]:
        nonlocal active_gpu, max_concurrent_gpu
        tag = params["tag"]
        with lock:
            active_gpu += 1
            max_concurrent_gpu = max(max_concurrent_gpu, active_gpu)
        start = time.monotonic()
        if tag == "gpu1":
            gpu1_started.set()
        progress_cb(1, 2, f"{tag} running")
        time.sleep(0.18)
        end = time.monotonic()
        with lock:
            intervals[tag] = (start, end)
            active_gpu -= 1
        progress_cb(2, 2, f"{tag} finished")
        return {"tag": tag}

    def cpu_handler(params: dict[str, Any], progress_cb, cancel_event: threading.Event) -> dict[str, Any]:
        if gpu1_started.is_set():
            cpu_ran_during_gpu1.set()
        return {"ok": True}

    mgr = JobManager(db_path, max_cpu_workers=2)
    try:
        mgr.register_handler("convert", "gpu_work", gpu_handler)
        mgr.register_handler("collect", "cpu_work", cpu_handler)

        j1 = mgr.submit_job("convert", "gpu_work", {"tag": "gpu1"}, requires_gpu=True)
        j2 = mgr.submit_job("convert", "gpu_work", {"tag": "gpu2"}, requires_gpu=True)

        assert gpu1_started.wait(timeout=3.0)
        assert mgr.gpu_busy is True

        # A CPU job runs concurrently without blocking behind GPU lock
        j_cpu = mgr.submit_job("collect", "cpu_work", {}, requires_gpu=False)
        assert cpu_ran_during_gpu1.wait(timeout=2.0)

        deadline = time.monotonic() + 10.0
        while time.monotonic() < deadline:
            s1 = mgr.get_job(j1.job_id)
            s2 = mgr.get_job(j2.job_id)
            sc = mgr.get_job(j_cpu.job_id)
            if (
                s1 and s2 and sc
                and s1.status == "succeeded"
                and s2.status == "succeeded"
                and sc.status == "succeeded"
            ):
                break
            time.sleep(0.02)
        else:
            pytest.fail("GPU/CPU test jobs timed out")

        assert max_concurrent_gpu == 1
        start1, end1 = intervals["gpu1"]
        start2, end2 = intervals["gpu2"]
        assert end1 <= start2 + 1e-6, f"GPU jobs overlapped: gpu1=({start1}, {end1}), gpu2=({start2}, {end2})"
        assert mgr.gpu_busy is False
    finally:
        mgr.shutdown(wait=True)


def test_job_cancellation_and_crash_recovery(tmp_path: Path) -> None:
    """Verify cooperative running-job cancel, queued-job cancel, and recover_interrupted_jobs()."""
    settings = _make_settings(tmp_path)
    init_backend_db(settings.catalog_db)

    # Seed leftover interrupted jobs BEFORE starting app (simulating crash)
    with write_tx(settings.catalog_db) as conn:
        create_job_row(conn, job_id="crashed_queued", stage="convert", action="convert", requires_gpu=True)
        create_job_row(conn, job_id="crashed_running", stage="tag", action="tag", requires_gpu=True)
        update_job_row(conn, "crashed_running", status="running", set_started=True)
        create_job_row(conn, job_id="healthy_done", stage="draft", action="build", requires_gpu=False)
        update_job_row(conn, "healthy_done", status="succeeded", set_finished=True)

    app = create_app(settings)
    started_ev = threading.Event()

    def cancellable_gpu(params: dict[str, Any], progress_cb, cancel_event: threading.Event) -> dict[str, Any]:
        started_ev.set()
        for i in range(100):
            if cancel_event.is_set():
                raise JobCancelledError("Stopped cleanly on cancel_event")
            progress_cb(i, 100, "working")
            time.sleep(0.02)
        return {"ok": True}

    app.state.job_manager.register_handler("convert", "convert", cancellable_gpu)

    with TestClient(app, base_url="http://127.0.0.1", client=("127.0.0.1", 50000)) as client:
        # 1. Lifespan startup must have called recover_interrupted_jobs()
        q_job = client.get("/api/v1/jobs/crashed_queued").json()
        r_job = client.get("/api/v1/jobs/crashed_running").json()
        ok_job = client.get("/api/v1/jobs/healthy_done").json()
        assert q_job["status"] == "failed"
        assert "interrupted by server restart" in q_job["error_msg"]
        assert r_job["status"] == "failed"
        assert "interrupted by server restart" in r_job["error_msg"]
        assert ok_job["status"] == "succeeded"

        # 2. Submit two GPU jobs: first runs, second is queued behind GPU executor
        r1 = client.post("/api/v1/pipeline/convert", json={"upscale": "cugan_4x_d3"})
        r2 = client.post("/api/v1/pipeline/convert", json={"upscale": "cugan_4x_d3"})
        assert r1.status_code == 202 and r2.status_code == 202
        jid1 = r1.json()["job_id"]
        jid2 = r2.json()["job_id"]
        assert started_ev.wait(timeout=3.0)

        # Cancel queued job #2 first (immediate cancellation)
        c2 = client.post(f"/api/v1/jobs/{jid2}/cancel")
        assert c2.status_code == 200
        assert c2.json()["cancelled"] is True

        # Cancel running job #1 (cooperative cancellation)
        c1 = client.post(f"/api/v1/jobs/{jid1}/cancel")
        assert c1.status_code == 200
        assert c1.json()["cancelled"] is True

        final1 = _wait_for_job(client, jid1)
        final2 = _wait_for_job(client, jid2)
        assert final1["status"] == "cancelled"
        assert final2["status"] == "cancelled"

        # Cancelling an already-terminal job returns cancelled=False
        c_again = client.post(f"/api/v1/jobs/{jid1}/cancel")
        assert c_again.status_code == 200
        assert c_again.json()["cancelled"] is False


def test_sse_events_streaming_and_last_event_id_replay(tmp_path: Path) -> None:
    """Verify SSE event streaming format and Last-Event-ID replay (header + query param)."""
    settings = _make_settings(tmp_path)
    init_backend_db(settings.catalog_db)
    app = create_app(settings)

    def multi_step_handler(params: dict[str, Any], progress_cb, cancel_event: threading.Event) -> dict[str, Any]:
        progress_cb(1, 3, "step 1")
        progress_cb(2, 3, "step 2")
        progress_cb(3, 3, "step 3")
        return {"steps": 3}

    app.state.job_manager.register_handler("draft", "build", multi_step_handler)

    with TestClient(app, base_url="http://127.0.0.1", client=("127.0.0.1", 50000)) as client:
        r = client.post("/api/v1/pipeline/draft/build", json={})
        assert r.status_code == 202
        job_id = r.json()["job_id"]
        done = _wait_for_job(client, job_id)
        assert done["status"] == "succeeded"

        # Full SSE stream from beginning
        r_sse = client.get(f"/api/v1/jobs/{job_id}/events")
        assert r_sse.status_code == 200
        assert r_sse.headers["content-type"].startswith("text/event-stream")
        frames = _parse_sse_frames(r_sse.text)
        event_types = [f["event"] for f in frames]
        assert "status" in event_types
        assert event_types.count("progress") == 3
        assert "result" in event_types
        assert frames[-1]["event"] == "status"
        assert frames[-1]["data"]["status"] == "succeeded"

        ids = [f["id"] for f in frames]
        assert ids == sorted(ids) and len(set(ids)) == len(ids)

        # Replay via Last-Event-ID header
        cutoff = ids[2]
        r_replay_hdr = client.get(
            f"/api/v1/jobs/{job_id}/events",
            headers={"Last-Event-ID": str(cutoff)},
        )
        assert r_replay_hdr.status_code == 200
        replayed_hdr = _parse_sse_frames(r_replay_hdr.text)
        assert [f["id"] for f in replayed_hdr] == [i for i in ids if i > cutoff]

        # Replay via last_event_id query param
        r_replay_q = client.get(f"/api/v1/jobs/{job_id}/events?last_event_id={cutoff}")
        assert r_replay_q.status_code == 200
        replayed_q = _parse_sse_frames(r_replay_q.text)
        assert [f["id"] for f in replayed_q] == [i for i in ids if i > cutoff]

        # Unknown job returns 404
        assert client.get("/api/v1/jobs/nonexistent/events").status_code == 404
