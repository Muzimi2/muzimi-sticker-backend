"""Authentication dependency and remote-write confirmation guards."""

from __future__ import annotations

from dataclasses import dataclass
import hmac
from typing import Literal

from fastapi import Header, HTTPException, Request, status

from server.config import BackendSettings


@dataclass(frozen=True)
class AuthContext:
    """Verified caller identity attached by `require_auth`."""

    authenticated: bool
    mode: Literal["bearer", "local-open"]
    actor: str


def get_settings(request: Request) -> BackendSettings:
    """Retrieve `BackendSettings` from `request.app.state.settings`."""
    settings = getattr(request.app.state, "settings", None)
    if settings is None:
        raise HTTPException(
            status_code=status.HTTP_500_INTERNAL_SERVER_ERROR,
            detail="Backend settings are not initialized on app.state.settings.",
        )
    return settings


def _extract_bearer_token(authorization: str | None) -> str | None:
    if not authorization:
        return None
    parts = authorization.strip().split(None, 1)
    if len(parts) != 2 or parts[0].lower() != "bearer":
        return None
    token = parts[1].strip()
    return token or None


def _matches_any_token(candidate: str, configured_tokens: list[str]) -> bool:
    """Constant-time comparison across all configured Bearer tokens."""
    cand_bytes = candidate.encode("utf-8")
    matched = False
    for expected in configured_tokens:
        if hmac.compare_digest(cand_bytes, expected.encode("utf-8")):
            matched = True
    return matched


def require_auth(
    request: Request,
    authorization: str | None = Header(default=None),
) -> AuthContext:
    """FastAPI dependency enforcing Bearer token authentication.

    Allows unauthenticated access ONLY in explicit loopback ``local-open`` mode
    when no Bearer token is configured and ``api_auth_mode != 'bearer'``.
    """
    settings = get_settings(request)
    configured_tokens = settings.bearer_tokens
    explicit_mode = settings.api_auth_mode.strip().lower()

    if not configured_tokens:
        if settings.is_loopback and explicit_mode != "bearer":
            return AuthContext(authenticated=True, mode="local-open", actor="local-dev")
        raise HTTPException(
            status_code=status.HTTP_401_UNAUTHORIZED,
            detail="Authentication required.",
            headers={"WWW-Authenticate": "Bearer"},
        )

    candidate = _extract_bearer_token(authorization)
    if not candidate or not _matches_any_token(candidate, configured_tokens):
        raise HTTPException(
            status_code=status.HTTP_401_UNAUTHORIZED,
            detail="Invalid or missing Bearer token.",
            headers={"WWW-Authenticate": "Bearer"},
        )

    return AuthContext(authenticated=True, mode="bearer", actor="user")


def require_execute_confirmation(
    execute: bool,
    confirm: bool,
    *,
    action_name: str = "remote Telegram write",
) -> None:
    """Guard enforcing explicit two-flag human confirmation for remote Telegram writes."""
    if execute and not confirm:
        raise HTTPException(
            status_code=status.HTTP_400_BAD_REQUEST,
            detail=(
                f"Refusing {action_name}: remote Telegram write actions require both "
                "execute=true and confirm=true."
            ),
        )
