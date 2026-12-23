"""Runtime configuration and fail-fast security validation for the FastAPI backend.

Secrets are kept strictly in memory and are never printed, logged, or exposed in
`repr()` or HTTP API responses.
"""

from __future__ import annotations

import logging
import os
from pathlib import Path
import re
from typing import Any, Literal
from uuid import uuid4

from pydantic import AliasChoices, Field
from pydantic_settings import BaseSettings, SettingsConfigDict

from shared.env import load_dotenv
from shared.paths import CATALOG_DB, LIBRARY_ROOT

logger = logging.getLogger(__name__)

LOOPBACK_HOSTS = frozenset({"127.0.0.1", "localhost", "::1"})


class BackendSettings(BaseSettings):
    """Configuration for the local/LAN FastAPI backend service."""

    model_config = SettingsConfigDict(
        extra="ignore",
        populate_by_name=True,
        hide_input_in_errors=True,
    )

    # A loopback-bound tunnel is still a remote deployment. A random fallback
    # prevents two unconfigured services from acquiring the same identity.
    api_remote_enabled: bool = False
    api_instance_id: str = Field(default_factory=lambda: uuid4().hex)
    api_device_tokens: str = Field(default="", repr=False, exclude=True)

    backend_host: str = Field(
        default="127.0.0.1",
        validation_alias=AliasChoices("backend_host", "BACKEND_HOST", "API_HOST"),
    )
    backend_port: int = Field(
        default=8000,
        ge=1,
        le=65535,
        validation_alias=AliasChoices("backend_port", "BACKEND_PORT", "API_PORT"),
    )
    api_auth_mode: str = Field(
        default="",
        validation_alias=AliasChoices("api_auth_mode", "API_AUTH_MODE"),
    )
    api_bearer_token: str = Field(
        default="",
        repr=False,
        validation_alias=AliasChoices("api_bearer_token", "API_BEARER_TOKEN"),
    )
    api_bearer_tokens: str = Field(
        default="",
        repr=False,
        validation_alias=AliasChoices("api_bearer_tokens", "API_BEARER_TOKENS"),
    )
    cors_allow_origins: str = Field(
        default="",
        validation_alias=AliasChoices("cors_allow_origins", "CORS_ALLOW_ORIGINS", "API_CORS_ORIGINS"),
    )
    trust_proxy_headers: bool = Field(
        default=True,
        validation_alias=AliasChoices("trust_proxy_headers", "TRUST_PROXY_HEADERS"),
    )
    library_root: Path = Field(
        default=LIBRARY_ROOT,
        validation_alias=AliasChoices("library_root", "LIBRARY_ROOT"),
    )
    catalog_db: Path = Field(
        default=CATALOG_DB,
        validation_alias=AliasChoices("catalog_db", "CATALOG_DB"),
    )
    tg_channel_id: str = Field(
        default="@muzimi2",
        validation_alias=AliasChoices("tg_channel_id", "TG_CHANNEL_ID"),
    )

    # AI copy-revision LLM settings (fall back to VLM_* environment variables)
    llm_copy_provider: str = Field(
        default="",
        validation_alias=AliasChoices("llm_copy_provider", "LLM_COPY_PROVIDER"),
    )
    llm_copy_model: str = Field(
        default="",
        validation_alias=AliasChoices("llm_copy_model", "LLM_COPY_MODEL"),
    )
    llm_copy_base_url: str = Field(
        default="",
        validation_alias=AliasChoices("llm_copy_base_url", "LLM_COPY_BASE_URL"),
    )
    llm_copy_api_key: str = Field(
        default="",
        repr=False,
        validation_alias=AliasChoices("llm_copy_api_key", "LLM_COPY_API_KEY"),
    )

    vlm_provider: str = Field(
        default="",
        validation_alias=AliasChoices("vlm_provider", "VLM_PROVIDER"),
    )
    vlm_model: str = Field(
        default="",
        validation_alias=AliasChoices("vlm_model", "VLM_MODEL"),
    )
    vlm_base_url: str = Field(
        default="",
        validation_alias=AliasChoices("vlm_base_url", "VLM_BASE_URL"),
    )
    vlm_api_key: str = Field(
        default="",
        repr=False,
        validation_alias=AliasChoices("vlm_api_key", "VLM_API_KEY"),
    )

    @property
    def is_loopback(self) -> bool:
        """Return True if backend_host binds strictly to a loopback interface."""
        return self.backend_host.strip().lower() in LOOPBACK_HOSTS

    @property
    def legacy_tokens(self) -> list[str]:
        """Return legacy unnamed Bearer tokens (deduplicated, order-preserving)."""
        tokens: list[str] = []
        seen: set[str] = set()
        raw_candidates: list[str] = []
        if self.api_bearer_token:
            raw_candidates.append(self.api_bearer_token)
        if self.api_bearer_tokens:
            raw_candidates.extend(self.api_bearer_tokens.split(","))
        for item in raw_candidates:
            tok = item.strip()
            if tok and tok not in seen:
                seen.add(tok)
                tokens.append(tok)
        return tokens

    @property
    def device_tokens(self) -> dict[str, str]:
        """Parse device=token pairs. No device may share its grant with another identity."""
        grants: dict[str, str] = {}
        if not self.api_device_tokens.strip():
            return grants
        used = set(self.legacy_tokens)
        for entry in self.api_device_tokens.split(","):
            name, _, token = entry.strip().partition("=")
            if (
                not re.fullmatch(r"[a-zA-Z0-9_-]{1,48}", name)
                or not re.fullmatch(r"[a-zA-Z0-9._~+/-]+=*", token)
                or name in grants or token in used
            ):
                raise ValueError("API_DEVICE_TOKENS requires unique device=token entries.")
            grants[name] = token
            used.add(token)
        return grants

    @property
    def bearer_tokens(self) -> list[str]:
        return [*self.legacy_tokens, *self.device_tokens.values()]

    @property
    def cors_origins(self) -> list[str]:
        """Return parsed list of allowed CORS origins."""
        if not self.cors_allow_origins:
            return []
        return [origin.strip() for origin in self.cors_allow_origins.split(",") if origin.strip()]

    @property
    def auth_mode(self) -> Literal["bearer", "local-open"]:
        """Return the effective authentication mode."""
        if self.bearer_tokens:
            return "bearer"
        return "local-open"

    @property
    def effective_llm_provider(self) -> str:
        return (self.llm_copy_provider or self.vlm_provider or "").strip()

    @property
    def effective_llm_model(self) -> str:
        return (self.llm_copy_model or self.vlm_model or "").strip()

    @property
    def effective_llm_base_url(self) -> str:
        return (self.llm_copy_base_url or self.vlm_base_url or "").strip()

    @property
    def effective_llm_api_key(self) -> str:
        return (self.llm_copy_api_key or self.vlm_api_key or "").strip()

    @property
    def bot_configured(self) -> bool:
        """Return True if a Telegram Bot API token is present in the environment."""
        return bool(os.environ.get("TG_BOT_TOKEN", "").strip())

    @property
    def llm_configured(self) -> bool:
        """Return True if an LLM/VLM API key is configured for AI copy revision."""
        return bool(self.effective_llm_api_key)

    def secret_values(self) -> tuple[str, ...]:
        """Return non-empty secret strings for log/error redaction (never expose directly)."""
        secrets: list[str] = []
        secrets.extend(self.bearer_tokens)
        for val in (
            self.llm_copy_api_key.strip(),
            self.vlm_api_key.strip(),
            os.environ.get("TG_BOT_TOKEN", "").strip(),
        ):
            if val and val not in secrets:
                secrets.append(val)
        return tuple(secrets)

    def validate_runtime_security(self) -> Literal["bearer", "local-open"]:
        """Enforce fail-fast security rules before the HTTP server starts.

        - Non-loopback bindings MUST have at least one Bearer token configured.
        - Explicit ``API_AUTH_MODE=bearer`` MUST have at least one Bearer token.
        - Loopback bindings without a Bearer token run in ``local-open`` mode with a warning.
        """
        explicit_mode = self.api_auth_mode.strip().lower()
        has_tokens = bool(self.bearer_tokens)
        if explicit_mode not in {"", "bearer", "disabled", "local-open"}:
            raise ValueError("Unknown API_AUTH_MODE.")
        if not re.fullmatch(r"[A-Za-z0-9_-]{1,80}", self.api_instance_id) or self.api_instance_id in self.secret_values():
            raise ValueError("API_INSTANCE_ID must be a non-secret instance identifier.")
        if self.api_remote_enabled:
            if not has_tokens or explicit_mode in {"disabled", "local-open"}:
                raise ValueError("API_REMOTE_ENABLED requires Bearer authentication, including on loopback.")
            if "*" in self.cors_origins:
                raise ValueError("API_REMOTE_ENABLED does not allow wildcard CORS.")

        if explicit_mode == "bearer" and not has_tokens:
            raise ValueError(
                "API_AUTH_MODE=bearer requires API_BEARER_TOKEN or API_BEARER_TOKENS to be set."
            )

        if not self.is_loopback and not has_tokens:
            raise ValueError(
                f"Refusing to start on non-loopback host '{self.backend_host}' without "
                "API_BEARER_TOKEN / API_BEARER_TOKENS configured."
            )

        if not self.is_loopback and explicit_mode in {"disabled", "local-open"}:
            raise ValueError(
                f"Refusing to run with auth disabled on non-loopback host '{self.backend_host}'."
            )

        if not has_tokens:
            logger.warning(
                "Starting backend in 'local-open' auth mode on loopback host %s:%d "
                "(no API_BEARER_TOKEN configured; DO NOT expose to LAN/Internet).",
                self.backend_host,
                self.backend_port,
            )
            return "local-open"

        return "bearer"

    def safe_summary(self) -> dict[str, Any]:
        """Return a non-secret summary safe for logging or diagnostic responses."""
        return {
            "backend_host": self.backend_host,
            "backend_port": self.backend_port,
            "auth_mode": self.auth_mode,
            "cors_origins": self.cors_origins,
            "trust_proxy_headers": self.trust_proxy_headers,
            "library_root": str(self.library_root),
            "catalog_db": str(self.catalog_db),
            "tg_channel_id": self.tg_channel_id,
            "bot_configured": self.bot_configured,
            "llm_configured": self.llm_configured,
            "llm_provider": self.effective_llm_provider,
            "llm_model": self.effective_llm_model,
        }

    def __repr__(self) -> str:
        return (
            "BackendSettings("
            f"backend_host={self.backend_host!r}, "
            f"backend_port={self.backend_port!r}, "
            f"auth_mode={self.auth_mode!r}, "
            f"library_root={str(self.library_root)!r}, "
            f"catalog_db={str(self.catalog_db)!r}, "
            f"tg_channel_id={self.tg_channel_id!r}, "
            f"bot_configured={self.bot_configured!r}, "
            f"llm_configured={self.llm_configured!r}"
            ")"
        )


def load_settings(
    *,
    env_path: Path | None = None,
    load_env_file: bool = True,
    **overrides: Any,
) -> BackendSettings:
    """Load local `.env` (via `shared.env.load_dotenv`) and construct `BackendSettings`."""
    if load_env_file:
        load_dotenv(env_path)
    return BackendSettings(**overrides)
