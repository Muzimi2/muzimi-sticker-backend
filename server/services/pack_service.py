"""Pack discovery, manifest/item editing, Bot API sync, CSV export, and sticker tag management."""

from __future__ import annotations

import csv
from hashlib import sha256
import io
from tempfile import TemporaryDirectory
import time
import json
import os
from pathlib import Path
from typing import Any

from fastapi import HTTPException, status

from pack.batch_pack import collect_overview_records, discover_pack_manifests
from pack.db import get_pack_item_map, upsert_sticker_tag
from pack.schema import (
    load_manifest,
    normalize_emoji_list,
    normalize_keywords,
    plan_pack_volumes,
)
from pack.tag_stickers import sync_manifest_edits
from pack.upload_tg import sync_manifest_to_telegram
from server.auth import require_execute_confirmation
from server.config import BackendSettings
from server.db import (
    add_review_event,
    connect_backend_db,
    get_channel_post_row,
    mark_drafts_stale_for_pack,
    write_tx,
)
from server.jobs import JobManager
from server.media import resolve_safe_library_path
from server.services import publication_service as ledger
from shared.tg_client import TelegramStickerBotClient
from server.schemas import (
    PackDetailResponse,
    PackItemOut,
    PackItemsPatchRequest,
    PackItemsPatchResponse,
    PackListResponse,
    PackSummary,
    PackSyncRequest,
    PackSyncResponse,
    ReconcilePackRequest,
    StickerListResponse,
    StickerMediaUrls,
    StickerOut,
    StickerTagPatchRequest,
    StickerTagPatchResponse,
)


def _loads_list(raw: Any) -> list[str]:
    if isinstance(raw, list):
        return [str(x) for x in raw]
    if not raw:
        return []
    try:
        parsed = json.loads(raw)
        return [str(x) for x in parsed] if isinstance(parsed, list) else []
    except Exception:
        return []


def _effective_bot_username(manifest: dict[str, Any]) -> str:
    pack_cfg = manifest.get("pack") or {}
    return (
        str(pack_cfg.get("bot_username") or "")
        or os.environ.get("TG_BOT_USERNAME", "")
    ).strip().lstrip("@")


def _load_pack_entries(
    settings: BackendSettings,
    *,
    artist: str | None = None,
    character: str | None = None,
) -> list[dict[str, Any]]:
    manifests = discover_pack_manifests(
        settings.library_root,
        artist=artist,
        character=character,
        include_collections=True,
    )
    conn = connect_backend_db(settings.catalog_db)
    entries: list[dict[str, Any]] = []
    try:
        tg_packs = {
            str(r["pack_name"]): dict(r)
            for r in conn.execute("SELECT * FROM tg_packs").fetchall()
        }
        for mpath in manifests:
            try:
                manifest = load_manifest(mpath)
            except Exception:
                continue
            pack_cfg = manifest.get("pack") or {}
            base_slug = str(pack_cfg.get("base_slug") or mpath.parent.name)
            bot = _effective_bot_username(manifest)
            volumes = plan_pack_volumes(manifest, bot_username=bot or None)
            first_vol = volumes[0] if volumes else None
            short_name = str(first_vol["short_name"]) if first_vol else ""
            db_pack = tg_packs.get(short_name) if short_name else None
            item_map = get_pack_item_map(conn, short_name) if short_name else {}

            versions = [str(v) for v in (pack_cfg.get("versions") or []) if v]
            if not versions and pack_cfg.get("version"):
                versions = [str(pack_cfg["version"])]

            pack_status = str(db_pack["status"]) if db_pack else "planned"
            pack_url = (
                (str(first_vol["pack_url"]) if first_vol else "")
                or (str(db_pack["pack_url"]) if db_pack else "")
            )
            active_items = [it for it in (manifest.get("items") or []) if not it.get("excluded", False)]

            summary = PackSummary(
                pack_id=short_name or base_slug,
                base_slug=base_slug,
                short_name=short_name,
                title=str(pack_cfg.get("title") or base_slug),
                pack_url=pack_url,
                artist_name=str(pack_cfg.get("artist_name") or ""),
                character_name=str(pack_cfg.get("character_name") or ""),
                versions=versions,
                volume_index=int(first_vol["volume_index"]) if first_vol else 1,
                total_volumes=len(volumes) or 1,
                sticker_count=len(active_items),
                status=pack_status,
                manifest_path=str(mpath),
                updated_at=str(db_pack["updated_at"]) if db_pack else "",
            )
            entries.append(
                {
                    "summary": summary,
                    "manifest_path": mpath,
                    "manifest": manifest,
                    "volumes": volumes,
                    "db_pack": db_pack,
                    "item_map": item_map,
                }
            )
    finally:
        conn.close()
    return entries


def _find_pack_entry(settings: BackendSettings, pack_id: str) -> dict[str, Any]:
    needle = pack_id.strip().lower()
    for entry in _load_pack_entries(settings):
        summary: PackSummary = entry["summary"]
        vol_names = {str(v.get("short_name") or "").lower() for v in entry["volumes"]}
        candidates = {
            summary.pack_id.lower(),
            summary.base_slug.lower(),
            summary.short_name.lower(),
            Path(summary.manifest_path).parent.name.lower(),
            *vol_names,
        }
        candidates.discard("")
        if needle in candidates:
            return entry
    raise HTTPException(
        status_code=status.HTTP_404_NOT_FOUND,
        detail=f"Pack '{pack_id}' not found.",
    )


def list_packs(
    settings: BackendSettings,
    *,
    artist: str | None = None,
    character: str | None = None,
    status_filter: str | None = None,
) -> PackListResponse:
    entries = _load_pack_entries(settings, artist=artist, character=character)
    items = [e["summary"] for e in entries]
    if status_filter:
        items = [p for p in items if p.status == status_filter]
    return PackListResponse(items=items, total=len(items))


def get_pack_detail(settings: BackendSettings, pack_id: str) -> PackDetailResponse:
    entry = _find_pack_entry(settings, pack_id)
    summary: PackSummary = entry["summary"]
    manifest: dict[str, Any] = entry["manifest"]
    pack_cfg = manifest.get("pack") or {}
    item_map: dict[str, dict[str, Any]] = entry["item_map"]

    items_out: list[PackItemOut] = []
    for idx, it in enumerate(manifest.get("items") or [], start=1):
        ikey = str(it.get("item_key") or "")
        sid = int(it["sticker_id"]) if it.get("sticker_id") is not None else None
        remote = item_map.get(ikey) or {}
        items_out.append(
            PackItemOut(
                item_key=ikey,
                sticker_id=sid,
                order=int(it.get("order") or idx),
                webm_path=str(it.get("webm_path") or ""),
                media_url=f"/api/v1/media/stickers/{sid}?kind=webm" if sid is not None else None,
                emoji_list=_loads_list(it.get("emoji_list")),
                keywords=_loads_list(it.get("keywords")),
                caption=str(it.get("caption") or ""),
                reviewed=bool(it.get("reviewed", False)),
                excluded=bool(it.get("excluded", False)),
                ai_emoji_list=_loads_list(it.get("ai_emoji_list")),
                ai_keywords=_loads_list(it.get("ai_keywords")),
                ai_caption=str(it.get("ai_caption") or ""),
                remote_status=str(remote.get("status") or "pending"),
                tg_file_id=str(remote.get("tg_file_id") or ""),
            )
        )
    items_out.sort(key=lambda x: (x.order, x.item_key))

    return PackDetailResponse(
        pack=summary,
        cover_item_key=str(pack_cfg.get("cover_item_key") or "") or None,
        items=items_out,
        remote_pack=entry["db_pack"],
        manifest_metadata={
            k: v
            for k, v in pack_cfg.items()
            if k not in ("bot_token",)
        },
    )


def _mark_stale_for_pack_entry(
    settings: BackendSettings,
    entry: dict[str, Any],
    *,
    reason: str,
    actor: str,
) -> list[str]:
    summary: PackSummary = entry["summary"]
    identifiers: list[str] = []
    for ident in (
        summary.short_name,
        summary.base_slug,
        summary.manifest_path,
        *(str(v.get("short_name") or "") for v in entry["volumes"]),
    ):
        clean = ident.strip()
        if clean and clean not in identifiers:
            identifiers.append(clean)

    stale_keys: list[str] = []
    seen: set[str] = set()
    with write_tx(settings.catalog_db) as conn:
        for ident in identifiers:
            for dk in mark_drafts_stale_for_pack(conn, ident, reason=reason):
                if dk not in seen:
                    seen.add(dk)
                    stale_keys.append(dk)
                    post = get_channel_post_row(conn, dk)
                    cur_status = str(post.get("status") or "draft") if post else "draft"
                    add_review_event(
                        conn,
                        draft_key=dk,
                        event_type="pack_updated",
                        from_status=cur_status,
                        to_status=cur_status,
                        feedback=reason,
                        scope="pack_items",
                        actor=actor,
                        payload={"pack_id": summary.pack_id},
                    )
    return stale_keys


def patch_pack_items(
    settings: BackendSettings,
    pack_id: str,
    req: PackItemsPatchRequest,
    *,
    actor: str = "user",
) -> PackItemsPatchResponse:
    entry = _find_pack_entry(settings, pack_id)
    mpath: Path = entry["manifest_path"]
    manifest: dict[str, Any] = entry["manifest"]
    pack_cfg = manifest.setdefault("pack", {})

    updated_count = 0
    if req.title is not None:
        pack_cfg["title"] = req.title.strip()
        updated_count += 1
    if req.cover_item_key is not None:
        pack_cfg["cover_item_key"] = req.cover_item_key.strip()
        updated_count += 1

    items_by_key = {str(it.get("item_key") or ""): it for it in (manifest.get("items") or [])}
    missing_keys: list[str] = []
    for patch in req.items:
        target = items_by_key.get(patch.item_key)
        if target is None:
            missing_keys.append(patch.item_key)
            continue
        if patch.order is not None:
            target["order"] = int(patch.order)
        if patch.emoji_list is not None:
            target["emoji_list"] = normalize_emoji_list(patch.emoji_list)
        if patch.keywords is not None:
            target["keywords"] = normalize_keywords(patch.keywords)
        if patch.caption is not None:
            target["caption"] = patch.caption.strip()[:80]
        if patch.reviewed is not None:
            target["reviewed"] = bool(patch.reviewed)
        if patch.excluded is not None:
            target["excluded"] = bool(patch.excluded)
        updated_count += 1

    if missing_keys:
        raise HTTPException(
            status_code=status.HTTP_404_NOT_FOUND,
            detail=f"Item key(s) not found in pack '{pack_id}': {', '.join(missing_keys[:10])}",
        )

    manifest["items"] = sorted(
        manifest.get("items") or [],
        key=lambda x: (int(x.get("order") or 0), str(x.get("item_key") or "")),
    )

    sync_manifest_edits(mpath, manifest, db_path=settings.catalog_db)

    stale_keys = _mark_stale_for_pack_entry(
        settings,
        entry,
        reason=f"pack '{pack_id}' items/metadata updated",
        actor=actor,
    )
    refreshed = _find_pack_entry(settings, pack_id)

    return PackItemsPatchResponse(
        pack=refreshed["summary"],
        updated_count=updated_count,
        stale_draft_keys=stale_keys,
    )


def _sync_version(settings: BackendSettings, conn: Any, entry: dict[str, Any], options: dict[str, bool],
                  *, frozen: Path | None = None) -> str:
    """Bind the full local plan, including prior sync state which drives update/delete decisions."""
    path = entry["manifest_path"]
    manifest_hash = ledger.manifest_digest(settings, path)
    manifest = load_manifest(path)
    if manifest != entry["manifest"]:
        raise HTTPException(409, "Manifest changed; repeat preflight.")
    names = [v["short_name"] for v in entry["volumes"]]
    if not names or not all(names):
        raise HTTPException(409, "Cannot review a sync without a resolved Telegram pack name.")
    versions = []
    for name in names:
        pack = conn.execute("SELECT * FROM tg_packs WHERE pack_name=?", (name,)).fetchone()
        items = conn.execute("SELECT * FROM tg_pack_items WHERE pack_name=? ORDER BY item_key", (name,))
        versions.append([name, dict(pack) if pack else None, [dict(item) for item in items]])
    hashes = []
    for idx, item in enumerate(manifest["items"]):
        if item.get("excluded"):
            continue
        webm = resolve_safe_library_path(item["webm_path"], settings.library_root)
        if webm.suffix.lower() != ".webm" or not 0 < webm.stat().st_size <= 256 * 1024:
            raise ValueError("Invalid WebM.")
        data = webm.read_bytes()
        hashes.append(sha256(data).hexdigest())
        if frozen:
            copy = frozen.parent / f"{idx}.webm"
            copy.write_bytes(data)
            item["webm_path"] = str(copy)
    if frozen:
        # The uploader rewrites its input on completion; never let it overwrite an
        # editor's newer version, nor read mutable WebMs after the job was approved.
        pack = manifest["pack"]
        manifest["pack"] = {key: pack[key] for key in ("base_slug", "title", "bot_username", "cover_item_key", "max_per_pack") if key in pack}
        frozen.write_text(json.dumps(manifest, ensure_ascii=False), encoding="utf-8")
    return ledger.digest([str(path), manifest_hash, hashes, versions, options,
                          os.environ.get("TG_OWNER_USER_ID", "")])


def _sync_target(entry: dict[str, Any]) -> str:
    return entry["summary"].pack_id.lower()


def sync_pack(settings: BackendSettings, job_manager: JobManager, pack_id: str,
              req: PackSyncRequest, *, actor: str = "user") -> PackSyncResponse:
    require_execute_confirmation(req.execute, req.confirm, action_name="sync pack to Telegram")
    if not req.execute and req.confirm:
        raise HTTPException(400, "Review with execute=false and confirm=false first.")
    entry = _find_pack_entry(settings, pack_id)
    mpath = entry["manifest_path"]
    target = _sync_target(entry)
    options = req.model_dump(exclude={"execute", "confirm", "preflight_id"})
    with write_tx(settings.catalog_db) as conn:
        if not conn.in_transaction:
            conn.execute("BEGIN IMMEDIATE")
        conn.execute("""DELETE FROM remote_approvals WHERE kind='sync' AND target=? AND phase='queued'
                      AND (expires_at<=? OR preflight_id IN (SELECT json_extract(params_json,'$.preflight_id')
                          FROM jobs WHERE status IN ('cancelled','failed') AND action='sync_packs'))""",
                     (target, time.time()))
        ledger.check_available(conn, "sync", target)
        if not req.execute:
            ledger.record_check(conn, "sync", target, actor, "")
        try:
            fingerprint = _sync_version(settings, conn, entry, options)
        except (OSError, ValueError, KeyError) as exc:
            if req.execute:
                raise HTTPException(409, "Sync inputs missing or changed.") from exc
            return PackSyncResponse(pack_id=pack_id, dry_run=True, executed=False, valid=False,
                                    warnings=["Manifest or active WebM missing, unsafe or invalid."])
        if req.execute:
            pid = ledger.consume(conn, "sync", target, actor, fingerprint, req.preflight_id)

    if not req.execute:
        res = sync_manifest_to_telegram(mpath, client=None, owner_user_id=None, db_path=settings.catalog_db,
                                        execute=False, **options)
        valid = res.get("ok") is True and not res.get("errors") and (
            [v.get("short_name") for v in res.get("volumes", [])] == [v["short_name"] for v in entry["volumes"]]
        )
        pid = None
        if valid:
            with write_tx(settings.catalog_db) as conn:
                if _sync_version(settings, conn, entry, options) != fingerprint:
                    raise HTTPException(409, "Sync inputs changed during preflight.")
                pid = ledger.record_check(conn, "sync", target, actor, fingerprint)
        return PackSyncResponse(pack_id=pack_id, dry_run=True, executed=False, valid=valid,
                                preflight_id=pid, summary=res if valid else {"ok": False},
                                warnings=list(res.get("errors") or []))
    try:
        job = job_manager.submit_job(stage="pack", action="sync_packs", requires_gpu=False,
            params={"manifest_path": str(mpath), "pack_id": target, "preflight_id": pid, "execute": True, **options})
    except Exception:
        with write_tx(settings.catalog_db) as conn:
            conn.execute("DELETE FROM remote_approvals WHERE preflight_id=? AND phase='queued'", (pid,))
        raise
    return PackSyncResponse(pack_id=pack_id, dry_run=False, executed=True, valid=True,
                            summary={"queued": True, "manifest_path": str(mpath)}, job=job)


class _SingleAttemptBot(TelegramStickerBotClient):
    """Latch transport failures even when the resumable CLI catches them per item."""
    uncertain = False

    def call_method(self, method: str, **kwargs: Any) -> Any:
        if self.uncertain:
            raise RuntimeError(ledger.UNCERTAIN)
        try:
            result = super().call_method(method, **kwargs)
            if not method.startswith("get") and result is not True:
                raise RuntimeError(ledger.UNCERTAIN)
            return result
        except Exception:
            if not method.startswith("get"):
                self.uncertain = True
            raise


def execute_approved_sync(settings: BackendSettings, params: dict[str, Any], progress_cb: Any,
                          cancel_event: Any) -> dict[str, Any]:
    """Worker gate: queued params alone are never authority to perform a write."""
    target, pid = params.get("pack_id"), params.get("preflight_id")
    if not target or not pid or params.get("execute") is not True:
        raise ValueError("Missing sync approval.")
    target = str(target).lower()
    defaults = {
        "sync_updates": True,
        "require_reviewed": False,
        "upload_thumbnail": False,
        "skip_ffprobe": False,
    }
    options = {k: bool(params.get(k, default)) for k, default in defaults.items()}
    entry = _find_pack_entry(settings, target)
    requested_manifest = params.get("manifest_path")
    if (
        not requested_manifest
        or Path(str(entry["manifest_path"])).resolve() != Path(str(requested_manifest)).resolve()
        or _sync_target(entry) != target
    ):
        raise ValueError("Sync target changed.")
    inbox = settings.library_root.resolve() / "_inbox"
    if inbox.resolve() != inbox:
        raise ValueError("Unsafe workspace.")
    inbox.mkdir(exist_ok=True)
    with TemporaryDirectory(dir=inbox) as temp:
        frozen = Path(temp) / "reviewed.json"
        progress_cb(0, 1, "Checking reviewed pack")
        with write_tx(settings.catalog_db) as conn:
            if not conn.in_transaction:
                conn.execute("BEGIN IMMEDIATE")
            fingerprint = _sync_version(settings, conn, entry, options, frozen=frozen)
            if cancel_event.is_set() or not conn.execute("""UPDATE remote_approvals SET phase='sending'
                WHERE kind='sync' AND target=? AND preflight_id=? AND phase='queued'
                AND fingerprint=? AND expires_at>?""", (target, pid, fingerprint, time.time())).rowcount:
                raise ValueError("Missing, expired or changed sync approval.")
        if cancel_event.is_set():
            with write_tx(settings.catalog_db) as conn:
                conn.execute("DELETE FROM remote_approvals WHERE preflight_id=? AND phase='sending'", (pid,))
            raise ValueError("Sync cancelled before any Telegram write.")
        token = os.environ.get("TG_BOT_TOKEN", "").strip()
        owner = os.environ.get("TG_OWNER_USER_ID", "")
        bot = _SingleAttemptBot(token, max_retries=1) if token else None
        ok = False
        definite_failure = ""
        res: dict[str, Any] = {}
        try:
            res = sync_manifest_to_telegram(frozen, client=bot, owner_user_id=int(owner) if owner.isdigit() else None,
                                           bot_username=_effective_bot_username(entry["manifest"]),
                                           db_path=settings.catalog_db, execute=True, **options)
            errors = [str(e) for e in (res.get("errors") or []) if str(e).strip()]
            if errors:
                # upload_tg reports pre-send validation/configuration failures via
                # non-empty errors; no Telegram write happened, so release the claim.
                definite_failure = "; ".join(errors)
            elif res.get("ok") is True and not (bot and bot.uncertain):
                ok = True
        except Exception:
            definite_failure = ""
        finally:
            with write_tx(settings.catalog_db) as conn:
                # Restore durable ledger paths; the CLI records paths of its immutable inputs.
                conn.execute("UPDATE tg_packs SET manifest_path=? WHERE manifest_path=?",
                             (str(entry["manifest_path"]), str(frozen)))
                for i, item in enumerate(entry["manifest"]["items"]):
                    if not item.get("excluded"):
                        conn.execute("UPDATE tg_pack_items SET webm_path=? WHERE webm_path=?",
                                     (item["webm_path"], str(frozen.parent / f"{i}.webm")))
                if ok or definite_failure:
                    conn.execute("DELETE FROM remote_approvals WHERE preflight_id=?", (pid,))
                else:
                    conn.execute("UPDATE remote_approvals SET phase='uncertain' WHERE preflight_id=?", (pid,))
        if not ok:
            if definite_failure:
                raise RuntimeError(f"Sync failed before any Telegram write: {definite_failure}")
            raise RuntimeError(ledger.UNCERTAIN)
        progress_cb(1, 1, "Pack sync complete")
        return {"ok": True, "execute": True, "results": [res]}


def reconcile_sync(settings: BackendSettings, pack_id: str, req: ReconcilePackRequest, *, actor: str) -> None:
    if not (req.confirm and req.checked):
        raise HTTPException(400, "Confirm remote pack verification first.")
    target = _sync_target(_find_pack_entry(settings, pack_id))
    with write_tx(settings.catalog_db) as conn:
        if not conn.execute("DELETE FROM remote_approvals WHERE kind='sync' AND target=? AND phase='uncertain'",
                            (target,)).rowcount:
            raise HTTPException(409, "No uncertain sync for this pack.")
        add_review_event(conn, draft_key=f"pack:{target}", event_type="sync_reconciled", actor=actor)


def export_packs_csv_text(
    settings: BackendSettings,
    *,
    artist: str | None = None,
    character: str | None = None,
) -> str:
    records = collect_overview_records(
        library_root=settings.library_root,
        db_path=settings.catalog_db,
        artist=artist,
        character=character,
        include_collections=True,
    )
    fieldnames = [
        "title",
        "short_name",
        "pack_url",
        "artist_name",
        "character_name",
        "variant",
        "version",
        "volume_index",
        "total_volumes",
        "sticker_count",
        "uploaded_count",
        "failed_count",
        "status",
        "manifest_path",
    ]
    buf = io.StringIO()
    writer = csv.DictWriter(buf, fieldnames=fieldnames)
    writer.writeheader()
    for rec in records:
        writer.writerow({k: rec.get(k, "") for k in fieldnames})
    return buf.getvalue()


def _row_to_sticker_out(row: dict[str, Any]) -> StickerOut:
    sid = int(row["sticker_id"]) if row.get("sticker_id") is not None else None
    item_key = str(row.get("item_key") or (f"sid:{sid}" if sid is not None else ""))
    webm_path = str(row.get("webm_path") or row.get("conv_output_path") or "")
    raw_path = str(row.get("local_path") or "")
    kf_path = str(row.get("keyframes_path") or "")

    media_urls = StickerMediaUrls(
        webm_url=f"/api/v1/media/stickers/{sid}?kind=webm" if (sid is not None and webm_path) else None,
        raw_url=f"/api/v1/media/stickers/{sid}?kind=raw" if (sid is not None and raw_path) else None,
        keyframe_url=f"/api/v1/media/stickers/{sid}?kind=keyframe" if (sid is not None and kf_path) else None,
    )
    return StickerOut(
        item_key=item_key,
        sticker_id=sid,
        artist_name=str(row.get("artist_name") or ""),
        character_name=str(row.get("character_name") or ""),
        version=str(row.get("version") or ""),
        work_minor=str(row.get("work_minor") or ""),
        action_desc=str(row.get("action_desc") or ""),
        emotion=str(row.get("emotion") or ""),
        webm_path=webm_path,
        raw_path=raw_path,
        media_urls=media_urls,
        emoji_list=_loads_list(row.get("emoji_list")),
        keywords=_loads_list(row.get("keywords")),
        caption=str(row.get("caption") or ""),
        ai_emoji_list=_loads_list(row.get("ai_emoji_list")),
        ai_keywords=_loads_list(row.get("ai_keywords")),
        ai_caption=str(row.get("ai_caption") or ""),
        reviewed=bool(row.get("reviewed") or 0),
        excluded=bool(row.get("excluded") or 0),
        updated_at=str(row.get("tag_updated_at") or row.get("updated_at") or ""),
    )


def list_stickers(
    settings: BackendSettings,
    *,
    artist: str | None = None,
    character: str | None = None,
    version: str | None = None,
    reviewed: bool | None = None,
    limit: int = 50,
    offset: int = 0,
) -> StickerListResponse:
    conn = connect_backend_db(settings.catalog_db)
    try:
        clauses = ["s.is_duplicate = 0"]
        params: list[Any] = []
        if artist:
            clauses.append("s.artist_name = ?")
            params.append(artist)
        if character:
            clauses.append("s.character_name = ?")
            params.append(character)
        if version:
            clauses.append("s.version = ?")
            params.append(version)
        if reviewed is not None:
            clauses.append("COALESCE(t.reviewed, 0) = ?")
            params.append(1 if reviewed else 0)

        where = f"WHERE {' AND '.join(clauses)}"
        from_sql = """
            FROM stickers s
            LEFT JOIN conversions c ON c.sticker_id = s.sticker_id
            LEFT JOIN sticker_tags t ON t.item_key = ('sid:' || s.sticker_id)
        """
        total_row = conn.execute(f"SELECT COUNT(*) AS cnt {from_sql} {where}", params).fetchone()
        total = int(total_row["cnt"]) if total_row else 0

        rows = conn.execute(
            f"""
            SELECT
                COALESCE(t.item_key, 'sid:' || s.sticker_id) AS item_key,
                s.sticker_id,
                s.artist_name,
                s.character_name,
                s.version,
                s.work_minor,
                s.action_desc,
                s.emotion,
                s.local_path,
                s.updated_at,
                c.output_path AS conv_output_path,
                t.webm_path,
                t.keyframes_path,
                t.emoji_list,
                t.keywords,
                t.caption,
                t.ai_emoji_list,
                t.ai_keywords,
                t.ai_caption,
                t.reviewed,
                t.excluded,
                t.updated_at AS tag_updated_at
            {from_sql}
            {where}
            ORDER BY s.sticker_id ASC
            LIMIT ? OFFSET ?
            """,
            [*params, max(1, min(limit, 500)), max(0, offset)],
        ).fetchall()
        items = [_row_to_sticker_out(dict(r)) for r in rows]
    finally:
        conn.close()

    return StickerListResponse(items=items, total=total, limit=limit, offset=offset)


def patch_sticker_tags(
    settings: BackendSettings,
    item_key: str,
    req: StickerTagPatchRequest,
    *,
    actor: str = "user",
) -> StickerTagPatchResponse:
    norm_key = item_key.strip()
    if norm_key.isdigit():
        norm_key = f"sid:{norm_key}"

    sid: int | None = None
    if norm_key.startswith("sid:") and norm_key[4:].isdigit():
        sid = int(norm_key[4:])

    with write_tx(settings.catalog_db) as conn:
        tag_row = conn.execute("SELECT * FROM sticker_tags WHERE item_key = ?", (norm_key,)).fetchone()
        sticker_row = (
            conn.execute(
                """
                SELECT s.*, c.output_path AS conv_output_path
                FROM stickers s
                LEFT JOIN conversions c ON c.sticker_id = s.sticker_id
                WHERE s.sticker_id = ?
                """,
                (sid,),
            ).fetchone()
            if sid is not None
            else None
        )

        if tag_row is None and sticker_row is None:
            raise HTTPException(
                status_code=status.HTTP_404_NOT_FOUND,
                detail=f"Sticker '{item_key}' not found.",
            )

        existing = dict(tag_row) if tag_row is not None else {}
        sdict = dict(sticker_row) if sticker_row is not None else {}

        emojis = (
            normalize_emoji_list(req.emoji_list)
            if req.emoji_list is not None
            else _loads_list(existing.get("emoji_list"))
        )
        keywords = (
            normalize_keywords(req.keywords)
            if req.keywords is not None
            else _loads_list(existing.get("keywords"))
        )
        caption = (
            req.caption.strip()[:80]
            if req.caption is not None
            else str(existing.get("caption") or "")
        )
        reviewed = bool(req.reviewed) if req.reviewed is not None else bool(existing.get("reviewed") or 0)
        excluded = bool(req.excluded) if req.excluded is not None else bool(existing.get("excluded") or 0)

        webm_str = str(existing.get("webm_path") or sdict.get("conv_output_path") or "")
        kf_str = str(existing.get("keyframes_path") or "")

        upsert_sticker_tag(
            conn,
            item_key=norm_key,
            sticker_id=sid if sid is not None else existing.get("sticker_id"),
            webm_path=Path(webm_str) if webm_str else Path(norm_key),
            webm_sha256=str(existing.get("webm_sha256") or ""),
            keyframes_path=Path(kf_str) if kf_str else None,
            emoji_list=emojis,
            keywords=keywords,
            caption=caption,
            reviewed=reviewed,
            excluded=excluded,
        )

        refreshed = conn.execute(
            """
            SELECT
                t.item_key,
                COALESCE(t.sticker_id, s.sticker_id) AS sticker_id,
                s.artist_name,
                s.character_name,
                s.version,
                s.work_minor,
                s.action_desc,
                s.emotion,
                s.local_path,
                s.updated_at,
                c.output_path AS conv_output_path,
                t.webm_path,
                t.keyframes_path,
                t.emoji_list,
                t.keywords,
                t.caption,
                t.ai_emoji_list,
                t.ai_keywords,
                t.ai_caption,
                t.reviewed,
                t.excluded,
                t.updated_at AS tag_updated_at
            FROM sticker_tags t
            LEFT JOIN stickers s ON s.sticker_id = t.sticker_id
            LEFT JOIN conversions c ON c.sticker_id = t.sticker_id
            WHERE t.item_key = ?
            """,
            (norm_key,),
        ).fetchone()
        assert refreshed is not None
        sticker_out = _row_to_sticker_out(dict(refreshed))

    # Cascade tag edits to any local manifest containing this item_key and mark dependent drafts stale
    stale_keys: list[str] = []
    seen_stale: set[str] = set()
    for entry in _load_pack_entries(settings):
        manifest = entry["manifest"]
        matched = False
        for it in manifest.get("items") or []:
            if str(it.get("item_key") or "") == norm_key:
                it["emoji_list"] = emojis
                it["keywords"] = keywords
                it["caption"] = caption
                it["reviewed"] = reviewed
                it["excluded"] = excluded
                matched = True
        if matched:
            sync_manifest_edits(entry["manifest_path"], manifest, db_path=settings.catalog_db)
            for dk in _mark_stale_for_pack_entry(
                settings,
                entry,
                reason=f"sticker '{norm_key}' tags updated",
                actor=actor,
            ):
                if dk not in seen_stale:
                    seen_stale.add(dk)
                    stale_keys.append(dk)

    return StickerTagPatchResponse(sticker=sticker_out, stale_draft_keys=stale_keys)
