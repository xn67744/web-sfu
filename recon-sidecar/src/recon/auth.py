"""HS256 token handling compatible with the SFU's TokenService.

Token layout: base64url(json claims) + "." + base64url(HMAC-SHA256(payload)).
Claims: {"room": str|null, "peer": str|null, "perm": [str], "exp": epochSeconds}.
The sidecar additionally accepts a "scope": "reconstruct" claim for sidecar-only callers.
"""

from __future__ import annotations

import base64
import hashlib
import hmac
import json
import time
from dataclasses import dataclass, field
from typing import Iterable

RECONSTRUCT = "reconstruct"
ADMIN = "admin"


class AuthError(Exception):
    """Raised when a token is missing, malformed, expired or not valid for the room/scope."""


@dataclass(frozen=True)
class Claims:
    room: str | None
    peer_id: str | None
    permissions: frozenset[str] = field(default_factory=frozenset)
    expires_at: int = 0
    scope: str | None = None

    def can(self, permission: str) -> bool:
        return permission in self.permissions or ADMIN in self.permissions or self.scope == permission


def _b64encode(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode("ascii")


def _b64decode(value: str) -> bytes:
    padding = "=" * (-len(value) % 4)
    return base64.urlsafe_b64decode(value + padding)


def sign(payload: str, secret: str) -> str:
    return _b64encode(hmac.new(secret.encode("utf-8"), payload.encode("ascii"), hashlib.sha256).digest())


def make_token(
    secret: str,
    room: str | None = None,
    peer_id: str | None = None,
    permissions: Iterable[str] = (),
    ttl_s: int = 3600,
    scope: str | None = None,
) -> str:
    """Mints a token with the same claims as the Java TokenService (used for local tests)."""
    if not secret:
        raise AuthError("auth secret is not configured")
    claims = {
        "room": room,
        "peer": peer_id,
        "perm": sorted(set(permissions)),
        "exp": int(time.time()) + int(ttl_s),
    }
    if scope:
        claims["scope"] = scope
    payload = _b64encode(json.dumps(claims, separators=(",", ":")).encode("utf-8"))
    return f"{payload}.{sign(payload, secret)}"


def verify_token(
    token: str | None,
    secret: str,
    room: str | None = None,
    required: str = RECONSTRUCT,
) -> Claims:
    """Verifies signature, expiry, room binding and permission. Empty secret = auth disabled."""
    if not secret:
        return Claims(room=room, peer_id=None, permissions=frozenset({ADMIN}), expires_at=2**62)

    if not token or not token.strip():
        raise AuthError("token required")
    parts = token.strip().split(".")
    if len(parts) != 2 or not parts[0]:
        raise AuthError("malformed token")
    payload, signature = parts

    expected = sign(payload, secret)
    if not hmac.compare_digest(signature, expected):
        raise AuthError("invalid token signature")

    try:
        data = json.loads(_b64decode(payload))
    except Exception as exc:  # noqa: BLE001 - any decode failure means malformed
        raise AuthError("malformed token") from exc

    exp = int(data.get("exp") or 0)
    if exp * 1000 < time.time() * 1000:
        raise AuthError("token expired")

    token_room = data.get("room")
    if token_room not in (None, "*", room):
        raise AuthError(f"token not valid for room {room}")

    perms = frozenset(data.get("perm") or [])
    claims = Claims(room=token_room, peer_id=data.get("peer"), permissions=perms, expires_at=exp, scope=data.get("scope"))
    if required and not claims.can(required):
        raise AuthError(f"missing permission: {required}")
    return claims
