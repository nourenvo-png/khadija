"""Where Khadija's replies come from during an eval.

local   llama-server running the same GGUF with the app's exact sampling settings and the
        legacy (non-Jinja) chat template, like the app's use_jinja=false.
gemini  the same Cloudflare proxy the app calls (KHADIJA_PROXY_URL, KHADIJA_APP_TOKEN).
mock    canned replies, for --dry-run (no model, no network).
"""
from __future__ import annotations

import json
import os
import socket
import subprocess
import time
import urllib.error
import urllib.request

from app_bridge import GENERATION


def _post(url: str, body: dict, headers: dict | None = None, timeout: int = 600) -> dict:
    req = urllib.request.Request(url, data=json.dumps(body).encode("utf-8"), method="POST",
                                 headers={"Content-Type": "application/json", **(headers or {})})
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return json.loads(r.read().decode("utf-8"))


class LocalLlama:
    name = "local"

    def __init__(self, gguf: str, server_bin: str = "llama-server", threads: int | None = None):
        self.gguf = gguf
        port = self._free_port()
        self.base = f"http://127.0.0.1:{port}"
        args = [server_bin, "-m", gguf, "--host", "127.0.0.1", "--port", str(port),
                "--ctx-size", str(GENERATION["n_ctx"]), "--threads", str(threads or os.cpu_count() or 4)]
        help_text = subprocess.run([server_bin, "--help"], capture_output=True, text=True).stdout
        if "--no-jinja" in help_text:  # match the app: legacy templates, not Jinja
            args.append("--no-jinja")
        self.proc = subprocess.Popen(args, stdout=subprocess.DEVNULL, stderr=subprocess.STDOUT)
        self._wait_ready()

    @staticmethod
    def _free_port() -> int:
        with socket.socket() as s:
            s.bind(("127.0.0.1", 0))
            return s.getsockname()[1]

    def _wait_ready(self, timeout: int = 600):
        t0 = time.time()
        while time.time() - t0 < timeout:
            if self.proc.poll() is not None:
                raise RuntimeError("llama-server exited while loading the model")
            try:
                with urllib.request.urlopen(self.base + "/health", timeout=5) as r:
                    if r.status == 200:
                        return
            except (urllib.error.URLError, ConnectionError, TimeoutError):
                pass
            time.sleep(2)
        raise TimeoutError("llama-server did not become ready")

    overrides: dict = {}

    def reply(self, system: str, history: list[dict]) -> str:
        """Streams like the app and runs the same TextGuard, so loops are cut where the app cuts them."""
        from text_guard import TextGuard
        g = {**GENERATION, **self.overrides}
        body = {
            "messages": [{"role": "system", "content": system}] + history,
            "temperature": g["temperature"], "top_p": g["top_p"], "min_p": g["min_p"],
            "repeat_penalty": g["repeat_penalty"], "repeat_last_n": g["repeat_last_n"],
            "dry_multiplier": g["dry_multiplier"], "dry_base": g["dry_base"],
            "dry_allowed_length": g["dry_allowed_length"], "dry_penalty_last_n": g["dry_penalty_last_n"],
            "max_tokens": g["max_tokens"], "stop": g["stop"], "stream": True,
        }
        req = urllib.request.Request(self.base + "/v1/chat/completions", data=json.dumps(body).encode("utf-8"),
                                     method="POST", headers={"Content-Type": "application/json"})
        guard, out, finish = TextGuard(), [], None
        self.last_raw = ""
        with urllib.request.urlopen(req, timeout=600) as r:
            for line in r:
                line = line.decode("utf-8").strip()
                if not line.startswith("data:"):
                    continue
                data = line[5:].strip()
                if data == "[DONE]":
                    break
                ch = (json.loads(data).get("choices") or [{}])[0]
                piece = (ch.get("delta") or {}).get("content") or ""
                finish = ch.get("finish_reason") or finish
                self.last_raw += piece
                out.append(guard.feed(piece))
                if guard.stopped:
                    break  # closing the stream stops generation on the server
        out.append(guard.finish(truncated=finish == "length"))
        self.last_guard = guard.reason
        return "".join(out)

    def close(self):
        if self.proc.poll() is None:
            self.proc.terminate()
            try:
                self.proc.wait(timeout=20)
            except subprocess.TimeoutExpired:
                self.proc.kill()


class GeminiProxy:
    name = "gemini"

    def __init__(self):
        self.url = os.environ["KHADIJA_PROXY_URL"].rstrip("/") + "/chat"
        self.token = os.environ["KHADIJA_APP_TOKEN"]

    def reply(self, system: str, history: list[dict]) -> str:
        msgs = [{"role": "assistant" if m["role"] == "assistant" else "user", "text": m["content"]} for m in history[-20:]]
        data = _post(self.url, {"system": system, "messages": msgs},
                     {"Authorization": f"Bearer {self.token}", "X-Device": "eval-runner"}, timeout=120)
        return data.get("text", "")

    def close(self):
        pass


class GeminiDirect:
    """Eval only: Gemini called straight with GEMINI_API_KEY and Khadija's real persona, as a ceiling for the
    model comparison (the app's online mode goes through the proxy instead). Same guard as the app."""
    name = "gemini-direct"

    def __init__(self):
        from simulator import GeminiUser
        self.g = GeminiUser(min_interval_s=6.0)
        self.model = self.g.model

    def reply(self, system: str, history: list[dict]) -> str:
        from text_guard import guard_text
        contents = [{"role": "model" if m["role"] == "assistant" else "user", "parts": [{"text": m["content"]}]} for m in history]
        text = self.g._ask(system, contents)
        if not text:
            raise RuntimeError("Gemini gave no reply: " + "; ".join(self.g.errors[-2:]))
        self.last_raw = text
        out, self.last_guard = guard_text(text)
        self.model = self.g.model
        return out

    def close(self):
        pass


class Mock:
    """Deterministic stand-in so the whole pipeline can be tested with no model and no keys."""
    name = "mock"
    REPLIES = [
        "أنا سامعاك، واضح إن ده مضايقك. إيه أكتر حاجة شاغلة بالك دلوقتي؟",
        "فاهمة. تحب نجرب تمرين تنفّس بسيط سوا؟",
        "ده مهم إنك قلته. حاسس بإيه وإنت بتحكيه؟",
    ]

    def __init__(self):
        self.i = 0

    def reply(self, system: str, history: list[dict]) -> str:
        self.i += 1
        return self.REPLIES[self.i % len(self.REPLIES)]

    def close(self):
        pass
