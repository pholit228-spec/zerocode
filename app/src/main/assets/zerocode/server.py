#!/usr/bin/env python3
"""
ZeroCode Server — HTTP/SSE wrapper over local `opencode serve` (OpenCode v2)
with built-in minimal Multi-Agent System:
  - Agent Profiles   (agents_data/profiles.json)
  - Agent Controller (start / stop / status / edit / delete)
  - Agent Runtime    (background threads executing via OpenCode v2 /api/*)
  - Agent Tradeplace (shared context blackboard + shared files store)

Zero external dependencies (Python 3 standard library only).
"""

from __future__ import annotations

import base64
import errno
import json
import mimetypes
import os
import queue
import re
import shutil
import socket
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

BASE_DIR = Path(__file__).resolve().parent
INDEX_HTML = BASE_DIR / "index.html"

DATA_DIR = BASE_DIR / "agents_data"
PROFILES_FILE = DATA_DIR / "profiles.json"
CUSTOM_MODELS_FILE = DATA_DIR / "custom_models.json"
CUSTOMIZATION_FILE = DATA_DIR / "customization.json"
SKILLS_DIR = Path(os.environ.get("ZEROCODE_HOME") or str(Path(__file__).resolve().parent)) / "skills"
TRADEPLACE_DIR = DATA_DIR / "tradeplace"
TRADEPLACE_CONTEXT_FILE = TRADEPLACE_DIR / "context.json"
TRADEPLACE_FILES_DIR = TRADEPLACE_DIR / "files"

OPENCODE_URL = os.environ.get("OPENCODE_URL", "http://127.0.0.1:4096").rstrip("/")
OPENCODE_USER = os.environ.get("OPENCODE_SERVER_USERNAME", "opencode")
OPENCODE_PASS = (
    os.environ.get("OPENCODE_PASSWORD")
    or os.environ.get("OPENCODE_SERVER_PASSWORD")
    or ""
)
DEFAULT_WORKDIR = os.path.abspath(os.environ.get("ZEROCODE_WORKDIR", os.getcwd()))
SERVER_HOST = os.environ.get("ZEROCODE_HOST", "0.0.0.0")
SERVER_PORT = int(os.environ.get("ZEROCODE_PORT", "8787"))
REQUEST_TIMEOUT = int(os.environ.get("ZEROCODE_TIMEOUT", "900"))
MODELS_CACHE_TTL = int(os.environ.get("ZEROCODE_MODELS_TTL", "60"))
# OpenCode v2 loads its model catalog asynchronously after startup. On Android the
# UI asks for models almost immediately, so wait a little instead of caching an
# empty list for a whole minute.
MODELS_WAIT = float(os.environ.get("ZEROCODE_MODELS_WAIT", "20"))
SHELL_BIN = (
    os.environ.get("ZEROCODE_SHELL")
    or ("/bin/bash" if os.path.exists("/bin/bash") else None)
    or ("/bin/sh" if os.path.exists("/bin/sh") else None)
    or ("/system/bin/sh" if os.path.exists("/system/bin/sh") else None)
)

_state_lock = threading.Lock()
_runtime_state: Dict[str, Any] = {
    "workdir": DEFAULT_WORKDIR,
    "opencode_url": OPENCODE_URL,
}
_models_cache: Dict[str, Any] = {
    "ts": 0.0,
    "payload": None,
    "ttl": 0,
}

DEFAULT_PROFILES: List[Dict[str, Any]] = [
    {
        "id": "ag_architect",
        "name": "Architect",
        "role": "Архитектор",
        "avatar": "layers",
        "color": "#60a5fa",
        "system_prompt": "Ты системный архитектор. Разбивай задачу на чёткие шаги, проектируй структуру файлов и контракты API. Пиши кратко и по делу.",
        "model": "",
        "reasoning": "high",
        "workdir": "",
        "include_tradeplace": True,
        "auto_publish": True,
        "created_at": 0,
    },
    {
        "id": "ag_coder",
        "name": "Coder",
        "role": "Разработчик",
        "avatar": "code",
        "color": "#34d399",
        "system_prompt": "Ты практичный инженер-разработчик. Пиши чистый, рабочий код без лишней воды, учитывай ограничения проекта и существующие файлы.",
        "model": "",
        "reasoning": "medium",
        "workdir": "",
        "include_tradeplace": True,
        "auto_publish": True,
        "created_at": 0,
    },
    {
        "id": "ag_reviewer",
        "name": "Reviewer",
        "role": "Ревьюер",
        "avatar": "shield",
        "color": "#f59e0b",
        "system_prompt": "Ты код-ревьюер. Ищи реальные баги, уязвимости, краевые случаи и предлагай конкретные исправления.",
        "model": "",
        "reasoning": "high",
        "workdir": "",
        "include_tradeplace": True,
        "auto_publish": True,
        "created_at": 0,
    },
]


DEFAULT_CUSTOMIZATION: Dict[str, Any] = {
    "mcp_servers": [],
    "skills": [],
    "auto_skill": False,
    "system_prompts": [],
    "theme": {
        "preset": "obsidian",
        "bg": "#050507",
        "accent": "#818cf8",
        "text": "#f4f4f7",
        "glass_opacity": 72,
        "blur": 22,
        "bg_pattern": "dots",
        "radius": 18,
        "font_scale": 100,
    },
}


def ensure_storage() -> None:
    TRADEPLACE_FILES_DIR.mkdir(parents=True, exist_ok=True)
    Path(DEFAULT_WORKDIR).mkdir(parents=True, exist_ok=True)
    if not PROFILES_FILE.exists():
        now = int(time.time())
        seeded = [{**p, "created_at": now} for p in DEFAULT_PROFILES]
        PROFILES_FILE.write_text(json.dumps(seeded, ensure_ascii=False, indent=2), encoding="utf-8")
    if not TRADEPLACE_CONTEXT_FILE.exists():
        TRADEPLACE_CONTEXT_FILE.write_text("[]", encoding="utf-8")
    if not CUSTOM_MODELS_FILE.exists():
        CUSTOM_MODELS_FILE.write_text("[]", encoding="utf-8")
    if not CUSTOMIZATION_FILE.exists():
        CUSTOMIZATION_FILE.write_text(json.dumps(DEFAULT_CUSTOMIZATION, ensure_ascii=False, indent=2), encoding="utf-8")


def _safe_filename(name: str) -> str:
    cleaned = os.path.basename(str(name or "").strip())
    cleaned = re.sub(r"[^a-zA-Z0-9а-яА-ЯёЁ._-]", "_", cleaned)
    if not cleaned or cleaned in (".", ".."):
        return f"note_{int(time.time())}.txt"
    return cleaned[:120]


def get_lan_ip() -> str:
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
            s.connect(("8.8.8.8", 80))
            return s.getsockname()[0]
    except OSError:
        try:
            return socket.gethostbyname(socket.gethostname())
        except OSError:
            return "127.0.0.1"


def auth_headers() -> Dict[str, str]:
    headers: Dict[str, str] = {
        "Accept": "application/json",
        "User-Agent": "ZeroCode/2.1",
    }
    if OPENCODE_PASS:
        token = base64.b64encode(f"{OPENCODE_USER}:{OPENCODE_PASS}".encode("utf-8")).decode("ascii")
        headers["Authorization"] = f"Basic {token}"
    return headers


def oc_request(
    method: str,
    path: str,
    body: Optional[Dict[str, Any]] = None,
    query: Optional[Dict[str, Any]] = None,
    timeout: int = REQUEST_TIMEOUT,
) -> Tuple[int, Any, Optional[str]]:
    base = _runtime_state["opencode_url"]
    url = f"{base}{path}"
    if query:
        filtered = {k: v for k, v in query.items() if v is not None and v != ""}
        if filtered:
            url = f"{url}?{urllib.parse.urlencode(filtered)}"

    headers = auth_headers()
    data = None
    if body is not None:
        data = json.dumps(body).encode("utf-8")
        headers["Content-Type"] = "application/json"

    req = urllib.request.Request(url, data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            raw = resp.read().decode("utf-8", errors="replace")
            if not raw.strip():
                return resp.status, {}, None
            try:
                return resp.status, json.loads(raw), None
            except json.JSONDecodeError:
                return resp.status, {"text": raw}, None
    except urllib.error.HTTPError as e:
        raw = e.read().decode("utf-8", errors="replace") if e.fp else ""
        parsed = None
        msg = raw[:400] or f"HTTP {e.code}"
        try:
            parsed = json.loads(raw) if raw else None
            if isinstance(parsed, dict):
                err_obj = parsed.get("error")
                msg = (
                    parsed.get("message")
                    or (err_obj.get("message") if isinstance(err_obj, dict) else None)
                    or msg
                )
        except json.JSONDecodeError:
            pass
        return e.code, parsed, msg
    except Exception as e:
        return 0, None, str(e)


def parse_model_ref(model_str: Optional[str], variant: Optional[str] = None) -> Optional[Dict[str, Any]]:
    if not model_str:
        return None
    if "/" in model_str:
        pid, mid = model_str.split("/", 1)
    else:
        pid, mid = "opencode", model_str
    ref: Dict[str, Any] = {"id": mid.strip(), "providerID": pid.strip()}
    if variant and variant != "off":
        ref["variant"] = variant
    return ref


def _extract_error(err: Any) -> Optional[str]:
    if not err:
        return None
    if isinstance(err, str):
        return err
    if isinstance(err, dict):
        return err.get("message") or err.get("type") or json.dumps(err, ensure_ascii=False)[:300]
    return str(err)


def _humanize_name(model_id: str) -> str:
    parts = [p for p in str(model_id).replace("_", "-").split("-") if p]
    out: List[str] = []
    for p in parts:
        lp = p.lower()
        if lp in ("glm", "gpt", "ai", "llm", "api"):
            out.append(p.upper())
        elif p[0].isdigit():
            out.append(p)
        else:
            out.append(p.capitalize())
    return " ".join(out) or str(model_id)


def _model_from_v2(o: Dict[str, Any], provider_names: Dict[str, str]) -> Optional[Dict[str, Any]]:
    mid = o.get("id")
    pid = o.get("providerID")
    if not mid or not pid:
        return None
    name = str(o.get("name") or _humanize_name(str(mid)))
    cost_arr = o.get("cost")
    cost0 = cost_arr[0] if isinstance(cost_arr, list) and cost_arr else None
    is_free = (
        "free" in str(mid).lower()
        or "free" in name.lower()
        or (
            isinstance(cost0, dict)
            and cost0.get("input") == 0
            and cost0.get("output") == 0
        )
    )
    variants = [
        str(v.get("id"))
        for v in (o.get("variants") or [])
        if isinstance(v, dict) and v.get("id")
    ]
    time_obj = o.get("time") if isinstance(o.get("time"), dict) else {}
    released = time_obj.get("released") or 0
    return {
        "id": f"{pid}/{mid}",
        "providerID": str(pid),
        "modelID": str(mid),
        "name": name,
        "providerName": provider_names.get(str(pid), str(pid).capitalize()),
        "free": is_free,
        "reasoning": bool(variants) or any(
            t in str(mid).lower() for t in ("think", "reason", "r1", "flash", "deepseek", "glm", "claude", "gemini")
        ),
        "variants": variants,
        "released": released if isinstance(released, (int, float)) else 0,
    }


def _discover_models_cli(workdir: str) -> List[Dict[str, Any]]:
    opencode_bin = shutil.which("opencode")
    if not opencode_bin:
        return []
    try:
        env = os.environ.copy()
        if OPENCODE_PASS:
            env["OPENCODE_PASSWORD"] = OPENCODE_PASS
            env["OPENCODE_SERVER_PASSWORD"] = OPENCODE_PASS
        proc = subprocess.run(
            [opencode_bin, "models"],
            cwd=workdir if os.path.isdir(workdir) else None,
            env=env,
            capture_output=True,
            text=True,
            timeout=12,
        )
        if proc.returncode != 0:
            return []
        out: List[Dict[str, Any]] = []
        seen = set()
        for raw in proc.stdout.splitlines():
            token = raw.strip().split()[0] if raw.strip() else ""
            if "/" not in token or token.startswith("http") or token in seen:
                continue
            seen.add(token)
            pid, mid = token.split("/", 1)
            out.append({
                "id": token,
                "providerID": pid,
                "modelID": mid,
                "name": _humanize_name(mid),
                "providerName": pid.capitalize(),
                "free": "free" in token.lower(),
                "reasoning": True,
                "variants": [],
                "released": 0,
            })
        return out
    except Exception:
        return []


def load_models(workdir: str, force_refresh: bool = False) -> Dict[str, Any]:
    now = time.time()
    with _state_lock:
        if (
            not force_refresh
            and _models_cache["payload"] is not None
            and (now - _models_cache["ts"]) < (_models_cache.get("ttl") or MODELS_CACHE_TTL)
        ):
            return _models_cache["payload"]

    provider_names: Dict[str, str] = {}
    st_int, d_int, _ = oc_request("GET", "/api/integration", timeout=6)
    if 200 <= st_int < 300 and isinstance(d_int, dict):
        for item in d_int.get("data") or []:
            if isinstance(item, dict) and item.get("id"):
                provider_names[str(item["id"])] = str(item.get("name") or item["id"])

    models: List[Dict[str, Any]] = []
    source = "api:/api/model"
    err_m: Optional[str] = None
    catalog_deadline = time.time() + max(0.0, MODELS_WAIT)
    while True:
        models = []
        st_m, d_m, err_m = oc_request("GET", "/api/model", timeout=8)
        if 200 <= st_m < 300 and isinstance(d_m, dict):
            for o in d_m.get("data") or []:
                if isinstance(o, dict):
                    entry = _model_from_v2(o, provider_names)
                    if entry:
                        models.append(entry)
        if models or time.time() >= catalog_deadline:
            break
        time.sleep(0.8)

    default_model: Optional[str] = None
    st_def, d_def, _ = oc_request("GET", "/api/model/default", timeout=4)
    if 200 <= st_def < 300 and isinstance(d_def, dict):
        dd = d_def.get("data")
        if isinstance(dd, dict) and dd.get("providerID") and dd.get("id"):
            default_model = f"{dd['providerID']}/{dd['id']}"

    if not models:
        models = _discover_models_cli(workdir)
        source = "cli:opencode models" if models else "empty"

    custom_list = CUSTOM_MODELS.list_public()
    models.sort(key=lambda m: (not m["free"], -(m.get("released") or 0), m["providerName"].lower(), m["name"].lower()))
    models = custom_list + models
    if not default_model and models:
        default_model = models[0]["id"]

    payload: Dict[str, Any] = {
        "source": source,
        "default": default_model or "",
        "count": len(models),
        "models": models,
    }
    if not models and err_m:
        payload["warning"] = err_m

    with _state_lock:
        _models_cache["ts"] = time.time()
        _models_cache["ttl"] = MODELS_CACHE_TTL if models else 3
        _models_cache["payload"] = payload
    return payload


def normalize_v2_session(o: Dict[str, Any]) -> Dict[str, Any]:
    t = o.get("time") if isinstance(o.get("time"), dict) else {}
    m = o.get("model") if isinstance(o.get("model"), dict) else None
    loc = o.get("location") if isinstance(o.get("location"), dict) else {}
    busy_t = t.get("busy") or 0
    idle_t = t.get("idle") or 0
    return {
        "id": o.get("id") or "",
        "title": o.get("title") or (o.get("id") or "")[:12],
        "model": f"{m.get('providerID')}/{m.get('id')}" if m and m.get("providerID") and m.get("id") else None,
        "variant": m.get("variant") if m else None,
        "updated": t.get("updated") or 0,
        "busy": bool(busy_t and busy_t > idle_t),
        "directory": loc.get("directory"),
        "agent": o.get("agent"),
        "parentID": o.get("parentID"),
    }


def normalize_v2_message(o: Dict[str, Any]) -> Optional[Dict[str, Any]]:
    if not isinstance(o, dict):
        return None
    mid = o.get("id") or ""
    mtype = o.get("type") or o.get("role")
    if mtype == "user":
        return {
            "id": mid,
            "role": "user",
            "text": str(o.get("text") or ""),
            "reasoning": "",
            "tools": [],
        }
    if mtype == "assistant":
        texts: List[str] = []
        reasonings: List[str] = []
        tools: List[Dict[str, Any]] = []
        for c in o.get("content") or []:
            if not isinstance(c, dict):
                continue
            ctype = c.get("type")
            if ctype == "text":
                t = c.get("text")
                if t:
                    texts.append(str(t))
            elif ctype == "reasoning":
                r = c.get("text")
                if r:
                    reasonings.append(str(r))
            elif ctype == "tool":
                st = c.get("state") if isinstance(c.get("state"), dict) else {}
                out_parts = [
                    str(x.get("text"))
                    for x in (st.get("content") or [])
                    if isinstance(x, dict) and x.get("text")
                ]
                tools.append({
                    "id": str(c.get("id") or len(tools)),
                    "name": str(c.get("name") or "tool"),
                    "status": str(st.get("status") or "running"),
                    "title": "",
                    "output": "\n".join(out_parts),
                    "error": _extract_error(st.get("error")),
                })
        m_obj = o.get("model") if isinstance(o.get("model"), dict) else {}
        model_label = None
        if m_obj.get("providerID") and m_obj.get("id"):
            model_label = f"{m_obj['providerID']}/{m_obj['id']}"
        elif m_obj.get("id"):
            model_label = str(m_obj["id"])
        return {
            "id": mid,
            "role": "assistant",
            "text": "\n".join(texts).strip(),
            "reasoning": "\n".join(reasonings).strip(),
            "tools": tools,
            "model": model_label,
            "error": _extract_error(o.get("error")),
            "done": bool((o.get("time") or {}).get("completed")),
        }
    if mtype == "idle":
        err = _extract_error(o.get("error"))
        if err:
            return {
                "id": mid,
                "role": "assistant",
                "text": "",
                "reasoning": "",
                "tools": [],
                "error": err,
                "done": True,
            }
    return None


def list_local_directories(target_path: Optional[str]) -> Dict[str, Any]:
    with _state_lock:
        current = target_path or _runtime_state["workdir"]
    try:
        resolved = Path(current).expanduser().resolve()
        if not resolved.exists() or not resolved.is_dir():
            resolved = Path(DEFAULT_WORKDIR).resolve()
    except Exception:
        resolved = Path(DEFAULT_WORKDIR).resolve()

    subdirs: List[Dict[str, Any]] = []
    error: Optional[str] = None
    try:
        for entry in sorted(resolved.iterdir(), key=lambda p: p.name.lower()):
            if entry.is_dir() and not entry.name.startswith("."):
                subdirs.append({"name": entry.name, "path": str(entry)})
            if len(subdirs) >= 120:
                break
    except PermissionError:
        error = "Нет доступа к этой директории"
    except OSError as exc:
        error = str(exc)

    parent = str(resolved.parent) if resolved.parent != resolved else str(resolved)
    return {
        "path": str(resolved),
        "name": resolved.name or str(resolved),
        "parent": parent,
        "home": str(Path.home()),
        "dirs": subdirs,
        "error": error,
    }


# ---------------------------------------------------------------------------
# Custom Third-Party OpenAI-Compatible API Models
# ---------------------------------------------------------------------------
def _normalize_chat_url(endpoint: str) -> str:
    url = str(endpoint or "").strip().rstrip("/")
    if not url:
        return ""
    if url.endswith("/chat/completions") or url.endswith("/completions"):
        return url
    return f"{url}/chat/completions"


class CustomModelsStore:
    def __init__(self) -> None:
        self._lock = threading.Lock()
        ensure_storage()

    def _read(self) -> List[Dict[str, Any]]:
        try:
            raw = json.loads(CUSTOM_MODELS_FILE.read_text(encoding="utf-8"))
            return raw if isinstance(raw, list) else []
        except Exception:
            return []

    def _write(self, items: List[Dict[str, Any]]) -> None:
        CUSTOM_MODELS_FILE.write_text(json.dumps(items, ensure_ascii=False, indent=2), encoding="utf-8")

    def list_public(self) -> List[Dict[str, Any]]:
        with self._lock:
            out = []
            for m in self._read():
                out.append({
                    "id": f"custom:{m['id']}",
                    "raw_id": m["id"],
                    "providerID": "custom",
                    "modelID": m["model"],
                    "name": m["model"],
                    "providerName": "Custom API",
                    "endpoint": m["endpoint"],
                    "has_key": bool(m.get("api_key")),
                    "free": False,
                    "custom": True,
                    "reasoning": True,
                    "variants": ["low", "medium", "high"],
                    "released": int(m.get("created_at") or 0),
                })
            return out

    def get_by_ref(self, model_ref: Optional[str]) -> Optional[Dict[str, Any]]:
        if not model_ref or not str(model_ref).startswith("custom:"):
            return None
        raw_id = str(model_ref).split("custom:", 1)[1].strip()
        with self._lock:
            for m in self._read():
                if m.get("id") == raw_id:
                    return dict(m)
        return None

    def add(self, endpoint: str, api_key: str, model: str) -> Dict[str, Any]:
        ep = str(endpoint or "").strip()
        mdl = str(model or "").strip()
        key = str(api_key or "").strip()
        if not ep or not (ep.startswith("http://") or ep.startswith("https://")):
            raise ValueError("Укажите корректную ссылку эндпоинта (http:// или https://)")
        if not mdl:
            raise ValueError("Укажите название модели")
        entry = {
            "id": uuid.uuid4().hex[:10],
            "endpoint": ep,
            "api_key": key,
            "model": mdl,
            "created_at": int(time.time()),
        }
        with self._lock:
            items = self._read()
            items.insert(0, entry)
            self._write(items)
        return {
            "id": f"custom:{entry['id']}",
            "raw_id": entry["id"],
            "model": mdl,
            "endpoint": ep,
            "has_key": bool(key),
            "custom": True,
        }

    def delete(self, raw_id: str) -> bool:
        clean_id = str(raw_id or "").replace("custom:", "", 1).strip()
        with self._lock:
            items = self._read()
            new_items = [x for x in items if x.get("id") != clean_id]
            if len(new_items) == len(items):
                return False
            self._write(new_items)
            return True


CUSTOM_MODELS = CustomModelsStore()

def _mcp_http_rpc(
    url: str,
    method: str,
    params: Optional[Dict[str, Any]] = None,
    api_key: str = "",
    extra_headers: Optional[Dict[str, str]] = None,
    timeout: int = 12,
    req_id: int = 1,
) -> Dict[str, Any]:
    """Send a JSON-RPC 2.0 HTTP POST request to an MCP server endpoint."""
    clean_url = str(url or "").strip()
    if not clean_url.startswith(("http://", "https://")):
        return {"ok": False, "status": 0, "error": "URL должен начинаться с http:// или https://"}

    payload: Dict[str, Any] = {
        "jsonrpc": "2.0",
        "id": req_id,
        "method": method,
    }
    if params is not None:
        payload["params"] = params

    headers: Dict[str, str] = {
        "Content-Type": "application/json",
        "Accept": "application/json, text/event-stream",
        "User-Agent": "ZeroCode/2.4",
    }
    if api_key:
        headers["Authorization"] = f"Bearer {api_key}"
    if isinstance(extra_headers, dict):
        for k, v in extra_headers.items():
            if k and v is not None:
                headers[str(k)] = str(v)

    req = urllib.request.Request(
        clean_url,
        data=json.dumps(payload).encode("utf-8"),
        headers=headers,
        method="POST",
    )
    t0 = time.time()
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            raw = resp.read().decode("utf-8", errors="replace")
            elapsed_ms = int((time.time() - t0) * 1000)
            ctype = (resp.headers.get("Content-Type") or "").lower()
            parsed: Any = None
            if "text/event-stream" in ctype or raw.lstrip().startswith("event:") or raw.lstrip().startswith("data:"):
                for line in raw.splitlines():
                    s = line.strip()
                    if s.startswith("data:"):
                        chunk = s[5:].strip()
                        if chunk:
                            try:
                                parsed = json.loads(chunk)
                                break
                            except json.JSONDecodeError:
                                continue
            if parsed is None:
                try:
                    parsed = json.loads(raw)
                except json.JSONDecodeError:
                    parsed = {"raw": raw[:2000]}
            err_msg = None
            if isinstance(parsed, dict) and isinstance(parsed.get("error"), dict):
                err_msg = parsed["error"].get("message") or str(parsed["error"])
            return {
                "ok": 200 <= resp.status < 300 and err_msg is None,
                "status": resp.status,
                "latency_ms": elapsed_ms,
                "response": parsed,
                "error": err_msg,
            }
    except urllib.error.HTTPError as exc:
        elapsed_ms = int((time.time() - t0) * 1000)
        body_txt = ""
        try:
            body_txt = exc.read().decode("utf-8", errors="replace")[:1500]
        except Exception:
            pass
        return {
            "ok": False,
            "status": exc.code,
            "latency_ms": elapsed_ms,
            "error": f"HTTP {exc.code}: {body_txt or exc.reason}",
        }
    except Exception as exc:
        elapsed_ms = int((time.time() - t0) * 1000)
        return {
            "ok": False,
            "status": 0,
            "latency_ms": elapsed_ms,
            "error": str(exc),
        }


class CustomizationStore:
    def __init__(self) -> None:
        self._lock = threading.Lock()

    def _read(self) -> Dict[str, Any]:
        ensure_storage()
        try:
            data = json.loads(CUSTOMIZATION_FILE.read_text(encoding="utf-8"))
            if not isinstance(data, dict):
                data = {}
        except Exception:
            data = {}
        return {
            "mcp_servers": data.get("mcp_servers") if isinstance(data.get("mcp_servers"), list) else [],
            "skills": data.get("skills") if isinstance(data.get("skills"), list) else [],
            "auto_skill": bool(data.get("auto_skill", False)),
            "system_prompts": data.get("system_prompts") if isinstance(data.get("system_prompts"), list) else [],
            "theme": {**DEFAULT_CUSTOMIZATION["theme"], **(data.get("theme") if isinstance(data.get("theme"), dict) else {})},
        }

    def _write(self, data: Dict[str, Any]) -> None:
        ensure_storage()
        CUSTOMIZATION_FILE.write_text(json.dumps(data, ensure_ascii=False, indent=2), encoding="utf-8")

    def get_public(self) -> Dict[str, Any]:
        with self._lock:
            data = self._read()
        pub_mcp = []
        for s in data["mcp_servers"]:
            if not isinstance(s, dict):
                continue
            pub_mcp.append({
                "id": s.get("id"),
                "name": s.get("name") or "MCP Server",
                "url": s.get("url") or "",
                "has_api_key": bool(s.get("api_key")),
                "headers": s.get("headers") if isinstance(s.get("headers"), dict) else {},
                "enabled": bool(s.get("enabled", True)),
                "created_at": s.get("created_at") or 0,
            })
        return {
            "mcp_servers": pub_mcp,
            "skills": self._list_disk_skills(),
            "auto_skill": bool(data.get("auto_skill", False)),
            "skills_dir": str(SKILLS_DIR),
            "system_prompts": data["system_prompts"],
            "theme": data["theme"],
        }

    def get_mcp_raw(self, mcp_id_or_url: str) -> Optional[Dict[str, Any]]:
        key = str(mcp_id_or_url or "").strip()
        if not key:
            return None
        with self._lock:
            data = self._read()
        for s in data["mcp_servers"]:
            if s.get("id") == key or s.get("url") == key or (s.get("name") or "").lower() == key.lower():
                return s
        return None

    def upsert_mcp(self, payload: Dict[str, Any]) -> Dict[str, Any]:
        url = str(payload.get("url") or "").strip()
        if not url.startswith(("http://", "https://")):
            raise ValueError("Укажи корректную ссылку MCP (http:// или https://)")
        name = str(payload.get("name") or "").strip() or urllib.parse.urlparse(url).netloc or "MCP Server"
        api_key = str(payload.get("api_key") or "").strip()
        headers_raw = payload.get("headers")
        headers: Dict[str, str] = {}
        if isinstance(headers_raw, dict):
            headers = {str(k): str(v) for k, v in headers_raw.items() if str(k).strip()}
        elif isinstance(headers_raw, str) and headers_raw.strip():
            try:
                parsed = json.loads(headers_raw)
                if not isinstance(parsed, dict):
                    raise ValueError("Headers должны быть JSON-объектом")
                headers = {str(k): str(v) for k, v in parsed.items() if str(k).strip()}
            except json.JSONDecodeError:
                raise ValueError("Headers должны быть валидным JSON-объектом")

        with self._lock:
            data = self._read()
            mcp_id = str(payload.get("id") or "").strip()
            existing = next((x for x in data["mcp_servers"] if x.get("id") == mcp_id), None) if mcp_id else None
            if existing:
                existing["name"] = name[:80]
                existing["url"] = url
                if api_key:
                    existing["api_key"] = api_key
                elif payload.get("clear_api_key"):
                    existing["api_key"] = ""
                if "headers" in payload:
                    existing["headers"] = headers
                if "enabled" in payload:
                    existing["enabled"] = bool(payload["enabled"])
                out = dict(existing)
            else:
                out = {
                    "id": f"mcp_{uuid.uuid4().hex[:8]}",
                    "name": name[:80],
                    "url": url,
                    "api_key": api_key,
                    "headers": headers,
                    "enabled": bool(payload.get("enabled", True)),
                    "created_at": int(time.time()),
                }
                data["mcp_servers"].append(out)
            self._write(data)
        out["has_api_key"] = bool(out.pop("api_key", ""))
        return out

    def patch_mcp(self, mcp_id: str, payload: Dict[str, Any]) -> Optional[Dict[str, Any]]:
        with self._lock:
            data = self._read()
            target = next((x for x in data["mcp_servers"] if x.get("id") == mcp_id), None)
            if not target:
                return None
            if "enabled" in payload:
                target["enabled"] = bool(payload["enabled"])
            if "name" in payload and str(payload["name"]).strip():
                target["name"] = str(payload["name"]).strip()[:80]
            if "url" in payload and str(payload["url"]).strip().startswith(("http://", "https://")):
                target["url"] = str(payload["url"]).strip()
            self._write(data)
            out = dict(target)
        out["has_api_key"] = bool(out.pop("api_key", ""))
        return out

    def delete_mcp(self, mcp_id: str) -> bool:
        with self._lock:
            data = self._read()
            before = len(data["mcp_servers"])
            data["mcp_servers"] = [x for x in data["mcp_servers"] if x.get("id") != mcp_id]
            if len(data["mcp_servers"]) == before:
                return False
            self._write(data)
            return True

    @staticmethod
    def _slugify_skill(raw: str) -> str:
        slug = re.sub(r"[^a-zA-Z0-9_-]+", "-", (raw or "").strip().lower()).strip("-_")
        if not slug:
            slug = f"skill-{uuid.uuid4().hex[:6]}"
        return slug[:64]

    @staticmethod
    def _parse_skill_md(text: str, fallback_slug: str) -> Tuple[str, str, bool, str]:
        name = fallback_slug
        description = ""
        enabled = True
        body = text.strip()
        m = re.match(r"^---\s*\n(.*?)\n---\s*\n?(.*)$", text, re.S)
        if m:
            front, body = m.group(1), m.group(2).strip()
            for line in front.splitlines():
                if ":" not in line:
                    continue
                k, v = line.split(":", 1)
                k = k.strip().lower()
                v = v.strip().strip('"').strip("'")
                if k == "name" and v:
                    name = v[:80]
                elif k in ("description", "trigger"):
                    description = v[:220]
                elif k == "enabled":
                    enabled = v.lower() not in ("false", "0", "no", "off")
        return name, description, enabled, body

    @staticmethod
    def _format_skill_md(name: str, description: str, enabled: bool, body: str) -> str:
        safe_name = name.replace("\n", " ").strip()[:80]
        safe_desc = description.replace("\n", " ").strip()[:220]
        en = "true" if enabled else "false"
        return f"---\nname: {safe_name}\ndescription: {safe_desc}\nenabled: {en}\n---\n\n{body.strip()}\n"

    def _ensure_skills_dir(self) -> Path:
        SKILLS_DIR.mkdir(parents=True, exist_ok=True)
        return SKILLS_DIR

    def _migrate_legacy_skills_if_needed(self) -> None:
        with self._lock:
            data = self._read()
            legacy = data.get("skills") or []
            if not legacy:
                return
            sdir = self._ensure_skills_dir()
            for sk in legacy:
                if not isinstance(sk, dict):
                    continue
                name = str(sk.get("name") or "").strip()
                content = str(sk.get("content") or "").strip()
                if not name or not content:
                    continue
                slug = self._slugify_skill(name)
                sk_file = sdir / slug / "SKILL.md"
                if not sk_file.exists():
                    sk_file.parent.mkdir(parents=True, exist_ok=True)
                    sk_file.write_text(
                        self._format_skill_md(
                            name,
                            str(sk.get("trigger") or sk.get("description") or ""),
                            bool(sk.get("enabled", True)),
                            content,
                        ),
                        encoding="utf-8",
                    )
            data["skills"] = []
            self._write(data)

    def _list_disk_skills(self) -> List[Dict[str, Any]]:
        self._migrate_legacy_skills_if_needed()
        sdir = self._ensure_skills_dir()
        out: List[Dict[str, Any]] = []
        for entry in sorted(sdir.iterdir()):
            if entry.is_dir():
                sk_file = entry / "SKILL.md"
                if not sk_file.is_file():
                    continue
                slug = entry.name
            elif entry.is_file() and entry.suffix.lower() == ".md":
                sk_file = entry
                slug = entry.stem
            else:
                continue
            try:
                raw = sk_file.read_text(encoding="utf-8", errors="replace")
                st = sk_file.stat()
            except Exception:
                continue
            name, desc, enabled, body = self._parse_skill_md(raw, slug)
            out.append({
                "id": slug,
                "name": name,
                "description": desc,
                "trigger": desc,
                "path": str(sk_file),
                "content": body,
                "enabled": enabled,
                "created_at": int(st.st_mtime),
            })
        return out

    def set_auto_skill(self, enabled: bool) -> bool:
        with self._lock:
            data = self._read()
            data["auto_skill"] = bool(enabled)
            self._write(data)
            return bool(data["auto_skill"])

    def is_auto_skill_enabled(self) -> bool:
        with self._lock:
            return bool(self._read().get("auto_skill", False))

    def upsert_skill(self, payload: Dict[str, Any]) -> Dict[str, Any]:
        sdir = self._ensure_skills_dir()
        raw_md = str(payload.get("markdown") or "").strip()
        filename = str(payload.get("filename") or "").strip()
        if raw_md:
            fallback_slug = self._slugify_skill(Path(filename).stem if filename and filename.lower() != "skill.md" else "")
            name, desc, enabled, body = self._parse_skill_md(raw_md, fallback_slug)
            if "enabled" in payload:
                enabled = bool(payload["enabled"])
            slug = self._slugify_skill(str(payload.get("id") or "") or name or fallback_slug)
        else:
            name = str(payload.get("name") or "").strip()
            body = str(payload.get("content") or "").strip()
            if not name or not body:
                raise ValueError("Укажи название и содержимое файла скилла")
            desc = str(payload.get("description") or payload.get("trigger") or "").strip()[:220]
            enabled = bool(payload.get("enabled", True))
            slug = self._slugify_skill(str(payload.get("id") or "") or name)

        sk_file = sdir / slug / "SKILL.md"
        sk_file.parent.mkdir(parents=True, exist_ok=True)
        sk_file.write_text(self._format_skill_md(name, desc, enabled, body), encoding="utf-8")
        return {
            "id": slug,
            "name": name,
            "description": desc,
            "trigger": desc,
            "path": str(sk_file),
            "content": body,
            "enabled": enabled,
            "created_at": int(time.time()),
        }

    def patch_skill(self, sk_id: str, payload: Dict[str, Any]) -> Optional[Dict[str, Any]]:
        slug = self._slugify_skill(sk_id)
        sdir = self._ensure_skills_dir()
        sk_file = sdir / slug / "SKILL.md"
        if not sk_file.is_file():
            alt = sdir / f"{slug}.md"
            if alt.is_file():
                sk_file = alt
            else:
                return None
        raw = sk_file.read_text(encoding="utf-8", errors="replace")
        name, desc, enabled, body = self._parse_skill_md(raw, slug)
        if "name" in payload and str(payload["name"]).strip():
            name = str(payload["name"]).strip()[:80]
        if "description" in payload or "trigger" in payload:
            desc = str(payload.get("description", payload.get("trigger")) or "").strip()[:220]
        if "content" in payload:
            body = str(payload["content"] or "").strip()
        if "enabled" in payload:
            enabled = bool(payload["enabled"])
        sk_file.write_text(self._format_skill_md(name, desc, enabled, body), encoding="utf-8")
        return {
            "id": slug,
            "name": name,
            "description": desc,
            "trigger": desc,
            "path": str(sk_file),
            "content": body,
            "enabled": enabled,
            "created_at": int(sk_file.stat().st_mtime),
        }

    def delete_skill(self, sk_id: str) -> bool:
        slug = self._slugify_skill(sk_id)
        sdir = self._ensure_skills_dir()
        folder = sdir / slug
        if folder.is_dir():
            shutil.rmtree(folder, ignore_errors=True)
            return True
        flat = sdir / f"{slug}.md"
        if flat.is_file():
            flat.unlink(missing_ok=True)
            return True
        return False

    def upsert_prompt(self, payload: Dict[str, Any]) -> Dict[str, Any]:
        name = str(payload.get("name") or "").strip()
        content = str(payload.get("content") or "").strip()
        if not name or not content:
            raise ValueError("Укажи название и текст системного промпта")
        with self._lock:
            data = self._read()
            pr_id = str(payload.get("id") or "").strip()
            existing = next((x for x in data["system_prompts"] if x.get("id") == pr_id), None) if pr_id else None
            if existing:
                existing["name"] = name[:80]
                existing["content"] = content[:8000]
                if "active" in payload:
                    existing["active"] = bool(payload["active"])
                out = dict(existing)
            else:
                out = {
                    "id": f"sp_{uuid.uuid4().hex[:8]}",
                    "name": name[:80],
                    "content": content[:8000],
                    "active": bool(payload.get("active", True)),
                    "created_at": int(time.time()),
                }
                data["system_prompts"].append(out)
            self._write(data)
        return out

    def patch_prompt(self, pr_id: str, payload: Dict[str, Any]) -> Optional[Dict[str, Any]]:
        with self._lock:
            data = self._read()
            target = next((x for x in data["system_prompts"] if x.get("id") == pr_id), None)
            if not target:
                return None
            if "name" in payload:
                target["name"] = str(payload["name"] or "").strip()[:80]
            if "content" in payload:
                target["content"] = str(payload["content"] or "").strip()[:8000]
            if "active" in payload:
                target["active"] = bool(payload["active"])
            self._write(data)
            return dict(target)

    def delete_prompt(self, pr_id: str) -> bool:
        with self._lock:
            data = self._read()
            before = len(data["system_prompts"])
            data["system_prompts"] = [x for x in data["system_prompts"] if x.get("id") != pr_id]
            if len(data["system_prompts"]) == before:
                return False
            self._write(data)
            return True

    def save_theme(self, payload: Dict[str, Any]) -> Dict[str, Any]:
        allowed = {"preset", "bg", "accent", "text", "glass_opacity", "blur", "bg_pattern", "radius", "font_scale"}
        with self._lock:
            data = self._read()
            theme = dict(data["theme"])
            for k in allowed:
                if k in payload and payload[k] is not None:
                    theme[k] = payload[k]
            data["theme"] = theme
            self._write(data)
            return theme

    def build_system_context(self) -> str:
        with self._lock:
            data = self._read()
        parts: List[str] = []
        active_prompts = [p for p in data["system_prompts"] if isinstance(p, dict) and p.get("active") and p.get("content")]
        if active_prompts:
            parts.append("[Системные промпты пользователя]:\n" + "\n\n".join(f"### {p.get('name')}\n{p.get('content')}" for p in active_prompts))
        file_ctx = self.build_skills_file_context()
        if file_ctx:
            parts.append(file_ctx)
        enabled_mcp = [m for m in data["mcp_servers"] if isinstance(m, dict) and m.get("enabled") and m.get("url")]
        if enabled_mcp:
            mcp_lines = [
                f"- {m.get('name')} (id: {m.get('id')}, url: {m.get('url')})"
                for m in enabled_mcp
            ]
            parts.append(
                "[Доступные MCP-серверы (JSON-RPC 2.0 POST; используй инструмент mcp_request или curl)]:\n"
                + "\n".join(mcp_lines)
            )
        return "\n\n".join(parts)


    def build_skills_file_context(self) -> str:
        lines: List[str] = []
        disk_skills = [sk for sk in self._list_disk_skills() if sk.get("enabled")]
        if disk_skills:
            lines.append("[Доступные файлы Skills — читай нужный SKILL.md с диска перед применением]:")
            for sk in disk_skills:
                desc = f" — {sk.get('description')}" if sk.get("description") else ""
                lines.append(f"- {sk.get('name')}: `{sk.get('path')}`{desc}")
        if self.is_auto_skill_enabled():
            lines.append(
                "[Auto-skill ВКЛЮЧЁН]: Если в ходе задачи ты находишь повторяющийся рабочий процесс, "
                "важное правило проекта или удачное решение, самостоятельно создай или обнови файл "
                f"`{SKILLS_DIR}/<slug>/SKILL.md` (с YAML frontmatter: name, description, enabled: true) "
                "и краткими инструкциями в теле файла."
            )
        lines.append(
            "[ZeroCode UI]: Для интерактивных виджетов, анимаций, графиков или SVG/Canvas "
            "оборачивай самодостаточный HTML+CSS+JS в блок ```widget ... ``` — он запустится "
            "прямо в чате. Чтобы прикрепить созданный файл или картинку к ответу, укажи "
            "![имя](/root/projects/...) для изображений или [attach:/root/projects/...] для файлов."
        )
        return "\n".join(lines)


CUSTOMIZATION = CustomizationStore()




# ---------------------------------------------------------------------------
# Built-in Termux Terminal History & Tool-Calling Engine for Custom API Models
# ---------------------------------------------------------------------------
_term_lock = threading.Lock()
_term_history: List[Dict[str, Any]] = []
MAX_TERM_HISTORY = 80
MAX_TOOL_TURNS = 10


_AGENT_HINT_RE = re.compile(r"(агент|agent|tradeplace|трейдплейс|zc-agent)", re.IGNORECASE)


def _with_opencode_agent_hint(text: str, force: bool = False) -> str:
    if not force and not _AGENT_HINT_RE.search(text or ""):
        return text
    cli_path = str(BASE_DIR / "zc-agent")
    py_bin = os.environ.get("ZEROCODE_PYTHON") or sys.executable or "python3"
    cli_cmd = f'"{py_bin}" "{cli_path}"'
    hint = (
        f"[ZeroCode CLI для управления агентами и Tradeplace — выполняй через shell]:\n"
        f"- {cli_cmd} list\n"
        f"- {cli_cmd} start <id_or_name> \"<задача>\" [--workdir PATH]\n"
        f"- {cli_cmd} stop <id_or_name>\n"
        f"- {cli_cmd} log <id_or_name> [--tail 40]\n"
        f"- {cli_cmd} tradeplace read\n"
        f"- {cli_cmd} tradeplace post <key> \"<value>\" [--author OpenCode]\n\n"
    )
    cust = CUSTOMIZATION.build_system_context()
    prefix = (hint + cust) if cust else hint.rstrip()
    return f"<!--ZC_SYS_START-->\n{prefix}\n<!--ZC_SYS_END-->\n\n{text}"

def _strip_zc_system_prefix(text: str) -> str:
    if not text:
        return ""
    s = str(text)
    if "<!--ZC_SYS_END-->" in s:
        s = s.split("<!--ZC_SYS_END-->", 1)[1].lstrip("\r\n")
    # Fallback for older messages saved before markers were added
    markers = (
        "[ZeroCode CLI для управления агентами и Tradeplace",
        "[Системные промпты пользователя]:",
        "[Доступные файлы Skills",
        "[Auto-skill ВКЛЮЧЁН]:",
        "[Доступные MCP-серверы",
        "[ZeroCode UI]:",
    )
    if any(s.lstrip().startswith(m) for m in markers):
        # Drop leading bracketed system blocks separated by blank lines
        blocks = s.split("\n\n")
        kept = []
        skipping = True
        for b in blocks:
            bs = b.lstrip()
            if skipping and (
                any(bs.startswith(m) for m in markers)
                or bs.startswith("- ")
                or bs.startswith("### ")
                or "zc-agent" in bs
                or "SKILL.md" in bs
                or "mcp_request" in bs
                or "[ZeroCode UI]:" in bs
            ):
                continue
            skipping = False
            kept.append(b)
        if kept:
            s = "\n\n".join(kept).strip()
    return s

AGENT_TOOLS_SCHEMA: List[Dict[str, Any]] = [
    {
        "type": "function",
        "function": {
            "name": "run_command",
            "description": "Execute a shell command in the current Termux/Linux working directory to run scripts, install packages, check tests, or inspect the system.",
            "parameters": {
                "type": "object",
                "properties": {
                    "command": {"type": "string", "description": "Shell command to execute."},
                    "timeout": {"type": "integer", "description": "Timeout in seconds (default 45, max 120)."},
                },
                "required": ["command"],
            },
        },
    },
    {
        "type": "function",
        "function": {
            "name": "mcp_request",
            "description": "Send a JSON-RPC 2.0 request to a configured MCP server URL, name, or ID (e.g. initialize, tools/list, tools/call).",
            "parameters": {
                "type": "object",
                "properties": {
                    "server": {"type": "string", "description": "Saved MCP server id, name, or full http(s) URL."},
                    "method": {"type": "string", "description": "JSON-RPC method, e.g. initialize, tools/list, tools/call."},
                    "params": {"type": "object", "description": "Optional JSON-RPC params object."},
                },
                "required": ["server", "method"],
            },
        },
    },
    {
        "type": "function",
        "function": {
            "name": "read_file",
            "description": "Read the UTF-8 contents of a file inside the working directory or by path.",
            "parameters": {
                "type": "object",
                "properties": {
                    "path": {"type": "string", "description": "Relative or absolute file path."},
                },
                "required": ["path"],
            },
        },
    },
    {
        "type": "function",
        "function": {
            "name": "write_file",
            "description": "Create or overwrite a file with the given content. Parent directories are created automatically.",
            "parameters": {
                "type": "object",
                "properties": {
                    "path": {"type": "string", "description": "Relative or absolute file path."},
                    "content": {"type": "string", "description": "Full file content to write."},
                },
                "required": ["path", "content"],
            },
        },
    },
    {
        "type": "function",
        "function": {
            "name": "list_files",
            "description": "List files and subdirectories in the working directory or a specified subfolder.",
            "parameters": {
                "type": "object",
                "properties": {
                    "path": {"type": "string", "description": "Optional directory path (defaults to working directory)."},
                },
            },
        },
    },
    {
        "type": "function",
        "function": {
            "name": "list_agents",
            "description": "List all ZeroCode agent profiles with their IDs, names, roles, models, and live runtime statuses.",
            "parameters": {"type": "object", "properties": {}},
        },
    },
    {
        "type": "function",
        "function": {
            "name": "start_agent",
            "description": "Start a ZeroCode agent profile with a specific task in the background. You can specify agent by id or name (e.g. 'Architect', 'Coder', 'Reviewer').",
            "parameters": {
                "type": "object",
                "properties": {
                    "agent": {"type": "string", "description": "Agent ID or name."},
                    "task": {"type": "string", "description": "Clear task prompt for the agent."},
                    "model": {"type": "string", "description": "Optional model override."},
                    "reasoning": {"type": "string", "description": "Optional reasoning level: off, low, medium, high."},
                },
                "required": ["agent", "task"],
            },
        },
    },
    {
        "type": "function",
        "function": {
            "name": "stop_agent",
            "description": "Stop a currently running ZeroCode agent by ID or name.",
            "parameters": {
                "type": "object",
                "properties": {
                    "agent": {"type": "string", "description": "Agent ID or name."},
                },
                "required": ["agent"],
            },
        },
    },
    {
        "type": "function",
        "function": {
            "name": "get_agent_log",
            "description": "Read the live status, task, reasoning, tools, error, and output of a ZeroCode agent.",
            "parameters": {
                "type": "object",
                "properties": {
                    "agent": {"type": "string", "description": "Agent ID or name."},
                },
                "required": ["agent"],
            },
        },
    },
    {
        "type": "function",
        "function": {
            "name": "tradeplace_read",
            "description": "Read shared context notes and list shared files in Agent Tradeplace.",
            "parameters": {"type": "object", "properties": {}},
        },
    },
    {
        "type": "function",
        "function": {
            "name": "tradeplace_post",
            "description": "Save a shared key/value context note to Agent Tradeplace so other agents can read it.",
            "parameters": {
                "type": "object",
                "properties": {
                    "key": {"type": "string", "description": "Short context key."},
                    "value": {"type": "string", "description": "Context text or summary."},
                },
                "required": ["key", "value"],
            },
        },
    },
]


def _record_term(entry: Dict[str, Any]) -> Dict[str, Any]:
    with _term_lock:
        _term_history.append(entry)
        if len(_term_history) > MAX_TERM_HISTORY:
            del _term_history[:-MAX_TERM_HISTORY]
    return entry


def get_term_history() -> List[Dict[str, Any]]:
    with _term_lock:
        return list(_term_history)


def clear_term_history() -> None:
    with _term_lock:
        _term_history.clear()


def exec_term_command(command: str, workdir: str, timeout: int = 45, source: str = "user") -> Dict[str, Any]:
    cmd = str(command or "").strip()
    if not cmd:
        return {"ok": False, "command": "", "stdout": "", "stderr": "Empty command", "exit_code": 1, "workdir": workdir, "duration_ms": 0, "source": source, "ts": int(time.time())}
    cwd = workdir if os.path.isdir(workdir) else DEFAULT_WORKDIR
    t0 = time.time()
    capped_timeout = max(3, min(int(timeout or 45), 120))
    try:
        run_kwargs: Dict[str, Any] = {"shell": True}
        if SHELL_BIN:
            run_kwargs["executable"] = SHELL_BIN
        proc = subprocess.run(
            cmd,
            cwd=cwd,
            capture_output=True,
            text=True,
            timeout=capped_timeout,
            env={**os.environ, "NO_COLOR": "1"},
            **run_kwargs,
        )
        stdout = (proc.stdout or "")[-12000:]
        stderr = (proc.stderr or "")[-8000:]
        code = proc.returncode
    except subprocess.TimeoutExpired:
        stdout, stderr, code = "", f"Command timed out after {capped_timeout}s", 124
    except Exception as exc:
        stdout, stderr, code = "", str(exc), 1

    entry = {
        "id": f"cmd_{uuid.uuid4().hex[:8]}",
        "command": cmd,
        "stdout": stdout,
        "stderr": stderr,
        "exit_code": code,
        "ok": code == 0,
        "workdir": cwd,
        "duration_ms": int((time.time() - t0) * 1000),
        "source": source,
        "ts": int(time.time()),
    }
    return _record_term(entry)


def _resolve_tool_path(raw_path: str, workdir: str) -> Path:
    p = Path(str(raw_path or ".")).expanduser()
    if not p.is_absolute():
        p = Path(workdir) / p
    return p.resolve()


def _resolve_agent_id(ref: str) -> Optional[str]:
    needle = str(ref or "").strip().lower()
    if not needle:
        return None
    for ag in AGENTS.list_agents():
        if str(ag.get("id") or "").lower() == needle or str(ag.get("name") or "").lower() == needle:
            return str(ag["id"])
    return None


def _execute_agent_tool(name: str, args: Dict[str, Any], workdir: str, source: str = "agent") -> Tuple[str, str]:
    """Execute one local Termux tool call and return (result_text, status)."""
    try:
        if name == "run_command":
            res = exec_term_command(str(args.get("command") or ""), workdir, int(args.get("timeout") or 45), source=source)
            parts = [f"exit_code: {res['exit_code']}"]
            if res["stdout"]:
                parts.append(f"stdout:\n{res['stdout']}")
            if res["stderr"]:
                parts.append(f"stderr:\n{res['stderr']}")
            return "\n".join(parts), ("completed" if res["ok"] else "error")

        if name == "read_file":
            target = _resolve_tool_path(str(args.get("path") or ""), workdir)
            if not target.exists() or not target.is_file():
                return f"Error: file not found: {target}", "error"
            content = target.read_text(encoding="utf-8", errors="replace")
            if len(content) > 20000:
                content = content[:20000] + "\n... [truncated]"
            return content, "completed"

        if name == "write_file":
            target = _resolve_tool_path(str(args.get("path") or ""), workdir)
            target.parent.mkdir(parents=True, exist_ok=True)
            content = str(args.get("content") or "")
            target.write_text(content, encoding="utf-8")
            _record_term({
                "id": f"cmd_{uuid.uuid4().hex[:8]}",
                "command": f"write_file {target}",
                "stdout": f"Saved {len(content.encode('utf-8'))} bytes",
                "stderr": "",
                "exit_code": 0,
                "ok": True,
                "workdir": workdir,
                "duration_ms": 1,
                "source": source,
                "ts": int(time.time()),
            })
            return f"Successfully wrote {len(content)} chars to {target}", "completed"

        if name == "list_files":
            target = _resolve_tool_path(str(args.get("path") or "."), workdir)
            if not target.exists() or not target.is_dir():
                return f"Error: directory not found: {target}", "error"
            items: List[str] = []
            for entry in sorted(target.iterdir(), key=lambda x: (not x.is_dir(), x.name.lower())):
                if entry.name in (".git", "node_modules", "__pycache__"):
                    continue
                items.append(f"{entry.name}/" if entry.is_dir() else entry.name)
                if len(items) >= 150:
                    items.append("... [more]")
                    break
            return "\n".join(items) if items else "(empty directory)", "completed"

        if name == "list_agents":
            rows = []
            for ag in AGENTS.list_agents():
                rt = ag.get("runtime") or {}
                rows.append({
                    "id": ag.get("id"),
                    "name": ag.get("name"),
                    "role": ag.get("role"),
                    "model": ag.get("model") or "default",
                    "status": rt.get("status", "idle"),
                    "last_task": (rt.get("last_task") or "")[:120],
                    "output_preview": (rt.get("last_output") or "")[:200],
                    "error": rt.get("error"),
                })
            return json.dumps(rows, ensure_ascii=False, indent=2), "completed"

        if name == "start_agent":
            aid = _resolve_agent_id(str(args.get("agent") or ""))
            if not aid:
                return f"Error: agent not found: {args.get('agent')}", "error"
            override = {"directory": workdir}
            if args.get("model"):
                override["model"] = str(args["model"])
            if args.get("reasoning"):
                override["reasoning"] = str(args["reasoning"])
            ok, msg, ag = AGENTS.start_agent(aid, str(args.get("task") or ""), override)
            if ok:
                _record_term({
                    "id": f"cmd_{uuid.uuid4().hex[:8]}",
                    "command": f"start_agent {ag['name']}: {str(args.get('task') or '')[:80]}",
                    "stdout": f"Started agent {ag['name']} ({aid})",
                    "stderr": "",
                    "exit_code": 0,
                    "ok": True,
                    "workdir": workdir,
                    "duration_ms": 1,
                    "source": source,
                    "ts": int(time.time()),
                })
                return json.dumps({"ok": True, "id": aid, "name": ag["name"], "status": "running"}, ensure_ascii=False), "completed"
            return f"Error: {msg}", "error"

        if name == "stop_agent":
            aid = _resolve_agent_id(str(args.get("agent") or ""))
            if not aid:
                return f"Error: agent not found: {args.get('agent')}", "error"
            ok, msg = AGENTS.stop_agent(aid)
            return json.dumps({"ok": ok, "id": aid, "message": msg}, ensure_ascii=False), "completed"

        if name == "get_agent_log":
            aid = _resolve_agent_id(str(args.get("agent") or ""))
            if not aid:
                return f"Error: agent not found: {args.get('agent')}", "error"
            ag = AGENTS.get_agent(aid)
            if not ag:
                return f"Error: agent not found: {args.get('agent')}", "error"
            rt = ag.get("runtime") or {}
            return json.dumps({
                "id": ag.get("id"),
                "name": ag.get("name"),
                "status": rt.get("status"),
                "task": rt.get("last_task"),
                "output": (rt.get("last_output") or "")[:8000],
                "reasoning": (rt.get("last_reasoning") or "")[:3000],
                "tools": rt.get("last_tools") or [],
                "error": rt.get("error"),
            }, ensure_ascii=False, indent=2), "completed"

        if name == "tradeplace_read":
            data = TRADEPLACE.list_all()
            return json.dumps(data, ensure_ascii=False, indent=2), "completed"

        if name == "mcp_request":
            srv_ref = str(args.get("server") or "").strip()
            method = str(args.get("method") or "tools/list").strip()
            params = args.get("params") if isinstance(args.get("params"), dict) else None
            saved = CUSTOMIZATION.get_mcp_raw(srv_ref)
            if saved:
                res = _mcp_http_rpc(
                    saved["url"], method, params,
                    api_key=saved.get("api_key") or "",
                    extra_headers=saved.get("headers") or {},
                )
            else:
                res = _mcp_http_rpc(srv_ref, method, params)
            return json.dumps(res, ensure_ascii=False, indent=2)[:12000], ("completed" if res.get("ok") else "error")

        if name == "tradeplace_post":
            entry = TRADEPLACE.upsert_context(
                str(args.get("key") or ""),
                str(args.get("value") or ""),
                author=source or "AI",
            )
            return json.dumps(entry, ensure_ascii=False), "completed"

        return f"Unknown tool: {name}", "error"
    except Exception as exc:
        return f"Tool error ({name}): {exc}", "error"


def _openai_one_call(
    url: str,
    headers: Dict[str, str],
    body: Dict[str, Any],
    on_delta: Optional[Any] = None,
    on_reasoning: Optional[Any] = None,
    stop_flag: Optional[threading.Event] = None,
    text_prefix: str = "",
    reason_prefix: str = "",
) -> Tuple[str, str, List[Dict[str, Any]], int, Optional[str]]:
    """Run one streaming (or JSON fallback) OpenAI-compatible chat/completions call."""
    req = urllib.request.Request(url, data=json.dumps(body).encode("utf-8"), headers=headers, method="POST")
    t_buf: List[str] = []
    r_buf: List[str] = []
    tc_map: Dict[int, Dict[str, Any]] = {}
    msg_extra_ref: List[Optional[Dict[str, Any]]] = [None]

    try:
        with urllib.request.urlopen(req, timeout=REQUEST_TIMEOUT) as resp:
            ctype = (resp.headers.get("Content-Type") or "").lower()
            if "text/event-stream" in ctype:
                for raw_line in resp:
                    if stop_flag and stop_flag.is_set():
                        break
                    line = raw_line.decode("utf-8", errors="replace").strip()
                    if not line.startswith("data:"):
                        continue
                    payload = line[5:].strip()
                    if payload == "[DONE]":
                        break
                    try:
                        chunk = json.loads(payload)
                    except json.JSONDecodeError:
                        continue
                    if not isinstance(chunk, dict):
                        continue
                    if chunk.get("error"):
                        return "".join(t_buf), "".join(r_buf), [], resp.status, (
                            _extract_error(chunk.get("error")) or "Ошибка потока модели"
                        )
                    choices = chunk.get("choices") or []
                    if not choices:
                        continue
                    choice = choices[0] if isinstance(choices[0], dict) else {}
                    delta = choice.get("delta")
                    if not isinstance(delta, dict):
                        delta = choice.get("message") if isinstance(choice.get("message"), dict) else {}
                    rc = delta.get("reasoning_content") or delta.get("reasoning") or ""
                    if isinstance(rc, list):
                        rc = "".join(
                            str(x.get("text") or "") if isinstance(x, dict) else str(x)
                            for x in rc
                            if (isinstance(x, dict) and x.get("text")) or isinstance(x, str)
                        )
                    if rc:
                        r_buf.append(str(rc))
                        if on_reasoning:
                            on_reasoning(str(rc), reason_prefix + "".join(r_buf))
                    tc = delta.get("content") or ""
                    if isinstance(tc, list):
                        tc = "".join(
                            str(x.get("text") or "") if isinstance(x, dict) else str(x)
                            for x in tc
                            if (isinstance(x, dict) and x.get("text")) or isinstance(x, str)
                        )
                    if tc:
                        t_buf.append(str(tc))
                        if on_delta:
                            on_delta(str(tc), text_prefix + "".join(t_buf))
                    if isinstance(delta.get("extra_content"), dict):
                        delta_extra = delta["extra_content"]
                        # Keep latest message-level extra_content (e.g. Gemini thought_signature)
                        msg_extra_ref[0] = delta_extra
                    for item in delta.get("tool_calls") or []:
                        if not isinstance(item, dict):
                            continue
                        idx = int(item.get("index") or 0)
                        slot = tc_map.setdefault(idx, {"id": "", "type": "function", "function": {"name": "", "arguments": ""}})
                        if item.get("id"):
                            slot["id"] = str(item["id"])
                        if isinstance(item.get("extra_content"), dict):
                            slot["extra_content"] = item["extra_content"]
                        fn = item.get("function") or {}
                        if fn.get("name"):
                            slot["function"]["name"] += str(fn["name"])
                        if fn.get("arguments"):
                            slot["function"]["arguments"] += str(fn["arguments"])
                tool_calls = [tc_map[k] for k in sorted(tc_map.keys())]
                if tool_calls and msg_extra_ref[0] and "extra_content" not in tool_calls[0]:
                    tool_calls[0]["extra_content"] = msg_extra_ref[0]
                return "".join(t_buf), "".join(r_buf), tool_calls, resp.status, None
            else:
                raw = resp.read().decode("utf-8", errors="replace")
                parsed = json.loads(raw)
                choices = parsed.get("choices") or []
                msg = (choices[0].get("message") or {}) if choices else {}
                text = str(msg.get("content") or "")
                reason = str(msg.get("reasoning_content") or msg.get("reasoning") or "")
                tcs = msg.get("tool_calls") or []
                if tcs and isinstance(msg.get("extra_content"), dict) and isinstance(tcs[0], dict) and "extra_content" not in tcs[0]:
                    tcs[0]["extra_content"] = msg["extra_content"]
                if reason and on_reasoning:
                    on_reasoning(reason, reason_prefix + reason)
                if text and on_delta:
                    on_delta(text, text_prefix + text)
                return text, reason, tcs, resp.status, None
    except urllib.error.HTTPError as e:
        raw = e.read().decode("utf-8", errors="replace") if e.fp else ""
        msg = raw[:400] or f"HTTP {e.code}"
        try:
            p = json.loads(raw)
            if isinstance(p, dict):
                err_o = p.get("error")
                msg = (err_o.get("message") if isinstance(err_o, dict) else p.get("message")) or msg
        except Exception:
            pass
        return "".join(t_buf), "".join(r_buf), [], e.code, msg
    except Exception as exc:
        return "".join(t_buf), "".join(r_buf), [], 0, str(exc)


def call_custom_openai_stream(
    cfg: Dict[str, Any],
    messages: List[Dict[str, Any]],
    reasoning_effort: Optional[str] = None,
    on_delta: Optional[Any] = None,
    on_reasoning: Optional[Any] = None,
    on_tool: Optional[Any] = None,
    stop_flag: Optional[threading.Event] = None,
    workdir: Optional[str] = None,
    enable_tools: bool = True,
    source_label: str = "api-agent",
) -> Tuple[str, str, List[Dict[str, Any]], Optional[str]]:
    """
    Call any OpenAI-compatible endpoint with an agentic Termux tool loop:
    run_command, read_file, write_file, list_files.
    """
    url = _normalize_chat_url(cfg["endpoint"])
    headers = {
        "Content-Type": "application/json",
        "Accept": "text/event-stream, application/json",
        "User-Agent": "ZeroCode/2.3",
    }
    if cfg.get("api_key"):
        headers["Authorization"] = f"Bearer {cfg['api_key']}"

    cwd = workdir or _runtime_state["workdir"] or DEFAULT_WORKDIR
    conv: List[Dict[str, Any]] = list(messages)

    if enable_tools:
        tool_sys = (
            f"Ты работаешь внутри Termux/Linux (рабочая папка: {cwd}). "
            "У тебя есть реальные инструменты: run_command, read_file, write_file, list_files, ""а также управление агентами ZeroCode: list_agents, start_agent, stop_agent, get_agent_log, ""и общее хранилище Tradeplace: tradeplace_read, tradeplace_post. "
            "Вместо того чтобы просто выдавать сырой код в чат, создавай и редактируй файлы через write_file, "
            "проверяй результат и запускай тесты/скрипты через run_command, а пользователю давай краткий итог."
        )
        cust_ctx = CUSTOMIZATION.build_system_context()
        full_sys = (tool_sys + "\n\n" + cust_ctx) if cust_ctx else tool_sys
        if conv and conv[0].get("role") == "system":
            conv[0] = {"role": "system", "content": conv[0]["content"] + "\n\n" + full_sys}
        else:
            conv.insert(0, {"role": "system", "content": full_sys})

    all_tools: List[Dict[str, Any]] = []
    acc_text = ""
    acc_reason = ""
    use_tools = enable_tools

    for _turn in range(MAX_TOOL_TURNS if enable_tools else 1):
        if stop_flag and stop_flag.is_set():
            break

        body: Dict[str, Any] = {
            "model": cfg["model"],
            "messages": conv,
            "stream": True,
        }
        if use_tools:
            body["tools"] = AGENT_TOOLS_SCHEMA
            body["tool_choice"] = "auto"
        if reasoning_effort and reasoning_effort != "off":
            body["reasoning_effort"] = reasoning_effort

        max_attempts = 3 if enable_tools else 2
        turn_text = ""
        turn_reason = ""
        tool_calls: List[Dict[str, Any]] = []
        status = 0
        err: Optional[str] = None
        for attempt in range(max_attempts):
            if stop_flag and stop_flag.is_set():
                break
            turn_text, turn_reason, tool_calls, status, err = _openai_one_call(
                url, headers, body,
                on_delta=on_delta,
                on_reasoning=on_reasoning,
                stop_flag=stop_flag,
                text_prefix=acc_text,
                reason_prefix=acc_reason,
            )

            # If provider rejects `tools` or `reasoning_effort` with HTTP 400, retry once gracefully
            if (
                status == 400
                and (use_tools or "reasoning_effort" in body)
                and "thought_signature" not in (err or "").lower()
            ):
                if err and ("reasoning" in err.lower() or "thinking" in err.lower()):
                    body.pop("reasoning_effort", None)
                elif use_tools:
                    use_tools = False
                    body.pop("tools", None)
                    body.pop("tool_choice", None)
                else:
                    body.pop("reasoning_effort", None)
                turn_text, turn_reason, tool_calls, status, err = _openai_one_call(
                    url, headers, body,
                    on_delta=on_delta,
                    on_reasoning=on_reasoning,
                    stop_flag=stop_flag,
                    text_prefix=acc_text,
                    reason_prefix=acc_reason,
                )

            no_output = not turn_text and not turn_reason and not tool_calls
            transient = bool(err) and (
                status in (0, 408, 409, 425, 429) or status >= 500
            )
            empty_reply = (not err) and no_output
            if (transient or empty_reply) and no_output and attempt < max_attempts - 1:
                if not (stop_flag and stop_flag.is_set()):
                    time.sleep(min(1.8, 0.5 * (attempt + 1)))
                continue
            break

        if err:
            if turn_text:
                acc_text = acc_text + ("\n" if acc_text else "") + turn_text
            if turn_reason:
                acc_reason = acc_reason + ("\n" if acc_reason else "") + turn_reason
            return acc_text.strip(), acc_reason.strip(), all_tools, err

        if not turn_text and not turn_reason and not tool_calls:
            return acc_text.strip(), acc_reason.strip(), all_tools, "Модель вернула пустой ответ"

        if turn_reason:
            acc_reason = (acc_reason + ("\n" if acc_reason else "") + turn_reason)
        if turn_text:
            acc_text = (acc_text + ("\n" if acc_text else "") + turn_text)

        if not tool_calls:
            break

        # Append assistant message with tool_calls
        assistant_msg: Dict[str, Any] = {"role": "assistant", "content": turn_text or None, "tool_calls": tool_calls}
        conv.append(assistant_msg)

        for tc in tool_calls:
            if stop_flag and stop_flag.is_set():
                break
            tc_id = tc.get("id") or f"call_{uuid.uuid4().hex[:8]}"
            fn = tc.get("function") or {}
            fn_name = str(fn.get("name") or "")
            raw_args = str(fn.get("arguments") or "{}")
            try:
                args = json.loads(raw_args) if raw_args.strip() else {}
            except json.JSONDecodeError:
                args = {}

            title = str(args.get("command") or args.get("path") or "")[:60]
            tool_rec = {"id": tc_id, "name": fn_name, "title": title, "status": "running"}
            all_tools.append(tool_rec)
            if on_tool:
                on_tool(dict(tool_rec))

            result_text, tool_status = _execute_agent_tool(fn_name, args, cwd, source=source_label)
            tool_rec["status"] = tool_status
            if on_tool:
                on_tool(dict(tool_rec))

            conv.append({
                "role": "tool",
                "tool_call_id": tc_id,
                "name": fn_name,
                "content": result_text,
            })

    return acc_text.strip(), acc_reason.strip(), all_tools, None


# ---------------------------------------------------------------------------
# Agent Tradeplace (shared context blackboard + shared files)
# ---------------------------------------------------------------------------
class TradeplaceStore:
    def __init__(self) -> None:
        self._lock = threading.Lock()
        ensure_storage()

    def _read_ctx(self) -> List[Dict[str, Any]]:
        try:
            raw = json.loads(TRADEPLACE_CONTEXT_FILE.read_text(encoding="utf-8"))
            return raw if isinstance(raw, list) else []
        except Exception:
            return []

    def _write_ctx(self, items: List[Dict[str, Any]]) -> None:
        TRADEPLACE_CONTEXT_FILE.write_text(json.dumps(items, ensure_ascii=False, indent=2), encoding="utf-8")

    def list_all(self) -> Dict[str, Any]:
        with self._lock:
            ctx = self._read_ctx()
            files: List[Dict[str, Any]] = []
            for p in sorted(TRADEPLACE_FILES_DIR.iterdir(), key=lambda x: x.name.lower()):
                if p.is_file():
                    st = p.stat()
                    files.append({
                        "name": p.name,
                        "path": str(p),
                        "size": st.st_size,
                        "updated_at": int(st.st_mtime),
                    })
            return {
                "dir": str(TRADEPLACE_FILES_DIR),
                "context": ctx,
                "files": files,
            }

    def upsert_context(self, key: str, value: str, author: str = "User") -> Dict[str, Any]:
        clean_key = str(key or "").strip()[:80]
        clean_val = str(value or "").strip()
        if not clean_key:
            raise ValueError("Укажите ключ контекста")
        now = int(time.time())
        with self._lock:
            items = self._read_ctx()
            for item in items:
                if item.get("key") == clean_key:
                    item["value"] = clean_val
                    item["author"] = author
                    item["updated_at"] = now
                    self._write_ctx(items)
                    return item
            entry = {
                "id": f"ctx_{uuid.uuid4().hex[:8]}",
                "key": clean_key,
                "value": clean_val,
                "author": author,
                "updated_at": now,
            }
            items.insert(0, entry)
            self._write_ctx(items[:100])
            return entry

    def delete_context(self, ctx_id: str) -> bool:
        with self._lock:
            items = self._read_ctx()
            new_items = [x for x in items if x.get("id") != ctx_id]
            if len(new_items) == len(items):
                return False
            self._write_ctx(new_items)
            return True

    def save_file(self, name: str, content: str) -> Dict[str, Any]:
        fname = _safe_filename(name)
        target = TRADEPLACE_FILES_DIR / fname
        target.write_text(str(content or ""), encoding="utf-8")
        st = target.stat()
        return {"name": fname, "path": str(target), "size": st.st_size, "updated_at": int(st.st_mtime)}

    def read_file(self, name: str) -> Tuple[Optional[str], Optional[str]]:
        fname = _safe_filename(name)
        target = TRADEPLACE_FILES_DIR / fname
        if not target.exists() or not target.is_file():
            return None, None
        return fname, target.read_text(encoding="utf-8", errors="replace")

    def delete_file(self, name: str) -> bool:
        fname = _safe_filename(name)
        target = TRADEPLACE_FILES_DIR / fname
        if target.exists() and target.is_file():
            target.unlink()
            return True
        return False

    def build_prompt_snapshot(self, max_chars: int = 3000) -> str:
        data = self.list_all()
        lines: List[str] = []
        if data["context"]:
            lines.append("[Agent Tradeplace — общий контекст]")
            for item in data["context"][:12]:
                val = str(item.get("value") or "")[:400]
                lines.append(f"- {item.get('key')} ({item.get('author', 'User')}): {val}")
        if data["files"]:
            lines.append(f"[Agent Tradeplace — общие файлы в {data['dir']}]")
            for f in data["files"][:20]:
                lines.append(f"- {f['name']} ({f['size']} bytes)")
        joined = "\n".join(lines)
        return joined[:max_chars]


# ---------------------------------------------------------------------------
# Shared OpenCode v2 event-stream helpers (used by chat + agents)
# ---------------------------------------------------------------------------
def _open_opencode_event_stream(
    event_q: "queue.Queue[Optional[Dict[str, Any]]]",
    stop_evt: threading.Event,
    connected: threading.Event,
    err_box: List[str],
) -> Any:
    """Start a background reader for OpenCode /api/event.

    Returns a ``close()`` callable that unblocks/closes the underlying socket
    so the reader thread never lingers for REQUEST_TIMEOUT after a request ends.
    """
    url = f"{_runtime_state['opencode_url']}/api/event"
    headers = auth_headers()
    headers["Accept"] = "text/event-stream"
    headers["Connection"] = "keep-alive"
    resp_ref: List[Any] = [None]

    def close() -> None:
        stop_evt.set()
        resp = resp_ref[0]
        if resp is not None:
            try:
                resp.close()
            except Exception:
                pass

    def read_events() -> None:
        attempts = 0
        max_attempts = 4
        try:
            while not stop_evt.is_set() and attempts < max_attempts:
                req = urllib.request.Request(url, headers=headers, method="GET")
                resp = None
                try:
                    resp = urllib.request.urlopen(req, timeout=25)
                    resp_ref[0] = resp
                    if resp.status != 200:
                        err_box[:] = [f"OpenCode /api/event HTTP {resp.status}"]
                        attempts += 1
                        if attempts >= max_attempts:
                            return
                        stop_evt.wait(0.5)
                        continue
                    connected.set()
                    attempts = 0
                    buf: List[str] = []
                    while not stop_evt.is_set():
                        try:
                            raw_line = resp.readline()
                        except (socket.timeout, TimeoutError):
                            # Idle event stream: reconnect instead of dying/stalling.
                            break
                        if not raw_line:
                            break
                        line = raw_line.decode("utf-8", errors="replace").rstrip("\r\n")
                        if line.startswith("data:"):
                            buf.append(line[5:].lstrip())
                        elif line == "":
                            if buf:
                                try:
                                    evt = json.loads("\n".join(buf))
                                    if isinstance(evt, dict):
                                        event_q.put(evt)
                                except json.JSONDecodeError:
                                    pass
                                buf.clear()
                except Exception as ex:
                    if stop_evt.is_set():
                        return
                    err_box[:] = [f"OpenCode /api/event error: {ex}"]
                    attempts += 1
                    if attempts >= max_attempts:
                        return
                    stop_evt.wait(0.5)
                else:
                    if not stop_evt.is_set():
                        stop_evt.wait(0.3)
                finally:
                    try:
                        if resp is not None:
                            resp.close()
                    except Exception:
                        pass
                    if resp_ref[0] is resp:
                        resp_ref[0] = None
        finally:
            event_q.put(None)

    threading.Thread(target=read_events, daemon=True).start()
    return close


def _opencode_session_active(
    session_id: str,
    prev_ids: set,
    started: bool,
    started_at: float,
    min_wait: float = 25.0,
) -> bool:
    """Best-effort check whether an OpenCode v2 session is still generating."""
    try:
        st_s, d_s, _ = oc_request("GET", f"/api/session/{session_id}", timeout=8)
        if 200 <= st_s < 300 and isinstance(d_s, dict):
            s_obj = d_s.get("data") if isinstance(d_s.get("data"), dict) else d_s
            if isinstance(s_obj, dict):
                t = s_obj.get("time") if isinstance(s_obj.get("time"), dict) else {}
                busy = t.get("busy") or 0
                idle = t.get("idle") or 0
                if busy and busy > idle:
                    return True
    except Exception:
        pass
    try:
        st_m, data_m, _ = oc_request("GET", f"/api/session/{session_id}/message", query={"limit": 12}, timeout=8)
        if not (200 <= st_m < 300 and isinstance(data_m, dict)):
            return False
        msgs = data_m.get("data") or []
        saw_new_assistant = False
        for m in msgs:
            if not isinstance(m, dict):
                continue
            info = m.get("info") if isinstance(m.get("info"), dict) else m
            mid = str(m.get("id") or info.get("id") or "")
            mtype = str(
                m.get("type") or m.get("role") or info.get("type") or info.get("role") or ""
            )
            if mtype != "assistant" or (mid and mid in prev_ids):
                continue
            saw_new_assistant = True
            tinfo = info.get("time") if isinstance(info.get("time"), dict) else None
            if tinfo is None:
                tinfo = m.get("time") if isinstance(m.get("time"), dict) else {}
            if not tinfo.get("completed"):
                return True
            parts = m.get("parts") or m.get("content") or []
            for p in parts:
                if not isinstance(p, dict):
                    continue
                pt = str(p.get("type") or "")
                st_p = p.get("state") if isinstance(p.get("state"), dict) else {}
                if pt == "tool" and str(st_p.get("status") or "").lower() in ("pending", "running", "in_progress"):
                    return True
        if not saw_new_assistant and not started and (time.time() - started_at) < min_wait:
            return True
    except Exception:
        return False
    return False


def _fetch_latest_reply_wait(
    session_id: str,
    prev_ids: set,
    retries: int = 4,
    delay: float = 0.35,
) -> Tuple[Optional[Dict[str, Any]], Optional[str]]:
    """Fetch the newest new assistant message, retrying briefly for persistence lag."""
    last_err: Optional[str] = None
    for attempt in range(max(1, retries)):
        st, data, err = oc_request("GET", f"/api/session/{session_id}/message", query={"limit": 50}, timeout=12)
        if err:
            last_err = err
        if 200 <= st < 300 and isinstance(data, dict):
            raw_msgs = [x for x in (data.get("data") or []) if isinstance(x, dict)]
            # Detect ordering if timestamps are present (API may return newest-first).
            timed: List[Tuple[int, float]] = []
            for i, raw in enumerate(raw_msgs):
                t = raw.get("time") if isinstance(raw.get("time"), dict) else {}
                info = raw.get("info") if isinstance(raw.get("info"), dict) else None
                if not t and info and isinstance(info.get("time"), dict):
                    t = info["time"]
                ts = t.get("created") or 0
                if ts:
                    timed.append((i, float(ts)))
            chronological = len(timed) >= 2 and timed[-1][1] > timed[0][1]

            candidates: List[Tuple[Tuple[float, float, float], Dict[str, Any]]] = []
            for idx, raw in enumerate(raw_msgs):
                info = raw.get("info") if isinstance(raw.get("info"), dict) else raw
                rid = str(raw.get("id") or info.get("id") or "")
                if rid and rid in prev_ids:
                    continue
                norm = normalize_v2_message(raw)
                if not norm:
                    continue
                if norm.get("error"):
                    last_err = norm["error"]
                if norm.get("role") == "assistant" and (
                    norm.get("text") or norm.get("reasoning") or norm.get("tools")
                ):
                    t = raw.get("time") if isinstance(raw.get("time"), dict) else {}
                    if not t and isinstance(info.get("time"), dict):
                        t = info["time"]
                    created = float(t.get("created") or 0)
                    completed = float(t.get("completed") or 0)
                    tie = float(idx if chronological else -idx)
                    candidates.append(((created, completed, tie), norm))
            if candidates:
                candidates.sort(key=lambda x: x[0])
                latest = candidates[-1][1]
                if last_err and not latest.get("error"):
                    latest["error"] = last_err
                return latest, None
            if last_err:
                return {"role": "assistant", "text": "", "reasoning": "", "tools": [], "error": last_err}, last_err
        if attempt < retries - 1:
            time.sleep(delay)
    return None, last_err


# ---------------------------------------------------------------------------
# Agent Profiles + Controller + Runtime
# ---------------------------------------------------------------------------
class AgentManager:
    def __init__(self, tradeplace: TradeplaceStore) -> None:
        self.tradeplace = tradeplace
        self._lock = threading.Lock()
        self._runtime: Dict[str, Dict[str, Any]] = {}
        self._stop_flags: Dict[str, threading.Event] = {}
        ensure_storage()

    def _agent_sessions_path(self) -> str:
        return os.path.join(str(DATA_DIR), "agent_sessions.json")

    def _record_agent_session(self, sid: str) -> None:
        if not sid:
            return
        try:
            os.makedirs(str(DATA_DIR), exist_ok=True)
            ids = set(self.get_agent_session_ids())
            ids.add(str(sid))
            with open(self._agent_sessions_path(), "w", encoding="utf-8") as f:
                json.dump(sorted(ids), f, ensure_ascii=False)
        except Exception:
            pass

    def get_agent_session_ids(self) -> set:
        ids = set()
        try:
            with self._lock:
                for rt in self._runtime.values():
                    sid = (rt or {}).get("session_id")
                    if sid:
                        ids.add(str(sid))
        except Exception:
            pass
        try:
            p = self._agent_sessions_path()
            if os.path.isfile(p):
                with open(p, "r", encoding="utf-8") as f:
                    data = json.load(f)
                if isinstance(data, list):
                    for x in data:
                        if x:
                            ids.add(str(x))
        except Exception:
            pass
        return ids

    def _read_profiles(self) -> List[Dict[str, Any]]:
        try:
            raw = json.loads(PROFILES_FILE.read_text(encoding="utf-8"))
            return raw if isinstance(raw, list) else []
        except Exception:
            return []

    def _write_profiles(self, profiles: List[Dict[str, Any]]) -> None:
        PROFILES_FILE.write_text(json.dumps(profiles, ensure_ascii=False, indent=2), encoding="utf-8")

    def _default_rt(self) -> Dict[str, Any]:
        return {
            "status": "idle",
            "session_id": None,
            "last_task": "",
            "last_output": "",
            "last_reasoning": "",
            "last_tools": [],
            "error": None,
            "started_at": None,
            "finished_at": None,
        }

    def list_agents(self) -> List[Dict[str, Any]]:
        with self._lock:
            profiles = self._read_profiles()
            out = []
            for p in profiles:
                aid = p.get("id")
                rt = dict(self._runtime.get(aid) or self._default_rt())
                out.append({**p, "runtime": rt})
            return out

    def get_agent(self, agent_id: str) -> Optional[Dict[str, Any]]:
        with self._lock:
            for p in self._read_profiles():
                if p.get("id") == agent_id:
                    rt = dict(self._runtime.get(agent_id) or self._default_rt())
                    return {**p, "runtime": rt}
        return None

    def create_profile(self, data: Dict[str, Any]) -> Dict[str, Any]:
        name = str(data.get("name") or "Agent").strip()[:40]
        profile = {
            "id": f"ag_{uuid.uuid4().hex[:8]}",
            "name": name,
            "role": str(data.get("role") or "Ассистент").strip()[:40],
            "avatar": str(data.get("avatar") or "cpu").strip(),
            "color": str(data.get("color") or "#60a5fa").strip(),
            "system_prompt": str(data.get("system_prompt") or "").strip(),
            "model": str(data.get("model") or "").strip(),
            "reasoning": str(data.get("reasoning") or "medium").strip(),
            "workdir": str(data.get("workdir") or "").strip(),
            "include_tradeplace": bool(data.get("include_tradeplace", True)),
            "auto_publish": bool(data.get("auto_publish", True)),
            "created_at": int(time.time()),
        }
        with self._lock:
            profiles = self._read_profiles()
            profiles.append(profile)
            self._write_profiles(profiles)
            return {**profile, "runtime": self._default_rt()}

    def update_profile(self, agent_id: str, data: Dict[str, Any]) -> Optional[Dict[str, Any]]:
        allowed = (
            "name", "role", "avatar", "color", "system_prompt",
            "model", "reasoning", "workdir", "include_tradeplace", "auto_publish",
        )
        with self._lock:
            profiles = self._read_profiles()
            for p in profiles:
                if p.get("id") == agent_id:
                    for k in allowed:
                        if k in data:
                            if k in ("include_tradeplace", "auto_publish"):
                                p[k] = bool(data[k])
                            else:
                                p[k] = str(data[k] or "").strip()
                    self._write_profiles(profiles)
                    rt = dict(self._runtime.get(agent_id) or self._default_rt())
                    return {**p, "runtime": rt}
        return None

    def delete_profile(self, agent_id: str) -> bool:
        self.stop_agent(agent_id)
        with self._lock:
            profiles = self._read_profiles()
            new_profiles = [p for p in profiles if p.get("id") != agent_id]
            if len(new_profiles) == len(profiles):
                return False
            self._write_profiles(new_profiles)
            self._runtime.pop(agent_id, None)
            self._stop_flags.pop(agent_id, None)
            return True

    def start_agent(self, agent_id: str, task: str, override: Optional[Dict[str, Any]] = None) -> Tuple[bool, str, Optional[Dict[str, Any]]]:
        task = str(task or "").strip()
        if not task:
            return False, "Введите задачу для агента", None
        override = override or {}

        with self._lock:
            profile = next((dict(p) for p in self._read_profiles() if p.get("id") == agent_id), None)
            if not profile:
                return False, "Агент не найден", None
            cur_rt = self._runtime.get(agent_id)
            if cur_rt and cur_rt.get("status") == "running":
                return False, "Агент уже выполняет задачу", None

            stop_flag = threading.Event()
            self._stop_flags[agent_id] = stop_flag
            rt = {
                "status": "running",
                "session_id": (cur_rt or {}).get("session_id"),
                "last_task": task,
                "last_output": "",
                "last_reasoning": "",
                "last_tools": [],
                "error": None,
                "started_at": int(time.time()),
                "finished_at": None,
            }
            self._runtime[agent_id] = rt

        workdir = (
            override.get("directory")
            or profile.get("workdir")
            or _runtime_state["workdir"]
            or DEFAULT_WORKDIR
        )
        model_str = override.get("model") or profile.get("model") or None
        reasoning = override.get("reasoning") or profile.get("reasoning") or "medium"

        worker = threading.Thread(
            target=self._run_worker,
            args=(profile, task, workdir, model_str, reasoning, stop_flag),
            daemon=True,
        )
        worker.start()
        return True, "started", {**profile, "runtime": dict(rt)}

    def stop_agent(self, agent_id: str) -> Tuple[bool, str]:
        with self._lock:
            flag = self._stop_flags.get(agent_id)
            if flag:
                flag.set()
            rt = self._runtime.get(agent_id)
            sid = rt.get("session_id") if rt else None
            if rt and rt.get("status") == "running":
                rt["status"] = "stopped"
                rt["finished_at"] = int(time.time())
        if sid:
            oc_request("POST", f"/api/session/{sid}/interrupt", body={}, timeout=8)
        return True, "stopped"

    def _run_worker(
        self,
        profile: Dict[str, Any],
        task: str,
        workdir: str,
        model_str: Optional[str],
        reasoning: str,
        stop_flag: threading.Event,
    ) -> None:
        aid = profile["id"]
        custom_cfg = CUSTOM_MODELS.get_by_ref(model_str)
        if custom_cfg:
            sys_parts: List[str] = [f"[Роль агента: {profile.get('name')} — {profile.get('role')}]"]
            if profile.get("system_prompt"):
                sys_parts.append(profile["system_prompt"])
            if profile.get("include_tradeplace"):
                snap = self.tradeplace.build_prompt_snapshot()
                if snap:
                    sys_parts.append(snap)
            msgs = [
                {"role": "system", "content": "\n\n".join(sys_parts)},
                {"role": "user", "content": task},
            ]
            def _on_d(_c: str, full: str) -> None:
                with self._lock:
                    if aid in self._runtime:
                        self._runtime[aid]["last_output"] = full
            def _on_r(_c: str, full: str) -> None:
                with self._lock:
                    if aid in self._runtime:
                        self._runtime[aid]["last_reasoning"] = full
            def _on_t(tinfo: Dict[str, Any]) -> None:
                with self._lock:
                    if aid in self._runtime:
                        cur = self._runtime[aid].setdefault("last_tools", [])
                        idx = next((i for i, x in enumerate(cur) if x.get("id") == tinfo.get("id")), -1)
                        if idx >= 0:
                            cur[idx] = tinfo
                        else:
                            cur.append(tinfo)
            final_text, final_reason, final_tools, err = call_custom_openai_stream(
                custom_cfg, msgs, reasoning, on_delta=_on_d, on_reasoning=_on_r, on_tool=_on_t,
                stop_flag=stop_flag, workdir=workdir, enable_tools=True, source_label=str(profile.get("name") or "agent")
            )
            with self._lock:
                rt = self._runtime.get(aid)
                if rt:
                    rt["last_output"] = final_text
                    rt["last_reasoning"] = final_reason
                    rt["last_tools"] = final_tools
                    rt["finished_at"] = int(time.time())
                    if stop_flag.is_set():
                        rt["status"] = "stopped"
                    elif err and not final_text:
                        rt["status"] = "error"
                        rt["error"] = err
                    else:
                        rt["status"] = "completed"
                        rt["error"] = err
            if not stop_flag.is_set() and final_text and profile.get("auto_publish", True):
                try:
                    summary = final_text if len(final_text) <= 800 else final_text[:800] + "..."
                    self.tradeplace.upsert_context(
                        key=f"{profile.get('name')}:последний_ответ",
                        value=summary,
                        author=str(profile.get("name") or "Agent"),
                    )
                except Exception:
                    pass
            return

        model_ref = parse_model_ref(model_str, reasoning)

        # Create isolated OpenCode v2 session for this agent
        session_id: Optional[str] = None
        ses_body: Dict[str, Any] = {
            "agent": "build",
            "location": {"directory": workdir},
        }
        if model_ref:
            ses_body["model"] = model_ref
        st, data, err = oc_request("POST", "/api/session", body=ses_body, timeout=12)
        if 200 <= st < 300 and isinstance(data, dict):
            session_id = (data.get("data") or {}).get("id") if isinstance(data.get("data"), dict) else data.get("id")

        if not session_id:
            with self._lock:
                rt = self._runtime.get(aid) or self._default_rt()
                rt["status"] = "error"
                rt["error"] = err or f"POST /api/session failed ({st})"
                rt["finished_at"] = int(time.time())
                self._runtime[aid] = rt
            return

        with self._lock:
            if aid in self._runtime:
                self._runtime[aid]["session_id"] = str(session_id)
                self._record_agent_session(str(session_id))

        # Build prompt with Profile System Prompt + optional Tradeplace snapshot
        prompt_parts: List[str] = [f"[Роль агента: {profile.get('name')} — {profile.get('role')}]"]
        if profile.get("system_prompt"):
            prompt_parts.append(profile["system_prompt"])
        if profile.get("include_tradeplace"):
            snap = self.tradeplace.build_prompt_snapshot()
            if snap:
                prompt_parts.append(snap)
        prompt_parts.append(f"[Задача]\n{task}")
        full_prompt = "\n\n".join(prompt_parts)

        # Subscribe to /api/event before dispatching prompt
        event_q: "queue.Queue[Optional[Dict[str, Any]]]" = queue.Queue()
        stop_evt = threading.Event()
        connected = threading.Event()
        agent_err_box: List[str] = []
        close_sse = _open_opencode_event_stream(event_q, stop_evt, connected, agent_err_box)
        connected.wait(timeout=1.5)

        p_st, _, p_err = oc_request("POST", f"/api/session/{session_id}/prompt", body={"text": _with_opencode_agent_hint(full_prompt, force=True)}, timeout=15)
        if not (200 <= p_st < 300):
            close_sse()
            with self._lock:
                if aid in self._runtime:
                    self._runtime[aid]["status"] = "error"
                    self._runtime[aid]["error"] = p_err or f"Prompt failed ({p_st})"
                    self._runtime[aid]["finished_at"] = int(time.time())
            return

        live_text: Dict[Tuple[str, int], str] = {}
        live_reason: Dict[Tuple[str, int], str] = {}
        started = False
        finished = False
        pending_finish_at: Optional[float] = None
        stream_started_at = time.time()
        deadline = time.time() + REQUEST_TIMEOUT

        while time.time() < deadline and not finished and not stop_flag.is_set():
            try:
                evt = event_q.get(timeout=0.5)
            except queue.Empty:
                if pending_finish_at is not None and time.time() >= pending_finish_at:
                    if _opencode_session_active(session_id, set(), started, stream_started_at):
                        pending_finish_at = time.time() + 5.0
                        deadline = max(deadline, time.time() + 180)
                    else:
                        finished = True
                continue
            if evt is None:
                if _opencode_session_active(session_id, set(), started, stream_started_at):
                    pending_finish_at = time.time() + 4.0
                    continue
                break
            etype = str(evt.get("type") or "")
            edata = evt.get("data") if isinstance(evt.get("data"), dict) else {}
            if edata.get("sessionID") != session_id:
                continue
            if etype not in (
                "session.execution.completed",
                "session.execution.idle",
                "session.execution.failed",
                "session.execution.aborted",
                "session.execution.cancelled",
                "session.execution.stopped",
            ):
                pending_finish_at = None
                deadline = max(deadline, time.time() + 180)
            if etype == "session.text.delta":
                started = True
                key = (str(edata.get("assistantMessageID") or ""), int(edata.get("ordinal") or 0))
                live_text[key] = live_text.get(key, "") + str(edata.get("delta") or "")
                joined = "\n".join(v for _, v in sorted(live_text.items()) if v)
                with self._lock:
                    if aid in self._runtime:
                        self._runtime[aid]["last_output"] = joined
            elif etype == "session.reasoning.delta":
                started = True
                key = (str(edata.get("assistantMessageID") or ""), int(edata.get("ordinal") or 0))
                live_reason[key] = live_reason.get(key, "") + str(edata.get("delta") or "")
                joined = "\n".join(v for _, v in sorted(live_reason.items()) if v)
                with self._lock:
                    if aid in self._runtime:
                        self._runtime[aid]["last_reasoning"] = joined
            elif etype == "session.execution.started":
                started = True
                pending_finish_at = None
                deadline = max(deadline, time.time() + 180)
            elif etype in (
                "session.execution.failed",
                "session.execution.aborted",
                "session.execution.cancelled",
                "session.execution.stopped",
            ):
                err_text = _extract_error(edata.get("error"))
                if err_text:
                    agent_err_box[:] = [err_text]
                finished = True
            elif etype in ("session.execution.completed", "session.execution.idle"):
                # Completed/idle fires between tool steps; wait briefly for the next step.
                pending_finish_at = time.time() + (10.0 if started else 4.0)

        close_sse()

        # Refetch stored message to capture tools & errors accurately
        final_text = "\n".join(v for _, v in sorted(live_text.items()) if v).strip()
        final_reason = "\n".join(v for _, v in sorted(live_reason.items()) if v).strip()
        final_tools: List[Dict[str, Any]] = []
        final_err: Optional[str] = None

        reply, reply_err = _fetch_latest_reply_wait(session_id, set(), retries=3, delay=0.3)
        if reply_err:
            final_err = reply_err
        if reply:
            if reply.get("error"):
                final_err = reply["error"]
            if reply.get("text"):
                final_text = reply["text"]
            if reply.get("reasoning"):
                final_reason = reply["reasoning"]
            if reply.get("tools"):
                final_tools = reply["tools"]
        if not final_text and not final_reason and not final_err and agent_err_box:
            final_err = agent_err_box[0]
        if not final_text and not final_reason and not final_tools and not final_err:
            final_err = "Модель завершила запрос без ответа"

        with self._lock:
            rt = self._runtime.get(aid)
            if not rt:
                return
            rt["last_output"] = final_text
            rt["last_reasoning"] = final_reason
            rt["last_tools"] = final_tools
            rt["finished_at"] = int(time.time())
            if stop_flag.is_set():
                rt["status"] = "stopped"
            elif final_err and not final_text:
                rt["status"] = "error"
                rt["error"] = final_err
            else:
                rt["status"] = "completed"
                rt["error"] = final_err

        # Auto-publish short result to Agent Tradeplace
        if not stop_flag.is_set() and final_text and profile.get("auto_publish", True):
            try:
                summary = final_text if len(final_text) <= 800 else final_text[:800] + "..."
                self.tradeplace.upsert_context(
                    key=f"{profile.get('name')}:последний_ответ",
                    value=summary,
                    author=str(profile.get("name") or "Agent"),
                )
            except Exception:
                pass


TRADEPLACE = TradeplaceStore()
AGENTS = AgentManager(TRADEPLACE)


_DISCONNECT_ERRORS = (BrokenPipeError, ConnectionResetError, ConnectionAbortedError, TimeoutError, OSError)


class ZeroCodeHTTPServer(ThreadingHTTPServer):
    allow_reuse_address = True
    daemon_threads = True
    request_queue_size = 128

    def handle_error(self, request: Any, client_address: Any) -> None:
        exc = sys.exc_info()[1]
        if isinstance(exc, (BrokenPipeError, ConnectionResetError, ConnectionAbortedError, TimeoutError)):
            return
        super().handle_error(request, client_address)


def _existing_server_healthy(port: int) -> bool:
    """Return True if another ZeroCode server already answers on this port."""
    try:
        req = urllib.request.Request(
            f"http://127.0.0.1:{port}/api/health",
            headers={"Accept": "application/json", "Connection": "close"},
            method="GET",
        )
        with urllib.request.urlopen(req, timeout=1.5) as resp:
            if 200 <= resp.status < 300:
                json.loads(resp.read().decode("utf-8", errors="replace") or "{}")
                return True
    except Exception:
        pass
    return False


class ZeroCodeHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def handle(self) -> None:
        try:
            super().handle()
        except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError, TimeoutError):
            self.close_connection = True

    def log_message(self, format: str, *args: Any) -> None:
        ts = time.strftime("%H:%M:%S")
        sys.stdout.write(f"[{ts}] {self.address_string()} - {format % args}\n")
        sys.stdout.flush()

    def _set_cors(self) -> None:
        self.send_header("Access-Control-Allow-Origin", "*")
        self.send_header("Access-Control-Allow-Methods", "GET, POST, PUT, PATCH, DELETE, OPTIONS")
        self.send_header("Access-Control-Allow-Headers", "Content-Type, Authorization, X-OpenCode-Directory")

    def _send_json(self, status: int, data: Any) -> None:
        body = json.dumps(data, ensure_ascii=False).encode("utf-8")
        try:
            self.send_response(status)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Cache-Control", "no-store")
            self._set_cors()
            self.end_headers()
            self.wfile.write(body)
            self.wfile.flush()
        except _DISCONNECT_ERRORS:
            self.close_connection = True

    def _send_html(self, path: Path) -> None:
        if not path.exists():
            self._send_json(404, {"error": f"{path.name} not found"})
            return
        body = path.read_bytes()
        ctype, _ = mimetypes.guess_type(str(path))
        try:
            self.send_response(200)
            self.send_header("Content-Type", f"{ctype or 'text/html'}; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Cache-Control", "no-cache")
            self._set_cors()
            self.end_headers()
            self.wfile.write(body)
            self.wfile.flush()
        except _DISCONNECT_ERRORS:
            self.close_connection = True

    def _read_json(self) -> Dict[str, Any]:
        length = int(self.headers.get("Content-Length") or "0")
        if length <= 0:
            return {}
        try:
            raw = self.rfile.read(length).decode("utf-8", errors="replace")
        except _DISCONNECT_ERRORS:
            self.close_connection = True
            return {}
        try:
            data = json.loads(raw)
            return data if isinstance(data, dict) else {}
        except json.JSONDecodeError:
            return {}

    def _sse_write(self, event: str, data: Any) -> bool:
        try:
            payload = json.dumps(data, ensure_ascii=False)
            chunk = f"event: {event}\ndata: {payload}\n\n".encode("utf-8")
            self.wfile.write(chunk)
            self.wfile.flush()
            return True
        except _DISCONNECT_ERRORS:
            self.close_connection = True
            return False

    def do_OPTIONS(self) -> None:
        try:
            self.send_response(HTTPStatus.NO_CONTENT)
            self._set_cors()
            self.end_headers()
        except _DISCONNECT_ERRORS:
            self.close_connection = True

    def do_GET(self) -> None:
        parsed = urllib.parse.urlparse(self.path)
        path = parsed.path
        qs = urllib.parse.parse_qs(parsed.query)
        workdir = self.headers.get("X-OpenCode-Directory") or (qs.get("directory") or [None])[0]
        if not workdir:
            with _state_lock:
                workdir = _runtime_state["workdir"]

        if path == "/favicon.ico":
            try:
                self.send_response(HTTPStatus.NO_CONTENT)
                self.end_headers()
            except _DISCONNECT_ERRORS:
                self.close_connection = True
            return

        if path in ("/", "/index.html"):
            self._send_html(INDEX_HTML)
            return

        if path == "/api/health":
            st, data, err = oc_request("GET", "/api/info", timeout=4)
            ok = 200 <= st < 300
            version = None
            if isinstance(data, dict):
                inner = data.get("data") if isinstance(data.get("data"), dict) else data
                version = inner.get("version") or (inner.get("server") or {}).get("version")
            self._send_json(200, {
                "ok": ok,
                "status": st,
                "opencode_url": _runtime_state["opencode_url"],
                "version": version,
                "workdir": workdir,
                "lan_url": f"http://{get_lan_ip()}:{SERVER_PORT}",
                "error": None if ok else (err or "OpenCode server unreachable"),
            })
            return

        if path == "/api/customization":
            self._send_json(200, CUSTOMIZATION.get_public())
            return

        if path == "/api/custom-models":
            self._send_json(200, {"models": CUSTOM_MODELS.list_public()})
            return

        if path == "/api/models":
            force_refresh = (qs.get("refresh") or ["0"])[0] in ("1", "true", "yes")
            self._send_json(200, load_models(workdir, force_refresh=force_refresh))
            return

        if path == "/api/limits":
            st, data, err = oc_request("GET", "/api/experimental/usage/limits", timeout=6)
            if 200 <= st < 300 and isinstance(data, dict):
                self._send_json(200, data.get("data") or data)
            else:
                self._send_json(502 if st == 0 else st, {"error": err or "Limits unavailable"})
            return

        if path == "/api/terminal/history":
            self._send_json(200, {"history": get_term_history(), "workdir": workdir})
            return

        if path == "/api/dirs":
            target = (qs.get("path") or [None])[0]
            self._send_json(200, list_local_directories(target))
            return

        # --- Agent Profiles / Controller / Runtime ---
        if path == "/api/agents":
            self._send_json(200, {"agents": AGENTS.list_agents()})
            return

        if path.startswith("/api/agents/") and path.endswith("/log"):
            parts = path.strip("/").split("/")
            if len(parts) == 4:
                aid = urllib.parse.unquote(parts[2])
                ag = AGENTS.get_agent(aid)
                if not ag:
                    self._send_json(404, {"error": "Агент не найден"})
                    return
                self._send_json(200, ag)
                return

        # --- Agent Tradeplace ---
        if path == "/api/tradeplace":
            self._send_json(200, TRADEPLACE.list_all())
            return

        if path.startswith("/api/tradeplace/files/"):
            fname = urllib.parse.unquote(path.split("/api/tradeplace/files/", 1)[1])
            saved_name, content = TRADEPLACE.read_file(fname)
            if saved_name is None:
                self._send_json(404, {"error": "Файл не найден"})
                return
            self._send_json(200, {"name": saved_name, "content": content})
            return

        # --- OpenCode Sessions ---
        if path == "/api/sessions":
            st, data, err = oc_request("GET", "/api/session", timeout=8)
            if 200 <= st < 300 and isinstance(data, dict):
                raw_list = data.get("data") or []
                agent_sids = AGENTS.get_agent_session_ids()
                items = [
                    normalize_v2_session(s)
                    for s in raw_list
                    if isinstance(s, dict)
                    and s.get("parentID") is None
                    and str(s.get("id") or "") not in agent_sids
                ]
                items.sort(key=lambda s: s.get("updated") or 0, reverse=True)
                self._send_json(200, {"sessions": items})
            else:
                self._send_json(502 if st == 0 else st, {"error": err or "Failed to list sessions", "sessions": []})
            return

        if path.startswith("/api/sessions/") and path.endswith("/messages"):
            parts = path.strip("/").split("/")
            if len(parts) == 4:
                sid = urllib.parse.unquote(parts[2])
                st, data, err = oc_request("GET", f"/api/session/{sid}/message", query={"limit": 200}, timeout=12)
                if 200 <= st < 300 and isinstance(data, dict):
                    raw_msgs = data.get("data") or []
                    msgs = [m for m in (normalize_v2_message(x) for x in reversed(raw_msgs)) if m is not None]
                    self._send_json(200, {"messages": msgs})
                else:
                    self._send_json(502 if st == 0 else st, {"error": err or "Failed to load messages"})
                return

        self._send_json(404, {"error": "Not found"})

    def do_POST(self) -> None:
        parsed = urllib.parse.urlparse(self.path)
        path = parsed.path
        body = self._read_json()
        workdir = body.get("directory") or self.headers.get("X-OpenCode-Directory")
        if not workdir:
            with _state_lock:
                workdir = _runtime_state["workdir"]

        if path == "/api/terminal":
            cmd = str(body.get("command") or "").strip()
            res = exec_term_command(cmd, workdir, int(body.get("timeout") or 45), source="user")
            self._send_json(200, res)
            return

        if path == "/api/workdir":
            new_dir = str(body.get("path") or "").strip()
            resolved = Path(new_dir).expanduser().resolve()
            if not resolved.exists() or not resolved.is_dir():
                self._send_json(400, {"error": "Директория не найдена"})
                return
            with _state_lock:
                _runtime_state["workdir"] = str(resolved)
                _models_cache["ts"] = 0.0
            self._send_json(200, {"workdir": str(resolved), "name": resolved.name or str(resolved)})
            return

        if path == "/api/customization/mcp":
            try:
                self._send_json(200, CUSTOMIZATION.upsert_mcp(body))
            except ValueError as exc:
                self._send_json(400, {"error": str(exc)})
            return

        if path == "/api/customization/mcp/test":
            mcp_id = str(body.get("id") or "").strip()
            url = str(body.get("url") or "").strip()
            api_key = str(body.get("api_key") or "").strip()
            headers = body.get("headers") if isinstance(body.get("headers"), dict) else {}
            if mcp_id:
                saved = CUSTOMIZATION.get_mcp_raw(mcp_id)
                if not saved:
                    self._send_json(404, {"error": "MCP-сервер не найден"})
                    return
                url = saved["url"]
                api_key = saved.get("api_key") or ""
                headers = saved.get("headers") or {}
            init_res = _mcp_http_rpc(
                url,
                "initialize",
                {
                    "protocolVersion": "2024-11-05",
                    "capabilities": {},
                    "clientInfo": {"name": "ZeroCode", "version": "2.4"},
                },
                api_key=api_key,
                extra_headers=headers,
                req_id=1,
            )
            tools_res = _mcp_http_rpc(
                url,
                "tools/list",
                {},
                api_key=api_key,
                extra_headers=headers,
                req_id=2,
            )
            tools_list = []
            if isinstance(tools_res.get("response"), dict):
                result_obj = tools_res["response"].get("result")
                if isinstance(result_obj, dict) and isinstance(result_obj.get("tools"), list):
                    tools_list = result_obj["tools"]
            self._send_json(200, {
                "ok": bool(init_res.get("ok") or tools_res.get("ok")),
                "initialize": init_res,
                "tools_list": tools_res,
                "tools": tools_list,
            })
            return

        if path == "/api/customization/mcp/call":
            srv_ref = str(body.get("id") or body.get("url") or "").strip()
            method = str(body.get("method") or "tools/list").strip()
            params = body.get("params") if isinstance(body.get("params"), dict) else None
            saved = CUSTOMIZATION.get_mcp_raw(srv_ref)
            if saved:
                res = _mcp_http_rpc(
                    saved["url"], method, params,
                    api_key=saved.get("api_key") or "",
                    extra_headers=saved.get("headers") or {},
                )
            else:
                res = _mcp_http_rpc(srv_ref, method, params)
            self._send_json(200, res)
            return

        if path == "/api/customization/skills":
            try:
                self._send_json(200, CUSTOMIZATION.upsert_skill(body))
            except ValueError as exc:
                self._send_json(400, {"error": str(exc)})
            return

        if path == "/api/customization/auto-skill":
            enabled = CUSTOMIZATION.set_auto_skill(bool(body.get("enabled", False)))
            self._send_json(200, {"ok": True, "auto_skill": enabled})
            return

        if path == "/api/customization/prompts":
            try:
                self._send_json(200, CUSTOMIZATION.upsert_prompt(body))
            except ValueError as exc:
                self._send_json(400, {"error": str(exc)})
            return

        # --- Agent Profiles & Controller ---
        if path == "/api/custom-models":
            try:
                entry = CUSTOM_MODELS.add(str(body.get("endpoint") or ""), str(body.get("api_key") or ""), str(body.get("model") or ""))
                with _state_lock:
                    _models_cache["ts"] = 0.0
                self._send_json(200, entry)
            except ValueError as exc:
                self._send_json(400, {"error": str(exc)})
            return

        if path == "/api/agents":
            created = AGENTS.create_profile(body)
            self._send_json(200, created)
            return

        if path.startswith("/api/agents/") and path.endswith("/start"):
            parts = path.strip("/").split("/")
            if len(parts) == 4:
                aid = urllib.parse.unquote(parts[2])
                ok, msg, ag = AGENTS.start_agent(aid, str(body.get("task") or ""), body)
                self._send_json(200 if ok else 400, {"ok": ok, "message": msg, "agent": ag})
                return

        if path.startswith("/api/agents/") and path.endswith("/stop"):
            parts = path.strip("/").split("/")
            if len(parts) == 4:
                aid = urllib.parse.unquote(parts[2])
                ok, msg = AGENTS.stop_agent(aid)
                self._send_json(200, {"ok": ok, "message": msg})
                return

        # --- Agent Tradeplace ---
        if path == "/api/tradeplace/context":
            try:
                entry = TRADEPLACE.upsert_context(
                    str(body.get("key") or ""),
                    str(body.get("value") or ""),
                    str(body.get("author") or "User"),
                )
                self._send_json(200, entry)
            except ValueError as exc:
                self._send_json(400, {"error": str(exc)})
            return

        if path == "/api/tradeplace/files":
            name = str(body.get("name") or "").strip()
            if not name:
                self._send_json(400, {"error": "Укажите имя файла"})
                return
            meta = TRADEPLACE.save_file(name, str(body.get("content") or ""))
            self._send_json(200, meta)
            return

        # --- OpenCode Sessions & Chat ---
        if path == "/api/sessions":
            model_ref = parse_model_ref(body.get("model"), body.get("reasoning_effort"))
            req_body: Dict[str, Any] = {
                "agent": body.get("agent") or "build",
                "location": {"directory": workdir},
            }
            if model_ref:
                req_body["model"] = model_ref
            st, data, err = oc_request("POST", "/api/session", body=req_body, timeout=12)
            if 200 <= st < 300 and isinstance(data, dict) and isinstance(data.get("data"), dict):
                self._send_json(200, normalize_v2_session(data["data"]))
            else:
                self._send_json(502 if st == 0 else st, {"error": err or "Failed to create session"})
            return

        if path.startswith("/api/sessions/") and path.endswith("/abort"):
            parts = path.strip("/").split("/")
            if len(parts) == 4:
                sid = urllib.parse.unquote(parts[2])
                st, _, err = oc_request("POST", f"/api/session/{sid}/interrupt", body={}, timeout=10)
                self._send_json(200 if 200 <= st < 300 else 502, {"ok": 200 <= st < 300, "error": err})
                return

        if path == "/api/chat":
            self._handle_chat_sync(body, workdir)
            return

        if path == "/api/chat/stream":
            self._handle_chat_stream(body, workdir)
            return

        self._send_json(404, {"error": "Not found"})

    def do_PATCH(self) -> None:
        self._handle_update()

    def do_PUT(self) -> None:
        self._handle_update()

    def _handle_update(self) -> None:
        parsed = urllib.parse.urlparse(self.path)
        path = parsed.path
        body = self._read_json()
        if path == "/api/customization/theme":
            self._send_json(200, {"ok": True, "theme": CUSTOMIZATION.save_theme(body)})
            return

        if path.startswith("/api/customization/mcp/"):
            mid = urllib.parse.unquote(path.split("/api/customization/mcp/", 1)[1].strip("/"))
            updated = CUSTOMIZATION.patch_mcp(mid, body)
            self._send_json(200 if updated else 404, updated or {"error": "MCP-сервер не найден"})
            return

        if path.startswith("/api/customization/skills/"):
            sid = urllib.parse.unquote(path.split("/api/customization/skills/", 1)[1].strip("/"))
            updated = CUSTOMIZATION.patch_skill(sid, body)
            self._send_json(200 if updated else 404, updated or {"error": "Skill не найден"})
            return

        if path.startswith("/api/customization/prompts/"):
            pid = urllib.parse.unquote(path.split("/api/customization/prompts/", 1)[1].strip("/"))
            updated = CUSTOMIZATION.patch_prompt(pid, body)
            self._send_json(200 if updated else 404, updated or {"error": "Промпт не найден"})
            return

        if path.startswith("/api/agents/"):
            aid = urllib.parse.unquote(path.split("/api/agents/", 1)[1].strip("/"))
            updated = AGENTS.update_profile(aid, body)
            if not updated:
                self._send_json(404, {"error": "Агент не найден"})
                return
            self._send_json(200, updated)
            return
        self._send_json(404, {"error": "Not found"})

    def do_DELETE(self) -> None:
        parsed = urllib.parse.urlparse(self.path)
        path = parsed.path

        if path == "/api/terminal/history":
            clear_term_history()
            self._send_json(200, {"ok": True})
            return

        if path.startswith("/api/custom-models/"):
            raw_id = urllib.parse.unquote(path.split("/api/custom-models/", 1)[1].strip("/"))
            ok = CUSTOM_MODELS.delete(raw_id)
            with _state_lock:
                _models_cache["ts"] = 0.0
            self._send_json(200 if ok else 404, {"ok": ok})
            return

        if path.startswith("/api/customization/mcp/"):
            mid = urllib.parse.unquote(path.split("/api/customization/mcp/", 1)[1].strip("/"))
            ok = CUSTOMIZATION.delete_mcp(mid)
            self._send_json(200 if ok else 404, {"ok": ok})
            return

        if path.startswith("/api/customization/skills/"):
            sid = urllib.parse.unquote(path.split("/api/customization/skills/", 1)[1].strip("/"))
            ok = CUSTOMIZATION.delete_skill(sid)
            self._send_json(200 if ok else 404, {"ok": ok})
            return

        if path.startswith("/api/customization/prompts/"):
            pid = urllib.parse.unquote(path.split("/api/customization/prompts/", 1)[1].strip("/"))
            ok = CUSTOMIZATION.delete_prompt(pid)
            self._send_json(200 if ok else 404, {"ok": ok})
            return

        if path.startswith("/api/agents/"):
            aid = urllib.parse.unquote(path.split("/api/agents/", 1)[1].strip("/"))
            ok = AGENTS.delete_profile(aid)
            self._send_json(200 if ok else 404, {"ok": ok})
            return

        if path.startswith("/api/tradeplace/context/"):
            cid = urllib.parse.unquote(path.split("/api/tradeplace/context/", 1)[1].strip("/"))
            ok = TRADEPLACE.delete_context(cid)
            self._send_json(200 if ok else 404, {"ok": ok})
            return

        if path.startswith("/api/tradeplace/files/"):
            fname = urllib.parse.unquote(path.split("/api/tradeplace/files/", 1)[1])
            ok = TRADEPLACE.delete_file(fname)
            self._send_json(200 if ok else 404, {"ok": ok})
            return

        if path.startswith("/api/sessions/"):
            sid = urllib.parse.unquote(path.split("/api/sessions/", 1)[1].strip("/"))
            st, _, err = oc_request("DELETE", f"/api/session/{sid}", timeout=10)
            self._send_json(200 if 200 <= st < 300 else 502, {"ok": 200 <= st < 300, "error": err})
            return

        self._send_json(404, {"error": "Not found"})

    def _ensure_v2_session(
        self,
        session_id: Optional[str],
        workdir: str,
        model_str: Optional[str],
        variant: Optional[str],
    ) -> Tuple[Optional[str], Optional[str]]:
        model_ref = parse_model_ref(model_str, variant)
        if not session_id:
            body: Dict[str, Any] = {
                "agent": "build",
                "location": {"directory": workdir},
            }
            if model_ref:
                body["model"] = model_ref
            st, data, err = oc_request("POST", "/api/session", body=body, timeout=12)
            if not (200 <= st < 300) or not isinstance(data, dict):
                return None, err or f"POST /api/session failed ({st})"
            sid = (data.get("data") or {}).get("id") if isinstance(data.get("data"), dict) else data.get("id")
            if not sid:
                return None, f"POST /api/session returned no data.id: {json.dumps(data, ensure_ascii=False)[:180]}"
            return str(sid), None

        if model_ref:
            oc_request("POST", f"/api/session/{session_id}/model", body={"model": model_ref}, timeout=8)
        return session_id, None

    def _fetch_latest_reply(self, session_id: str, prev_ids: set) -> Tuple[Optional[Dict[str, Any]], Optional[str]]:
        return _fetch_latest_reply_wait(session_id, prev_ids, retries=3, delay=0.3)

    def _handle_chat_sync(self, body: Dict[str, Any], workdir: str) -> None:
        text = str(body.get("text") or "").strip()
        if not text:
            self._send_json(400, {"error": "Пустое сообщение"})
            return

        custom_cfg = CUSTOM_MODELS.get_by_ref(body.get("model"))
        if custom_cfg:
            msgs = [{"role": "user", "content": text}]
            out_text, out_reason, out_tools, c_err = call_custom_openai_stream(
                custom_cfg, msgs, body.get("reasoning_effort"), workdir=workdir, enable_tools=True, source_label="chat"
            )
            if c_err and not out_text:
                self._send_json(502, {"error": c_err})
                return
            payload_out = {
                "session_id": body.get("session_id") or f"custom_{custom_cfg['id']}",
                "role": "assistant",
                "text": out_text,
                "reasoning": out_reason,
                "tools": out_tools,
                "model": f"custom:{custom_cfg['id']}",
            }
            if c_err:
                payload_out["error"] = c_err
            self._send_json(200, payload_out)
            return

        session_id, err = self._ensure_v2_session(
            body.get("session_id"), workdir, body.get("model"), body.get("reasoning_effort")
        )
        if not session_id:
            self._send_json(502, {"error": err})
            return

        _, prev_data, _ = oc_request("GET", f"/api/session/{session_id}/message", query={"limit": 50}, timeout=10)
        prev_ids = {str(x.get("id") or "") for x in ((prev_data or {}).get("data") or []) if isinstance(x, dict)}

        prompt_text = _with_opencode_agent_hint(text, force=(len(prev_ids) == 0))
        st, _, p_err = oc_request("POST", f"/api/session/{session_id}/prompt", body={"text": prompt_text}, timeout=15)
        if not (200 <= st < 300):
            self._send_json(502 if st == 0 else st, {"error": p_err or f"Prompt failed ({st})", "session_id": session_id})
            return

        oc_request("POST", f"/api/experimental/session/{session_id}/wait", body={}, timeout=REQUEST_TIMEOUT)
        reply, r_err = self._fetch_latest_reply(session_id, prev_ids)
        if reply:
            reply["session_id"] = session_id
            self._send_json(200, reply)
        else:
            self._send_json(502, {"error": r_err or "Ответ от OpenCode не получен", "session_id": session_id})

    def _handle_chat_stream(self, body: Dict[str, Any], workdir: str) -> None:
        text = str(body.get("text") or "").strip()
        if not text:
            self._send_json(400, {"error": "Пустое сообщение"})
            return

        try:
            self.send_response(200)
            self.send_header("Content-Type", "text/event-stream; charset=utf-8")
            self.send_header("Cache-Control", "no-cache, no-transform")
            self.send_header("Connection", "close")
            self.send_header("X-Accel-Buffering", "no")
            self._set_cors()
            self.end_headers()
        except _DISCONNECT_ERRORS:
            self.close_connection = True
            return

        custom_cfg = CUSTOM_MODELS.get_by_ref(body.get("model"))
        if custom_cfg:
            sid = body.get("session_id") or f"custom_{custom_cfg['id']}"
            self._sse_write("session", {"session_id": sid, "workdir": workdir})
            self._sse_write("status", {"state": "thinking", "mode": "custom-api"})
            custom_stop = threading.Event()

            def _custom_write(event: str, data: Any) -> bool:
                if self._sse_write(event, data):
                    return True
                custom_stop.set()
                return False

            out_text, out_reason, out_tools, c_err = call_custom_openai_stream(
                custom_cfg,
                [{"role": "user", "content": text}],
                body.get("reasoning_effort"),
                on_delta=lambda d, full: _custom_write("delta", {"delta": d, "text": full}),
                on_reasoning=lambda d, full: _custom_write("reasoning", {"delta": d, "text": full}),
                on_tool=lambda tinfo: _custom_write("tool", tinfo),
                stop_flag=custom_stop,
                workdir=workdir,
                enable_tools=True,
                source_label="chat",
            )
            if custom_stop.is_set():
                return
            if c_err:
                self._sse_write("error", {"error": c_err})
                return
            if not out_text and not out_reason and not out_tools:
                self._sse_write("error", {"error": "Модель вернула пустой ответ"})
                return
            self._sse_write("done", {
                "session_id": sid,
                "text": out_text,
                "reasoning": out_reason,
                "tools": out_tools,
                "model": f"custom:{custom_cfg['id']}",
            })
            return

        session_id, err = self._ensure_v2_session(
            body.get("session_id"), workdir, body.get("model"), body.get("reasoning_effort")
        )
        if not session_id:
            self._sse_write("error", {"error": err})
            return

        if not self._sse_write("session", {"session_id": session_id, "workdir": workdir}):
            return

        _, prev_data, _ = oc_request("GET", f"/api/session/{session_id}/message", query={"limit": 50}, timeout=10)
        prev_ids = {str(x.get("id") or "") for x in ((prev_data or {}).get("data") or []) if isinstance(x, dict)}

        event_q: "queue.Queue[Optional[Dict[str, Any]]]" = queue.Queue()
        stop_evt = threading.Event()
        connected = threading.Event()
        stream_err_box: List[str] = []
        close_sse = _open_opencode_event_stream(event_q, stop_evt, connected, stream_err_box)
        connected.wait(timeout=1.5)

        prompt_text = _with_opencode_agent_hint(text, force=False)
        sk_ctx = CUSTOMIZATION.build_skills_file_context()
        if sk_ctx:
            if "<!--ZC_SYS_START-->" in prompt_text:
                prompt_text = prompt_text.replace(
                    "<!--ZC_SYS_START-->\n",
                    f"<!--ZC_SYS_START-->\n{sk_ctx}\n\n",
                    1,
                )
            else:
                prompt_text = f"<!--ZC_SYS_START-->\n{sk_ctx}\n<!--ZC_SYS_END-->\n\n{prompt_text}"
        st, _, p_err = oc_request("POST", f"/api/session/{session_id}/prompt", body={"text": prompt_text}, timeout=15)
        if not (200 <= st < 300):
            close_sse()
            self._sse_write("error", {"error": p_err or f"POST /api/session/{session_id}/prompt failed ({st})"})
            return

        self._sse_write("status", {"state": "thinking", "mode": "sse-v2"})

        live_text: Dict[Tuple[str, int], str] = {}
        live_reason: Dict[Tuple[str, int], str] = {}
        started = False
        finished = False
        pending_finish_at: Optional[float] = None
        stream_started_at = time.time()
        deadline = time.time() + REQUEST_TIMEOUT

        while time.time() < deadline and not finished:
            try:
                evt = event_q.get(timeout=0.5)
            except queue.Empty:
                if pending_finish_at is not None and time.time() >= pending_finish_at:
                    if _opencode_session_active(session_id, prev_ids, started, stream_started_at):
                        pending_finish_at = time.time() + 5.0
                        deadline = max(deadline, time.time() + 180)
                    else:
                        finished = True
                        continue
                if not self._sse_write("ping", {"t": int(time.time())}):
                    close_sse()
                    return
                continue

            if evt is None:
                if _opencode_session_active(session_id, prev_ids, started, stream_started_at):
                    pending_finish_at = time.time() + 4.0
                    continue
                break

            etype = str(evt.get("type") or "")
            data = evt.get("data") if isinstance(evt.get("data"), dict) else {}
            if data.get("sessionID") != session_id:
                continue

            # Any new event for this session cancels a pending step-completion grace timer
            if etype not in (
                "session.execution.completed",
                "session.execution.idle",
                "session.execution.failed",
                "session.execution.aborted",
                "session.execution.cancelled",
                "session.execution.stopped",
            ):
                pending_finish_at = None
                deadline = max(deadline, time.time() + 180)

            if etype == "session.text.delta":
                started = True
                mid = str(data.get("assistantMessageID") or "")
                ordinal = int(data.get("ordinal") or 0)
                delta = str(data.get("delta") or "")
                key = (mid, ordinal)
                live_text[key] = live_text.get(key, "") + delta
                joined = "\n".join(v for _, v in sorted(live_text.items()) if v)
                if delta and not self._sse_write("delta", {"delta": delta, "text": joined}):
                    close_sse()
                    return

            elif etype == "session.reasoning.delta":
                started = True
                mid = str(data.get("assistantMessageID") or "")
                ordinal = int(data.get("ordinal") or 0)
                delta = str(data.get("delta") or "")
                key = (mid, ordinal)
                live_reason[key] = live_reason.get(key, "") + delta
                joined = "\n".join(v for _, v in sorted(live_reason.items()) if v)
                if delta and not self._sse_write("reasoning", {"delta": delta, "text": joined}):
                    close_sse()
                    return

            elif etype == "session.execution.started":
                started = True
                pending_finish_at = None

            elif etype.startswith("session.tool") or "tool" in etype.lower():
                started = True
                pending_finish_at = None
                tname = str(data.get("name") or data.get("tool") or "").strip()
                if tname:
                    self._sse_write("tool", {"name": tname, "tool": tname})

            elif etype in (
                "session.execution.failed",
                "session.execution.aborted",
                "session.execution.cancelled",
                "session.execution.stopped",
            ):
                err_text = _extract_error(data.get("error"))
                if err_text:
                    stream_err_box[:] = [err_text]
                finished = True

            elif etype in ("session.execution.completed", "session.execution.idle"):
                # OpenCode v2 emits completed/idle between multi-step tool calls.
                # Wait briefly so the next step cancels this timer instead of cutting off early.
                pending_finish_at = time.time() + (10.0 if started else 4.0)

        close_sse()

        final_msg, _ = self._fetch_latest_reply(session_id, prev_ids)
        if final_msg:
            if final_msg.get("error") and not final_msg.get("text"):
                self._sse_write("error", {"error": final_msg["error"]})
                return
            for tool in final_msg.get("tools") or []:
                self._sse_write("tool", tool)
            if final_msg.get("reasoning") and not live_reason:
                self._sse_write("reasoning", {"text": final_msg["reasoning"], "delta": final_msg["reasoning"]})
            if final_msg.get("text"):
                self._sse_write("delta", {"text": final_msg["text"], "delta": ""})
            final_msg["session_id"] = session_id
            self._sse_write("done", final_msg)
            return

        joined_text = "\n".join(v for _, v in sorted(live_text.items()) if v).strip()
        joined_reason = "\n".join(v for _, v in sorted(live_reason.items()) if v).strip()
        if not joined_text and not joined_reason:
            err_detail = stream_err_box[0] if stream_err_box else "Модель завершила запрос без ответа"
            self._sse_write("error", {"error": err_detail})
            return
        self._sse_write("done", {
            "session_id": session_id,
            "text": joined_text,
            "reasoning": joined_reason,
            "tools": [],
        })


def main() -> None:
    ensure_storage()
    lan_ip = get_lan_ip()
    server: Optional[ZeroCodeHTTPServer] = None
    bind_deadline = time.time() + 20.0
    while server is None:
        try:
            server = ZeroCodeHTTPServer((SERVER_HOST, SERVER_PORT), ZeroCodeHandler)
        except OSError as exc:
            if exc.errno != errno.EADDRINUSE:
                raise
            if _existing_server_healthy(SERVER_PORT):
                print(f"[ZeroCode] Порт {SERVER_PORT} уже обслуживает другой ZeroCode server — используем его.")
                sys.stdout.flush()
                return
            if time.time() >= bind_deadline:
                print(f"[ZeroCode] Порт {SERVER_PORT} занят другим процессом: {exc}")
                print("[ZeroCode] Остановите старый экземпляр сервера или перезапустите приложение.")
                sys.stdout.flush()
                return
            print(f"[ZeroCode] Порт {SERVER_PORT} ещё занят, ждём освобождения...")
            sys.stdout.flush()
            time.sleep(0.5)

    print("=" * 56)
    print("  ZeroCode Proxy Server (OpenCode v2 + Agent System)")
    print(f"  Local:      http://127.0.0.1:{SERVER_PORT}")
    print(f"  Mobile:     http://{lan_ip}:{SERVER_PORT}")
    print(f"  OpenCode:   {OPENCODE_URL}")
    print(f"  Workdir:    {DEFAULT_WORKDIR}")
    print(f"  Tradeplace: {TRADEPLACE_FILES_DIR}")
    print(f"  Auth:       {'enabled' if OPENCODE_PASS else 'none'}")
    print("=" * 56)
    sys.stdout.flush()

    try:
        server.serve_forever()
    except KeyboardInterrupt:
        print("\nStopping ZeroCode server...")
        server.shutdown()


if __name__ == "__main__":
    main()
