#!/usr/bin/env python3
"""Private Linux command/file agent for the ForgeChat Docker worker.

The HTTP control process authenticates the backend. Job processes run as a
separate unprivileged UID and only receive a sanitized environment. The Docker
container, not this module, is the host isolation boundary.
"""
from __future__ import annotations

import base64
import hashlib
import hmac
import json
import mimetypes
import os
import re
import selectors
import shutil
import signal
import subprocess
import tempfile
import threading
import time
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, unquote, urlsplit

VERSION = "1.0.4"
HOST = os.environ.get("FORGE_AGENT_HOST", "0.0.0.0")
PORT = int(os.environ.get("FORGE_AGENT_PORT", "8787"))
USERNAME = os.environ.get("FORGE_AGENT_USERNAME", "")
PASSWORD = os.environ.get("FORGE_AGENT_PASSWORD", "")
WORKSPACE = Path(os.environ.get("FORGE_AGENT_WORKSPACE", "/workspace")).resolve()
HOME = Path(os.environ.get("FORGE_AGENT_HOME", str(WORKSPACE / "home"))).resolve()
FSROOT = Path(os.environ.get("FORGE_AGENT_FSROOT", str(WORKSPACE / "fs"))).resolve()
TEMP_DIR = Path(os.environ.get("FORGE_AGENT_TMPDIR", "/tmp")).resolve()
JOB_UID = int(os.environ.get("FORGE_AGENT_JOB_UID", "10000"))
JOB_GID = int(os.environ.get("FORGE_AGENT_JOB_GID", "10000"))
MAX_JSON_BYTES = 1 * 1024 * 1024
MAX_STREAM_BYTES = 512 * 1024 * 1024
MAX_READ_BYTES = 64 * 1024 * 1024
MAX_UPLOAD_CHUNK_BYTES = 8 * 1024 * 1024
UPLOAD_TTL_SECONDS = 24 * 60 * 60
UPLOADS_DIR = WORKSPACE / ".uploads"
UPLOAD_LOCKS: dict[str, threading.Lock] = {}
UPLOAD_LOCKS_GUARD = threading.Lock()
MAX_JOB_SECONDS = 1800
MAX_OUTPUT_BYTES = 2 * 1024 * 1024
MAX_BACKGROUND_JOBS = 32
CONCURRENT_JOBS = threading.BoundedSemaphore(2)
_BACKGROUND: dict[str, subprocess.Popen] = {}
_BACKGROUND_LOCK = threading.Lock()

PATH = f"{HOME}/.local/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"


def _safe_path(raw: str) -> Path:
    value = unquote(str(raw or "").strip())
    if not value:
        raise ValueError("path required")
    if value in {"$FS", "fs", "."}:
        value = str(FSROOT)
    elif value.startswith("$FS/"):
        value = str(FSROOT / value[4:])
    elif value == "$HOME":
        value = str(HOME)
    elif value.startswith("$HOME/"):
        value = str(HOME / value[6:])
    elif value == "~":
        value = str(HOME)
    elif value.startswith("~/"):
        value = str(HOME / value[2:])
    elif not value.startswith("/"):
        value = str(FSROOT / value)
    target = Path(os.path.abspath(value)).resolve(strict=False)
    bases = (FSROOT, HOME)
    if not any(target == base or base in target.parents for base in bases):
        raise ValueError("path must be under the agent fs root or home")
    return target


def _ensure_job_directories(path: Path) -> None:
    pending: list[Path] = []
    current = path
    while not current.exists():
        pending.append(current)
        current = current.parent
    for directory in reversed(pending):
        directory.mkdir(mode=0o777)
        if os.geteuid() == 0:
            # Only the single shared unprivileged job UID uses this workspace.
            # Docker's user-namespace/mount combination may deny chown, so make
            # root-created directories writable to that UID without ownership changes.
            os.chmod(directory, 0o777)


def _safe_cwd(raw: object) -> Path:
    if raw is None or raw == "":
        return FSROOT
    if not isinstance(raw, str) or len(raw) > 4096:
        raise ValueError("cwd must be a path under the agent workspace")
    target = _safe_path(raw)
    if not target.is_dir():
        raise ValueError("cwd is not a directory")
    return target


def _auth_value(headers) -> tuple[str, str] | None:
    raw = headers.get("Authorization", "")
    scheme, _, value = raw.partition(" ")
    if scheme.lower() != "basic" or not value:
        return None
    try:
        decoded = base64.b64decode(value, validate=True).decode("utf-8")
        user, separator, password = decoded.partition(":")
        if not separator:
            return None
        return user, password
    except (ValueError, UnicodeDecodeError):
        return None


def _authenticated(headers) -> bool:
    supplied = _auth_value(headers)
    if supplied is None:
        return False
    return hmac.compare_digest(supplied[0], USERNAME) and hmac.compare_digest(supplied[1], PASSWORD)


def _job_env() -> dict[str, str]:
    return {
        "HOME": str(HOME),
        "PREFIX": "/usr/local",
        "PATH": f"{HOME}/.local/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
        "LANG": "C.UTF-8",
        "LC_ALL": "C.UTF-8",
        "TMPDIR": "/tmp",
        "TERM": "dumb",
    }


def _process_identity() -> dict[str, int]:
    if os.geteuid() == 0:
        return {"user": JOB_UID, "group": JOB_GID, "extra_groups": []}
    return {}


def _command(job: dict) -> list[str]:
    script = job.get("script")
    if isinstance(script, str) and script.strip():
        if len(script.encode("utf-8")) > MAX_JSON_BYTES // 2:
            raise ValueError("script is too large")
        # Non-login shell so the sanitized job environment (not /etc/profile)
        # controls PATH; this keeps the per-user prefix ($HOME/.local/bin) first
        # so a Termux-style `pkg` can install tools that jobs find on PATH.
        return ["/bin/bash", "-c", script]
    command_path = job.get("cmdPath")
    args = job.get("args", [])
    if not isinstance(command_path, str) or not command_path.strip() or len(command_path) > 4096:
        raise ValueError("Provide script or cmdPath with optional args")
    if not isinstance(args, list) or len(args) > 128 or any(not isinstance(arg, str) or len(arg) > 8192 for arg in args):
        raise ValueError("args must be an array of at most 128 strings")
    return [command_path] + args


def _terminate(process: subprocess.Popen) -> None:
    try:
        os.killpg(process.pid, signal.SIGTERM)
    except (ProcessLookupError, PermissionError):
        try:
            process.terminate()
        except ProcessLookupError:
            pass
    try:
        process.wait(timeout=1.5)
    except subprocess.TimeoutExpired:
        try:
            os.killpg(process.pid, signal.SIGKILL)
        except (ProcessLookupError, PermissionError):
            process.kill()
        process.wait(timeout=2)


def _capture_process(process: subprocess.Popen, started: float, timeout: float) -> tuple[str, str, int, bool, bool]:
    selector = selectors.DefaultSelector()
    streams = {"stdout": process.stdout, "stderr": process.stderr}
    output = {"stdout": bytearray(), "stderr": bytearray()}
    for name, stream in streams.items():
        os.set_blocking(stream.fileno(), False)
        selector.register(stream, selectors.EVENT_READ, name)
    total = 0
    timed_out = False
    output_limited = False
    terminated = False
    try:
        while selector.get_map() or process.poll() is None:
            if not terminated and time.monotonic() - started >= timeout:
                timed_out = True
                terminated = True
                _terminate(process)
            events = selector.select(0.05)
            for key, _ in events:
                while True:
                    try:
                        chunk = os.read(key.fileobj.fileno(), 65536)
                    except BlockingIOError:
                        break
                    if not chunk:
                        selector.unregister(key.fileobj)
                        key.fileobj.close()
                        break
                    remaining = MAX_OUTPUT_BYTES - total
                    accepted = chunk[:max(0, remaining)]
                    output[key.data].extend(accepted)
                    total += len(accepted)
                    if len(accepted) < len(chunk):
                        output_limited = True
                        if not terminated:
                            terminated = True
                            _terminate(process)
                        break
                    if len(chunk) < 65536:
                        break
            if process.poll() is not None and not selector.get_map():
                break
    finally:
        selector.close()
        for stream in streams.values():
            if stream and not stream.closed:
                stream.close()
    exit_code = process.wait()
    return (
        output["stdout"].decode("utf-8", "replace"),
        output["stderr"].decode("utf-8", "replace"),
        exit_code,
        timed_out,
        output_limited,
    )


def _run_job(job: dict) -> dict:
    started = time.monotonic()
    job_id = job.get("id") if isinstance(job.get("id"), str) and len(job["id"]) <= 128 else str(uuid.uuid4())
    timeout_ms = job.get("timeoutMs", 120000)
    if not isinstance(timeout_ms, int) or isinstance(timeout_ms, bool):
        raise ValueError("timeoutMs must be an integer")
    timeout = max(1.0, min(timeout_ms / 1000.0, MAX_JOB_SECONDS))
    cwd = _safe_cwd(job.get("cwd"))
    command = _command(job)
    background = job.get("wait") is False or job.get("background") is True

    if background:
        with _BACKGROUND_LOCK:
            for old_id, process in list(_BACKGROUND.items()):
                if process.poll() is not None:
                    _BACKGROUND.pop(old_id, None)
            if len(_BACKGROUND) >= MAX_BACKGROUND_JOBS:
                return {"ok": False, "stdout": "", "stderr": "", "exitCode": 429, "errmsg": "background job limit reached", "id": job_id}
            if not CONCURRENT_JOBS.acquire(blocking=False):
                return {"ok": False, "stdout": "", "stderr": "", "exitCode": 429, "errmsg": "agent is busy", "id": job_id}
            try:
                process = subprocess.Popen(
                    command,
                    cwd=str(cwd),
                    env=_job_env(),
                    stdin=subprocess.DEVNULL,
                    stdout=subprocess.DEVNULL,
                    stderr=subprocess.DEVNULL,
                    start_new_session=True,
                    **_process_identity(),
                )
            except Exception:
                CONCURRENT_JOBS.release()
                raise
            _BACKGROUND[job_id] = process

        def reap() -> None:
            try:
                try:
                    process.wait(timeout=MAX_JOB_SECONDS)
                except subprocess.TimeoutExpired:
                    _terminate(process)
            finally:
                with _BACKGROUND_LOCK:
                    _BACKGROUND.pop(job_id, None)
                CONCURRENT_JOBS.release()

        threading.Thread(target=reap, name="agent-job-reaper", daemon=True).start()
        return {"ok": True, "stdout": "", "stderr": "", "exitCode": 0, "note": "started background", "id": job_id, "pid": process.pid}

    if not CONCURRENT_JOBS.acquire(blocking=False):
        return {"ok": False, "stdout": "", "stderr": "agent is busy", "exitCode": 429, "errmsg": "agent is busy", "id": job_id}
    try:
        process = subprocess.Popen(
            command,
            cwd=str(cwd),
            env=_job_env(),
            stdin=subprocess.DEVNULL,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            start_new_session=True,
            **_process_identity(),
        )
        stdout, stderr, exit_code, timed_out, output_limited = _capture_process(process, started, timeout)
        if timed_out:
            return {"ok": False, "stdout": stdout, "stderr": stderr or "timeout", "exitCode": 124, "errmsg": f"timeout after {timeout:g}s", "id": job_id, "ms": int((time.monotonic() - started) * 1000)}
        if output_limited:
            return {"ok": False, "stdout": stdout, "stderr": (stderr + "\noutput limit exceeded").strip(), "exitCode": 122, "errmsg": "output limit exceeded", "id": job_id, "ms": int((time.monotonic() - started) * 1000)}
        return {"ok": exit_code == 0, "stdout": stdout, "stderr": stderr, "exitCode": exit_code, "id": job_id, "ms": int((time.monotonic() - started) * 1000)}
    finally:
        CONCURRENT_JOBS.release()


def _chunks(handler):
    transfer = (handler.headers.get("Transfer-Encoding") or "").lower()
    if "chunked" in transfer:
        total = 0
        while True:
            line = handler.rfile.readline(128).decode("ascii", "replace").strip()
            if not line:
                continue
            try:
                size = int(line.split(";", 1)[0], 16)
            except ValueError as exc:
                raise ValueError("invalid chunked body") from exc
            if size == 0:
                while handler.rfile.readline(4096).strip():
                    pass
                return
            total += size
            if total > MAX_STREAM_BYTES:
                raise ValueError("file exceeds 512 MiB streaming limit")
            remaining = size
            while remaining:
                block = handler.rfile.read(min(65536, remaining))
                if not block:
                    raise ValueError("unexpected end of request body")
                yield block
                remaining -= len(block)
            if handler.rfile.read(2) != b"\r\n":
                raise ValueError("invalid chunk terminator")
    else:
        try:
            length = int(handler.headers.get("Content-Length") or 0)
        except ValueError as exc:
            raise ValueError("invalid Content-Length") from exc
        if length < 0 or length > MAX_STREAM_BYTES:
            raise ValueError("invalid or oversized Content-Length")
        remaining = length
        while remaining:
            block = handler.rfile.read(min(65536, remaining))
            if not block:
                raise ValueError("unexpected end of request body")
            yield block
            remaining -= len(block)


def _upload_id(raw: str) -> str:
    value = str(raw or "")
    if not re.fullmatch(r"[a-f0-9]{32}", value):
        raise ValueError("invalid upload id")
    return value

def _upload_lock(upload_id: str) -> threading.Lock:
    with UPLOAD_LOCKS_GUARD:
        return UPLOAD_LOCKS.setdefault(upload_id, threading.Lock())

def _uploads_dir() -> Path:
    return WORKSPACE / ".uploads"

def _upload_paths(upload_id: str) -> tuple[Path, Path]:
    upload_id = _upload_id(upload_id)
    root = _uploads_dir()
    return root / (upload_id + ".json"), root / (upload_id + ".part")

def _upload_metadata(upload_id: str) -> tuple[dict, Path, Path]:
    metadata_path, part_path = _upload_paths(upload_id)
    metadata = json.loads(metadata_path.read_text("utf-8"))
    return metadata, metadata_path, part_path

def _confirmed_upload_offset(metadata: dict) -> int:
    return sum(int(item["size"]) for item in metadata.get("chunks", []))

def _repair_upload_part(metadata: dict, part_path: Path) -> int:
    confirmed = _confirmed_upload_offset(metadata)
    actual = part_path.stat().st_size if part_path.exists() else 0
    if actual < confirmed:
        raise ValueError("staged upload is shorter than its committed chunk manifest")
    if actual > confirmed:
        with part_path.open("r+b") as target:
            target.truncate(confirmed)
            target.flush()
            os.fsync(target.fileno())
    return confirmed

def _write_upload_metadata(path: Path, metadata: dict) -> None:
    temporary = path.with_suffix(".json.tmp")
    temporary.write_text(json.dumps(metadata, separators=(",", ":")), encoding="utf-8")
    os.replace(temporary, path)

def _cleanup_stale_uploads() -> None:
    uploads_dir = _uploads_dir()
    uploads_dir.mkdir(parents=True, exist_ok=True)
    cutoff = time.time() - UPLOAD_TTL_SECONDS
    known_ids: set[str] = set()
    for metadata_path in uploads_dir.glob("*.json"):
        upload_id = metadata_path.stem
        lock = _upload_lock(upload_id)
        if not lock.acquire(blocking=False):
            continue
        try:
            try:
                stale = metadata_path.stat().st_mtime < cutoff
            except OSError:
                stale = True
            if stale:
                metadata_path.unlink(missing_ok=True)
                uploads_dir.joinpath(upload_id + ".part").unlink(missing_ok=True)
            else:
                known_ids.add(upload_id)
        finally:
            lock.release()
    for part_path in uploads_dir.glob("*.part"):
        if part_path.stem in known_ids:
            continue
        try:
            if part_path.stat().st_mtime < cutoff:
                part_path.unlink(missing_ok=True)
        except OSError:
            pass
    for metadata_temp in uploads_dir.glob("*.json.tmp"):
        try:
            if metadata_temp.stat().st_mtime < cutoff:
                metadata_temp.unlink(missing_ok=True)
        except OSError:
            pass

class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    server_version = "ForgeLinuxAgent/" + VERSION
    sys_version = ""

    def log_message(self, *_args):
        pass

    def _send_json(self, status: int, payload: dict) -> None:
        raw = json.dumps(payload, separators=(",", ":")).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(raw)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        try:
            self.wfile.write(raw)
        except (BrokenPipeError, ConnectionError, OSError):
            self.close_connection = True

    def _send_error_json(self, status: int, message: str) -> None:
        self._send_json(status, {"ok": False, "errmsg": message})

    def _authorize(self) -> bool:
        if _authenticated(self.headers):
            return True
        self.send_response(401)
        self.send_header("WWW-Authenticate", 'Basic realm="Forge agent", charset="UTF-8"')
        self.send_header("Content-Length", "0")
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        return False

    def _read_json_body(self, max_bytes: int = MAX_JSON_BYTES) -> dict:
        try:
            length = int(self.headers.get("Content-Length") or 0)
        except ValueError as exc:
            raise ValueError("invalid Content-Length") from exc
        if length <= 0 or length > max_bytes:
            raise ValueError("missing or oversized JSON")
        try:
            value = json.loads(self.rfile.read(length).decode("utf-8"))
        except (UnicodeDecodeError, json.JSONDecodeError) as exc:
            raise ValueError("invalid JSON") from exc
        if not isinstance(value, dict):
            raise ValueError("JSON must be an object")
        return value

    def _read_job(self) -> dict:
        try:
            length = int(self.headers.get("Content-Length") or 0)
        except ValueError as exc:
            raise ValueError("invalid Content-Length") from exc
        if length <= 0 or length > MAX_JSON_BYTES:
            raise ValueError("missing or oversized job JSON")
        try:
            value = json.loads(self.rfile.read(length).decode("utf-8"))
        except (UnicodeDecodeError, json.JSONDecodeError) as exc:
            raise ValueError("invalid job JSON") from exc
        if not isinstance(value, dict):
            raise ValueError("job must be an object")
        return value

    def _serve_file(self, query: dict[str, list[str]]) -> None:
        try:
            target = _safe_path((query.get("path") or [""])[0])
            max_bytes_raw = (query.get("maxBytes") or [str(MAX_READ_BYTES)])[0]
            max_bytes = max(1, min(int(max_bytes_raw), MAX_READ_BYTES))
            if not target.is_file():
                self._send_error_json(404, "file not found")
                return
            size = target.stat().st_size
            if size > max_bytes:
                self._send_error_json(413, f"file too large ({size} > {max_bytes})")
                return
            mime = (query.get("mime") or [mimetypes.guess_type(target.name)[0] or "application/octet-stream"])[0]
            if len(mime) > 200 or not re.fullmatch(r"[A-Za-z0-9!#$&^_.+-]+/[A-Za-z0-9!#$&^_.+-]+", mime):
                self._send_error_json(400, "invalid MIME type")
                return
            self.send_response(200)
            self.send_header("Content-Type", mime[:200])
            self.send_header("Content-Length", str(size))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            try:
                remaining = size
                with target.open("rb") as source:
                    while remaining > 0:
                        block = source.read(min(65536, remaining))
                        if not block:
                            break
                        self.wfile.write(block)
                        remaining -= len(block)
            except (BrokenPipeError, ConnectionError, OSError):
                self.close_connection = True
        except (ValueError, OSError) as exc:
            self._send_error_json(400, str(exc)[:300])

    def _upload_status(self, upload_id: str) -> None:
        upload_id = _upload_id(upload_id)
        lock = _upload_lock(upload_id)
        with lock:
            try:
                metadata, _, part_path = _upload_metadata(upload_id)
            except (OSError, ValueError, json.JSONDecodeError):
                self._send_error_json(404, "upload session not found")
                return
            metadata["offset"] = int(metadata["size"]) if metadata.get("completed") else _repair_upload_part(metadata, part_path)
            payload = {"ok": True, "uploadId": upload_id, "offset": metadata["offset"], "size": metadata["size"], "completed": bool(metadata.get("completed")), "chunks": [item["sha256"] for item in metadata.get("chunks", [])]}
            if metadata.get("completed") and isinstance(metadata.get("result"), dict):
                payload["result"] = metadata["result"]
            self._send_json(200, payload)

    def _start_upload(self) -> None:
        try:
            payload = self._read_json_body()
            destination = _safe_path(payload.get("destination", ""))
            size = int(payload.get("size", -1))
            digest = str(payload.get("manifestSha256", "")).lower()
            declared_chunks = payload.get("chunks")
            chunk_size = int(payload.get("chunkSize", 0))
            overwrite = payload.get("overwrite") is True
            mkdirs = payload.get("mkdirs") is not False
            if size < 0 or size > MAX_STREAM_BYTES:
                raise ValueError("file exceeds 512 MiB streaming limit")
            existing_bytes = destination.stat().st_size if destination.is_file() and overwrite else 0
            if shutil.disk_usage(WORKSPACE).free < size + existing_bytes + 64 * 1024 * 1024:
                raise ValueError("not enough free agent workspace storage to stage this upload safely")
            if not re.fullmatch(r"[a-f0-9]{64}", digest) or not isinstance(declared_chunks, list) or len(declared_chunks) > 1024:
                raise ValueError("valid upload chunk manifest required")
            if chunk_size != 4 * 1024 * 1024:
                raise ValueError("unsupported upload chunk size")
            if any(not isinstance(item, str) or not re.fullmatch(r"[a-f0-9]{64}", item) for item in declared_chunks):
                raise ValueError("invalid upload chunk digest")
            if not hmac.compare_digest(digest, hashlib.sha256(b"".join(bytes.fromhex(item) for item in declared_chunks)).hexdigest()):
                raise ValueError("upload manifest digest mismatch")
            expected_chunks = (size + chunk_size - 1) // chunk_size
            if len(declared_chunks) != expected_chunks:
                raise ValueError("upload manifest chunk count does not match file size")
            _uploads_dir().mkdir(parents=True, exist_ok=True)
            if not destination.parent.exists() and mkdirs:
                _ensure_job_directories(destination.parent)
            if not destination.parent.is_dir():
                raise ValueError("destination parent is not a directory")
            if destination.is_symlink():
                raise ValueError("destination cannot be a symlink")
            if destination.exists() and not overwrite:
                self._send_error_json(409, "destination already exists")
                return
            upload_id = uuid.uuid4().hex
            metadata_path, part_path = _upload_paths(upload_id)
            part_path.touch(mode=0o600)
            _write_upload_metadata(metadata_path, {"destination": str(destination), "size": size, "manifestSha256": digest, "declaredChunks": declared_chunks, "chunks": [], "overwrite": overwrite, "created": time.time()})
            self._send_json(200, {"ok": True, "uploadId": upload_id, "offset": 0, "size": size})
        except (TypeError, ValueError, OSError) as exc:
            self._send_error_json(400, str(exc)[:300])

    def _append_upload(self, upload_id: str) -> None:
        try:
            upload_id = _upload_id(upload_id)
            length = int(self.headers.get("Content-Length") or -1)
            offset = int(self.headers.get("X-Forge-Upload-Offset") or -1)
            if length < 0 or length > MAX_UPLOAD_CHUNK_BYTES:
                raise ValueError("upload chunk must be at most 8 MiB")
            if offset < 0:
                raise ValueError("upload offset required")
            lock = _upload_lock(upload_id)
            with lock:
                metadata, metadata_path, part_path = _upload_metadata(upload_id)
                current = _repair_upload_part(metadata, part_path)
                if metadata.get("completed"):
                    self._send_json(409, {"ok": False, "errmsg": "upload already completed", "offset": metadata["size"]})
                    return
                if offset != current:
                    self._send_json(409, {"ok": False, "errmsg": "upload offset mismatch", "offset": current})
                    return
                if current + length > metadata["size"]:
                    raise ValueError("upload exceeds declared file size")
                expected_digest = str(self.headers.get("X-Forge-Chunk-Sha256") or "").lower()
                if not re.fullmatch(r"[a-f0-9]{64}", expected_digest):
                    raise ValueError("valid chunk SHA-256 digest required")
                chunk = bytearray()
                remaining = length
                while remaining:
                    block = self.rfile.read(min(65536, remaining))
                    if not block:
                        raise ValueError("unexpected end of upload chunk")
                    chunk.extend(block)
                    remaining -= len(block)
                chunk_index = offset // (4 * 1024 * 1024)
                declared_chunks = metadata.get("declaredChunks", [])
                if offset % (4 * 1024 * 1024) or chunk_index >= len(declared_chunks):
                    raise ValueError("upload chunk offset does not align with manifest")
                if length != min(4 * 1024 * 1024, int(metadata["size"]) - offset):
                    raise ValueError("upload chunk size does not match manifest")
                if not hmac.compare_digest(expected_digest, declared_chunks[chunk_index]) or not hmac.compare_digest(expected_digest, hashlib.sha256(chunk).hexdigest()):
                    raise ValueError("upload chunk SHA-256 mismatch")
                with part_path.open("ab") as target:
                    target.write(chunk)
                    target.flush()
                    os.fsync(target.fileno())
                metadata.setdefault("chunks", []).append({"sha256": expected_digest, "size": length})
                metadata["updated"] = time.time()
                _write_upload_metadata(metadata_path, metadata)
                current += length
            self._send_json(200, {"ok": True, "uploadId": upload_id, "offset": current, "size": metadata["size"]})
        except (OSError, TypeError, ValueError, json.JSONDecodeError) as exc:
            self._send_error_json(400, str(exc)[:300])

    def _complete_upload(self, upload_id: str) -> None:
        try:
            upload_id = _upload_id(upload_id)
            lock = _upload_lock(upload_id)
            with lock:
                metadata, metadata_path, part_path = _upload_metadata(upload_id)
                if metadata.get("completed"):
                    self._send_json(200, metadata["result"])
                    return
                current = _repair_upload_part(metadata, part_path)
                if current != metadata["size"]:
                    self._send_json(409, {"ok": False, "errmsg": "upload is incomplete", "offset": current, "size": metadata["size"]})
                    return
                digest = hashlib.sha256()
                chunk_hashes = metadata.get("chunks", [])
                with part_path.open("rb") as source:
                    for item in chunk_hashes:
                        block = source.read(int(item["size"]))
                        if len(block) != int(item["size"]) or not hmac.compare_digest(item["sha256"], hashlib.sha256(block).hexdigest()):
                            raise ValueError("upload chunk data mismatch")
                        digest.update(block)
                    if source.read(1):
                        raise ValueError("upload chunk manifest is incomplete")
                manifest = hashlib.sha256(b"".join(bytes.fromhex(item["sha256"]) for item in chunk_hashes)).hexdigest()
                if len(chunk_hashes) != len(metadata.get("declaredChunks", [])) or any(item["sha256"] != expected for item, expected in zip(chunk_hashes, metadata.get("declaredChunks", []))):
                    raise ValueError("upload chunk manifest mismatch")
                if not hmac.compare_digest(metadata["manifestSha256"], manifest):
                    raise ValueError("upload chunk manifest mismatch")
                destination = _safe_path(metadata["destination"])
                if destination.is_symlink():
                    raise ValueError("destination cannot be a symlink")
                if destination.exists() and not metadata["overwrite"]:
                    self._send_error_json(409, "destination already exists")
                    return
                destination.parent.mkdir(parents=True, exist_ok=True)
                os.chmod(part_path, 0o666)
                os.replace(part_path, destination)
                result = {"ok": True, "path": str(destination), "bytes": metadata["size"], "sha256": digest.hexdigest()}
                metadata["completed"] = True
                metadata["result"] = result
                metadata["updated"] = time.time()
                _write_upload_metadata(metadata_path, metadata)
                self._send_json(200, result)
        except (OSError, ValueError, json.JSONDecodeError) as exc:
            self._send_error_json(400, str(exc)[:300])

    def do_GET(self):
        if not self._authorize():
            return
        parsed = urlsplit(self.path)
        query = parse_qs(parsed.query, keep_blank_values=True)
        if parsed.path in {"/", "/status"}:
            self._send_json(200, {
                "ok": True,
                "pid": os.getpid(),
                "version": VERSION,
                "home": str(HOME),
                "fsRoot": str(FSROOT),
                "prefix": "/usr/local",
                "port": PORT,
                "root": str(WORKSPACE),
                "ts": int(time.time()),
            })
        elif parsed.path == "/files":
            self._serve_file(query)
        elif re.fullmatch(r"/uploads/[a-f0-9]{32}", parsed.path):
            self._upload_status(parsed.path.rsplit("/", 1)[-1])
        else:
            self._send_error_json(404, "not found")

    def do_POST(self):
        if not self._authorize():
            return
        parsed_path = urlsplit(self.path).path
        if parsed_path == "/uploads":
            _cleanup_stale_uploads()
            self._start_upload()
            return
        if re.fullmatch(r"/uploads/[a-f0-9]{32}/complete", parsed_path):
            try:
                self._read_json_body()
                self._complete_upload(parsed_path.split("/")[2])
            except ValueError as exc:
                self._send_error_json(400, str(exc)[:300])
            return
        if parsed_path not in {"/exec", "/run"}:
            self._send_error_json(404, "not found")
            return
        try:
            job = self._read_job()
            result = _run_job(job)
            self._send_json(200, result)
        except ValueError as exc:
            self._send_error_json(400, str(exc)[:300])
        except Exception:
            self._send_error_json(500, "agent execution failed")

    def do_DELETE(self):
        if not self._authorize():
            return
        parsed = urlsplit(self.path)
        if not re.fullmatch(r"/uploads/[a-f0-9]{32}", parsed.path):
            self._send_error_json(404, "not found")
            return
        upload_id = parsed.path.rsplit("/", 1)[-1]
        lock = _upload_lock(upload_id)
        with lock:
            metadata_path, part_path = _upload_paths(upload_id)
            metadata_path.unlink(missing_ok=True)
            part_path.unlink(missing_ok=True)
        self._send_json(200, {"ok": True, "uploadId": upload_id, "aborted": True})

    def do_PUT(self):
        if not self._authorize():
            return
        parsed = urlsplit(self.path)
        if re.fullmatch(r"/uploads/[a-f0-9]{32}", parsed.path):
            self._append_upload(parsed.path.rsplit("/", 1)[-1])
            return
        if parsed.path != "/files":
            self._send_error_json(404, "not found")
            return
        temp_path: Path | None = None
        try:
            query = parse_qs(parsed.query, keep_blank_values=True)
            destination = _safe_path((query.get("destination") or [""])[0])
            parent = destination.parent
            if (self.headers.get("X-Forge-Mkdirs") or "").lower() == "true" and not parent.exists():
                _ensure_job_directories(parent)
                destination = _safe_path(str(destination))
                parent = destination.parent
            if not parent.is_dir():
                raise ValueError("destination parent is not a directory")
            if destination.exists() and (self.headers.get("X-Forge-Overwrite") or "false").lower() != "true":
                self._send_error_json(409, "destination already exists")
                return
            expected = (self.headers.get("X-Forge-Sha256") or "").strip().lower()
            digest = hashlib.sha256()
            count = 0
            with tempfile.NamedTemporaryFile(prefix=".forge-upload-", dir=str(parent), delete=False) as target:
                temp_path = Path(target.name)
                for block in _chunks(self):
                    count += len(block)
                    digest.update(block)
                    target.write(block)
            if expected and not hmac.compare_digest(expected, digest.hexdigest()):
                raise ValueError("sha256 mismatch")
            if destination.exists() and destination.is_symlink():
                raise ValueError("destination cannot be a symlink")
            # The worker runs as one shared unprivileged UID. Make its uploaded
            # file writable without requiring CAP_CHOWN in the container.
            os.chmod(temp_path, 0o666)
            os.replace(temp_path, destination)
            temp_path = None
            self._send_json(200, {"ok": True, "path": str(destination), "bytes": count, "sha256": digest.hexdigest()})
        except FileExistsError:
            self._send_error_json(409, "destination already exists")
        except (ValueError, OSError) as exc:
            if temp_path is not None:
                try:
                    temp_path.unlink(missing_ok=True)
                except OSError:
                    pass
            self._send_error_json(400, str(exc)[:300])
        except Exception:
            if temp_path is not None:
                try:
                    temp_path.unlink(missing_ok=True)
                except OSError:
                    pass
            self._send_error_json(500, "file upload failed")


def main() -> None:
    if not USERNAME or not PASSWORD:
        raise SystemExit("FORGE_AGENT_USERNAME and FORGE_AGENT_PASSWORD are required")
    for directory in (HOME, FSROOT):
        directory.mkdir(parents=True, exist_ok=True)
    server = ThreadingHTTPServer((HOST, PORT), Handler)
    server.daemon_threads = True
    print(f"Forge Linux agent {VERSION} listening on {HOST}:{PORT}", flush=True)
    try:
        server.serve_forever(poll_interval=0.5)
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()


if __name__ == "__main__":
    main()
