"""Zero-crash Linux desktop app host (loopback HTTP + SSE + native browser --app window).

Avoids GTK/WebKit2GTK/QtWebEngine ABI mismatches across Linux distros while exposing
the exact same window.pywebview.api bridge and live SSE events to ui/index.html.
"""

from __future__ import annotations

from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import hmac
import json
import os
from pathlib import Path
import queue
import secrets
import shutil
import signal
import subprocess
import sys
import threading
import urllib.parse
import webbrowser
from typing import Any

from core.vault import APP_DIR


BRIDGE_JS_TEMPLATE = r"""
<script>
(() => {
  const TOKEN = __PULSE_TOKEN_JSON__;
  async function callApi(method, args) {
    const resp = await fetch("/api/call", {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        "X-Pulse-Token": TOKEN,
      },
      body: JSON.stringify({ method, args }),
    });
    if (!resp.ok) {
      throw new Error(`API HTTP ${resp.status}`);
    }
    const payload = await resp.json();
    if (!payload.ok) {
      throw new Error(payload.error || "API call failed");
    }
    return payload.result;
  }

  window.pywebview = {
    api: new Proxy({}, {
      get(_target, prop) {
        if (typeof prop !== "string") return undefined;
        return (...args) => callApi(prop, args);
      },
    }),
  };

  function connectEvents() {
    const es = new EventSource(`/api/events?token=${encodeURIComponent(TOKEN)}`);
    es.onmessage = (ev) => {
      try {
        const msg = JSON.parse(ev.data);
        if (typeof window.__pulseEvent === "function") {
          window.__pulseEvent(msg.type, msg.payload);
        }
      } catch (_) {}
    };
    es.onerror = () => {
      es.close();
      setTimeout(connectEvents, 2500);
    };
  }

  window.addEventListener("load", () => {
    connectEvents();
    window.dispatchEvent(new Event("pywebviewready"));
  });
})();
</script>
"""


def _open_linux_app_window(url: str) -> None:
    """Open URL in a native frameless Chromium/Chrome/Brave/Edge app window, or fallback to default browser."""
    browsers = (
        "google-chrome",
        "google-chrome-stable",
        "chromium",
        "chromium-browser",
        "brave-browser",
        "microsoft-edge",
        "vivaldi",
    )
    for b in browsers:
        exe = shutil.which(b)
        if exe:
            try:
                subprocess.Popen(
                    [exe, f"--app={url}", "--window-size=1100,740", "--class=GSB-Pulse"],
                    stdout=subprocess.DEVNULL,
                    stderr=subprocess.DEVNULL,
                    start_new_session=True,
                )
                return
            except OSError:
                continue
    try:
        webbrowser.open(url)
    except Exception:
        pass


def _acquire_linux_lock() -> tuple[Any | None, str]:
    """Ensure a single GSB Pulse instance on Linux using flock. Returns (lock_fd, existing_url)."""
    APP_DIR.mkdir(parents=True, exist_ok=True)
    lock_path = APP_DIR / "instance.lock"
    url_path = APP_DIR / "instance.url"
    try:
        import fcntl
        f = lock_path.open("a+", encoding="utf-8")
        try:
            fcntl.flock(f.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
            return f, ""
        except BlockingIOError:
            f.close()
            existing = url_path.read_text(encoding="utf-8").strip() if url_path.exists() else ""
            return None, existing
    except Exception:
        return True, ""


def run_linux_host(
    engine: Any,
    api: Any,
    ui_dir: Path,
    open_browser: bool = True,
    port: int = 0,
) -> None:
    lock_handle, existing_url = _acquire_linux_lock()
    if lock_handle is None:
        if existing_url and open_browser:
            _open_linux_app_window(existing_url)
        print("GSB Pulse zaten çalışıyor.", flush=True)
        return

    token = secrets.token_urlsafe(32)
    sse_clients: list[queue.Queue[str]] = []
    sse_lock = threading.Lock()
    stop_event = threading.Event()

    def broadcast(event_type: str, payload: dict[str, Any]) -> None:
        msg = f"data: {json.dumps({'type': event_type, 'payload': payload}, ensure_ascii=False)}\n\n"
        with sse_lock:
            dead: list[queue.Queue[str]] = []
            for q in sse_clients:
                try:
                    if q.qsize() >= 24:
                        try:
                            q.get_nowait()
                        except queue.Empty:
                            pass
                    q.put_nowait(msg)
                except Exception:
                    dead.append(q)
            for q in dead:
                sse_clients.remove(q)

    engine.subscribe(broadcast)

    ui_root = ui_dir.resolve()
    allowed_methods = {
        name for name in dir(api)
        if not name.startswith("_") and callable(getattr(api, name))
    }

    class PulseHandler(BaseHTTPRequestHandler):
        def log_message(self, fmt: str, *args: Any) -> None:
            pass

        def _valid_token(self, query_token: str = "") -> bool:
            hdr = self.headers.get("X-Pulse-Token", "")
            cand = hdr or query_token
            return bool(cand) and hmac.compare_digest(cand, token)

        def do_GET(self) -> None:
            parsed = urllib.parse.urlparse(self.path)
            path = parsed.path
            qs = urllib.parse.parse_qs(parsed.query)
            q_tok = (qs.get("token") or [""])[0]

            if path == "/api/health":
                body = json.dumps({"ok": True, "app": "GSB Pulse"}).encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)
                return

            if path == "/api/events":
                if not self._valid_token(q_tok):
                    self.send_response(403)
                    self.end_headers()
                    return
                self.send_response(200)
                self.send_header("Content-Type", "text/event-stream; charset=utf-8")
                self.send_header("Cache-Control", "no-cache")
                self.send_header("Connection", "keep-alive")
                self.end_headers()

                client_q: queue.Queue[str] = queue.Queue(maxsize=32)
                with sse_lock:
                    sse_clients.append(client_q)
                try:
                    init_msg = f"data: {json.dumps({'type': 'state', 'payload': engine.get_snapshot()}, ensure_ascii=False)}\n\n"
                    self.wfile.write(init_msg.encode("utf-8"))
                    self.wfile.flush()
                    while not stop_event.is_set():
                        try:
                            chunk = client_q.get(timeout=1.5)
                            self.wfile.write(chunk.encode("utf-8"))
                            self.wfile.flush()
                        except queue.Empty:
                            self.wfile.write(b": keepalive\n\n")
                            self.wfile.flush()
                except (BrokenPipeError, ConnectionResetError, OSError):
                    pass
                finally:
                    with sse_lock:
                        if client_q in sse_clients:
                            sse_clients.remove(client_q)
                return

            if path in ("/", "/index.html"):
                if not self._valid_token(q_tok):
                    self.send_response(403)
                    self.send_header("Content-Type", "text/plain; charset=utf-8")
                    self.end_headers()
                    self.wfile.write(b"Yetkisiz erisim: gecerli oturum anahtari gerekli.")
                    return
                html = (ui_root / "index.html").read_text(encoding="utf-8")
                bridge = BRIDGE_JS_TEMPLATE.replace("__PULSE_TOKEN_JSON__", json.dumps(token))
                html = html.replace('<script src="app.js"></script>', bridge + '\n  <script src="app.js"></script>')
                body = html.encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "text/html; charset=utf-8")
                self.send_header("Cache-Control", "no-store")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)
                return

            rel = path.lstrip("/")
            target = (ui_root / rel).resolve()
            if target.exists() and target.is_file() and target.parent == ui_root:
                ctype = (
                    "text/css; charset=utf-8" if target.suffix == ".css"
                    else "application/javascript; charset=utf-8" if target.suffix == ".js"
                    else "application/octet-stream"
                )
                body = target.read_bytes()
                self.send_response(200)
                self.send_header("Content-Type", ctype)
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)
                return

            self.send_response(404)
            self.end_headers()

        def do_POST(self) -> None:
            if self.path != "/api/call":
                self.send_response(404)
                self.end_headers()
                return
            if not self._valid_token():
                self.send_response(403)
                self.end_headers()
                return
            origin = self.headers.get("Origin", "")
            if origin and not origin.startswith(f"http://127.0.0.1:{bound_port}"):
                self.send_response(403)
                self.end_headers()
                return

            try:
                length = int(self.headers.get("Content-Length", "0"))
                if length <= 0 or length > 262_144:
                    raise ValueError("Invalid payload length")
                req = json.loads(self.rfile.read(length).decode("utf-8"))
                method = str(req.get("method") or "")
                args = req.get("args") or []
                if method not in allowed_methods or not isinstance(args, list):
                    raise ValueError(f"Method not allowed: {method}")
                res = getattr(api, method)(*args)
                body = json.dumps({"ok": True, "result": res}, ensure_ascii=False).encode("utf-8")
                self.send_response(200)
            except Exception as exc:
                body = json.dumps({"ok": False, "error": str(exc)}, ensure_ascii=False).encode("utf-8")
                self.send_response(400)

            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

    server = ThreadingHTTPServer(("127.0.0.1", port), PulseHandler)
    bound_port = server.server_address[1]
    app_url = f"http://127.0.0.1:{bound_port}/?token={token}"

    url_path = APP_DIR / "instance.url"
    try:
        url_path.write_text(app_url, encoding="utf-8")
        os.chmod(url_path, 0o600)
    except OSError:
        pass

    def _shutdown(*_args: Any) -> None:
        stop_event.set()
        threading.Thread(target=server.shutdown, daemon=True).start()

    signal.signal(signal.SIGINT, _shutdown)
    signal.signal(signal.SIGTERM, _shutdown)

    engine.start()
    print(f"GSB Pulse Linux arayüzü hazır: {app_url}", flush=True)
    if open_browser:
        _open_linux_app_window(app_url)

    try:
        server.serve_forever(poll_interval=0.4)
    finally:
        stop_event.set()
        engine.stop()
        server.server_close()
        try:
            if url_path.exists():
                url_path.unlink()
        except OSError:
            pass
        if hasattr(lock_handle, "close"):
            try:
                lock_handle.close()
            except OSError:
                pass
