"""Soak / latency probe for a reconstruction session (stdlib only).

Examples:
    # attach to a running session for 30 minutes, one sample per minute
    python scripts/bench_recon.py --session ab12cd34 --minutes 30 --out soak.csv

    # create a session for two publishers, then poll it
    python scripts/bench_recon.py --room bench --sources peer-a peer-b --minutes 5

The CSV columns are one sample per row: state, points, keyframes, fpsIn, fpsOut, latencyMs,
gpuMemMb, skewMs, queue, dropped.  Use it to check that GPU memory plateaus instead of climbing.
"""

from __future__ import annotations

import argparse
import csv
import json
import sys
import time
import urllib.error
import urllib.request

FIELDS = ["state", "points", "keyframes", "fpsIn", "fpsOut", "latencyMs", "gpuMemMb", "skewMs", "queue", "dropped"]


def request(url: str, method: str = "GET", payload: dict | None = None, token: str | None = None) -> dict:
    data = None if payload is None else json.dumps(payload).encode()
    req = urllib.request.Request(url, data=data, method=method)
    req.add_header("content-type", "application/json")
    if token:
        req.add_header("authorization", f"Bearer {token}")
    with urllib.request.urlopen(req, timeout=15) as response:
        body = response.read().decode()
    return json.loads(body) if body else {}


def create_session(base: str, room: str, sources: list[str], mode: str, token: str | None) -> str:
    payload = {"room": room, "mode": mode, "publish": True, "sources": sources}
    started = request(f"{base}/v1/sessions", "POST", payload, token)
    session_id = str(started.get("sessionId") or "")
    if not session_id:
        raise SystemExit(f"sidecar did not return a sessionId: {started}")
    print(f"session {session_id} created, publisher={started.get('publisher')}")
    return session_id


def main() -> int:
    parser = argparse.ArgumentParser(description="poll a reconstruction session and write a CSV")
    parser.add_argument("--base-url", default="http://127.0.0.1:9200")
    parser.add_argument("--token", default=None, help="Bearer token when the sidecar enforces auth")
    parser.add_argument("--session", default=None, help="existing session id")
    parser.add_argument("--room", default=None, help="create a session in this room when --session is absent")
    parser.add_argument("--sources", nargs="*", default=[], help="publisher peer ids to subscribe to")
    parser.add_argument("--mode", default="phone", choices=["phone", "drone"])
    parser.add_argument("--minutes", type=float, default=30.0)
    parser.add_argument("--interval", type=float, default=60.0, help="seconds between samples")
    parser.add_argument("--out", default="recon-soak.csv")
    args = parser.parse_args()

    session_id = args.session
    if not session_id:
        if not args.room:
            parser.error("either --session or --room is required")
        session_id = create_session(args.base_url.rstrip("/"), args.room, args.sources, args.mode, args.token)

    url = f"{args.base_url.rstrip('/')}/v1/sessions/{session_id}"
    deadline = time.monotonic() + max(0.1, args.minutes) * 60.0
    samples = 0
    with open(args.out, "w", newline="", encoding="utf-8") as handle:
        writer = csv.DictWriter(handle, fieldnames=FIELDS)
        writer.writeheader()
        while time.monotonic() < deadline:
            try:
                status = request(url, token=args.token)
            except (urllib.error.URLError, TimeoutError) as exc:
                print(f"poll failed: {exc}", file=sys.stderr)
                time.sleep(args.interval)
                continue
            row = {field: status.get(field, "") for field in FIELDS}
            writer.writerow(row)
            handle.flush()
            samples += 1
            print(
                f"{samples:4d} state={row['state']:<11} points={row['points']:<8} "
                f"fpsIn={row['fpsIn']} fpsOut={row['fpsOut']} gpu={row['gpuMemMb']}MB "
                f"latency={row['latencyMs']}ms"
            )
            if row["state"] in ("stopped", "error"):
                print(f"session ended: {status.get('error') or row['state']}")
                break
            time.sleep(args.interval)

    if samples == 0:
        print("no samples collected; is the sidecar reachable?", file=sys.stderr)
        return 1
    print(f"wrote {samples} samples to {args.out}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
