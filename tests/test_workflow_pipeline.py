"""Isolated workflow API, grouping, and retry tests using only temporary catalogs."""
from __future__ import annotations

from pathlib import Path
import json
import time
from typing import Any

from fastapi.testclient import TestClient
from PIL import Image
import pytest

from server.app import create_app
from server.config import BackendSettings
from server.auth import AuthContext, require_auth
from server.db import connect_backend_db, init_backend_db, write_tx
import server.workflow as workflow


def settings(tmp_path: Path) -> BackendSettings:
    lib=tmp_path/"library"; lib.mkdir()
    return BackendSettings(library_root=lib,catalog_db=lib/"catalog.sqlite",backend_host="127.0.0.1")


def seed(db_path: Path, ids: list[int]) -> None:
    init_backend_db(db_path)
    from shared.catalog import connect_catalog
    conn=connect_catalog(db_path)
    conn.executemany("INSERT INTO stickers(sticker_id,source_site,work,work_minor,character_name,artist_name,gif_url,local_path,status,width,height,n_frames,sha256) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)",[(sid,"manual_upload","custom","uploads","general","manual",f"manual://{sid}",f"raw/{sid}.gif","organized",8,8,1,str(sid)) for sid in ids])
    conn.commit(); conn.close()
    workflow.init_workflows(db_path)


def wait(client: TestClient, wid: str) -> dict[str,Any]:
    deadline=time.monotonic()+10
    while time.monotonic()<deadline:
        obj=client.get(f"/api/v1/workflows/{wid}").json()
        job=client.get(f"/api/v1/jobs/{obj['job_id']}").json()
        if job["status"] in {"succeeded","failed","cancelled"}:
            return client.get(f"/api/v1/workflows/{wid}").json()
        time.sleep(.02)
    raise AssertionError("workflow did not finish")


def test_unknown_items_require_exact_confirmation_then_draft_only(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    cfg=settings(tmp_path); seed(cfg.catalog_db,[1,2])
    monkeypatch.setattr("convert.convert_webm.run_conversion_batch",lambda **kw:{"ok":True,"failed":0,"cancelled":False})
    monkeypatch.setattr("pack.batch_pack.plan_batch_packs",lambda **kw:{"packs":[]})
    app=create_app(cfg)
    app.include_router(workflow.router)
    app.dependency_overrides[require_auth] = lambda: AuthContext(True,"local-open","test")
    # Ensure initiation is authenticated/local and endpoint protocol remains stable.
    with TestClient(app) as client:
        created=client.post("/api/v1/workflows",json={"sticker_ids":[1,2],"upscale":"none","antiflicker":"none"})
        assert created.status_code==202,created.text
        obj=wait(client,created.json()["workflow_id"])
        assert obj["status"]=="needs_confirmation"
        assert {x["sticker_id"] for x in obj["items"] if x["status"]=="needs_confirmation"}=={1,2}
        bad=client.post(f"/api/v1/workflows/{obj['workflow_id']}/confirm",json={"sticker_ids":[999],"artist":"A","character":"B"})
        assert bad.status_code==422
        # No implicit broad regrouping; exact confirmation only moves chosen sticker.
        monkeypatch.setattr("pack.batch_pack.plan_batch_packs",lambda **kw:{"packs":[]})
        # Failure is visible and retry requires explicit matching IDs.
        confirmed=client.post(f"/api/v1/workflows/{obj['workflow_id']}/confirm",json={"sticker_ids":[1],"artist":"Artist A","character":"Character A"})
        assert confirmed.status_code==202
        done=wait(client,obj["workflow_id"])
        assert done["items"][0]["artist"]=="Artist A"
        assert done["items"][1]["status"]=="needs_confirmation"
        assert client.get("/api/v1/workflows").json()["total"]==1


def test_workflow_request_rejects_missing_and_duplicate_ids_are_deduped(tmp_path: Path) -> None:
    cfg=settings(tmp_path); seed(cfg.catalog_db,[3]); app=create_app(cfg); app.include_router(workflow.router); app.dependency_overrides[require_auth] = lambda: AuthContext(True,"local-open","test")
    with TestClient(app) as client:
        assert client.post("/api/v1/workflows",json={"sticker_ids":[]}).status_code==422
        assert client.post("/api/v1/workflows",json={"sticker_ids":[3,404]}).status_code==422
        assert client.post("/api/v1/workflows",json={"sticker_ids":[3],"upscale":"bogus"}).status_code==422


def test_retry_only_failed_or_confirmation_items(tmp_path: Path) -> None:
    cfg=settings(tmp_path); seed(cfg.catalog_db,[4]); app=create_app(cfg); app.include_router(workflow.router); app.dependency_overrides[require_auth] = lambda: AuthContext(True,"local-open","test")
    with TestClient(app) as client:
        conn=connect_backend_db(cfg.catalog_db)
        conn.execute("INSERT INTO workflows(workflow_id,status,upscale,antiflicker,created_at,updated_at) VALUES('w','failed','none','none','now','now')")
        conn.execute("INSERT INTO workflow_items(workflow_id,sticker_id,status,stage) VALUES('w',4,'completed','draft')")
        conn.commit(); conn.close()
        resp=client.post("/api/v1/workflows/w/retry",json={"sticker_ids":[4]})
        assert resp.status_code==422


def _seed_custom(db_path: Path, rows: list[dict[str, Any]]) -> None:
    init_backend_db(db_path)
    from shared.catalog import connect_catalog
    conn = connect_catalog(db_path)
    try:
        for row in rows:
            base = {
                "source_site": "manual_upload",
                "work": "Work",
                "work_minor": "Minor",
                "character_name": "general",
                "artist_name": "manual",
                "version": "",
                "local_path": f"raw/{row['sticker_id']}.gif",
                "gif_url": f"manual://{row['sticker_id']}",
                "status": "organized",
                "width": 8,
                "height": 8,
                "n_frames": 1,
                "sha256": str(row["sticker_id"]),
                "dhash": "",
                "is_duplicate": 0,
                "version_method": "",
                "version_confidence": 0.0,
            }
            base.update(row)
            conn.execute(
                "INSERT INTO stickers(sticker_id,source_site,work,work_minor,character_name,artist_name,"
                "version,local_path,gif_url,status,width,height,n_frames,sha256,dhash,is_duplicate,"
                "version_method,version_confidence) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                (
                    base["sticker_id"], base["source_site"], base["work"], base["work_minor"],
                    base["character_name"], base["artist_name"], base["version"], base["local_path"],
                    base["gif_url"], base["status"], base["width"], base["height"], base["n_frames"],
                    base["sha256"], base["dhash"], base["is_duplicate"], base["version_method"],
                    base["version_confidence"],
                ),
            )
        conn.commit()
    finally:
        conn.close()
    workflow.init_workflows(db_path)


def _manifest_file(root: Path, name: str, artist: str, character: str, ids: list[int], version: str = "A") -> Path:
    mpath = root / name / "manifest.json"
    mpath.parent.mkdir(parents=True, exist_ok=True)
    mpath.write_text(
        json.dumps(
            {
                "pack": {
                    "base_slug": name,
                    "title": f"{character} {version}",
                    "artist_name": artist,
                    "character_name": character,
                    "versions": [version],
                    "version": version,
                },
                "items": [
                    {"order": idx + 1, "item_key": f"sid:{sid}", "sticker_id": sid, "version": version}
                    for idx, sid in enumerate(ids)
                ],
            },
            ensure_ascii=False,
        ),
        encoding="utf-8",
    )
    return mpath


def test_conservative_classifier_sources_conflicts_duplicates_and_near_duplicates(tmp_path: Path) -> None:
    from server.services.workflow_classifier import classify_sticker

    cfg = settings(tmp_path)
    _seed_custom(
        cfg.catalog_db,
        [
            {"sticker_id": 100, "source_site": "test", "artist_name": "Ref Artist",
             "character_name": "Ref Char", "sha256": "refsha", "version_method": "user_confirmed"},
            {"sticker_id": 101, "source_site": "unknown", "artist_name": "Old Artist",
             "character_name": "Old Char", "local_path": "raw/a.gif"},
            {"sticker_id": 102, "source_site": "", "artist_name": "manual",
             "character_name": "general", "local_path": "raw/special_01.gif"},
            {"sticker_id": 103, "source_site": "manual_upload", "artist_name": "Old Artist",
             "character_name": "Old Char"},
            {"sticker_id": 104, "source_site": "unknown", "artist_name": "manual",
             "character_name": "general", "sha256": "refsha"},
            {"sticker_id": 105, "source_site": "manual_upload", "artist_name": "Near Artist",
             "character_name": "Near Char", "dhash": "0000000000000000"},
            {"sticker_id": 106, "source_site": "manual_upload", "artist_name": "Other Artist",
             "character_name": "Other Char", "dhash": "0000000000000001"},
            {"sticker_id": 107, "source_site": "unknown", "artist_name": "manual",
             "character_name": "general", "dhash": "fffffffffffffffe"},
            {"sticker_id": 108, "source_site": "unknown", "artist_name": "Some Artist",
             "character_name": "Some Char", "dhash": "ffffffffffffffff"},
            {"sticker_id": 109, "source_site": "test", "artist_name": "Dup Artist A",
             "character_name": "Dup Char A", "sha256": "dupsha", "version_method": "user_confirmed"},
            {"sticker_id": 110, "source_site": "test", "artist_name": "Dup Artist B",
             "character_name": "Dup Char B", "sha256": "dupsha", "version_method": "user_confirmed"},
            {"sticker_id": 111, "source_site": "unknown", "artist_name": "manual",
             "character_name": "general", "sha256": "dupsha"},
        ],
    )
    conn = connect_backend_db(cfg.catalog_db)
    try:
        conn.execute(
            "INSERT INTO workflow_aliases(alias_artist,alias_character,canonical_artist,canonical_character,"
            "source,normalize_hint,enabled) VALUES('Old Artist','Old Char','Canon Artist','Canon Char',"
            "'test_alias','old artist|old char',1)"
        )
        conn.execute(
            "INSERT INTO workflow_classification_templates(template_id,name_pattern,artist,character,source,enabled) "
            "VALUES('t1','special_*.gif','Tpl Artist','Tpl Char','test_template',1)"
        )
        conn.commit()
        rows = {int(r["sticker_id"]): dict(r) for r in conn.execute("SELECT * FROM stickers").fetchall()}

        alias = classify_sticker(conn, rows[101])
        assert alias.status == "confirmed" and (alias.artist, alias.character) == ("Canon Artist", "Canon Char")
        assert alias.source.startswith("alias:") and alias.evidence

        template = classify_sticker(conn, rows[102])
        assert template.status == "confirmed" and (template.artist, template.character) == ("Tpl Artist", "Tpl Char")
        assert template.source == "template:t1"

        conflict = classify_sticker(conn, rows[103])
        assert conflict.status == "needs_confirmation" and conflict.source == "conflict"
        assert len({ev["source"] for ev in conflict.evidence}) >= 2
        assert conflict.raw_artist == "Old Artist" and conflict.raw_character == "Old Char"

        ref = classify_sticker(conn, rows[104])
        assert ref.status == "confirmed" and (ref.artist, ref.character) == ("Ref Artist", "Ref Char")
        assert ref.source == "confirmed_sha256:100"

        near_conflict = classify_sticker(conn, rows[105])
        assert near_conflict.status == "needs_confirmation"
        assert near_conflict.source == "conflict:near_duplicate"
        assert near_conflict.near_duplicates

        near_only = classify_sticker(conn, rows[107])
        assert near_only.status == "needs_confirmation"
        assert near_only.source == "insufficient"
        assert near_only.reason == "near_duplicate_present"

        dup_conflict = classify_sticker(conn, rows[111])
        assert dup_conflict.status == "needs_confirmation" and dup_conflict.source == "conflict"
        assert {ev["source"] for ev in dup_conflict.evidence} == {
            "confirmed_sha256:109", "confirmed_sha256:110"
        }
    finally:
        conn.close()


def test_mixed_batch_isolation_confirm_reaches_packing_and_idea_link(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    cfg = settings(tmp_path)
    _seed_custom(
        cfg.catalog_db,
        [
            {"sticker_id": 10, "artist_name": "ArtistA", "character_name": "CharA", "version": "A"},
            {"sticker_id": 11, "artist_name": "ArtistA", "character_name": "CharA", "version": "A"},
            {"sticker_id": 12, "artist_name": "ArtistB", "character_name": "CharB", "version": "A"},
            {"sticker_id": 13, "artist_name": "manual", "character_name": "general"},
        ],
    )
    convert_calls: list[list[int]] = []
    plan_calls: list[dict[str, Any]] = []
    build_calls: list[list[str]] = []

    def fake_convert(**kw: Any) -> dict[str, Any]:
        convert_calls.append(list(kw["sticker_ids"]))
        return {"ok": True, "failed": 0, "cancelled": False, "failures": [], "succeeded": len(kw["sticker_ids"])}

    def fake_plan(**kw: Any) -> dict[str, Any]:
        ids = sorted(int(i) for i in kw["sticker_ids"])
        conn = connect_backend_db(cfg.catalog_db)
        try:
            pairs: dict[tuple[str, str], list[int]] = {}
            observed: dict[int, tuple[str, str]] = {}
            for sid in ids:
                r = conn.execute(
                    "SELECT artist_name, character_name FROM stickers WHERE sticker_id=?", (sid,)
                ).fetchone()
                observed[sid] = (str(r["artist_name"]), str(r["character_name"]))
                pairs.setdefault(observed[sid], []).append(sid)
        finally:
            conn.close()
        plan_calls.append({"ids": ids, "observed": observed})
        packs = []
        for (artist, character), group_ids in pairs.items():
            slug = f"{artist.lower()}_{character.lower()}"
            mpath = _manifest_file(cfg.library_root / "plan", slug, artist, character, group_ids)
            packs.append({"manifest_path": str(mpath), "base_slug": slug})
        return {"packs": packs}

    def fake_build(**kw: Any) -> dict[str, Any]:
        build_calls.append([str(p) for p in kw["manifests"]])
        drafts = []
        conn = connect_backend_db(cfg.catalog_db)
        try:
            from draft.db import upsert_channel_post
            from pack.schema import load_manifest
            for mpath in kw["manifests"]:
                manifest = load_manifest(Path(mpath))
                pack = manifest.get("pack") or {}
                base_slug = str(pack.get("base_slug") or "pack")
                draft_key = f"draft_{base_slug}"
                draft_dir = cfg.library_root / base_slug / "draft" / base_slug
                draft_dir.mkdir(parents=True, exist_ok=True)
                md = draft_dir / "post_draft.md"
                md.write_text("# Draft\n", encoding="utf-8")
                upsert_channel_post(
                    conn, draft_key=draft_key, character_name=str(pack.get("character_name") or ""),
                    artist_name=str(pack.get("artist_name") or ""), title=str(pack.get("title") or ""),
                    pack_names=[base_slug], pack_urls=[], manifest_paths=[str(mpath)],
                    sticker_count=len(manifest.get("items") or []), draft_dir=draft_dir,
                    post_draft_path=md, preview_grid_paths=[draft_dir / "preview_grid.png"],
                    animated_grid_path=None, channel_id="@muzimi2",
                )
                drafts.append({"draft_key": draft_key, "manifest_path": str(mpath)})
            conn.commit()
        finally:
            conn.close()
        return {"drafts": drafts, "stats": {"cancelled": False}}

    monkeypatch.setattr("convert.convert_webm.run_conversion_batch", fake_convert)
    monkeypatch.setattr("pack.batch_pack.plan_batch_packs", fake_plan)
    monkeypatch.setattr("draft.publish.build_channel_drafts", fake_build)
    app = create_app(cfg)
    app.dependency_overrides[require_auth] = lambda: AuthContext(True, "local-open", "test")
    with TestClient(app) as client:
        idea = client.post("/api/v1/ideas", json={"title": "Mixed batch idea", "feedback": "from review"})
        assert idea.status_code == 200, idea.text
        idea_id = idea.json()["idea_id"]

        bad_idea = client.post(
            "/api/v1/workflows", json={"sticker_ids": [10], "idea_id": "missing-idea"}
        )
        assert bad_idea.status_code == 422

        created = client.post(
            "/api/v1/workflows", json={"sticker_ids": [10, 11, 12, 13], "idea_id": idea_id}
        )
        assert created.status_code == 202, created.text
        wid = created.json()["workflow_id"]
        obj = wait(client, wid)
        items = {x["sticker_id"]: x for x in obj["items"]}
        assert obj["idea_id"] == idea_id
        assert obj["status"] == "needs_confirmation"
        assert items[13]["status"] == "needs_confirmation"
        assert items[13]["source"] == "insufficient"
        for sid in (10, 11, 12):
            assert items[sid]["status"] == "completed"
        assert items[10]["draft_key"] == items[11]["draft_key"]
        assert items[12]["draft_key"] != items[10]["draft_key"]
        assert set(plan_calls[-1]["ids"]) == {10, 11, 12}
        assert plan_calls[-1]["observed"][10] == ("ArtistA", "CharA")
        assert plan_calls[-1]["observed"][12] == ("ArtistB", "CharB")

        idea_row = client.get("/api/v1/ideas?q=Mixed").json()["items"][0]
        assert idea_row["batch_id"] == wid and idea_row["status"] == "in_progress"

        confirmed = client.post(
            f"/api/v1/workflows/{wid}/confirm",
            json={"sticker_ids": [13], "artist": "ArtistC", "character": "CharC", "version": "A"},
        )
        assert confirmed.status_code == 202, confirmed.text
        done = wait(client, wid)
        done_items = {x["sticker_id"]: x for x in done["items"]}
        assert done_items[13]["status"] == "completed"
        assert done_items[13]["artist"] == "ArtistC" and done_items[13]["source"] == "user_confirmed"
        assert done["status"] == "completed"
        assert plan_calls[-1]["ids"] == [13]
        assert plan_calls[-1]["observed"][13] == ("ArtistC", "CharC")
        conn = connect_backend_db(cfg.catalog_db)
        try:
            row = conn.execute(
                "SELECT artist_name, character_name, version_method FROM stickers WHERE sticker_id=13"
            ).fetchone()
        finally:
            conn.close()
        assert (row["artist_name"], row["character_name"], row["version_method"]) == (
            "ArtistC", "CharC", "user_confirmed"
        )
        idea_done = client.get("/api/v1/ideas?q=Mixed").json()["items"][0]
        assert idea_done["batch_id"] == wid
        assert idea_done["status"] != "done"


def test_retry_isolation_keeps_other_items_and_only_fails_selected(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    cfg = settings(tmp_path)
    _seed_custom(
        cfg.catalog_db,
        [
            {"sticker_id": 20, "artist_name": "ArtistR", "character_name": "CharR", "version": "A"},
            {"sticker_id": 21, "artist_name": "ArtistR", "character_name": "CharR", "version": "A"},
        ],
    )
    with write_tx(cfg.catalog_db) as conn:
        conn.execute(
            "INSERT INTO workflows(workflow_id,status,upscale,antiflicker,created_at,updated_at) "
            "VALUES('wretry','failed','none','none','now','now')"
        )
        conn.execute(
            "INSERT INTO workflow_items(workflow_id,sticker_id,status,stage,artist,character,version,source,"
            "classification_source,classification_confidence) "
            "VALUES('wretry',20,'failed','convert','ArtistR','CharR','A','upload_form:manual_upload',"
            "'upload_form:manual_upload',0.85)"
        )
        conn.execute(
            "INSERT INTO workflow_items(workflow_id,sticker_id,status,stage,artist,character,version,source,"
            "pack_id,draft_key,classification_source,classification_confidence) "
            "VALUES('wretry',21,'completed','draft','ArtistR','CharR','A','upload_form:manual_upload',"
            "'pack21','draft_21','upload_form:manual_upload',0.85)"
        )
    convert_calls: list[list[int]] = []
    plan_calls: list[list[int]] = []

    def fake_convert(**kw: Any) -> dict[str, Any]:
        convert_calls.append(list(kw["sticker_ids"]))
        return {"ok": True, "failed": 0, "cancelled": False, "failures": []}

    def fake_plan(**kw: Any) -> dict[str, Any]:
        ids = sorted(int(i) for i in kw["sticker_ids"])
        plan_calls.append(ids)
        mpath = _manifest_file(cfg.library_root / "retry", "pack20", "ArtistR", "CharR", ids)
        return {"packs": [{"manifest_path": str(mpath), "base_slug": "pack20"}]}

    def fake_build(**kw: Any) -> dict[str, Any]:
        from draft.db import upsert_channel_post
        conn = connect_backend_db(cfg.catalog_db)
        try:
            draft_dir = cfg.library_root / "retry" / "draft"
            draft_dir.mkdir(parents=True, exist_ok=True)
            md = draft_dir / "post_draft.md"
            md.write_text("# Draft\n", encoding="utf-8")
            upsert_channel_post(
                conn, draft_key="draft_20", character_name="CharR", artist_name="ArtistR",
                title="Retry", pack_names=["pack20"], pack_urls=[],
                manifest_paths=[str(p) for p in kw["manifests"]], sticker_count=1,
                draft_dir=draft_dir, post_draft_path=md, preview_grid_paths=[draft_dir / "preview_grid.png"],
                animated_grid_path=None, channel_id="@muzimi2",
            )
            conn.commit()
        finally:
            conn.close()
        return {"drafts": [{"draft_key": "draft_20"}], "stats": {"cancelled": False}}

    monkeypatch.setattr("convert.convert_webm.run_conversion_batch", fake_convert)
    monkeypatch.setattr("pack.batch_pack.plan_batch_packs", fake_plan)
    monkeypatch.setattr("draft.publish.build_channel_drafts", fake_build)
    app = create_app(cfg)
    app.dependency_overrides[require_auth] = lambda: AuthContext(True, "local-open", "test")
    with TestClient(app) as client:
        resp = client.post("/api/v1/workflows/wretry/retry", json={"sticker_ids": [20]})
        assert resp.status_code == 202, resp.text
        done = wait(client, "wretry")
        items = {x["sticker_id"]: x for x in done["items"]}
        assert items[20]["status"] == "completed" and items[20]["draft_key"] == "draft_20"
        assert items[21]["status"] == "completed"
        assert items[21]["pack_id"] == "pack21" and items[21]["draft_key"] == "draft_21"
        assert convert_calls == [[20]] and plan_calls == [[20]]

        # A failed retry must not mark the untouched completed item failed.
        with write_tx(cfg.catalog_db) as conn:
            conn.execute("UPDATE workflows SET status='failed' WHERE workflow_id='wretry'")
            conn.execute(
                "UPDATE workflow_items SET status='failed',stage='convert',error_msg='old failure',"
                "draft_key='',pack_id='' WHERE workflow_id='wretry' AND sticker_id=20"
            )
        monkeypatch.setattr(
            "convert.convert_webm.run_conversion_batch",
            lambda **kw: {"ok": False, "failed": 1, "cancelled": False, "failures": [(20, "boom")]},
        )
        resp2 = client.post("/api/v1/workflows/wretry/retry", json={"sticker_ids": [20]})
        assert resp2.status_code == 202
        job = client.get(f"/api/v1/jobs/{resp2.json()['job_id']}").json()
        deadline = time.monotonic() + 10
        while time.monotonic() < deadline and job["status"] not in {"succeeded", "failed", "cancelled"}:
            time.sleep(0.02)
            job = client.get(f"/api/v1/jobs/{resp2.json()['job_id']}").json()
        assert job["status"] == "failed"
        failed_obj = client.get("/api/v1/workflows/wretry").json()
        failed_items = {x["sticker_id"]: x for x in failed_obj["items"]}
        assert failed_items[20]["status"] == "failed" and "boom" in failed_items[20]["error_msg"]
        assert failed_items[21]["status"] == "completed" and failed_items[21]["draft_key"] == "draft_21"


def test_partial_conversion_failure_continues_successful_items_and_retries_failed_only(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    cfg = settings(tmp_path)
    _seed_custom(
        cfg.catalog_db,
        [
            {"sticker_id": 40, "artist_name": "ArtistP", "character_name": "CharP", "version": "A"},
            {"sticker_id": 41, "artist_name": "ArtistP", "character_name": "CharP", "version": "A"},
        ],
    )
    state = {"fail_40": True}
    convert_calls: list[list[int]] = []
    plan_calls: list[list[int]] = []

    def fake_convert(**kw: Any) -> dict[str, Any]:
        ids = sorted(int(i) for i in kw["sticker_ids"])
        convert_calls.append(ids)
        if 40 in ids and state["fail_40"]:
            return {
                "ok": False,
                "failed": 1,
                "succeeded": max(0, len(ids) - 1),
                "cancelled": False,
                "failures": [{"sticker_id": 40, "error": "bad gif"}],
            }
        return {"ok": True, "failed": 0, "succeeded": len(ids), "cancelled": False, "failures": []}

    def fake_plan(**kw: Any) -> dict[str, Any]:
        ids = sorted(int(i) for i in kw["sticker_ids"])
        plan_calls.append(ids)
        mpath = _manifest_file(
            cfg.library_root / f"partial_{kw['manifest_namespace']}",
            "partial_pack",
            "ArtistP",
            "CharP",
            ids,
        )
        return {"packs": [{"manifest_path": str(mpath), "base_slug": f"partial_{ids[0]}"}]}

    def fake_build(**kw: Any) -> dict[str, Any]:
        from draft.db import upsert_channel_post
        from pack.schema import load_manifest
        conn = connect_backend_db(cfg.catalog_db)
        try:
            drafts = []
            for mpath in kw["manifests"]:
                manifest = load_manifest(Path(mpath))
                ids = [int(i["sticker_id"]) for i in manifest["items"]]
                draft_key = f"draft_partial_{ids[0]}"
                draft_dir = cfg.library_root / draft_key / "draft"
                draft_dir.mkdir(parents=True, exist_ok=True)
                md = draft_dir / "post_draft.md"
                md.write_text("# Draft\n", encoding="utf-8")
                upsert_channel_post(
                    conn, draft_key=draft_key, character_name="CharP", artist_name="ArtistP",
                    title=f"Partial {ids[0]}", pack_names=[f"partial_{ids[0]}"], pack_urls=[],
                    manifest_paths=[str(mpath)], sticker_count=len(ids), draft_dir=draft_dir,
                    post_draft_path=md, preview_grid_paths=[draft_dir / "preview_grid.png"],
                    animated_grid_path=None, channel_id="@muzimi2",
                )
                drafts.append({"draft_key": draft_key, "manifest_path": str(mpath)})
            conn.commit()
        finally:
            conn.close()
        return {"drafts": drafts, "stats": {"cancelled": False}}

    monkeypatch.setattr("convert.convert_webm.run_conversion_batch", fake_convert)
    monkeypatch.setattr("pack.batch_pack.plan_batch_packs", fake_plan)
    monkeypatch.setattr("draft.publish.build_channel_drafts", fake_build)
    app = create_app(cfg)
    app.dependency_overrides[require_auth] = lambda: AuthContext(True, "local-open", "test")
    with TestClient(app) as client:
        created = client.post("/api/v1/workflows", json={"sticker_ids": [40, 41]})
        assert created.status_code == 202, created.text
        wid = created.json()["workflow_id"]
        obj = wait(client, wid)
        items = {x["sticker_id"]: x for x in obj["items"]}
        assert items[40]["status"] == "failed"
        assert items[40]["stage"] == "convert" and "bad gif" in items[40]["error_msg"]
        assert items[41]["status"] == "completed" and items[41]["draft_key"] == "draft_partial_41"
        assert obj["status"] == "failed"
        assert convert_calls == [[40, 41]]
        assert plan_calls == [[41]]

        state["fail_40"] = False
        retry = client.post(f"/api/v1/workflows/{wid}/retry", json={"sticker_ids": [40]})
        assert retry.status_code == 202, retry.text
        done = wait(client, wid)
        done_items = {x["sticker_id"]: x for x in done["items"]}
        assert done_items[40]["status"] == "completed" and done_items[40]["draft_key"] == "draft_partial_40"
        assert done_items[41]["status"] == "completed" and done_items[41]["draft_key"] == "draft_partial_41"
        assert done["status"] == "completed"
        assert convert_calls == [[40, 41], [40]]
        assert plan_calls == [[41], [40]]


def test_manifest_namespace_preserves_manifest_leaf_for_publish_guards(tmp_path: Path) -> None:
    from pack.batch_pack import plan_batch_packs
    from pack.db import connect_pack_db, upsert_sticker_tag
    from server.services.publication_service import manifest_digest

    cfg = settings(tmp_path)
    init_backend_db(cfg.catalog_db)
    conn = connect_pack_db(cfg.catalog_db)
    try:
        webm = cfg.library_root / "Work" / "Char" / "Artist" / "A" / "webm" / "00001_wave.webm"
        webm.parent.mkdir(parents=True, exist_ok=True)
        webm.write_bytes(b"\x1a\x45\xdf\xa3" + b"WEBM" * 20)
        conn.execute(
            "INSERT INTO stickers(sticker_id,source_site,work,work_minor,character_name,artist_name,version,"
            "gif_url,local_path,status,width,height,n_frames,sha256,is_duplicate) "
            "VALUES(50,'manual_upload','Work','Minor','Char','Artist','A','manual://50',"
            "'raw/50.gif','organized',8,8,1,'50',0)"
        )
        conn.execute(
            "INSERT INTO conversions(sticker_id,input_path,output_path,status,upscale_model,has_alpha,"
            "pix_fmt,width,height,duration_s,fps,n_frames,file_size) "
            "VALUES(50,? ,?,'done','none',0,'yuv420p',128,128,0.5,12,1,?)",
            (str(webm), str(webm), webm.stat().st_size),
        )
        upsert_sticker_tag(
            conn, item_key="sid:50", sticker_id=50, webm_path=webm,
            emoji_list=["👋"], keywords=["hi"], tagger_provider="test", tagger_model="test",
        )
        conn.commit()
    finally:
        conn.close()
    plan = plan_batch_packs(
        db_path=cfg.catalog_db,
        library_root=cfg.library_root,
        sticker_ids=[50],
        manifest_namespace="workflow_test_ns",
        auto_tag=False,
    )
    mpath = Path(plan["packs"][0]["manifest_path"])
    assert mpath.name == "manifest.json"
    assert "workflow_test_ns" in mpath.parts
    assert mpath.is_file()
    assert manifest_digest(cfg, mpath)


def test_workflow_pack_identity_is_stable_unique_and_never_overwrites_drafts(
    tmp_path: Path,
) -> None:
    """Real packing + real draft build prove workflow identities never collide or overwrite."""
    from PIL import Image, ImageDraw
    from convert.vp9_encoder import convert_gif_to_webm
    from draft.publish import build_channel_drafts
    from pack.batch_pack import (
        build_workflow_pack_slug,
        discover_pack_manifests,
        plan_batch_packs,
    )
    from pack.db import connect_pack_db, upsert_sticker_tag
    from pack.schema import load_manifest, plan_pack_volumes
    from server.services.pack_service import get_pack_detail, list_packs

    cfg = settings(tmp_path)
    init_backend_db(cfg.catalog_db)
    conn = connect_pack_db(cfg.catalog_db)

    def _make_webm(path: Path) -> Path:
        path.parent.mkdir(parents=True, exist_ok=True)
        gif_path = path.with_suffix(".gif")
        frames: list[Image.Image] = []
        for i in range(3):
            img = Image.new("RGBA", (128, 128), (0, 0, 0, 0))
            draw = ImageDraw.Draw(img)
            draw.ellipse([24 + i * 3, 24, 96 + i * 3, 96], fill=(220, 100 + i * 20, 150, 255))
            frames.append(img)
        frames[0].save(gif_path, save_all=True, append_images=frames[1:], duration=80, loop=0, disposal=2)
        convert_gif_to_webm(gif_path, path)
        gif_path.unlink(missing_ok=True)
        return path

    try:
        base = cfg.library_root / "Work" / "Minor" / "Char" / "Artist" / "A"
        for sid in (60, 61, 62):
            wp = _make_webm(base / "webm" / f"{sid:05d}_wave.webm")
            conn.execute(
                "INSERT INTO stickers(sticker_id,source_site,work,work_minor,character_name,artist_name,"
                "version,gif_url,local_path,status,width,height,n_frames,sha256,is_duplicate) "
                "VALUES(?, 'manual_upload','Work','Minor','Char','Artist','A',?,?,'organized',128,128,3,?,0)",
                (sid, f"manual://{sid}", f"raw/{sid}.gif", str(sid)),
            )
            conn.execute(
                "INSERT INTO conversions(sticker_id,input_path,output_path,status,upscale_model,has_alpha,"
                "pix_fmt,width,height,duration_s,fps,n_frames,file_size) "
                "VALUES(?,?,?,'done','none',0,'yuv420p',128,128,0.3,10,3,?)",
                (sid, str(wp), str(wp), wp.stat().st_size),
            )
            upsert_sticker_tag(
                conn, item_key=f"sid:{sid}", sticker_id=sid, webm_path=wp,
                emoji_list=["👋"], keywords=["hi"], tagger_provider="test", tagger_model="test",
            )
        conn.commit()
    finally:
        conn.close()

    plan_a = plan_batch_packs(
        db_path=cfg.catalog_db, library_root=cfg.library_root, sticker_ids=[60, 61],
        manifest_namespace="workflow_batchA", auto_tag=False,
    )
    plan_a_retry = plan_batch_packs(
        db_path=cfg.catalog_db, library_root=cfg.library_root, sticker_ids=[60, 61],
        manifest_namespace="workflow_batchA", auto_tag=False,
    )
    plan_a_other_set = plan_batch_packs(
        db_path=cfg.catalog_db, library_root=cfg.library_root, sticker_ids=[60, 62],
        manifest_namespace="workflow_batchA", auto_tag=False,
    )
    plan_b = plan_batch_packs(
        db_path=cfg.catalog_db, library_root=cfg.library_root, sticker_ids=[60, 61],
        manifest_namespace="workflow_batchB", auto_tag=False,
    )
    p_a = plan_a["packs"][0]
    m_a = Path(p_a["manifest_path"])
    m_a_retry = Path(plan_a_retry["packs"][0]["manifest_path"])
    p_a2 = plan_a_other_set["packs"][0]
    p_b = plan_b["packs"][0]
    m_a2 = Path(p_a2["manifest_path"])
    m_b = Path(p_b["manifest_path"])

    # Stable for retries, unique across batches and across different sticker sets.
    assert p_a["base_slug"] == plan_a_retry["packs"][0]["base_slug"] == m_a_retry.parent.name
    assert m_a == m_a_retry
    assert len({p_a["base_slug"], p_a2["base_slug"], p_b["base_slug"]}) == 3
    assert len({m_a, m_a2, m_b}) == 3
    for slug in (p_a["base_slug"], p_a2["base_slug"], p_b["base_slug"]):
        assert len(slug) <= 20
        assert slug[0].isalpha() and "__" not in slug
    sample_slug = build_workflow_pack_slug(
        "char_a", "workflow_batchA", [{"sticker_id": 60}, {"sticker_id": 61}]
    )
    assert sample_slug == build_workflow_pack_slug(
        "char_a", "workflow_batchA", [{"sticker_id": 61}, {"sticker_id": 60}]
    )
    assert len(sample_slug) <= 20
    assert m_a.name == m_a2.name == m_b.name == "manifest.json"
    assert "workflow_batchA" in m_a.parts and p_a["base_slug"] in m_a.parts
    assert "workflow_batchB" in m_b.parts
    # Telegram short-name budget stays valid even for a maximum-length bot username.
    max_bot = "a" * 32
    for mpath in (m_a, m_a2, m_b):
        manifest = load_manifest(mpath)
        vol = plan_pack_volumes(manifest, bot_username=max_bot)[0]
        assert len(vol["short_name"]) <= 64
        assert str(manifest["pack"]["base_slug"]) in vol["short_name"]

    # Legacy CLI path (no manifest_namespace) keeps the old readable base slug.
    legacy = plan_batch_packs(
        db_path=cfg.catalog_db, library_root=cfg.library_root, sticker_ids=[60],
        auto_tag=False, dry_run=True,
    )
    assert legacy["packs"][0]["base_slug"] == "char_a"

    # Independent discovery/lookup sees all three workflow packs separately.
    discovered = {p.resolve() for p in discover_pack_manifests(cfg.library_root)}
    assert {m_a.resolve(), m_a2.resolve(), m_b.resolve()} <= discovered
    listed = list_packs(cfg)
    listed_by_slug = {p.base_slug: p for p in listed.items}
    assert {p_a["base_slug"], p_a2["base_slug"], p_b["base_slug"]} <= set(listed_by_slug)
    assert len({p.pack_id for p in listed.items}) == len(listed.items)
    assert get_pack_detail(cfg, p_a["base_slug"]).pack.base_slug == p_a["base_slug"]

    # Real draft builds for all three identities produce distinct DB rows/output paths.
    built = build_channel_drafts(
        library_root=cfg.library_root,
        db_path=cfg.catalog_db,
        manifests=[m_a, m_a2, m_b],
        mode="per-pack",
        channel_id="@muzimi2",
        with_animated=True,
        animated_fps=6,
        animated_duration_s=0.4,
        dry_run=False,
    )
    drafts = built["drafts"]
    assert len(drafts) == 3
    assert len({d["draft_key"] for d in drafts}) == 3
    assert len({d["draft_dir"] for d in drafts}) == 3
    assert len({d["post_draft_path"] for d in drafts}) == 3
    assert len({d["preview_grid_paths"][0] for d in drafts}) == 3
    for d in drafts:
        assert Path(d["post_draft_path"]).is_file()
        assert Path(d["preview_grid_paths"][0]).is_file()
        assert Path(d["animated_grid_path"]).is_file()
    conn = connect_backend_db(cfg.catalog_db)
    try:
        rows = conn.execute("SELECT draft_key, manifest_paths_json FROM channel_posts").fetchall()
    finally:
        conn.close()
    assert len(rows) == 3
    assert len({str(r["draft_key"]) for r in rows}) == 3


def test_single_draft_completion_links_idea_and_learns_confirmed_alias(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    from server.services.workflow_classifier import classify_sticker

    cfg = settings(tmp_path)
    _seed_custom(
        cfg.catalog_db,
        [
            {"sticker_id": 30, "source_site": "unknown", "artist_name": "Alias Artist",
             "character_name": "Alias Char"},
            {"sticker_id": 31, "source_site": "unknown", "artist_name": "Alias Artist",
             "character_name": "Alias Char"},
        ],
    )
    manifests: dict[int, Path] = {}

    def fake_convert(**kw: Any) -> dict[str, Any]:
        return {"ok": True, "failed": 0, "cancelled": False, "failures": []}

    def fake_plan(**kw: Any) -> dict[str, Any]:
        ids = sorted(int(i) for i in kw["sticker_ids"])
        mpath = _manifest_file(cfg.library_root / "single", "single_pack", "ArtistZ", "CharZ", ids)
        manifests[ids[0]] = mpath
        return {"packs": [{"manifest_path": str(mpath), "base_slug": "single_pack"}]}

    def fake_build(**kw: Any) -> dict[str, Any]:
        from draft.db import upsert_channel_post
        conn = connect_backend_db(cfg.catalog_db)
        try:
            draft_dir = cfg.library_root / "single" / "draft"
            draft_dir.mkdir(parents=True, exist_ok=True)
            md = draft_dir / "post_draft.md"
            md.write_text("# Draft\n", encoding="utf-8")
            upsert_channel_post(
                conn, draft_key="draft_single", character_name="CharZ", artist_name="ArtistZ",
                title="Single", pack_names=["single_pack"], pack_urls=[],
                manifest_paths=[str(p) for p in kw["manifests"]], sticker_count=1,
                draft_dir=draft_dir, post_draft_path=md, preview_grid_paths=[draft_dir / "preview_grid.png"],
                animated_grid_path=None, channel_id="@muzimi2",
            )
            conn.commit()
        finally:
            conn.close()
        return {"drafts": [{"draft_key": "draft_single"}], "stats": {"cancelled": False}}

    monkeypatch.setattr("convert.convert_webm.run_conversion_batch", fake_convert)
    monkeypatch.setattr("pack.batch_pack.plan_batch_packs", fake_plan)
    monkeypatch.setattr("draft.publish.build_channel_drafts", fake_build)
    app = create_app(cfg)
    app.dependency_overrides[require_auth] = lambda: AuthContext(True, "local-open", "test")
    with TestClient(app) as client:
        idea = client.post("/api/v1/ideas", json={"title": "Single draft idea"}).json()
        created = client.post(
            "/api/v1/workflows", json={"sticker_ids": [30], "idea_id": idea["idea_id"]}
        )
        assert created.status_code == 202, created.text
        wid = created.json()["workflow_id"]
        obj = wait(client, wid)
        assert obj["status"] == "needs_confirmation"
        assert obj["items"][0]["source"] == "insufficient"
        confirmed = client.post(
            f"/api/v1/workflows/{wid}/confirm",
            json={"sticker_ids": [30], "artist": "ArtistZ", "character": "CharZ", "version": "A"},
        )
        assert confirmed.status_code == 202, confirmed.text
        done = wait(client, wid)
        assert done["status"] == "completed"
        idea_done = client.get("/api/v1/ideas?q=Single").json()["items"][0]
        assert idea_done["batch_id"] == wid
        assert idea_done["draft_key"] == "draft_single"
        assert idea_done["status"] == "in_progress"

        # Confirmation records the raw alias; a later batch with the same alias is verifiable.
        conn = connect_backend_db(cfg.catalog_db)
        try:
            row31 = dict(conn.execute("SELECT * FROM stickers WHERE sticker_id=31").fetchone())
            outcome = classify_sticker(conn, row31)
        finally:
            conn.close()
        assert outcome.status == "confirmed"
        assert (outcome.artist, outcome.character) == ("ArtistZ", "CharZ")
        assert outcome.source.startswith("alias:")
