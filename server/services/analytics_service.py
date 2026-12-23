"""User-owned analytics snapshot import, dedupe, aggregation, and read-only suggestions."""

from __future__ import annotations

from datetime import datetime, timezone
import json
from pathlib import Path
import re
import sqlite3
from typing import Any

import httpx

from server import copy_reviser
from server.config import BackendSettings
from server.db import (
    analytics_content_hash,
    connect_backend_db,
    write_tx,
)
from server.schemas import (
    ANALYTICS_METRICS_BY_ENTITY,
    AnalyticsEntityAggregate,
    AnalyticsImportItemResult,
    AnalyticsImportRequest,
    AnalyticsImportResponse,
    AnalyticsQueryResponse,
    AnalyticsSnapshotOut,
    AnalyticsSuggestRequest,
    AnalyticsSuggestResponse,
    AnalyticsSuggestion,
    normalize_utc_timestamp,
)


class AnalyticsConflictError(Exception):
    """Raised when an existing snapshot identity arrives with conflicting values."""


ANALYTICS_SUGGEST_SYSTEM_PROMPT = """你是 Telegram 贴纸频道的只读运营分析助手。
你只能基于用户提供的聚合统计值与允许的 evidence_id 列表给出可核查建议，并严格遵守：
1. 只输出 JSON：{"suggestions":[{"title":"简短标题","rationale":"依据说明","evidence_ids":["允许的ID"]}]}，不要输出 Markdown 或额外文字。
2. 每条建议必须引用至少一个 evidence_ids，且只能使用 allowed_evidence_ids 中出现的 ID，禁止编造。
3. 只能做只读建议，禁止建议自动修改排序、封面、文案或发布状态；禁止假设未提供的数据，缺失值保持缺失。
4. 不要输出 SQL、代码、链接、文件路径或任何个人身份信息。"""

_FENCE_RE = re.compile(r"```(?:json)?\s*(.*?)\s*```", re.DOTALL | re.IGNORECASE)


def _utc_now() -> str:
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def _parse_metrics_json(raw: Any) -> dict[str, Any]:
    if isinstance(raw, dict):
        return raw
    try:
        parsed = json.loads(raw or "{}")
    except Exception:
        return {}
    return parsed if isinstance(parsed, dict) else {}


def decode_analytics_snapshot_row(row: sqlite3.Row) -> dict[str, Any]:
    """Decode a stored snapshot row, exposing every allowed metric (missing = None)."""
    d = dict(row)
    entity_type = str(d.get("entity_type") or "")
    allowed = ANALYTICS_METRICS_BY_ENTITY.get(entity_type, ())
    raw_metrics = _parse_metrics_json(d.get("metrics_json"))
    metrics: dict[str, int | None] = {}
    missing: list[str] = []
    for metric in allowed:
        value = raw_metrics.get(metric)
        if isinstance(value, bool) or not isinstance(value, int) or value < 0:
            metrics[metric] = None
            missing.append(metric)
        else:
            metrics[metric] = int(value)
    window_start = str(d.get("window_start_utc") or "")
    window_end = str(d.get("window_end_utc") or "")
    return {
        "snapshot_id": int(d["snapshot_id"]),
        "source": str(d.get("source") or ""),
        "entity_type": entity_type,
        "entity_key": str(d.get("entity_key") or ""),
        "semantics": str(d.get("semantics") or "cumulative"),
        "captured_at_utc": str(d.get("captured_at_utc") or ""),
        "window_start_utc": window_start or None,
        "window_end_utc": window_end or None,
        "metrics": metrics,
        "missing_metrics": missing,
        "content_hash": str(d.get("content_hash") or ""),
        "imported_at": str(d.get("imported_at") or ""),
    }


def _snapshot_out(record: dict[str, Any]) -> AnalyticsSnapshotOut:
    return AnalyticsSnapshotOut(**record)


def _list_rows(
    db_path: Path,
    *,
    entity_type: str | None = None,
    entity_key: str | None = None,
    source: str | None = None,
    semantics: str | None = None,
    from_utc: str | None = None,
    to_utc: str | None = None,
) -> list[dict[str, Any]]:
    clauses: list[str] = []
    params: list[Any] = []
    if entity_type:
        clauses.append("entity_type = ?")
        params.append(entity_type)
    if entity_key:
        clauses.append("entity_key = ?")
        params.append(entity_key)
    if source:
        clauses.append("source = ?")
        params.append(source)
    if semantics:
        clauses.append("semantics = ?")
        params.append(semantics)
    if from_utc:
        clauses.append("captured_at_utc >= ?")
        params.append(normalize_utc_timestamp(from_utc, "from_utc"))
    if to_utc:
        clauses.append("captured_at_utc <= ?")
        params.append(normalize_utc_timestamp(to_utc, "to_utc"))
    where = f"WHERE {' AND '.join(clauses)}" if clauses else ""
    conn = connect_backend_db(db_path)
    try:
        rows = conn.execute(
            f"""
            SELECT * FROM analytics_snapshots
            {where}
            ORDER BY captured_at_utc DESC, snapshot_id DESC
            """,
            params,
        ).fetchall()
    finally:
        conn.close()
    return [decode_analytics_snapshot_row(r) for r in rows]


def import_snapshots(db_path: Path, request: AnalyticsImportRequest) -> AnalyticsImportResponse:
    """Transactionally import sanitized aggregate snapshots with dedupe/conflict checks."""
    imported_at = _utc_now()
    results: list[AnalyticsImportItemResult] = []
    imported_count = 0
    duplicate_count = 0

    with write_tx(db_path) as conn:
        seen: dict[tuple[str, ...], tuple[str, int]] = {}
        for index, snap in enumerate(request.snapshots):
            window_start = snap.window_start_utc or ""
            window_end = snap.window_end_utc or ""
            metrics = {str(k): int(v) for k, v in snap.metrics.items() if v is not None}
            content_hash = analytics_content_hash(
                source=snap.source,
                entity_type=snap.entity_type,
                entity_key=snap.entity_key,
                semantics=snap.semantics,
                captured_at_utc=snap.captured_at_utc,
                window_start_utc=window_start,
                window_end_utc=window_end,
                metrics=metrics,
            )
            identity = (
                snap.source,
                snap.entity_type,
                snap.entity_key,
                snap.semantics,
                snap.captured_at_utc,
                window_start,
                window_end,
            )

            existing = conn.execute(
                """
                SELECT snapshot_id, content_hash FROM analytics_snapshots
                WHERE source = ? AND entity_type = ? AND entity_key = ?
                  AND semantics = ? AND captured_at_utc = ?
                  AND window_start_utc = ? AND window_end_utc = ?
                """,
                identity,
            ).fetchone()
            if existing is not None:
                if str(existing["content_hash"] or "") != content_hash:
                    raise AnalyticsConflictError(
                        "Conflicting duplicate analytics snapshot for "
                        f"{snap.entity_type}:{snap.entity_key} at {snap.captured_at_utc} "
                        f"from source '{snap.source}'; import rejected."
                    )
                duplicate_count += 1
                results.append(
                    AnalyticsImportItemResult(
                        index=index,
                        status="duplicate",
                        snapshot_id=int(existing["snapshot_id"]),
                        source=snap.source,
                        entity_type=snap.entity_type,
                        entity_key=snap.entity_key,
                        content_hash=content_hash,
                    )
                )
                continue

            prior = seen.get(identity)
            if prior is not None:
                prior_hash, prior_id = prior
                if prior_hash != content_hash:
                    raise AnalyticsConflictError(
                        "Conflicting duplicate analytics snapshot within the same import batch for "
                        f"{snap.entity_type}:{snap.entity_key} at {snap.captured_at_utc}."
                    )
                duplicate_count += 1
                results.append(
                    AnalyticsImportItemResult(
                        index=index,
                        status="duplicate",
                        snapshot_id=prior_id,
                        source=snap.source,
                        entity_type=snap.entity_type,
                        entity_key=snap.entity_key,
                        content_hash=content_hash,
                    )
                )
                continue

            cur = conn.execute(
                """
                INSERT INTO analytics_snapshots (
                    source, entity_type, entity_key, semantics,
                    captured_at_utc, window_start_utc, window_end_utc,
                    metrics_json, content_hash, imported_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                (
                    snap.source,
                    snap.entity_type,
                    snap.entity_key,
                    snap.semantics,
                    snap.captured_at_utc,
                    window_start,
                    window_end,
                    json.dumps(metrics, ensure_ascii=False, sort_keys=True),
                    content_hash,
                    imported_at,
                ),
            )
            snapshot_id = int(cur.lastrowid)
            seen[identity] = (content_hash, snapshot_id)
            imported_count += 1
            results.append(
                AnalyticsImportItemResult(
                    index=index,
                    status="imported",
                    snapshot_id=snapshot_id,
                    source=snap.source,
                    entity_type=snap.entity_type,
                    entity_key=snap.entity_key,
                    content_hash=content_hash,
                )
            )

    return AnalyticsImportResponse(
        ok=True,
        imported_count=imported_count,
        duplicate_count=duplicate_count,
        items=results,
    )


def _build_entities(rows: list[dict[str, Any]]) -> list[AnalyticsEntityAggregate]:
    groups: dict[tuple[str, str], list[dict[str, Any]]] = {}
    for row in rows:
        groups.setdefault((row["entity_type"], row["entity_key"]), []).append(row)

    entities: list[AnalyticsEntityAggregate] = []
    for (entity_type, entity_key) in sorted(groups):
        group = groups[(entity_type, entity_key)]  # already newest-first
        allowed = ANALYTICS_METRICS_BY_ENTITY.get(entity_type, ())
        latest_overall = group[0]
        latest_cumulative = next((r for r in group if r["semantics"] == "cumulative"), None)
        latest_interval = next((r for r in group if r["semantics"] == "interval"), None)
        interval_rows = [r for r in group if r["semantics"] == "interval"]

        interval_totals: dict[str, int | None] = {}
        for metric in allowed:
            values = [r["metrics"].get(metric) for r in interval_rows]
            if interval_rows and all(v is not None for v in values):
                interval_totals[metric] = int(sum(v for v in values if v is not None))
            else:
                interval_totals[metric] = None

        entities.append(
            AnalyticsEntityAggregate(
                entity_type=entity_type,
                entity_key=entity_key,
                sources=sorted({str(r["source"]) for r in group}),
                snapshot_ids=[int(r["snapshot_id"]) for r in group],
                snapshot_count=len(group),
                latest_cumulative=_snapshot_out(latest_cumulative) if latest_cumulative else None,
                latest_interval=_snapshot_out(latest_interval) if latest_interval else None,
                interval_totals=interval_totals,
                latest_metrics=dict(latest_overall["metrics"]),
                missing_metrics=list(latest_overall["missing_metrics"]),
                latest_captured_at_utc=latest_overall["captured_at_utc"],
            )
        )
    return entities


def build_allowed_evidence_ids(rows: list[dict[str, Any]]) -> list[str]:
    """Build the closed set of aggregate evidence IDs an AI may cite."""
    ids: set[str] = set()
    for row in rows:
        et = row["entity_type"]
        ek = row["entity_key"]
        ids.add(f"entity:{et}:{ek}")
        ids.add(f"snapshot:{row['snapshot_id']}")
        for metric in ANALYTICS_METRICS_BY_ENTITY.get(et, ()):
            ids.add(f"metric:{et}:{ek}:{metric}")
    return sorted(ids)


def build_rule_suggestions(rows: list[dict[str, Any]]) -> list[AnalyticsSuggestion]:
    """Deterministic, auditable, read-only suggestions derived only from stored aggregates."""
    groups: dict[tuple[str, str], list[dict[str, Any]]] = {}
    for row in rows:
        groups.setdefault((row["entity_type"], row["entity_key"]), []).append(row)

    suggestions: list[AnalyticsSuggestion] = []
    for (entity_type, entity_key), group in sorted(groups.items()):
        entity_evidence = f"entity:{entity_type}:{entity_key}"
        latest_overall = group[0]
        if latest_overall["missing_metrics"]:
            suggestions.append(
                AnalyticsSuggestion(
                    suggestion_id=f"rule:missing:{entity_type}:{entity_key}",
                    origin="rule",
                    title="缺失指标保持缺失",
                    rationale=(
                        f"{entity_type}:{entity_key} 的最新快照缺失指标 "
                        f"{', '.join(latest_overall['missing_metrics'])}；应保持 null，禁止填零或臆测。"
                    ),
                    evidence_ids=[
                        entity_evidence,
                        f"snapshot:{latest_overall['snapshot_id']}",
                    ],
                )
            )

        cumulative_by_source: dict[str, list[dict[str, Any]]] = {}
        for row in group:
            if row["semantics"] == "cumulative":
                cumulative_by_source.setdefault(str(row["source"]), []).append(row)
        for source, source_rows in sorted(cumulative_by_source.items()):
            if len(source_rows) < 2:
                continue
            latest, previous = source_rows[0], source_rows[1]
            deltas: list[str] = []
            changed_metrics: list[str] = []
            for metric in ANALYTICS_METRICS_BY_ENTITY.get(entity_type, ()):
                latest_val = latest["metrics"].get(metric)
                prev_val = previous["metrics"].get(metric)
                if latest_val is None or prev_val is None or latest_val == prev_val:
                    continue
                deltas.append(f"{metric} {prev_val}->{latest_val} (Δ{latest_val - prev_val:+d})")
                changed_metrics.append(metric)
            if deltas:
                suggestions.append(
                    AnalyticsSuggestion(
                        suggestion_id=f"rule:trend:{entity_type}:{entity_key}:{source}",
                        origin="rule",
                        title="累计指标变化",
                        rationale=(
                            f"{entity_type}:{entity_key} 来源 {source} 的累计快照变化："
                            + "; ".join(deltas)
                            + "。仅供人工核查。"
                        ),
                        evidence_ids=[
                            entity_evidence,
                            f"snapshot:{latest['snapshot_id']}",
                            f"snapshot:{previous['snapshot_id']}",
                            *[f"metric:{entity_type}:{entity_key}:{m}" for m in changed_metrics],
                        ],
                    )
                )

        interval_rows = [r for r in group if r["semantics"] == "interval"]
        if interval_rows:
            totals: dict[str, int | None] = {}
            for metric in ANALYTICS_METRICS_BY_ENTITY.get(entity_type, ()):
                values = [r["metrics"].get(metric) for r in interval_rows]
                if all(v is not None for v in values):
                    totals[metric] = int(sum(v for v in values if v is not None))
            known = [f"{k}={v}" for k, v in sorted(totals.items()) if v is not None]
            if known:
                suggestions.append(
                    AnalyticsSuggestion(
                        suggestion_id=f"rule:interval:{entity_type}:{entity_key}",
                        origin="rule",
                        title="区间指标汇总",
                        rationale=(
                            f"{entity_type}:{entity_key} 区间快照汇总：{', '.join(known)}"
                            "（仅在所有区间快照均有该指标时求和）。"
                        ),
                        evidence_ids=[
                            entity_evidence,
                            f"snapshot:{interval_rows[0]['snapshot_id']}",
                        ],
                    )
                )
    return suggestions


def query_analytics(
    db_path: Path,
    *,
    entity_type: str | None = None,
    entity_key: str | None = None,
    source: str | None = None,
    semantics: str | None = None,
    from_utc: str | None = None,
    to_utc: str | None = None,
    limit: int = 100,
    offset: int = 0,
) -> AnalyticsQueryResponse:
    """Read-only filtered snapshot history with aggregates and rule suggestions."""
    rows = _list_rows(
        db_path,
        entity_type=entity_type,
        entity_key=entity_key,
        source=source,
        semantics=semantics,
        from_utc=from_utc,
        to_utc=to_utc,
    )
    total = len(rows)
    page = rows[offset : offset + limit]
    return AnalyticsQueryResponse(
        generated_at_utc=_utc_now(),
        items=[_snapshot_out(r) for r in page],
        total=total,
        limit=limit,
        offset=offset,
        entities=_build_entities(rows),
        suggestions=build_rule_suggestions(rows),
    )


def _ai_configured(settings: BackendSettings) -> bool:
    provider = settings.effective_llm_provider.strip().lower()
    return bool(settings.llm_configured and provider and provider != "heuristic")


def _model_label(settings: BackendSettings) -> str:
    provider = settings.effective_llm_provider.strip().lower()
    if provider == "gemini":
        model = settings.effective_llm_model or "gemini-2.5-flash"
    else:
        model = settings.effective_llm_model or "gpt-4o-mini"
    return f"{provider}/{model}"


def call_analytics_model(
    payload: dict[str, Any],
    *,
    settings: BackendSettings,
    http_client: httpx.Client | None = None,
) -> str:
    """Call the configured LLM with aggregate-only JSON; never executes SQL or reads files."""
    provider = settings.effective_llm_provider.strip().lower()
    api_key = settings.effective_llm_api_key
    if not provider or not api_key or provider == "heuristic":
        raise RuntimeError("No analytics LLM provider configured.")
    user_prompt = json.dumps(payload, ensure_ascii=False, sort_keys=True)
    if provider == "gemini":
        model = settings.effective_llm_model or "gemini-2.5-flash"
        base_url = (
            settings.effective_llm_base_url or "https://generativelanguage.googleapis.com/v1beta"
        ).strip()
        return copy_reviser._call_gemini_copy_api(
            api_key=api_key,
            model=model,
            base_url=base_url,
            user_prompt=user_prompt,
            system_prompt=ANALYTICS_SUGGEST_SYSTEM_PROMPT,
            http_client=http_client,
        )
    model = settings.effective_llm_model or "gpt-4o-mini"
    base_url = (settings.effective_llm_base_url or "https://api.openai.com/v1").strip()
    return copy_reviser._call_openai_compat_copy_api(
        api_key=api_key,
        model=model,
        base_url=base_url,
        user_prompt=user_prompt,
        system_prompt=ANALYTICS_SUGGEST_SYSTEM_PROMPT,
        http_client=http_client,
    )


def _build_ai_payload(rows: list[dict[str, Any]]) -> dict[str, Any]:
    entities = _build_entities(rows)
    return {
        "instruction": (
            "Only propose read-only operational observations from these aggregates. "
            "Cite at least one allowed_evidence_ids entry per suggestion; never propose "
            "automatic ordering, cover, or publishing changes, free-form database queries, "
            "or claims about missing metrics."
        ),
        "entities": [
            {
                "entity_type": e.entity_type,
                "entity_key": e.entity_key,
                "sources": e.sources,
                "snapshot_ids": e.snapshot_ids,
                "snapshot_count": e.snapshot_count,
                "latest_cumulative": (
                    e.latest_cumulative.model_dump() if e.latest_cumulative else None
                ),
                "latest_interval": e.latest_interval.model_dump() if e.latest_interval else None,
                "interval_totals": e.interval_totals,
                "latest_metrics": e.latest_metrics,
                "missing_metrics": e.missing_metrics,
                "latest_captured_at_utc": e.latest_captured_at_utc,
            }
            for e in entities
        ],
        "allowed_evidence_ids": build_allowed_evidence_ids(rows),
    }


def _parse_ai_suggestions(
    raw_output: str,
    allowed_ids: set[str],
) -> tuple[list[AnalyticsSuggestion], str, str]:
    """Validate model output; reject any out-of-bounds evidence or malformed output."""
    cleaned = (raw_output or "").strip()
    fence = _FENCE_RE.search(cleaned)
    if fence:
        cleaned = fence.group(1).strip()
    try:
        data = json.loads(cleaned)
    except Exception:
        return [], "failed", "AI analytics response was not valid JSON; returned rule-based suggestions only."

    raw_suggestions = data.get("suggestions") if isinstance(data, dict) else data
    if not isinstance(raw_suggestions, list) or not raw_suggestions:
        return [], "failed", "AI analytics response contained no suggestions; returned rule-based suggestions only."

    parsed: list[AnalyticsSuggestion] = []
    for idx, item in enumerate(raw_suggestions):
        if not isinstance(item, dict):
            return [], "failed", "AI analytics response had an invalid suggestion format; returned rule-based suggestions only."
        title = item.get("title")
        rationale = item.get("rationale")
        evidence = item.get("evidence_ids")
        if (
            not isinstance(title, str)
            or not title.strip()
            or len(title.strip()) > 200
            or not isinstance(rationale, str)
            or not rationale.strip()
            or len(rationale.strip()) > 500
        ):
            return [], "failed", "AI analytics response had an invalid suggestion format; returned rule-based suggestions only."
        if not isinstance(evidence, list) or not evidence or not all(
            isinstance(ev, str) and ev.strip() for ev in evidence
        ):
            return (
                [],
                "rejected_out_of_bounds",
                "AI analytics suggestion rejected: each suggestion requires valid allowed evidence_ids.",
            )
        if any(ev not in allowed_ids for ev in evidence):
            return (
                [],
                "rejected_out_of_bounds",
                "AI analytics suggestion rejected: evidence_ids must be within allowed aggregate evidence IDs.",
            )
        unique_evidence = list(dict.fromkeys(ev for ev in evidence))
        parsed.append(
            AnalyticsSuggestion(
                suggestion_id=f"ai:{idx}",
                origin="ai",
                title=title.strip()[:200],
                rationale=rationale.strip()[:500],
                evidence_ids=unique_evidence,
                read_only=True,
                applied=False,
            )
        )
        if len(parsed) >= 10:
            break
    return parsed, "used", ""


def suggest_analytics(
    db_path: Path,
    request: AnalyticsSuggestRequest,
    settings: BackendSettings,
) -> AnalyticsSuggestResponse:
    """Return read-only suggestions; only call a model on explicit opt-in with aggregate data."""
    rows = _list_rows(
        db_path,
        entity_type=request.entity_type,
        entity_key=request.entity_key,
        source=request.source,
    )
    if not rows:
        message = (
            "No matching analytics source data; AI model was not called."
            if request.use_ai
            else "No matching analytics source data; no rule suggestions available."
        )
        return AnalyticsSuggestResponse(
            mode="rules",
            ai_requested=request.use_ai,
            ai_used=False,
            ai_status="skipped_no_source" if request.use_ai else "not_requested",
            model_used="none",
            message=message,
            warnings=[message] if request.use_ai else [],
            allowed_evidence_ids=[],
            suggestions=[],
        )

    rule_suggestions = build_rule_suggestions(rows)
    allowed_ids = build_allowed_evidence_ids(rows)
    if not request.use_ai:
        message = "Rule-based suggestions only; AI was not requested."
        return AnalyticsSuggestResponse(
            mode="rules",
            ai_requested=False,
            ai_used=False,
            ai_status="not_requested",
            model_used="none",
            message=message,
            allowed_evidence_ids=allowed_ids,
            suggestions=rule_suggestions,
        )

    if not _ai_configured(settings):
        message = (
            "AI analytics model is not configured; returned verifiable rule-based suggestions only."
        )
        return AnalyticsSuggestResponse(
            mode="rules",
            ai_requested=True,
            ai_used=False,
            ai_status="unavailable_not_configured",
            model_used="none",
            message=message,
            warnings=[message],
            allowed_evidence_ids=allowed_ids,
            suggestions=rule_suggestions,
        )

    payload = _build_ai_payload(rows)
    try:
        raw_output = call_analytics_model(payload, settings=settings)
    except Exception:
        message = "AI analytics request failed; returned verifiable rule-based suggestions only."
        return AnalyticsSuggestResponse(
            mode="rules",
            ai_requested=True,
            ai_used=False,
            ai_status="failed",
            model_used="none",
            message=message,
            warnings=[message],
            allowed_evidence_ids=allowed_ids,
            suggestions=rule_suggestions,
        )

    ai_suggestions, status, error_message = _parse_ai_suggestions(
        raw_output, set(allowed_ids)
    )
    if status != "used" or not ai_suggestions:
        message = error_message or (
            "AI analytics response produced no valid suggestions; returned rule-based suggestions only."
        )
        return AnalyticsSuggestResponse(
            mode="rules",
            ai_requested=True,
            ai_used=False,
            ai_status="failed" if status == "used" else status,
            model_used="none",
            message=message,
            warnings=[message],
            allowed_evidence_ids=allowed_ids,
            suggestions=rule_suggestions,
        )

    return AnalyticsSuggestResponse(
        mode="ai",
        ai_requested=True,
        ai_used=True,
        ai_status="used",
        model_used=_model_label(settings),
        message="AI suggestions validated against allowed aggregate evidence; read-only output.",
        allowed_evidence_ids=allowed_ids,
        suggestions=[*rule_suggestions, *ai_suggestions],
        read_only=True,
        applied=False,
    )
