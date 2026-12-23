"""Safe local .env loader and secret redaction utilities.

Secrets are loaded strictly into process memory and must never be printed,
logged, or serialized into manifests, HTML, or SQLite.
"""

from __future__ import annotations

import os
from pathlib import Path

from shared.paths import PROJECT_ROOT


def load_dotenv(env_path: Path | None = None, *, override: bool = False) -> bool:
    """Load KEY=VALUE pairs from local .env file without logging values.

    Returns True if the file existed and was parsed.
    """
    path = env_path or (PROJECT_ROOT / ".env")
    if not path.is_file():
        return False

    for raw_line in path.read_text(encoding="utf-8").splitlines():
        line = raw_line.strip()
        if not line or line.startswith("#"):
            continue
        if line.startswith("export "):
            line = line[7:].strip()
        if "=" not in line:
            continue
        key, value = line.split("=", 1)
        key = key.strip()
        value = value.strip()
        if not key:
            continue
        if len(value) >= 2 and value[0] == value[-1] and value[0] in ("'", '"'):
            value = value[1:-1]
        if override or key not in os.environ or not os.environ[key]:
            os.environ[key] = value
    return True


def redact_secret(text: str, *secrets: str | None) -> str:
    """Replace any occurrence of non-empty secrets in error/log strings."""
    cleaned = text
    for secret in secrets:
        if secret:
            cleaned = cleaned.replace(secret, "***REDACTED***")
    return cleaned
