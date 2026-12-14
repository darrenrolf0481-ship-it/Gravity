package com.example.data.network

import android.util.Base64
import com.example.data.local.ConnectionProfile
import java.security.SecureRandom

object BridgeScriptGenerator {

    fun generateSecureToken(): String {
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    fun termuxPrereqCommand(distro: String): String =
        "pkg update -y && pkg install proot-distro -y && proot-distro install ${sanitizeShellToken(distro)}"

    fun installAntigravityCommand(distro: String): String =
        "proot-distro login ${sanitizeShellToken(distro)} -- bash -lc \"apt update && apt install -y curl git python3 && curl -fsSL https://antigravity.google/cli/install.sh | bash\""

    fun oneLineTermuxStartCommand(profile: ConnectionProfile): String {
        val encoded = Base64.encodeToString(
            pythonBridgeScript().toByteArray(Charsets.UTF_8),
            Base64.NO_WRAP
        )
        val distro = sanitizeShellToken(profile.distroName)
        val bindHost = if (profile.host == "127.0.0.1" || profile.host == "localhost") "127.0.0.1" else "0.0.0.0"
        val workspace = sanitizePath(profile.workspacePath)
        val token = sanitizeShellToken(profile.authToken)
        return "proot-distro login $distro -- bash -lc \"echo '$encoded' | base64 -d > ~/.agy_bridge.py && mkdir -p '$workspace' && python3 ~/.agy_bridge.py --host $bindHost --port ${profile.port} --token '$token' --workspace '$workspace' --distro '$distro'\""
    }

    fun oneLineInsideUbuntuStartCommand(profile: ConnectionProfile): String {
        val encoded = Base64.encodeToString(
            pythonBridgeScript().toByteArray(Charsets.UTF_8),
            Base64.NO_WRAP
        )
        val distro = sanitizeShellToken(profile.distroName)
        val bindHost = if (profile.host == "127.0.0.1" || profile.host == "localhost") "127.0.0.1" else "0.0.0.0"
        val workspace = sanitizePath(profile.workspacePath)
        val token = sanitizeShellToken(profile.authToken)
        return "echo '$encoded' | base64 -d > ~/.agy_bridge.py && mkdir -p '$workspace' && python3 ~/.agy_bridge.py --host $bindHost --port ${profile.port} --token '$token' --workspace '$workspace' --distro '$distro'"
    }

    private fun sanitizeShellToken(input: String): String =
        input.trim().replace(Regex("[^a-zA-Z0-9._:-]"), "").ifBlank { "ubuntu" }

    private fun sanitizePath(input: String): String =
        input.trim().replace("'", "").ifBlank { "/root/workspace" }

    fun pythonBridgeScript(): String = """#!/usr/bin/env python3
\"\"\"GravityLink Local Bridge for Termux PRoot Ubuntu + Antigravity CLI (agy).
Zero external dependencies (Python 3 stdlib only).
\"\"\"
import argparse
import hmac
import json
import os
import platform
import queue
import shlex
import shutil
import subprocess
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlparse

START_TIME = time.time()
EXTRA_PATHS = [
    os.path.expanduser("~/.local/bin"),
    os.path.expanduser("~/.antigravity/bin"),
    os.path.expanduser("~/.npm-global/bin"),
    "/usr/local/bin",
    "/usr/bin",
    "/bin",
]

def build_env():
    env = os.environ.copy()
    cur = env.get("PATH", "")
    parts = [p for p in EXTRA_PATHS if p not in cur.split(":")]
    env["PATH"] = ":".join(parts + [cur]) if cur else ":".join(parts)
    env["TERM"] = "xterm-256color"
    return env

def detect_ubuntu_version():
    try:
        for line in Path("/etc/os-release").read_text().splitlines():
            if line.startswith("PRETTY_NAME="):
                return line.split("=", 1)[1].strip().strip('"')
    except Exception:
        pass
    return platform.platform()

def detect_agy(agy_bin="agy"):
    env = build_env()
    resolved = shutil.which(agy_bin, path=env["PATH"])
    if not resolved:
        return False, "", ""
    try:
        out = subprocess.check_output(
            [resolved, "--version"],
            stderr=subprocess.STDOUT,
            timeout=4,
            env=env,
            text=True,
        ).strip()
        return True, out.splitlines()[0] if out else "installed", resolved
    except Exception:
        return True, "installed", resolved

def detect_language(path_str):
    ext = Path(path_str).suffix.lower()
    return {
        ".py": "python", ".kt": "kotlin", ".kts": "kotlin", ".java": "java",
        ".ts": "typescript", ".tsx": "typescript", ".js": "javascript",
        ".jsx": "javascript", ".json": "json", ".md": "markdown",
        ".sh": "bash", ".yml": "yaml", ".yaml": "yaml", ".rs": "rust",
        ".go": "go", ".c": "c", ".cpp": "cpp", ".h": "c", ".xml": "xml",
        ".html": "html", ".css": "css", ".toml": "toml", ".sql": "sql",
    }.get(ext, "text")

def make_handler(token, default_workspace, distro_name):
    class BridgeHandler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, fmt, *args):
            print(f"[GravityLink] {self.address_string()} - {fmt % args}", flush=True)

        def _check_auth(self):
            if not token:
                return True
            hdr = self.headers.get("Authorization", "")
            expected = f"Bearer {token}"
            if hmac.compare_digest(hdr.encode(), expected.encode()):
                return True
            self._send_json(401, {"ok": False, "message": "Invalid Bearer token"})
            return False

        def _send_json(self, code, payload):
            raw = json.dumps(payload).encode("utf-8")
            self.send_response(code)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(raw)))
            self.end_headers()
            self.wfile.write(raw)

        def _read_json(self):
            length = int(self.headers.get("Content-Length", "0"))
            raw = self.rfile.read(length) if length > 0 else b"{}"
            return json.loads(raw.decode("utf-8"))

        def _write_ndjson(self, obj):
            line = (json.dumps(obj) + "\n").encode("utf-8")
            self.wfile.write(line)
            self.wfile.flush()

        def _stream_process(self, cmd_args, cwd, display_cmd, use_shell=False):
            start = time.time()
            self.send_response(200)
            self.send_header("Content-Type", "application/x-ndjson; charset=utf-8")
            self.send_header("Cache-Control", "no-cache")
            self.send_header("Connection", "close")
            self.end_headers()
            self._write_ndjson({"type": "meta", "command": display_cmd, "cwd": cwd})
            try:
                proc = subprocess.Popen(
                    cmd_args,
                    cwd=cwd if os.path.isdir(cwd) else default_workspace,
                    stdout=subprocess.PIPE,
                    stderr=subprocess.PIPE,
                    shell=use_shell,
                    env=build_env(),
                    text=True,
                    bufsize=1,
                )
            except Exception as exc:
                self._write_ndjson({"type": "stderr", "data": str(exc) + "\n"})
                self._write_ndjson({"type": "done", "exit_code": 127, "duration_ms": 0, "cwd": cwd})
                return

            q = queue.Queue()
            def reader(stream, kind):
                try:
                    for line in iter(stream.readline, ""):
                        q.put((kind, line))
                finally:
                    stream.close()
                    q.put((kind, None))

            t1 = threading.Thread(target=reader, args=(proc.stdout, "stdout"), daemon=True)
            t2 = threading.Thread(target=reader, args=(proc.stderr, "stderr"), daemon=True)
            t1.start()
            t2.start()

            closed = 0
            while closed < 2:
                kind, data = q.get()
                if data is None:
                    closed += 1
                else:
                    try:
                        self._write_ndjson({"type": kind, "data": data})
                    except BrokenPipeError:
                        proc.terminate()
                        return

            exit_code = proc.wait()
            dur_ms = int((time.time() - start) * 1000)
            self._write_ndjson({
                "type": "done",
                "exit_code": exit_code,
                "duration_ms": dur_ms,
                "cwd": cwd,
            })

        def do_GET(self):
            if not self._check_auth():
                return
            parsed = urlparse(self.path)
            qs = parse_qs(parsed.query)

            if parsed.path == "/health":
                ok_agy, agy_ver, agy_path = detect_agy("agy")
                self._send_json(200, {
                    "status": "ok",
                    "distro": distro_name,
                    "ubuntu_version": detect_ubuntu_version(),
                    "agy_available": ok_agy,
                    "agy_version": agy_ver,
                    "agy_path": agy_path,
                    "workspace": default_workspace,
                    "hostname": platform.node(),
                    "uptime_seconds": int(time.time() - START_TIME),
                    "python_version": platform.python_version(),
                })
                return

            if parsed.path == "/files":
                req_path = qs.get("path", [default_workspace])[0] or default_workspace
                target = Path(os.path.expanduser(req_path)).resolve()
                if not target.exists():
                    target.mkdir(parents=True, exist_ok=True)
                if not target.is_dir():
                    self._send_json(400, {"ok": False, "message": f"Not a directory: {target}"})
                    return
                entries = []
                try:
                    for item in sorted(target.iterdir(), key=lambda p: (not p.is_dir(), p.name.lower())):
                        try:
                            st = item.stat()
                            entries.append({
                                "name": item.name,
                                "path": str(item),
                                "is_dir": item.is_dir(),
                                "size": 0 if item.is_dir() else st.st_size,
                                "modified": int(st.st_mtime * 1000),
                            })
                        except OSError:
                            continue
                except PermissionError:
                    self._send_json(403, {"ok": False, "message": f"Permission denied: {target}"})
                    return
                parent = str(target.parent) if str(target) != "/" else None
                self._send_json(200, {"path": str(target), "parent": parent, "entries": entries})
                return

            if parsed.path == "/tree":
                req_path = qs.get("path", [default_workspace])[0] or default_workspace
                max_depth = min(max(int(qs.get("depth", ["2"])[0]), 1), 4)
                target = Path(os.path.expanduser(req_path)).resolve()
                if not target.exists():
                    target.mkdir(parents=True, exist_ok=True)
                if not target.is_dir():
                    self._send_json(400, {"ok": False, "message": f"Not a directory: {target}"})
                    return
                skip_dirs = {".git", "node_modules", "__pycache__", ".venv", "venv", "build", "dist", ".gradle", "target"}
                directories = {}
                def walk_dir(cur_path, depth):
                    items = []
                    try:
                        children = sorted(cur_path.iterdir(), key=lambda p: (not p.is_dir(), p.name.lower()))
                    except OSError:
                        children = []
                    for item in children[:300]:
                        try:
                            st = item.stat()
                            is_d = item.is_dir()
                            items.append({
                                "name": item.name,
                                "path": str(item),
                                "is_dir": is_d,
                                "size": 0 if is_d else st.st_size,
                                "modified": int(st.st_mtime * 1000),
                            })
                            if is_d and depth < max_depth and item.name not in skip_dirs:
                                walk_dir(item, depth + 1)
                        except OSError:
                            continue
                    directories[str(cur_path)] = items
                walk_dir(target, 1)
                parent = str(target.parent) if str(target) != "/" else None
                self._send_json(200, {"root": str(target), "parent": parent, "directories": directories})
                return

            if parsed.path == "/file":
                req_path = qs.get("path", [""])[0]
                target = Path(os.path.expanduser(req_path)).resolve()
                if not target.is_file():
                    self._send_json(404, {"ok": False, "message": f"File not found: {target}"})
                    return
                if target.stat().st_size > 2 * 1024 * 1024:
                    self._send_json(413, {"ok": False, "message": "File exceeds 2MB editor limit"})
                    return
                content = target.read_text(encoding="utf-8", errors="replace")
                self._send_json(200, {
                    "path": str(target),
                    "content": content,
                    "size": target.stat().st_size,
                    "language": detect_language(str(target)),
                })
                return

            self._send_json(404, {"ok": False, "message": "Unknown endpoint"})

        def do_PUT(self):
            if not self._check_auth():
                return
            parsed = urlparse(self.path)
            if parsed.path == "/file":
                body = self._read_json()
                target = Path(os.path.expanduser(body.get("path", ""))).resolve()
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_text(body.get("content", ""), encoding="utf-8")
                self._send_json(200, {"ok": True, "message": "Saved", "path": str(target)})
                return
            self._send_json(404, {"ok": False, "message": "Unknown endpoint"})

        def do_DELETE(self):
            if not self._check_auth():
                return
            parsed = urlparse(self.path)
            qs = parse_qs(parsed.query)
            if parsed.path == "/file":
                req_path = qs.get("path", [""])[0]
                target = Path(os.path.expanduser(req_path)).resolve()
                if not target.exists():
                    self._send_json(404, {"ok": False, "message": "Path not found"})
                    return
                if target.is_dir():
                    shutil.rmtree(target)
                else:
                    target.unlink()
                self._send_json(200, {"ok": True, "message": "Deleted", "path": str(target)})
                return
            self._send_json(404, {"ok": False, "message": "Unknown endpoint"})

        def do_POST(self):
            if not self._check_auth():
                return
            parsed = urlparse(self.path)
            body = self._read_json()

            if parsed.path == "/file/create":
                target = Path(os.path.expanduser(body.get("path", ""))).resolve()
                if body.get("is_dir", False):
                    target.mkdir(parents=True, exist_ok=True)
                else:
                    target.parent.mkdir(parents=True, exist_ok=True)
                    target.touch(exist_ok=True)
                self._send_json(200, {"ok": True, "message": "Created", "path": str(target)})
                return

            if parsed.path == "/exec/stream":
                command = body.get("command", "").strip()
                cwd = body.get("cwd", default_workspace) or default_workspace
                if not os.path.isdir(cwd):
                    os.makedirs(cwd, exist_ok=True)
                if command == "cd" or command.startswith("cd "):
                    dest = command[2:].strip() or os.path.expanduser("~")
                    new_dir = os.path.abspath(os.path.join(cwd, os.path.expanduser(dest)))
                    self.send_response(200)
                    self.send_header("Content-Type", "application/x-ndjson; charset=utf-8")
                    self.send_header("Connection", "close")
                    self.end_headers()
                    if os.path.isdir(new_dir):
                        self._write_ndjson({"type": "done", "exit_code": 0, "duration_ms": 1, "cwd": new_dir})
                    else:
                        self._write_ndjson({"type": "stderr", "data": f"cd: no such directory: {new_dir}\n"})
                        self._write_ndjson({"type": "done", "exit_code": 1, "duration_ms": 1, "cwd": cwd})
                    return
                self._stream_process(["bash", "-lc", command], cwd, command, use_shell=False)
                return

            if parsed.path == "/agy/stream":
                prompt = body.get("prompt", "").strip()
                cwd = body.get("cwd", default_workspace) or default_workspace
                agy_bin = body.get("agy_bin", "agy").strip() or "agy"
                mode = body.get("mode", "code")
                extra_args = body.get("extra_args", "").strip()
                if not os.path.isdir(cwd):
                    os.makedirs(cwd, exist_ok=True)

                prefix_map = {
                    "plan": "Create a concise implementation plan before editing files: ",
                    "explain": "Explain the architecture and code relevant to: ",
                    "review": "Review recent code and git diff for bugs or improvements: ",
                }
                final_prompt = prefix_map.get(mode, "") + prompt
                cmd = [agy_bin]
                if extra_args:
                    cmd.extend(shlex.split(extra_args))
                if mode == "raw":
                    cmd = ["bash", "-lc", f"{agy_bin} {prompt}"]
                    display = f"{agy_bin} {prompt}"
                else:
                    cmd.extend(["-p", final_prompt])
                    display = " ".join(shlex.quote(c) for c in cmd)
                self._stream_process(cmd, cwd, display, use_shell=False)
                return

            self._send_json(404, {"ok": False, "message": "Unknown endpoint"})

    return BridgeHandler

def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=8787)
    parser.add_argument("--token", default="")
    parser.add_argument("--workspace", default="/root/workspace")
    parser.add_argument("--distro", default="ubuntu")
    args = parser.parse_args()
    os.makedirs(args.workspace, exist_ok=True)
    server = ThreadingHTTPServer((args.host, args.port), make_handler(args.token, args.workspace, args.distro))
    print(f"GravityLink Bridge listening on http://{args.host}:{args.port} (workspace={args.workspace})", flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        print("\nBridge stopped.", flush=True)

if __name__ == "__main__":
    main()
"""
}
