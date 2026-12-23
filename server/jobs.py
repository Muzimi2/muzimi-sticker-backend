"""SQLite-persisted async JobManager with GPU serialization and SSE fan-out."""

from __future__ import annotations

import asyncio
from collections import defaultdict
from concurrent.futures import Future, ThreadPoolExecutor
import logging
from pathlib import Path
import threading
from typing import Any, AsyncIterator, Callable
import uuid

from fastapi import HTTPException, Request, status

from server.db import (
    append_job_event,
    connect_backend_db,
    create_job_row,
    get_job_row,
    list_job_events,
    list_job_rows,
    mark_interrupted_jobs,
    update_job_row,
    write_tx,
)
from server.schemas import JobOut

logger = logging.getLogger(__name__)

JobRecord = JobOut
ProgressCallback = Callable[[int, int, str], None]
JobHandler = Callable[[dict[str, Any], ProgressCallback, threading.Event], dict[str, Any]]
SecretRedactor = Callable[[str], str]

TERMINAL_JOB_STATUSES = frozenset({"succeeded", "failed", "cancelled"})


class JobCancelledError(Exception):
    """Raised by a job handler when cooperative cancellation is triggered."""


class JobManager:
    """Thread-pool backed async job runner with SQLite persistence and GPU mutex.

    - CPU/IO jobs run on a bounded `ThreadPoolExecutor(max_workers=2)`.
    - GPU jobs (`requires_gpu=True`, e.g., neural upscaling or local ConvNeXt tagging)
      run exclusively on a single-worker GPU executor guarded by a lock so the local
      RTX 4060 (8 GB VRAM) never faces concurrent GPU memory spikes.
    - All state transitions and events are persisted in SQLite (`jobs`, `job_events`)
      and broadcast to live SSE subscribers via thread-safe `asyncio.Queue` fan-out.
    """

    def __init__(
        self,
        db_path: Path,
        *,
        max_cpu_workers: int = 2,
        keepalive_interval_s: float = 15.0,
        secret_redactor: SecretRedactor | None = None,
    ) -> None:
        self.db_path = Path(db_path)
        self.keepalive_interval_s = keepalive_interval_s
        self._secret_redactor = secret_redactor

        self._cpu_executor = ThreadPoolExecutor(
            max_workers=max(1, max_cpu_workers),
            thread_name_prefix="sticker-job-cpu",
        )
        self._gpu_executor = ThreadPoolExecutor(
            max_workers=1,
            thread_name_prefix="sticker-job-gpu",
        )
        self._gpu_lock = threading.Lock()
        self._state_lock = threading.RLock()

        self._gpu_active_job_id: str | None = None
        self._handlers: dict[tuple[str, str], JobHandler] = {}
        self._cancel_events: dict[str, threading.Event] = {}
        self._futures: dict[str, Future[Any]] = {}
        self._subscribers: dict[
            str, list[tuple[asyncio.AbstractEventLoop, asyncio.Queue[dict[str, Any] | None]]]
        ] = defaultdict(list)
        self._shutdown = False

    @property
    def gpu_busy(self) -> bool:
        """Return True while a `requires_gpu=True` job is actively executing."""
        with self._state_lock:
            return self._gpu_active_job_id is not None

    def register_handler(self, stage: str, action: str, fn: JobHandler) -> None:
        """Register a callable `(params, progress_cb, cancel_event) -> dict` for `(stage, action)`."""
        with self._state_lock:
            self._handlers[(stage, action)] = fn

    def has_handler(self, stage: str, action: str) -> bool:
        with self._state_lock:
            return (stage, action) in self._handlers

    def list_registered_handlers(self) -> list[tuple[str, str]]:
        with self._state_lock:
            return sorted(self._handlers.keys())

    def _redact(self, text: str) -> str:
        if self._secret_redactor is not None:
            return self._secret_redactor(text)
        return text

    def recover_interrupted_jobs(self) -> int:
        """Mark leftover `queued`/`running` jobs from a previous process as `failed`."""
        with write_tx(self.db_path) as conn:
            recovered_ids = mark_interrupted_jobs(conn, reason="interrupted by server restart")
        if recovered_ids:
            logger.warning(
                "Recovered %d interrupted job(s) from prior run: %s",
                len(recovered_ids),
                ", ".join(recovered_ids),
            )
        return len(recovered_ids)

    def submit_job(
        self,
        stage: str,
        action: str,
        params: dict[str, Any] | None = None,
        *,
        requires_gpu: bool = False,
    ) -> JobRecord:
        """Persist a queued job and schedule it on the CPU or GPU executor."""
        with self._state_lock:
            if self._shutdown:
                raise RuntimeError("JobManager has already been shut down.")
            handler = self._handlers.get((stage, action))
            if handler is None:
                raise KeyError(f"No job handler registered for ({stage!r}, {action!r}).")

        job_id = uuid.uuid4().hex
        job_params = dict(params or {})

        with write_tx(self.db_path) as conn:
            row = create_job_row(
                conn,
                job_id=job_id,
                stage=stage,
                action=action,
                requires_gpu=requires_gpu,
                params=job_params,
            )
            queued_event = append_job_event(
                conn,
                job_id=job_id,
                event_type="status",
                data={
                    "status": "queued",
                    "stage": stage,
                    "action": action,
                    "requires_gpu": requires_gpu,
                },
            )

        cancel_event = threading.Event()
        executor = self._gpu_executor if requires_gpu else self._cpu_executor

        with self._state_lock:
            self._cancel_events[job_id] = cancel_event
            future = executor.submit(
                self._run_job,
                job_id,
                handler,
                job_params,
                requires_gpu,
                cancel_event,
            )
            self._futures[job_id] = future

        self._broadcast_event(job_id, queued_event)
        return JobRecord.model_validate(row)

    def _emit_event(self, job_id: str, event_type: str, data: dict[str, Any]) -> dict[str, Any]:
        with write_tx(self.db_path) as conn:
            event = append_job_event(conn, job_id=job_id, event_type=event_type, data=data)
        self._broadcast_event(job_id, event)
        return event

    def _broadcast_event(self, job_id: str, event: dict[str, Any] | None) -> None:
        with self._state_lock:
            subscribers = list(self._subscribers.get(job_id, ()))
        if not subscribers:
            return

        def _enqueue(q: asyncio.Queue[dict[str, Any] | None], item: dict[str, Any] | None) -> None:
            try:
                q.put_nowait(item)
            except asyncio.QueueFull:
                try:
                    q.get_nowait()
                except asyncio.QueueEmpty:
                    pass
                try:
                    q.put_nowait(item)
                except asyncio.QueueFull:
                    pass

        for loop, queue in subscribers:
            if loop.is_closed():
                continue
            try:
                loop.call_soon_threadsafe(_enqueue, queue, event)
            except RuntimeError:
                pass

    def _run_job(
        self,
        job_id: str,
        handler: JobHandler,
        params: dict[str, Any],
        requires_gpu: bool,
        cancel_event: threading.Event,
    ) -> None:
        try:
            if cancel_event.is_set():
                with write_tx(self.db_path) as conn:
                    update_job_row(conn, job_id, status="cancelled", set_finished=True)
                    ev = append_job_event(
                        conn,
                        job_id=job_id,
                        event_type="status",
                        data={"status": "cancelled", "message": "Cancelled before execution"},
                    )
                self._broadcast_event(job_id, ev)
                return

            if requires_gpu:
                self._gpu_lock.acquire()
                with self._state_lock:
                    self._gpu_active_job_id = job_id

            try:
                if cancel_event.is_set():
                    with write_tx(self.db_path) as conn:
                        update_job_row(conn, job_id, status="cancelled", set_finished=True)
                        ev = append_job_event(
                            conn,
                            job_id=job_id,
                            event_type="status",
                            data={"status": "cancelled", "message": "Cancelled before execution"},
                        )
                    self._broadcast_event(job_id, ev)
                    return

                with write_tx(self.db_path) as conn:
                    update_job_row(conn, job_id, status="running", set_started=True)
                    start_ev = append_job_event(
                        conn,
                        job_id=job_id,
                        event_type="status",
                        data={"status": "running"},
                    )
                self._broadcast_event(job_id, start_ev)

                def progress_cb(current: int, total: int, message: str = "") -> None:
                    safe_msg = self._redact(str(message))
                    with write_tx(self.db_path) as conn:
                        update_job_row(
                            conn,
                            job_id,
                            progress_current=int(current),
                            progress_total=int(total),
                            progress_message=safe_msg,
                        )
                        prog_ev = append_job_event(
                            conn,
                            job_id=job_id,
                            event_type="progress",
                            data={
                                "current": int(current),
                                "total": int(total),
                                "message": safe_msg,
                            },
                        )
                    self._broadcast_event(job_id, prog_ev)

                result = handler(params, progress_cb, cancel_event)

                if cancel_event.is_set():
                    with write_tx(self.db_path) as conn:
                        update_job_row(
                            conn,
                            job_id,
                            status="cancelled",
                            result=result if isinstance(result, dict) else {},
                            set_finished=True,
                        )
                        cancel_ev = append_job_event(
                            conn,
                            job_id=job_id,
                            event_type="status",
                            data={"status": "cancelled"},
                        )
                    self._broadcast_event(job_id, cancel_ev)
                    return

                result_dict = result if isinstance(result, dict) else {"value": result}
                with write_tx(self.db_path) as conn:
                    update_job_row(
                        conn,
                        job_id,
                        status="succeeded",
                        result=result_dict,
                        set_finished=True,
                    )
                    res_ev = append_job_event(
                        conn,
                        job_id=job_id,
                        event_type="result",
                        data={"status": "succeeded", "result": result_dict},
                    )
                    done_ev = append_job_event(
                        conn,
                        job_id=job_id,
                        event_type="status",
                        data={"status": "succeeded"},
                    )
                self._broadcast_event(job_id, res_ev)
                self._broadcast_event(job_id, done_ev)

            except JobCancelledError as exc:
                msg = self._redact(str(exc) or "Job cancelled")
                with write_tx(self.db_path) as conn:
                    update_job_row(
                        conn,
                        job_id,
                        status="cancelled",
                        error_msg=msg,
                        set_finished=True,
                    )
                    cancel_ev = append_job_event(
                        conn,
                        job_id=job_id,
                        event_type="status",
                        data={"status": "cancelled", "message": msg},
                    )
                self._broadcast_event(job_id, cancel_ev)

            except Exception as exc:
                safe_err = self._redact(f"{type(exc).__name__}: {exc}")
                logger.exception("Job %s failed: %s", job_id, safe_err)
                with write_tx(self.db_path) as conn:
                    update_job_row(
                        conn,
                        job_id,
                        status="failed",
                        error_msg=safe_err,
                        set_finished=True,
                    )
                    err_ev = append_job_event(
                        conn,
                        job_id=job_id,
                        event_type="error",
                        data={"status": "failed", "error_msg": safe_err},
                    )
                    fail_ev = append_job_event(
                        conn,
                        job_id=job_id,
                        event_type="status",
                        data={"status": "failed", "error_msg": safe_err},
                    )
                self._broadcast_event(job_id, err_ev)
                self._broadcast_event(job_id, fail_ev)

            finally:
                if requires_gpu:
                    with self._state_lock:
                        if self._gpu_active_job_id == job_id:
                            self._gpu_active_job_id = None
                    self._gpu_lock.release()
        finally:
            with self._state_lock:
                self._cancel_events.pop(job_id, None)
                self._futures.pop(job_id, None)
            self._broadcast_event(job_id, None)

    def cancel_job(self, job_id: str) -> tuple[JobRecord | None, bool, str]:
        """Request cooperative cancellation of a running job or immediately cancel a queued job."""
        existing = self.get_job(job_id)
        if existing is None:
            return None, False, "Job not found."

        if existing.status in TERMINAL_JOB_STATUSES:
            return existing, False, f"Job is already in terminal state '{existing.status}'."

        with self._state_lock:
            cancel_event = self._cancel_events.get(job_id)
            future = self._futures.get(job_id)
            if cancel_event is not None:
                cancel_event.set()

        if future is not None and future.cancel():
            with write_tx(self.db_path) as conn:
                updated = update_job_row(conn, job_id, status="cancelled", set_finished=True)
                ev = append_job_event(
                    conn,
                    job_id=job_id,
                    event_type="status",
                    data={"status": "cancelled", "message": "Queued job cancelled"},
                )
            with self._state_lock:
                self._cancel_events.pop(job_id, None)
                self._futures.pop(job_id, None)
            self._broadcast_event(job_id, ev)
            self._broadcast_event(job_id, None)
            assert updated is not None
            return JobRecord.model_validate(updated), True, "Queued job cancelled immediately."

        return existing, True, "Cancellation signal sent to running job."

    def get_job(self, job_id: str) -> JobRecord | None:
        conn = connect_backend_db(self.db_path)
        try:
            row = get_job_row(conn, job_id)
        finally:
            conn.close()
        return JobRecord.model_validate(row) if row is not None else None

    def list_jobs(
        self,
        *,
        stage: str | None = None,
        status_filter: str | None = None,
        limit: int = 50,
    ) -> list[JobRecord]:
        conn = connect_backend_db(self.db_path)
        try:
            rows = list_job_rows(conn, stage=stage, status=status_filter, limit=limit)
        finally:
            conn.close()
        return [JobRecord.model_validate(r) for r in rows]

    def active_and_queued_counts(self) -> tuple[int, int]:
        conn = connect_backend_db(self.db_path)
        try:
            running_row = conn.execute("SELECT COUNT(*) AS c FROM jobs WHERE status = 'running'").fetchone()
            queued_row = conn.execute("SELECT COUNT(*) AS c FROM jobs WHERE status = 'queued'").fetchone()
        finally:
            conn.close()
        return (
            int(running_row["c"]) if running_row else 0,
            int(queued_row["c"]) if queued_row else 0,
        )

    async def subscribe(
        self,
        job_id: str,
        *,
        last_event_id: int = 0,
    ) -> AsyncIterator[dict[str, Any]]:
        """Yield persisted `job_events` after `last_event_id`, then live updates until terminal state.

        Yields `{"_keepalive": True}` periodically while idle so SSE proxies stay open.
        """
        loop = asyncio.get_running_loop()
        queue: asyncio.Queue[dict[str, Any] | None] = asyncio.Queue(maxsize=1000)
        entry = (loop, queue)

        with self._state_lock:
            self._subscribers[job_id].append(entry)

        try:
            highest_seen = int(last_event_id)
            conn = connect_backend_db(self.db_path)
            try:
                job_row = get_job_row(conn, job_id)
                replayed = list_job_events(conn, job_id, after_event_id=highest_seen)
            finally:
                conn.close()

            for ev in replayed:
                ev_id = int(ev["event_id"])
                if ev_id > highest_seen:
                    highest_seen = ev_id
                    yield ev

            if job_row is None or job_row["status"] in TERMINAL_JOB_STATUSES:
                return

            while True:
                try:
                    item = await asyncio.wait_for(queue.get(), timeout=self.keepalive_interval_s)
                except asyncio.TimeoutError:
                    current_job = self.get_job(job_id)
                    if current_job is None or current_job.status in TERMINAL_JOB_STATUSES:
                        return
                    yield {"_keepalive": True}
                    continue

                if item is None:
                    return

                ev_id = int(item.get("event_id", 0))
                if ev_id <= highest_seen:
                    continue
                highest_seen = ev_id
                yield item

                if item.get("event_type") == "status":
                    ev_status = str(item.get("data", {}).get("status", ""))
                    if ev_status in TERMINAL_JOB_STATUSES:
                        return
        finally:
            with self._state_lock:
                subs = self._subscribers.get(job_id)
                if subs and entry in subs:
                    subs.remove(entry)
                if subs is not None and not subs:
                    self._subscribers.pop(job_id, None)

    def shutdown(self, *, wait: bool = True) -> None:
        """Signal cancellation to active jobs and shut down worker pools."""
        with self._state_lock:
            self._shutdown = True
            for ev in self._cancel_events.values():
                ev.set()
            job_ids = list(self._subscribers.keys())

        for job_id in job_ids:
            self._broadcast_event(job_id, None)

        self._cpu_executor.shutdown(wait=wait, cancel_futures=True)
        self._gpu_executor.shutdown(wait=wait, cancel_futures=True)


def get_job_manager(request: Request) -> JobManager:
    """Retrieve the active `JobManager` from `request.app.state.job_manager`."""
    manager = getattr(request.app.state, "job_manager", None)
    if manager is None:
        raise HTTPException(
            status_code=status.HTTP_500_INTERNAL_SERVER_ERROR,
            detail="JobManager is not initialized on app.state.job_manager.",
        )
    return manager
