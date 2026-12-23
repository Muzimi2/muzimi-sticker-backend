"""CLI entrypoint for running the FastAPI backend (`uv run python -m server`) or exporting OpenAPI."""

from __future__ import annotations

import argparse
import json
from pathlib import Path
import sys

import uvicorn

from server.app import create_app
from server.config import BackendSettings, load_settings


def _build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="python -m server",
        description="Run the @muzimi2 Telegram sticker pure-backend FastAPI service or export OpenAPI schema.",
    )
    parser.add_argument("--host", help="Bind host override (default from BACKEND_HOST / 127.0.0.1)")
    parser.add_argument("--port", type=int, help="Bind port override (default from BACKEND_PORT / 8000)")
    parser.add_argument(
        "--export-openapi",
        metavar="PATH",
        help="Write OpenAPI 3.1 schema JSON to PATH and exit without starting the server or touching .env/SQLite.",
    )
    return parser


def export_openapi_schema(output_path: Path) -> Path:
    """Generate and write the OpenAPI JSON schema cleanly without secrets or background workers."""
    safe_settings = BackendSettings(
        backend_host="127.0.0.1",
        backend_port=8000,
        api_bearer_token="",
        api_bearer_tokens="",
        llm_copy_api_key="",
        vlm_api_key="",
    )
    app = create_app(safe_settings)
    schema = app.openapi()
    output_path.parent.mkdir(parents=True, exist_ok=True)
    output_path.write_text(json.dumps(schema, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    # Shut down idle executors immediately so the process exits cleanly.
    app.state.job_manager.shutdown(wait=False)
    return output_path


def main(argv: list[str] | None = None) -> int:
    args = _build_parser().parse_args(argv)

    if args.export_openapi:
        out = export_openapi_schema(Path(args.export_openapi))
        print(f"Exported OpenAPI schema -> {out}")
        return 0

    overrides = {}
    if args.host:
        overrides["backend_host"] = args.host
    if args.port:
        overrides["backend_port"] = args.port

    settings = load_settings(**overrides)
    try:
        app = create_app(settings)
    except ValueError as exc:
        print(f"Configuration security error: {exc}", file=sys.stderr)
        return 2

    uvicorn.run(
        app,
        host=settings.backend_host,
        port=settings.backend_port,
        proxy_headers=settings.trust_proxy_headers,
        timeout_keep_alive=600,
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
