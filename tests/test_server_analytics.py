"""Isolated tests for Extension B analytics import, query, migration, and read-only suggestions."""

from __future__ import annotations

import json
from pathlib import Path
import sqlite3
from typing import Any

from fastapi.testclient import TestClient
import pytest

from server.app import create_app
from server.config import BackendSettings
from server.db import connect_backend_db, init_backend_db, write_tx
from server.services import analytics_service

AUTH_TOKEN = "fake-analytics-test-token"
AUTH_HEADERS = {"Authorization": f"Bearer {AUTH_TOKEN}"}


def _make_settings(
    tmp_path: Path,
    *,
    llm_copy_provider: str = "",
    llm_copy_model: str = "",
    llm_copy_base_url: str = "",
    llm_copy_api_key: str = "",
) -> BackendSettings:
    lib_root = tmp_path / "library"
    lib_root.mkdir(parents=True, exist_ok=True)
    return BackendSettings(
        backend_host="127.0.0.1",
        backend_port=8000,
        api_auth_mode="bearer",
        api_bearer_token=AUTH_TOKEN,
        api_bearer_tokens="",
        library_root=lib_root,
        catalog_db=lib_root / "catalog.sqlite",
        tg_channel_id="@muzimi2",
        llm_copy_provider=llm_copy_provider,
        llm_copy_model=llm_copy_model,
        llm_copy_base_url=llm_copy_base_url,
        llm_copy_api_key=llm_copy_api_key,
        vlm_provider="",
        vlm_model="",
        vlm_base_url="",
        vlm_api_key="",
    )


def _snap(
    *,
    source: str = "manual_import",
    entity_type: str = "pack",
    entity_key: str = "pack_ab",
    semantics: str = "cumulative",
    captured_at_utc: str = "2026-01-01T00:00:00Z",
    window_start_utc: str | None = None,
    window_end_utc: str | None = None,
    metrics: dict[str, Any] | None = None,
) -> dict[str, Any]:
    body: dict[str, Any] = {
        "source": source,
        "entity_type": entity_type,
        "entity_key": entity_key,
        "semantics": semantics,
        "captured_at_utc": captured_at_utc,
        "metrics": metrics if metrics is not None else {"views": 10},
    }
    if window_start_utc is not None:
        body["window_start_utc"] = window_start_utc
    if window_end_utc is not None:
        body["window_end_utc"] = window_end_utc
    return body


def _import(client: TestClient, snapshots: list[dict[str, Any]]) -> Any:
    return client.post(
        "/api/v1/analytics/import",
        json={"snapshots": snapshots},
        headers=AUTH_HEADERS,
    )


def _analytics_count(settings: BackendSettings) -> int:
    conn = connect_backend_db(settings.catalog_db)
    try:
        return int(conn.execute("SELECT COUNT(*) AS c FROM analytics_snapshots").fetchone()["c"])
    finally:
        conn.close()


def _analytics_rows(settings: BackendSettings) -> list[dict[str, Any]]:
    conn = connect_backend_db(settings.catalog_db)
    try:
        return [dict(r) for r in conn.execute("SELECT * FROM analytics_snapshots ORDER BY snapshot_id").fetchall()]
    finally:
        conn.close()


def test_analytics_endpoints_require_bearer_auth(tmp_path: Path) -> None:
    settings = _make_settings(tmp_path)
    app = create_app(settings)
    with TestClient(app) as client:
        payload = {"snapshots": [_snap()]}
        assert client.post("/api/v1/analytics/import", json=payload).status_code == 401
        assert (
            client.post(
                "/api/v1/analytics/import",
                json=payload,
                headers={"Authorization": "Bearer wrong-token"},
            ).status_code
            == 401
        )
        assert client.get("/api/v1/analytics").status_code == 401
        assert client.post("/api/v1/analytics/suggest", json={}).status_code == 401
        assert (
            client.post(
                "/api/v1/analytics/suggest",
                json={},
                headers={"Authorization": "Bearer wrong-token"},
            ).status_code
            == 401
        )

        ok = client.get("/api/v1/analytics", headers=AUTH_HEADERS)
        assert ok.status_code == 200
        assert ok.json()["total"] == 0


def test_import_dedupe_history_missing_and_interval_semantics(tmp_path: Path) -> None:
    settings = _make_settings(tmp_path)
    app = create_app(settings)
    with TestClient(app) as client:
        batch = [
            _snap(
                entity_key="pack_ab",
                captured_at_utc="2026-01-01T00:00:00Z",
                metrics={"views": 10, "installs": None},
            ),
            _snap(
                entity_key="pack_ab",
                semantics="interval",
                captured_at_utc="2026-01-02T00:00:00Z",
                window_start_utc="2026-01-01T00:00:00Z",
                window_end_utc="2026-01-02T00:00:00Z",
                metrics={"sends": 3},
            ),
            _snap(
                entity_type="sticker",
                entity_key="sid:101",
                captured_at_utc="2026-01-01T00:00:00Z",
                metrics={"views": 0},
            ),
        ]
        r = _import(client, batch)
        assert r.status_code == 200, r.text
        data = r.json()
        assert data["ok"] is True
        assert data["imported_count"] == 3
        assert data["duplicate_count"] == 0
        assert [item["status"] for item in data["items"]] == ["imported"] * 3
        assert all(item["snapshot_id"] for item in data["items"])

        # Idempotent re-import of identical snapshots: all duplicates, no new rows.
        r2 = _import(client, batch)
        assert r2.status_code == 200, r2.text
        data2 = r2.json()
        assert data2["imported_count"] == 0
        assert data2["duplicate_count"] == 3
        assert [item["status"] for item in data2["items"]] == ["duplicate"] * 3
        assert [item["snapshot_id"] for item in data2["items"]] == [
            item["snapshot_id"] for item in data["items"]
        ]
        assert _analytics_count(settings) == 3

        # Newer cumulative snapshot becomes latest while old history is preserved.
        r3 = _import(
            client,
            [
                _snap(
                    entity_key="pack_ab",
                    captured_at_utc="2026-01-03T00:00:00+00:00",
                    metrics={"views": 15, "shares": 2},
                )
            ],
        )
        assert r3.status_code == 200, r3.text
        assert r3.json()["imported_count"] == 1

        q = client.get("/api/v1/analytics", headers=AUTH_HEADERS)
        assert q.status_code == 200, q.text
        body = q.json()
        assert body["total"] == 4

        items_by_key = {(i["entity_type"], i["entity_key"], i["semantics"], i["captured_at_utc"]): i for i in body["items"]}
        first = items_by_key[("pack", "pack_ab", "cumulative", "2026-01-01T00:00:00Z")]
        assert first["metrics"]["views"] == 10
        assert first["metrics"]["installs"] is None
        assert first["metrics"]["sends"] is None
        assert first["metrics"]["shares"] is None
        assert set(first["missing_metrics"]) == {"installs", "sends", "shares"}
        assert first["window_start_utc"] is None and first["window_end_utc"] is None

        interval = items_by_key[("pack", "pack_ab", "interval", "2026-01-02T00:00:00Z")]
        assert interval["window_start_utc"] == "2026-01-01T00:00:00Z"
        assert interval["window_end_utc"] == "2026-01-02T00:00:00Z"
        assert interval["metrics"]["sends"] == 3
        assert interval["metrics"]["views"] is None

        sticker = items_by_key[("sticker", "sid:101", "cumulative", "2026-01-01T00:00:00Z")]
        assert sticker["metrics"]["views"] == 0  # explicit zero preserved
        assert sticker["metrics"]["sends"] is None
        assert "sends" in sticker["missing_metrics"]

        pack_entity = next(
            e for e in body["entities"] if e["entity_type"] == "pack" and e["entity_key"] == "pack_ab"
        )
        assert pack_entity["snapshot_count"] == 3
        assert pack_entity["sources"] == ["manual_import"]
        assert pack_entity["latest_cumulative"]["captured_at_utc"] == "2026-01-03T00:00:00Z"
        assert pack_entity["latest_cumulative"]["metrics"]["views"] == 15
        assert pack_entity["latest_interval"]["metrics"]["sends"] == 3
        assert pack_entity["interval_totals"]["sends"] == 3
        # Partial interval data must not produce a misleading sum.
        assert pack_entity["interval_totals"]["views"] is None
        assert pack_entity["latest_metrics"]["shares"] == 2
        assert "installs" in pack_entity["missing_metrics"]

        # Filters: semantics and UTC range.
        only_interval = client.get(
            "/api/v1/analytics",
            params={"semantics": "interval", "entity_key": "pack_ab"},
            headers=AUTH_HEADERS,
        )
        assert only_interval.status_code == 200
        assert only_interval.json()["total"] == 1
        ranged = client.get(
            "/api/v1/analytics",
            params={"from_utc": "2026-01-02T00:00:00Z", "to_utc": "2026-01-03T00:00:00Z"},
            headers=AUTH_HEADERS,
        )
        assert ranged.status_code == 200
        assert ranged.json()["total"] == 2
        assert (
            client.get(
                "/api/v1/analytics",
                params={"from_utc": "2026-01-01T08:00:00+08:00"},
                headers=AUTH_HEADERS,
            ).status_code
            == 422
        )


def test_import_conflicting_duplicates_rejected_transactionally(tmp_path: Path) -> None:
    settings = _make_settings(tmp_path)
    app = create_app(settings)
    with TestClient(app) as client:
        base = _snap(metrics={"views": 10})
        assert _import(client, [base]).status_code == 200
        assert _analytics_count(settings) == 1

        # Existing identity with different values: whole batch rolled back.
        conflict = [
            _snap(entity_key="pack_new", metrics={"views": 99}),
            _snap(metrics={"views": 11}),
        ]
        r = client.post(
            "/api/v1/analytics/import",
            json={"snapshots": conflict},
            headers=AUTH_HEADERS,
        )
        assert r.status_code == 409
        assert "Conflicting duplicate" in r.json()["detail"]
        assert _analytics_count(settings) == 1

        # Conflict within a single batch also rejected with zero writes.
        in_batch_conflict = [
            _snap(entity_key="pack_other", metrics={"views": 1}),
            _snap(entity_key="pack_other", metrics={"views": 2}),
        ]
        r2 = client.post(
            "/api/v1/analytics/import",
            json={"snapshots": in_batch_conflict},
            headers=AUTH_HEADERS,
        )
        assert r2.status_code == 409
        assert _analytics_count(settings) == 1

        # Identical duplicates inside one batch are deduplicated deterministically.
        same_batch = [
            _snap(entity_key="pack_same", metrics={"views": 5}),
            _snap(entity_key="pack_same", metrics={"views": 5}),
        ]
        r3 = client.post(
            "/api/v1/analytics/import",
            json={"snapshots": same_batch},
            headers=AUTH_HEADERS,
        )
        assert r3.status_code == 200, r3.text
        assert r3.json()["imported_count"] == 1
        assert r3.json()["duplicate_count"] == 1
        assert _analytics_count(settings) == 2


def test_import_strict_validation_sources_metrics_times_and_no_identity(tmp_path: Path) -> None:
    settings = _make_settings(tmp_path)
    app = create_app(settings)
    with TestClient(app) as client:
        invalid_snapshots: list[dict[str, Any]] = [
            _snap(source="scraped_auto"),
            _snap(source="telegram_scraper"),
            _snap(metrics={"unknown_metric": 1}),
            _snap(metrics={"views": -1}),
            _snap(metrics={"views": 1.5}),
            _snap(metrics={"views": True}),
            _snap(metrics={"views": "5"}),
            _snap(entity_key="bad key/../x"),
            _snap(semantics="interval", metrics={"sends": 1}),
            _snap(
                semantics="interval",
                window_start_utc="2026-01-02T00:00:00Z",
                window_end_utc="2026-01-01T00:00:00Z",
                metrics={"sends": 1},
            ),
            _snap(
                semantics="interval",
                window_start_utc="2026-01-01T00:00:00+08:00",
                window_end_utc="2026-01-02T00:00:00Z",
                metrics={"sends": 1},
            ),
            _snap(captured_at_utc="2026-01-01T00:00:00"),
            _snap(captured_at_utc="2026-01-01T00:00:00+08:00"),
            _snap(
                window_start_utc="2026-01-01T00:00:00Z",
                window_end_utc="2026-01-02T00:00:00Z",
            ),
            {**_snap(), "user_id": "123"},
            {"source": "manual_import", "entity_type": "pack", "entity_key": "x", "semantics": "cumulative", "captured_at_utc": "2026-01-01T00:00:00Z", "file_path": "/etc/passwd"},
        ]
        for bad in invalid_snapshots:
            r = client.post(
                "/api/v1/analytics/import",
                json={"snapshots": [bad]},
                headers=AUTH_HEADERS,
            )
            assert r.status_code == 422, (bad, r.status_code, r.text)
        assert _analytics_count(settings) == 0

        # Empty batch, extra top-level field, and unknown entity type rejected.
        assert client.post(
            "/api/v1/analytics/import", json={"snapshots": []}, headers=AUTH_HEADERS
        ).status_code == 422
        assert client.post(
            "/api/v1/analytics/import",
            json={"snapshots": [_snap()], "sql": "DROP TABLE analytics_snapshots"},
            headers=AUTH_HEADERS,
        ).status_code == 422
        assert _import(client, [_snap(entity_type="user")]).status_code == 422

        # Explicit null metric is accepted as missing, not zero.
        r = _import(client, [_snap(metrics={"views": None})])
        assert r.status_code == 200, r.text
        q = client.get("/api/v1/analytics", headers=AUTH_HEADERS)
        item = q.json()["items"][0]
        assert item["metrics"]["views"] is None
        assert "views" in item["missing_metrics"]


def test_legacy_analytics_table_is_migrated_and_history_preserved(tmp_path: Path) -> None:
    settings = _make_settings(tmp_path)
    settings.library_root.mkdir(parents=True, exist_ok=True)
    conn = sqlite3.connect(settings.catalog_db)
    try:
        conn.execute(
            """
            CREATE TABLE analytics_snapshots (
                snapshot_id INTEGER PRIMARY KEY AUTOINCREMENT,
                source TEXT NOT NULL,
                entity_type TEXT NOT NULL,
                entity_key TEXT NOT NULL,
                semantics TEXT NOT NULL,
                captured_at_utc TEXT NOT NULL,
                metrics_json TEXT NOT NULL DEFAULT '{}'
            )
            """
        )
        conn.execute(
            """
            INSERT INTO analytics_snapshots (
                source, entity_type, entity_key, semantics, captured_at_utc, metrics_json
            ) VALUES ('manual_import', 'pack', 'legacy_pack', 'cumulative', '2026-01-01T00:00:00Z', ?)
            """,
            (json.dumps({"views": 7}),),
        )
        conn.commit()
    finally:
        conn.close()

    app = create_app(settings)
    with TestClient(app) as client:
        q = client.get("/api/v1/analytics", headers=AUTH_HEADERS)
        assert q.status_code == 200, q.text
        data = q.json()
        assert data["total"] == 1
        item = data["items"][0]
        assert item["entity_key"] == "legacy_pack"
        assert item["metrics"]["views"] == 7
        assert item["metrics"]["installs"] is None
        assert item["window_start_utc"] is None
        assert item["content_hash"]
        assert item["imported_at"] == "2026-01-01T00:00:00Z"
        assert "installs" in item["missing_metrics"]

        # Legacy identity re-import is deduplicated using the backfilled hash.
        r = _import(client, [_snap(entity_key="legacy_pack", metrics={"views": 7})])
        assert r.status_code == 200, r.text
        assert r.json()["duplicate_count"] == 1
        assert _analytics_count(settings) == 1

        # New history can be appended after migration.
        r2 = _import(
            client,
            [
                _snap(
                    entity_key="legacy_pack",
                    captured_at_utc="2026-01-02T00:00:00Z",
                    metrics={"views": 9},
                )
            ],
        )
        assert r2.status_code == 200, r2.text
        assert r2.json()["imported_count"] == 1
        assert _analytics_count(settings) == 2


def test_suggest_rules_no_model_without_explicit_opt_in_or_source(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    settings_no_llm = _make_settings(tmp_path)
    app = create_app(settings_no_llm)
    with TestClient(app) as client:
        assert _import(
            client,
            [
                _snap(
                    entity_key="pack_rule",
                    captured_at_utc="2026-01-01T00:00:00Z",
                    metrics={"views": 10},
                ),
                _snap(
                    entity_key="pack_rule",
                    captured_at_utc="2026-01-02T00:00:00Z",
                    metrics={"views": 13},
                ),
            ],
        ).status_code == 200

        import server.services.analytics_service as svc  # noqa: F401

        def _forbidden(*args: Any, **kwargs: Any) -> Any:
            raise AssertionError("model must not be called")

        monkeypatch.setattr(analytics_service, "call_analytics_model", _forbidden)

        r = client.post("/api/v1/analytics/suggest", json={}, headers=AUTH_HEADERS)
        assert r.status_code == 200, r.text
        data = r.json()
        assert data["mode"] == "rules"
        assert data["ai_requested"] is False
        assert data["ai_used"] is False
        assert data["ai_status"] == "not_requested"
        assert data["model_used"] == "none"
        assert data["read_only"] is True and data["applied"] is False
        assert data["suggestions"]
        assert all(s["origin"] == "rule" for s in data["suggestions"])
        allowed = set(data["allowed_evidence_ids"])
        assert allowed
        for suggestion in data["suggestions"]:
            assert suggestion["evidence_ids"]
            assert set(suggestion["evidence_ids"]) <= allowed
            assert suggestion["read_only"] is True
            assert suggestion["applied"] is False

        # Explicit AI request but no configured model: never pretend AI.
        r2 = client.post(
            "/api/v1/analytics/suggest", json={"use_ai": True}, headers=AUTH_HEADERS
        )
        assert r2.status_code == 200, r2.text
        data2 = r2.json()
        assert data2["mode"] == "rules"
        assert data2["ai_requested"] is True
        assert data2["ai_used"] is False
        assert data2["ai_status"] == "unavailable_not_configured"
        assert data2["model_used"] == "none"
        assert data2["message"]
        assert all(s["origin"] == "rule" for s in data2["suggestions"])

        # Free-form SQL/extra fields are rejected by strict schema.
        assert (
            client.post(
                "/api/v1/analytics/suggest",
                json={"use_ai": True, "sql": "SELECT * FROM analytics_snapshots"},
                headers=AUTH_HEADERS,
            ).status_code
            == 422
        )

    # Configured model, but explicit opt-in with no matching source -> no call.
    settings_llm = _make_settings(
        tmp_path / "empty",
        llm_copy_provider="gemini",
        llm_copy_model="gemini-2.5-flash",
        llm_copy_api_key="fake-gemini-key-analytics",
    )
    calls: list[dict[str, Any]] = []

    def fake_model(payload: dict[str, Any], **kwargs: Any) -> str:
        calls.append(payload)
        return '{"suggestions": []}'

    monkeypatch.setattr(analytics_service, "call_analytics_model", fake_model)
    app2 = create_app(settings_llm)
    with TestClient(app2) as client:
        r = client.post(
            "/api/v1/analytics/suggest", json={"use_ai": True}, headers=AUTH_HEADERS
        )
        assert r.status_code == 200, r.text
        data = r.json()
        assert data["ai_status"] == "skipped_no_source"
        assert data["ai_used"] is False
        assert data["model_used"] == "none"
        assert data["suggestions"] == []
        assert data["allowed_evidence_ids"] == []
        assert calls == []


def test_suggest_fake_model_success_receives_aggregates_only_and_is_read_only(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    fake_key = "fake-gemini-key-analytics-success"
    settings = _make_settings(
        tmp_path,
        llm_copy_provider="gemini",
        llm_copy_model="gemini-2.5-flash",
        llm_copy_api_key=fake_key,
    )
    app = create_app(settings)
    calls: list[dict[str, Any]] = []

    def fake_model(payload: dict[str, Any], **kwargs: Any) -> str:
        calls.append(payload)
        allowed = payload["allowed_evidence_ids"]
        entity_id = next(ev for ev in allowed if ev.startswith("entity:pack:"))
        metric_id = next(ev for ev in allowed if ev.startswith("metric:pack:pack_ai:views"))
        return json.dumps(
            {
                "suggestions": [
                    {
                        "title": "累计浏览上升",
                        "rationale": "基于两次累计快照的浏览值变化，仅供人工复核。",
                        "evidence_ids": [entity_id, metric_id],
                    }
                ]
            },
            ensure_ascii=False,
        )

    monkeypatch.setattr(analytics_service, "call_analytics_model", fake_model)
    with TestClient(app) as client:
        assert _import(
            client,
            [
                _snap(
                    entity_key="pack_ai",
                    captured_at_utc="2026-01-01T00:00:00Z",
                    metrics={"views": 20},
                ),
                _snap(
                    entity_key="pack_ai",
                    captured_at_utc="2026-01-02T00:00:00Z",
                    metrics={"views": 25},
                ),
            ],
        ).status_code == 200
        before_rows = _analytics_rows(settings)

        r = client.post(
            "/api/v1/analytics/suggest", json={"use_ai": True}, headers=AUTH_HEADERS
        )
        assert r.status_code == 200, r.text
        data = r.json()
        assert len(calls) == 1
        payload = calls[0]
        assert set(payload) == {"instruction", "entities", "allowed_evidence_ids"}
        serialized = json.dumps(payload, ensure_ascii=False)
        assert fake_key not in serialized
        assert "sql" not in serialized.lower()
        assert "file_path" not in serialized
        assert "user_id" not in serialized
        assert payload["allowed_evidence_ids"] == data["allowed_evidence_ids"]

        assert data["mode"] == "ai"
        assert data["ai_requested"] is True
        assert data["ai_used"] is True
        assert data["ai_status"] == "used"
        assert data["model_used"] == "gemini/gemini-2.5-flash"
        assert data["read_only"] is True and data["applied"] is False
        origins = {s["origin"] for s in data["suggestions"]}
        assert "ai" in origins and "rule" in origins
        allowed = set(data["allowed_evidence_ids"])
        for suggestion in data["suggestions"]:
            assert suggestion["evidence_ids"]
            assert set(suggestion["evidence_ids"]) <= allowed
            assert suggestion["read_only"] is True
            assert suggestion["applied"] is False
        ai_suggestion = next(s for s in data["suggestions"] if s["origin"] == "ai")
        assert ai_suggestion["title"] == "累计浏览上升"
        assert fake_key not in r.text

        # Read-only: no analytics rows or review/job audit rows were added/modified.
        assert _analytics_rows(settings) == before_rows
        conn = connect_backend_db(settings.catalog_db)
        try:
            assert conn.execute("SELECT COUNT(*) AS c FROM review_events").fetchone()["c"] == 0
            assert conn.execute("SELECT COUNT(*) AS c FROM jobs").fetchone()["c"] == 0
        finally:
            conn.close()


@pytest.mark.parametrize(
    ("fake_output", "expected_status"),
    [
        (
            json.dumps(
                {
                    "suggestions": [
                        {
                            "title": "越界建议",
                            "rationale": "引用不存在的依据",
                            "evidence_ids": ["snapshot:999999"],
                        }
                    ]
                }
            ),
            "rejected_out_of_bounds",
        ),
        (
            json.dumps(
                {
                    "suggestions": [
                        {"title": "空依据", "rationale": "没有依据", "evidence_ids": []}
                    ]
                }
            ),
            "rejected_out_of_bounds",
        ),
        ("not valid json at all", "failed"),
        ('{"suggestions": []}', "failed"),
    ],
)
def test_suggest_fake_model_invalid_output_is_explicitly_rejected(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    fake_output: str,
    expected_status: str,
) -> None:
    settings = _make_settings(
        tmp_path,
        llm_copy_provider="gemini",
        llm_copy_model="gemini-2.5-flash",
        llm_copy_api_key="fake-gemini-key-analytics-invalid",
    )
    app = create_app(settings)
    monkeypatch.setattr(
        analytics_service,
        "call_analytics_model",
        lambda payload, **kwargs: fake_output,
    )
    with TestClient(app) as client:
        assert _import(
            client,
            [
                _snap(
                    entity_key="pack_bad_ai",
                    metrics={"views": 4},
                )
            ],
        ).status_code == 200
        r = client.post(
            "/api/v1/analytics/suggest", json={"use_ai": True}, headers=AUTH_HEADERS
        )
        assert r.status_code == 200, r.text
        data = r.json()
        assert data["mode"] == "rules"
        assert data["ai_requested"] is True
        assert data["ai_used"] is False
        assert data["ai_status"] == expected_status
        assert data["model_used"] == "none"
        assert data["message"]
        assert data["warnings"]
        assert all(s["origin"] == "rule" for s in data["suggestions"])
        allowed = set(data["allowed_evidence_ids"])
        for suggestion in data["suggestions"]:
            assert set(suggestion["evidence_ids"]) <= allowed
        assert "snapshot:999999" not in r.text


def test_suggest_fake_model_failure_falls_back_and_redacts_secret(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    fake_key = "fake-gemini-key-analytics-failure"
    settings = _make_settings(
        tmp_path,
        llm_copy_provider="gemini",
        llm_copy_model="gemini-2.5-flash",
        llm_copy_api_key=fake_key,
    )
    app = create_app(settings)

    def boom(payload: dict[str, Any], **kwargs: Any) -> str:
        raise RuntimeError(f"simulated model failure with key {fake_key}")

    monkeypatch.setattr(analytics_service, "call_analytics_model", boom)
    with TestClient(app) as client:
        assert _import(client, [_snap(entity_key="pack_fail", metrics={"views": 2})]).status_code == 200
        r = client.post(
            "/api/v1/analytics/suggest", json={"use_ai": True}, headers=AUTH_HEADERS
        )
        assert r.status_code == 200, r.text
        assert fake_key not in r.text
        data = r.json()
        assert data["mode"] == "rules"
        assert data["ai_requested"] is True
        assert data["ai_used"] is False
        assert data["ai_status"] == "failed"
        assert data["model_used"] == "none"
        assert "failed" in data["message"].lower()
        assert data["suggestions"]
        assert all(s["origin"] == "rule" for s in data["suggestions"])
