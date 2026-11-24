"""Minimal HTTP helpers for the SFU's SDP endpoints (no extra async HTTP dependency)."""

from __future__ import annotations

import urllib.error
import urllib.request


class SdpHttpError(RuntimeError):
    """Raised with the SFU response body so 401/404/409 are easy to diagnose."""


def post_sdp(url: str, sdp: str, token: str | None, timeout: float) -> tuple[int, str, str | None]:
    headers = {"Content-Type": "application/sdp"}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    request = urllib.request.Request(url, data=sdp.encode("utf-8"), headers=headers, method="POST")
    try:
        with urllib.request.urlopen(request, timeout=timeout) as response:
            return response.status, response.read().decode("utf-8"), response.headers.get("Location")
    except urllib.error.HTTPError as exc:
        body = exc.read().decode("utf-8", "replace")
        raise SdpHttpError(f"POST {url} -> {exc.code}: {body}") from exc
    except urllib.error.URLError as exc:
        raise SdpHttpError(f"POST {url} unreachable: {exc.reason}") from exc


def http_delete(url: str, token: str | None, timeout: float) -> None:
    headers = {"Authorization": f"Bearer {token}"} if token else {}
    request = urllib.request.Request(url, headers=headers, method="DELETE")
    with urllib.request.urlopen(request, timeout=timeout):
        pass


def absolute_url(base: str, location: str | None) -> str | None:
    """Resolves the Location header returned by the SFU against the request base URL."""
    if not location:
        return None
    if location.startswith("http://") or location.startswith("https://"):
        return location
    scheme_host = "/".join(base.split("/", 3)[:3])
    if location.startswith("/"):
        return scheme_host + location
    return base.rsplit("/", 1)[0] + "/" + location
