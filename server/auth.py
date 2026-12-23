"""Authentication dependency and remote-write confirmation guards."""

from __future__ import annotations

from dataclasses import dataclass
import hmac
from ipaddress import ip_address
import re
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


def _direct_loopback(request: Request) -> bool:
    """Headers can disqualify an open request, never establish trust in its peer."""
    if request.client is None:
        return False
    try:
        if not ip_address(request.client.host).is_loopback:
            return False
    except ValueError:
        return False
    hosts = request.headers.getlist("host")
    if len(hosts) != 1 or not re.fullmatch(
        r"(?:localhost|127\.0\.0\.1|\[::1\])(?::[0-9]{1,5})?", hosts[0].lower()
    ):
        return False
    return not any(
        name in {"forwarded", "via", "x-real-ip", "cf-connecting-ip"} or name.startswith("x-forwarded-")
        for name in request.headers
    )


def _bearer_actor(candidate: str, settings: BackendSettings) -> str | None:
    """Check every grant without exposing the token or using it as an actor ID."""
    cand_bytes = candidate.encode("utf-8")
    actor = None
    for expected in settings.legacy_tokens:
        if hmac.compare_digest(cand_bytes, expected.encode("utf-8")):
            actor = "user"
    for name, expected in settings.device_tokens.items():
        if hmac.compare_digest(cand_bytes, expected.encode("utf-8")):
            actor = f"device:{name}"
    return actor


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
        if (
            settings.is_loopback and not settings.api_remote_enabled
            and explicit_mode in {"", "local-open", "disabled"}
            and _direct_loopback(request)
        ):
            return AuthContext(authenticated=True, mode="local-open", actor="local-dev")
        raise HTTPException(
            status_code=status.HTTP_401_UNAUTHORIZED,
            detail="Authentication required.",
            headers={"WWW-Authenticate": "Bearer"},
        )

    candidate = _extract_bearer_token(authorization)
    actor = _bearer_actor(candidate, settings) if candidate and len(request.headers.getlist("authorization")) == 1 else None
    if actor is None:
        raise HTTPException(
            status_code=status.HTTP_401_UNAUTHORIZED,
            detail="Invalid or missing Bearer token.",
            headers={"WWW-Authenticate": "Bearer"},
        )

    return AuthContext(authenticated=True, mode="bearer", actor=actor)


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
