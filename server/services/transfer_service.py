"""Private, resumable chunk staging for manual sticker ingestion."""

from __future__ import annotations

from dataclasses import dataclass
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import threading
import time
from typing import Any

from collect.manual_ingest import UploadedFilePayload, ingest_uploaded_files

DEFAULT_CHUNK_BYTES = 256 * 1024
DEFAULT_MAX_FILE_BYTES = 50 * 1024 * 1024
DEFAULT_MAX_BATCH_BYTES = 100 * 1024 * 1024
DEFAULT_TTL_SECONDS = 24 * 60 * 60
_SAFE_ID = re.compile(r"^[a-f0-9]{48}$")


class TransferError(ValueError):
    def __init__(self, message: str, status: int = 400):
        super().__init__(message)
        self.status = status


@dataclass(frozen=True)
class TransferConfig:
    library_root: Path
    db_path: Path
    chunk_bytes: int = DEFAULT_CHUNK_BYTES
    max_file_bytes: int = DEFAULT_MAX_FILE_BYTES
    max_batch_bytes: int = DEFAULT_MAX_BATCH_BYTES
    ttl_seconds: int = DEFAULT_TTL_SECONDS


class TransferService:
    """Transfer state is private per authenticated actor, re-openable and range-checkable."""

    def __init__(self, config: TransferConfig):
        self.config = config
        self.root = (config.library_root / "_inbox" / ".transfers").resolve()
        self.root.mkdir(parents=True, exist_ok=True)
        self._lock = threading.RLock()

    def _directory(self, transfer_id: str, actor: str) -> Path:
        if not _SAFE_ID.fullmatch(transfer_id):
            raise TransferError("Transfer not found.", 404)
        actor_key = hashlib.sha256(actor.encode("utf-8")).hexdigest()
        directory = (self.root / actor_key / transfer_id).resolve()
        if not directory.is_relative_to(self.root):
            raise TransferError("Transfer not found.", 404)
        return directory

    def _load(self, transfer_id: str, actor: str) -> tuple[Path, dict[str, Any]]:
        directory = self._directory(transfer_id, actor)
        state_path = directory / "state.json"
        try:
            state = json.loads(state_path.read_text(encoding="utf-8"))
        except (OSError, ValueError):
            raise TransferError("Transfer not found.", 404) from None
        if state.get("actor") != hashlib.sha256(actor.encode("utf-8")).hexdigest():
            raise TransferError("Transfer not found.", 404)
        if time.time() - float(state.get("created", 0)) > self.config.ttl_seconds:
            self._remove(directory)
            raise TransferError("Transfer expired.", 410)
        return directory, state

    def _save(self, directory: Path, state: dict[str, Any]) -> None:
        tmp = directory / "state.json.tmp"
        tmp.write_text(json.dumps(state, ensure_ascii=False), encoding="utf-8")
        os.replace(tmp, directory / "state.json")

    @staticmethod
    def _remove(directory: Path) -> None:
        for path in directory.iterdir() if directory.exists() else ():
            if path.is_dir():
                TransferService._remove(path)
            else:
                path.unlink(missing_ok=True)
        directory.rmdir() if directory.exists() else None

    def create(self, actor: str, files: list[dict[str, Any]], options: dict[str, Any]) -> dict[str, Any]:
        if not files or len(files) > 500:
            raise TransferError("Choose between 1 and 500 files.")
        total = 0
        clean_files = []
        for raw in files:
            name = str(raw.get("filename") or "upload").replace("\\", "/").rsplit("/", 1)[-1]
            size = raw.get("size")
            sha = str(raw.get("sha256") or "").lower()
            if not name or isinstance(size, bool) or not isinstance(size, int) or size <= 0:
                raise TransferError("Each file needs a name and positive integer size.")
            if size > self.config.max_file_bytes:
                raise TransferError("File exceeds 50 MiB.", 413)
            if re.fullmatch(r"[a-f0-9]{64}", sha) is None:
                raise TransferError("Each file needs a valid SHA-256.")
            total += size
            if total > self.config.max_batch_bytes:
                raise TransferError("Upload batch exceeds its configured limit.", 413)
            clean_files.append({"filename": name, "size": size, "sha256": sha})
        transfer_id = secrets.token_hex(24)
        directory = self._directory(transfer_id, actor)
        directory.mkdir(parents=True, exist_ok=False)
        actor_key = hashlib.sha256(actor.encode("utf-8")).hexdigest()
        state = {
            "actor": actor_key,
            "created": time.time(),
            "files": clean_files,
            "options": options,
            "complete": False,
        }
        self._save(directory, state)
        return {"transfer_id": transfer_id, "chunk_bytes": self.config.chunk_bytes,
                "offsets": [0] * len(clean_files)}

    def status(self, transfer_id: str, actor: str) -> dict[str, Any]:
        with self._lock:
            directory, state = self._load(transfer_id, actor)
            offsets = []
            for index, item in enumerate(state["files"]):
                path = directory / f"{index}.part"
                offset = path.stat().st_size if path.exists() else 0
                if offset > item["size"]:
                    raise TransferError("Stored upload exceeds declared size.", 409)
                offsets.append(offset)
            return {"transfer_id": transfer_id, "chunk_bytes": self.config.chunk_bytes,
                    "offsets": offsets, "complete": bool(state.get("complete", False))}

    def append(self, transfer_id: str, actor: str, index: int, offset: int, chunk: bytes) -> dict[str, int]:
        with self._lock:
            directory, state = self._load(transfer_id, actor)
            files = state["files"]
            if not 0 <= index < len(files):
                raise TransferError("File index not found.", 404)
            if state.get("complete"):
                raise TransferError("Transfer already completed.", 409)
            if not chunk or len(chunk) > self.config.chunk_bytes:
                raise TransferError("Chunk size is empty or exceeds the configured limit.", 413)
            item = files[index]
            path = directory / f"{index}.part"
            current = path.stat().st_size if path.exists() else 0
            if offset != current:
                return {"offset": current, "accepted": 0}
            if current + len(chunk) > item["size"]:
                raise TransferError("Chunk exceeds the declared file size.", 413)
            with path.open("ab") as stream:
                stream.write(chunk)
                stream.flush()
                os.fsync(stream.fileno())
            return {"offset": current + len(chunk), "accepted": len(chunk)}

    def complete(self, transfer_id: str, actor: str) -> dict[str, Any]:
        with self._lock:
            directory, state = self._load(transfer_id, actor)
            if state.get("complete"):
                return state["result"]
            payloads = []
            for index, item in enumerate(state["files"]):
                path = directory / f"{index}.part"
                if not path.is_file() or path.stat().st_size != item["size"]:
                    raise TransferError("Upload is incomplete.", 409)
                digest = hashlib.sha256(path.read_bytes()).hexdigest()
                if not secrets.compare_digest(digest, item["sha256"]):
                    raise TransferError(f"SHA-256 mismatch for file {index}.", 422)
                payloads.append(UploadedFilePayload(item["filename"], path.read_bytes()))
            options = state["options"]
            result = ingest_uploaded_files(payloads, db_path=self.config.db_path,
                library_root=self.config.library_root, artist=options.get("artist", "manual"),
                character=options.get("character", "general"), work=options.get("work", "custom"),
                work_minor=options.get("work_minor", "uploads"), work_major=options.get("work_major", "custom"),
                version=options.get("version", ""), collection_name=options.get("collection_name"),
                keep_duplicates=bool(options.get("keep_duplicates", False)),
                max_file_bytes=self.config.max_file_bytes)
            state["complete"] = True
            state["result"] = result
            self._save(directory, state)
            return result

    def delete(self, transfer_id: str, actor: str) -> None:
        with self._lock:
            directory, _ = self._load(transfer_id, actor)
            self._remove(directory)
