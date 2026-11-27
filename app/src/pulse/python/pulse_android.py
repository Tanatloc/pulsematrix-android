"""Pulse on the phone: runs the same Pulse server as on the home server, inside the app.

Only reachable from this phone (127.0.0.1), and only with the app's own token, so other apps cannot read your data."""
import os
import threading
import time
import urllib.request

_server = None


def start(data_dir: str, port: int, token: str) -> None:
    global _server
    if _server is not None:
        return
    os.makedirs(data_dir, exist_ok=True)
    os.environ["PULSE_DATA"] = data_dir
    os.environ["PULSE_AUTH"] = "off"  # only this app can reach it (token below); no password needed
    import uvicorn
    from app.main import app

    async def guarded(scope, receive, send):
        if scope["type"] == "http":
            headers = dict(scope.get("headers") or [])
            cookie = headers.get(b"cookie", b"").decode("latin-1")
            ok = headers.get(b"x-pulse-token", b"").decode("latin-1") == token or f"pulse_token={token}" in cookie
            # Strava's sign-in returns in the phone's browser, without the app's token; that page checks
            # the one-time code in the link itself (strava.py)
            ok = ok or scope.get("path") == "/api/strava/callback"
            if not ok:
                await send({"type": "http.response.start", "status": 403, "headers": [(b"content-type", b"text/plain")]})
                await send({"type": "http.response.body", "body": b"Forbidden"})
                return
        await app(scope, receive, send)

    config = uvicorn.Config(guarded, host="127.0.0.1", port=port, log_level="warning", loop="asyncio",
                            http="h11", ws="none", lifespan="on")
    _server = uvicorn.Server(config)
    threading.Thread(target=_server.run, name="pulse-server", daemon=True).start()
    # wait until it answers, so the first page load does not fail
    for _ in range(150):
        try:
            req = urllib.request.Request(f"http://127.0.0.1:{port}/api/status", headers={"X-Pulse-Token": token})
            urllib.request.urlopen(req, timeout=1).read()
            return
        except Exception:
            time.sleep(0.2)


def backup(out_path: str) -> None:
    """Database (a consistent copy, also while Pulse runs) plus every FIT file, in one zip."""
    import sqlite3
    import zipfile
    data = os.environ["PULSE_DATA"]
    snap = os.path.join(data, ".backup.db")
    src = sqlite3.connect(os.path.join(data, "pulse.db"))
    dst = sqlite3.connect(snap)
    src.backup(dst)
    dst.close()
    src.close()
    try:
        with zipfile.ZipFile(out_path, "w", zipfile.ZIP_DEFLATED) as z:
            z.write(snap, "pulse.db")
            fit = os.path.join(data, "fit")
            if os.path.isdir(fit):
                for name in sorted(os.listdir(fit)):
                    z.write(os.path.join(fit, name), "fit/" + name)
    finally:
        os.remove(snap)


def stage_restore(zip_path: str, target: str) -> None:
    import shutil
    import zipfile
    shutil.rmtree(target, ignore_errors=True)
    with zipfile.ZipFile(zip_path) as z:
        names = z.namelist()
        if "pulse.db" not in names:
            raise ValueError("This is not a Pulse backup")
        for n in names:
            if n != "pulse.db" and not n.startswith("fit/") or ".." in n or n.startswith("/"):
                continue
            z.extract(n, target)
