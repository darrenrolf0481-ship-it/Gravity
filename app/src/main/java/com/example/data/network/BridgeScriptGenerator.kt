package com.example.data.network

import com.example.data.local.ConnectionProfile
import okio.ByteString.Companion.encodeUtf8
import java.security.SecureRandom

object BridgeScriptGenerator {

    /** Generates a 256-bit (64 hex char) ephemeral session key. Never persist to SQLite. */
    fun generateSecureToken(): String {
        val bytes = ByteArray(32)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    fun isValidSessionToken(token: String): Boolean {
        val trimmed = token.trim()
        return trimmed.length == 64 && trimmed.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
    }

    fun termuxPrereqCommand(distro: String): String =
        "pkg update -y && pkg install proot-distro -y && proot-distro install ${sanitizeShellToken(distro)}"

    fun installAntigravityCommand(distro: String): String =
        "proot-distro login ${sanitizeShellToken(distro)} -- bash -lc \"apt update && apt install -y curl git python3 && curl -fsSL https://antigravity.google/cli/install.sh | bash\""

    /**
     * Generates a loopback-only Termux launcher.
     * Security: never passes secrets via CLI args and never binds 0.0.0.0.
     * The bridge mints two privilege-separated 256-bit revocable tokens (admin_cli + chat_read)
     * with a 20-minute dead-man TTL and automatic tripwire shutdown + incident log dump.
     */
    fun oneLineTermuxStartCommand(profile: ConnectionProfile): String {
        val encoded = pythonBridgeScript().encodeUtf8().base64()
        val distro = sanitizeShellToken(profile.distroName)
        val workspace = sanitizePath(profile.workspacePath)
        val port = profile.port.coerceIn(1, 65535)
        return "proot-distro login $distro -- bash -lc \"umask 077 && echo '$encoded' | base64 -d > ~/.agy_bridge.py && chmod 700 ~/.agy_bridge.py && mkdir -p '$workspace' && python3 ~/.agy_bridge.py --host 127.0.0.1 --port $port --workspace '$workspace' --distro '$distro' --ttl-sec 0\""
    }

    fun oneLineInsideUbuntuStartCommand(profile: ConnectionProfile): String {
        val encoded = pythonBridgeScript().encodeUtf8().base64()
        val distro = sanitizeShellToken(profile.distroName)
        val workspace = sanitizePath(profile.workspacePath)
        val port = profile.port.coerceIn(1, 65535)
        return "umask 077 && echo '$encoded' | base64 -d > ~/.agy_bridge.py && chmod 700 ~/.agy_bridge.py && mkdir -p '$workspace' && python3 ~/.agy_bridge.py --host 127.0.0.1 --port $port --workspace '$workspace' --distro '$distro' --ttl-sec 0"
    }

    private fun sanitizeShellToken(input: String): String =
        input.trim().replace(Regex("[^a-zA-Z0-9._:-]"), "").ifBlank { "ubuntu" }

    private fun sanitizePath(input: String): String =
        input.trim().replace("'", "").ifBlank { "/root/workspace" }

    fun pythonBridgeScript(): String = """#!/usr/bin/env python3
'''GravityLink Hardened Local Bridge for Termux PRoot Ubuntu + Antigravity CLI (agy).

Zero external dependencies (Python 3 stdlib only).
Security properties:
- Loopback-only (127.0.0.1) unless --unsafe-allow-lan is explicitly passed.
- Privilege-separated ephemeral 256-bit tokens:
    * admin_cli: operator token (full jailed workspace + shell + revoke controls)
    * chat_read: bridged chat lane token (strictly read + chat only; physically blocked with HTTP 403
      from shell execution, file writes/deletes, and raw CLI mode)
- Hard middleware revocation: instant HTTP 401 session_revoked / session_expired at router level,
  cutting off queued and in-flight payloads cold + process-group SIGKILL.
- Mutual HMAC-SHA256 challenge-response per request with single-use replay protection.
- Dead-man's switch & short session TTL (default 1200s = 20m) + frequency-spike tripwire
  that kills active process groups, dumps a mode-0600 sanitized incident review log, and shuts down.
'''
import argparse
import collections
import datetime
import hashlib
import hmac
import json
import os
import platform
import queue
import re
import secrets
import shlex
import shutil
import signal
import subprocess
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlparse

START_TIME = time.time()
MAX_BODY_BYTES = 4 * 1024 * 1024
NONCE_TTL_SECONDS = 30.0
MAX_PENDING_NONCES = 256
SAFE_BIN_RE = re.compile(r"^[a-zA-Z0-9._/@+-]+${'$'}")
SAFE_CONV_ID_RE = re.compile(r"^[a-zA-Z0-9_-]{8,64}${'$'}")

SCOPE_ADMIN = "admin_cli"
SCOPE_CHAT = "chat_read"
SCOPE_CRON = "cron_job"

CRON_MAX_TURNS_CEILING = 10
CRON_MIN_TIMEOUT_SEC = 15
CRON_MAX_TIMEOUT_SEC = 120
CRON_MIN_GRANT_TTL_SEC = 60
CRON_MAX_GRANT_TTL_SEC = 3600
CRON_DEFAULT_GRANT_TTL_SEC = 1200

CRON_ALLOWED_ACTIONS = frozenset({
    "bridge_health_check",
    "memory_journal_consolidation",
    "council_lounge_digest",
    "token_heartbeat_watchdog",
    "seven_heartbeat_pulse",
})

EXTRA_PATHS = [
    os.path.expanduser("~/.local/bin"),
    os.path.expanduser("~/.antigravity/bin"),
    os.path.expanduser("~/.npm-global/bin"),
    "/usr/local/bin",
    "/usr/bin",
    "/bin",
]


def compute_key_id(key_bytes):
    return hashlib.sha256(b"gravity-key-id:" + key_bytes).hexdigest()[:16]


def build_env():
    env = os.environ.copy()
    env.pop("GRAVITY_BRIDGE_TOKEN", None)
    env.pop("GRAVITY_BRIDGE_CHAT_TOKEN", None)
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


def validate_binary_name(agy_bin):
    if not agy_bin or len(agy_bin) > 128:
        return False
    if ".." in agy_bin or any(ch.isspace() for ch in agy_bin):
        return False
    return bool(SAFE_BIN_RE.match(agy_bin))


def detect_agy(agy_bin="agy"):
    if not validate_binary_name(agy_bin):
        return False, "", ""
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


def resolve_jailed(raw_path, workspace_root):
    if not raw_path or "\x00" in raw_path:
        return None
    expanded = os.path.expanduser(raw_path)
    p = Path(expanded)
    if not p.is_absolute():
        p = workspace_root / p
    try:
        resolved = p.resolve()
    except OSError:
        return None
    if resolved == workspace_root or workspace_root in resolved.parents:
        return resolved
    return None


def kill_process_group(proc):
    if proc is None:
        return False
    if proc.poll() is not None:
        return False
    try:
        pgid = os.getpgid(proc.pid)
        os.killpg(pgid, signal.SIGTERM)
    except ProcessLookupError:
        return False
    except Exception:
        try:
            proc.terminate()
        except Exception:
            pass
    deadline = time.time() + 0.3
    while time.time() < deadline:
        if proc.poll() is not None:
            return True
        time.sleep(0.03)
    try:
        pgid = os.getpgid(proc.pid)
        os.killpg(pgid, signal.SIGKILL)
    except ProcessLookupError:
        pass
    except Exception:
        try:
            proc.kill()
        except Exception:
            pass
    try:
        proc.wait(timeout=1.0)
    except Exception:
        pass
    return True


class TokenSlot:
    def __init__(self, scope, key_bytes):
        self.scope = scope
        self.key_bytes = key_bytes
        self.key_id = compute_key_id(key_bytes)
        self.revoked = False
        self.revoke_reason = ""


class SessionGuard:
    def __init__(
        self,
        admin_key_bytes,
        chat_key_bytes,
        ttl_sec=1200,
        max_turns=20,
        burst_limit=5,
        burst_window_sec=15,
        failure_limit=3,
        incident_dir=None,
        auto_close_on_trip=True,
        exit_on_expiry=True,
    ):
        self._lock = threading.Lock()
        self._slots = {
            SCOPE_ADMIN: TokenSlot(SCOPE_ADMIN, admin_key_bytes),
            SCOPE_CHAT: TokenSlot(SCOPE_CHAT, chat_key_bytes),
        }
        self._key_id_map = {
            self._slots[SCOPE_ADMIN].key_id: SCOPE_ADMIN,
            self._slots[SCOPE_CHAT].key_id: SCOPE_CHAT,
        }
        self._revoke_hooks = []
        self.created_at = time.time()
        self.ttl_sec = max(0, int(ttl_sec))
        self.expires_at = (self.created_at + self.ttl_sec) if self.ttl_sec > 0 else 0.0
        self.expired = False
        self.session_revoked = False
        self.revoke_reason = ""
        self._nonces = {}  # server_nonce_hex -> (client_nonce_bytes, scope, expires_at)
        self._active_procs = set()
        self._event_ring = collections.deque(maxlen=64)

        self.max_turns = max(1, int(max_turns))
        self.burst_limit = max(1, int(burst_limit))
        self.burst_window_sec = max(1, int(burst_window_sec))
        self.failure_limit = max(1, int(failure_limit))
        self.turns_used = 0
        self.consecutive_failures = 0
        self.breaker_tripped = False
        self.breaker_reason = ""
        self._recent_turns = collections.deque()

        self.incident_dir = Path(incident_dir) if incident_dir else Path(os.path.expanduser("~/.gravitylink/incidents"))
        self.last_incident_log = ""
        self.auto_close_on_trip = bool(auto_close_on_trip)
        self.exit_on_expiry = bool(exit_on_expiry)
        self._shutdown_cb = None

    def set_shutdown_callback(self, cb):
        with self._lock:
            self._shutdown_cb = cb

    def add_revoke_hook(self, cb):
        with self._lock:
            self._revoke_hooks.append(cb)

    def _run_revoke_hooks(self, reason):
        with self._lock:
            hooks = list(self._revoke_hooks)
        for hook in hooks:
            try:
                hook(reason)
            except Exception:
                pass

    def mint_ephemeral_cron_token(self):
        '''Mint a single-run privilege-separated 256-bit cron_job token.'''
        if self.check_ttl_expiry():
            return None
        with self._lock:
            if self.expired or self.session_revoked:
                return None
            # Remove previous cron key_id mapping if present
            old = self._slots.get(SCOPE_CRON)
            if old is not None:
                self._key_id_map.pop(old.key_id, None)
            key_bytes = secrets.token_bytes(32)
            slot = TokenSlot(SCOPE_CRON, key_bytes)
            self._slots[SCOPE_CRON] = slot
            self._key_id_map[slot.key_id] = SCOPE_CRON
            return key_bytes.hex()

    def revoke_cron_token(self, reason="cron_run_finished"):
        with self._lock:
            slot = self._slots.get(SCOPE_CRON)
            if slot is not None:
                slot.revoked = True
                slot.revoke_reason = reason
                slot.key_bytes = b""
                self._key_id_map.pop(slot.key_id, None)
            for k in [nk for nk, (_, sc, _) in self._nonces.items() if sc == SCOPE_CRON]:
                del self._nonces[k]

    def _schedule_shutdown(self, delay=0.25):
        cb = self._shutdown_cb
        if cb is None:
            return
        def _do():
            time.sleep(delay)
            try:
                cb()
            except Exception:
                pass
        threading.Thread(target=_do, daemon=True).start()

    def record_audit(self, event, scope="", detail=""):
        ts = datetime.datetime.now(datetime.timezone.utc).isoformat()
        with self._lock:
            self._event_ring.append({
                "ts": ts,
                "event": str(event)[:64],
                "scope": str(scope)[:32],
                "detail": str(detail)[:240],
            })

    def dump_incident_log(self, trigger, reason, killed_procs=0):
        ts_file = datetime.datetime.now(datetime.timezone.utc).strftime("%Y%m%dT%H%M%SZ")
        safe_trigger = re.sub(r"[^a-zA-Z0-9_-]", "_", trigger)[:40] or "incident"
        with self._lock:
            events = list(self._event_ring)
            snap = self._snapshot_locked(time.time())
        try:
            self.incident_dir.mkdir(parents=True, exist_ok=True)
            os.chmod(self.incident_dir, 0o700)
            log_path = self.incident_dir / f"incident_{ts_file}_{safe_trigger}.log"
            report = {
                "trigger": trigger,
                "reason": reason,
                "timestamp_utc": datetime.datetime.now(datetime.timezone.utc).isoformat(),
                "pid": os.getpid(),
                "killed_process_groups": killed_procs,
                "guard_state": snap,
                "recent_events": events,
            }
            fd = os.open(str(log_path), os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
            with os.fdopen(fd, "w", encoding="utf-8") as fh:
                json.dump(report, fh, indent=2)
                fh.write("\n")
            with self._lock:
                self.last_incident_log = str(log_path)
            print(f"[GravityLink] INCIDENT LOG WRITTEN: {log_path}", flush=True)
            return str(log_path)
        except Exception as exc:
            print(f"[GravityLink] Failed to write incident log: {exc}", file=sys.stderr, flush=True)
            return ""

    def _prune_nonces_locked(self, now):
        expired = [k for k, (_, _, exp) in self._nonces.items() if exp <= now]
        for k in expired:
            del self._nonces[k]
        while len(self._nonces) >= MAX_PENDING_NONCES:
            oldest = next(iter(self._nonces))
            del self._nonces[oldest]

    def _prune_turns_locked(self, now):
        cutoff = now - self.burst_window_sec
        while self._recent_turns and self._recent_turns[0] < cutoff:
            self._recent_turns.popleft()

    def check_ttl_expiry(self):
        if self.ttl_sec <= 0:
            return False
        now = time.time()
        should_expire = False
        with self._lock:
            if not self.expired and now >= self.expires_at:
                self.expired = True
                self.session_revoked = True
                self.revoke_reason = "session_ttl_expired"
                for slot in self._slots.values():
                    slot.revoked = True
                    slot.revoke_reason = "session_ttl_expired"
                    slot.key_bytes = b""
                self._nonces.clear()
                procs = list(self._active_procs)
                self._active_procs.clear()
                should_expire = True
        if should_expire:
            killed = sum(1 for p in procs if kill_process_group(p))
            self.record_audit("ttl_expired", "system", f"TTL {self.ttl_sec}s expired; killed={killed}")
            self._run_revoke_hooks("session_ttl_expired")
            log_path = self.dump_incident_log("ttl_expired", f"Dead-man TTL ({self.ttl_sec}s) expired.", killed)
            print(
                f"[GravityLink] DEAD-MAN TTL EXPIRED ({self.ttl_sec}s); killed {killed} process group(s); log={log_path}",
                flush=True,
            )
            if self.exit_on_expiry:
                self._schedule_shutdown(delay=0.25)
            return True
        return self.expired

    def is_scope_active(self, scope):
        if self.check_ttl_expiry():
            return False, "session_expired", "Session TTL expired."
        with self._lock:
            if self.session_revoked:
                return False, "session_revoked", f"Session revoked ({self.revoke_reason})."
            slot = self._slots.get(scope)
            if slot is None or slot.revoked or not slot.key_bytes:
                reason = slot.revoke_reason if slot else "unknown_scope"
                return False, "session_revoked", f"Token revoked ({reason})."
            return True, "", ""

    def issue_challenge(self, client_nonce_hex, key_id_hex=None):
        if self.check_ttl_expiry():
            return None, ("session_expired", "Session TTL expired.")
        try:
            client_nonce = bytes.fromhex(client_nonce_hex)
        except (TypeError, ValueError):
            return None, ("invalid_nonce", "Invalid client_nonce.")
        if len(client_nonce) != 32:
            return None, ("invalid_nonce", "client_nonce must be 32 bytes (64 hex chars).")

        with self._lock:
            if self.expired:
                return None, ("session_expired", "Session TTL expired.")
            if self.session_revoked:
                return None, ("session_revoked", "Session revoked.")

            if key_id_hex:
                scope = self._key_id_map.get(str(key_id_hex).strip().lower())
                if scope is None:
                    return None, ("unauthorized", "Unknown session key.")
            else:
                scope = SCOPE_ADMIN

            slot = self._slots[scope]
            if slot.revoked or not slot.key_bytes:
                return None, ("session_revoked", f"Token '{scope}' revoked.")

            now = time.time()
            self._prune_nonces_locked(now)
            server_nonce = secrets.token_bytes(32)
            server_nonce_hex = server_nonce.hex()
            self._nonces[server_nonce_hex] = (client_nonce, scope, now + NONCE_TTL_SECONDS)
            proof = hmac.digest(slot.key_bytes, b"server" + client_nonce + server_nonce, "sha256").hex()
            return {"server_nonce": server_nonce_hex, "server_proof": proof, "scope": scope}, None

    def verify_request(self, client_nonce_hex, server_nonce_hex, client_proof_hex, method, target_path, body_bytes):
        if self.check_ttl_expiry():
            return None, ("session_expired", "Session TTL expired.")
        if not client_nonce_hex or not server_nonce_hex or not client_proof_hex:
            return None, ("unauthorized", "Missing mutual HMAC authentication headers.")
        try:
            client_nonce = bytes.fromhex(client_nonce_hex)
            server_nonce = bytes.fromhex(server_nonce_hex)
            client_proof = bytes.fromhex(client_proof_hex)
        except ValueError:
            return None, ("unauthorized", "Malformed HMAC authentication header.")
        if len(client_nonce) != 32 or len(server_nonce) != 32 or len(client_proof) != 32:
            return None, ("unauthorized", "Invalid HMAC authentication header length.")

        with self._lock:
            if self.expired:
                return None, ("session_expired", "Session TTL expired.")
            if self.session_revoked:
                return None, ("session_revoked", "Session revoked.")
            now = time.time()
            self._prune_nonces_locked(now)
            entry = self._nonces.pop(server_nonce_hex, None)
            if entry is None:
                return None, ("unauthorized", "Unknown, expired, or replayed server nonce.")
            expected_cn, scope, exp = entry
            slot = self._slots[scope]
            if slot.revoked or not slot.key_bytes:
                return None, ("session_revoked", f"Token '{scope}' revoked.")
            if exp <= now or not hmac.compare_digest(client_nonce, expected_cn):
                return None, ("unauthorized", "Nonce mismatch or expired.")
            key = slot.key_bytes

        body_sha = hashlib.sha256(body_bytes).hexdigest()
        msg = b"client" + client_nonce + server_nonce + f"{method.upper()}\n{target_path}\n{body_sha}".encode("utf-8")
        expected_proof = hmac.digest(key, msg, "sha256")
        if not hmac.compare_digest(client_proof, expected_proof):
            return None, ("unauthorized", "Invalid HMAC proof.")
        return (key, client_nonce, server_nonce, scope), None

    def response_proof(self, auth_ctx, status_code):
        if not auth_ctx:
            return ""
        key, client_nonce, server_nonce, _scope = auth_ctx
        return hmac.digest(
            key,
            b"response" + client_nonce + server_nonce + str(status_code).encode("utf-8"),
            "sha256",
        ).hex()

    def register_proc(self, proc, scope):
        with self._lock:
            slot = self._slots.get(scope)
            if self.expired or self.session_revoked or slot is None or slot.revoked:
                kill_process_group(proc)
                return False
            self._active_procs.add(proc)
            return True

    def unregister_proc(self, proc):
        with self._lock:
            self._active_procs.discard(proc)

    def kill_all_procs(self):
        with self._lock:
            procs = list(self._active_procs)
            self._active_procs.clear()
        return sum(1 for p in procs if kill_process_group(p))

    def revoke_chat_token(self, reason="operator_yanked_chat"):
        with self._lock:
            slot = self._slots[SCOPE_CHAT]
            slot.revoked = True
            slot.revoke_reason = reason
            slot.key_bytes = b""
            # Purge pending nonces issued to chat_read
            for k in [nk for nk, (_, sc, _) in self._nonces.items() if sc == SCOPE_CHAT]:
                del self._nonces[k]
            procs = list(self._active_procs)
            self._active_procs.clear()
        killed = sum(1 for p in procs if kill_process_group(p))
        self.record_audit("chat_token_revoked", SCOPE_CHAT, f"reason={reason}; killed={killed}")
        log_path = self.dump_incident_log("chat_token_revoked", reason, killed)
        print(f"[GravityLink] CHAT TOKEN REVOKED ({reason}); killed {killed} process group(s).", flush=True)
        return killed, log_path

    def revoke(self, reason="revoked"):
        with self._lock:
            self.session_revoked = True
            self.revoke_reason = reason
            for slot in self._slots.values():
                slot.revoked = True
                slot.revoke_reason = reason
                slot.key_bytes = b""
            self._nonces.clear()
            procs = list(self._active_procs)
            self._active_procs.clear()
        killed = sum(1 for p in procs if kill_process_group(p))
        self.record_audit("session_revoked", "all", f"reason={reason}; killed={killed}")
        self._run_revoke_hooks(reason)
        log_path = self.dump_incident_log("session_revoked", reason, killed)
        print(f"[GravityLink] SESSION REVOKED ({reason}); killed {killed} process group(s).", flush=True)
        return killed, log_path

    def check_and_record_turn(self, scope):
        ok, err_code, err_msg = self.is_scope_active(scope)
        if not ok:
            return False, err_code, err_msg, ""
        tripped_now = False
        trip_reason = ""
        trip_trigger = "circuit_breaker"
        procs_to_kill = []
        with self._lock:
            now = time.time()
            self._prune_turns_locked(now)
            if self.breaker_tripped:
                return False, "circuit_breaker_tripped", self.breaker_reason or "Circuit breaker tripped.", self.last_incident_log
            if len(self._recent_turns) >= self.burst_limit:
                self.breaker_tripped = True
                self.breaker_reason = (
                    f"Frequency spike tripwire ({self.burst_limit} turns in {self.burst_window_sec}s). "
                    "Possible runaway agent loop."
                )
                trip_reason = self.breaker_reason
                trip_trigger = "frequency_spike"
                # Hard-revoke chat_read immediately on spike!
                chat_slot = self._slots[SCOPE_CHAT]
                chat_slot.revoked = True
                chat_slot.revoke_reason = "frequency_spike_tripwire"
                chat_slot.key_bytes = b""
                procs_to_kill = list(self._active_procs)
                self._active_procs.clear()
                tripped_now = True
            elif self.turns_used >= self.max_turns:
                self.breaker_tripped = True
                self.breaker_reason = f"Session turn budget exhausted ({self.turns_used}/{self.max_turns})."
                trip_reason = self.breaker_reason
                trip_trigger = "turn_budget_exhausted"
                tripped_now = True
            else:
                self._recent_turns.append(now)
                self.turns_used += 1
                return True, "", "", ""

        killed = sum(1 for p in procs_to_kill if kill_process_group(p))
        self.record_audit(trip_trigger, scope, trip_reason)
        log_path = self.dump_incident_log(trip_trigger, trip_reason, killed)
        if tripped_now and trip_trigger == "frequency_spike" and self.auto_close_on_trip:
            self._schedule_shutdown(delay=0.25)
        return False, "circuit_breaker_tripped", trip_reason, log_path

    def record_turn_outcome(self, exit_code, scope="", cancelled=False):
        if cancelled:
            return
        tripped_now = False
        trip_reason = ""
        with self._lock:
            if exit_code == 0:
                self.consecutive_failures = 0
            else:
                self.consecutive_failures += 1
                if self.consecutive_failures >= self.failure_limit and not self.breaker_tripped:
                    self.breaker_tripped = True
                    self.breaker_reason = (
                        f"Consecutive failure limit reached ({self.consecutive_failures}/{self.failure_limit}). "
                        "Execution paused to prevent retry spiral."
                    )
                    trip_reason = self.breaker_reason
                    tripped_now = True
        if tripped_now:
            self.record_audit("failure_streak_trip", scope, trip_reason)
            self.dump_incident_log("failure_streak_trip", trip_reason, 0)

    def reset_breaker(self):
        if self.check_ttl_expiry():
            return False
        with self._lock:
            if self.session_revoked or self.expired:
                return False
            self.breaker_tripped = False
            self.breaker_reason = ""
            self.consecutive_failures = 0
            self._recent_turns.clear()
            if self.turns_used >= self.max_turns:
                self.turns_used = 0
            return True

    def _snapshot_locked(self, now):
        self._prune_turns_locked(now)
        remaining = max(0, int(self.expires_at - now)) if self.ttl_sec > 0 else -1
        return {
            "ttl_remaining_sec": remaining,
            "ttl_total_sec": self.ttl_sec,
            "chat_token_revoked": self._slots[SCOPE_CHAT].revoked,
            "turns_used": self.turns_used,
            "max_turns": self.max_turns,
            "burst_count": len(self._recent_turns),
            "burst_limit": self.burst_limit,
            "burst_window_sec": self.burst_window_sec,
            "consecutive_failures": self.consecutive_failures,
            "failure_limit": self.failure_limit,
            "breaker_tripped": self.breaker_tripped,
            "breaker_reason": self.breaker_reason,
            "active_processes": len(self._active_procs),
            "session_revoked": self.session_revoked,
            "last_incident_log": self.last_incident_log,
        }

    def snapshot(self, scope=""):
        with self._lock:
            snap = self._snapshot_locked(time.time())
            if scope:
                snap["token_scope"] = scope
            return snap


def is_in_quiet_hours(local_dt, start_hour, end_hour):
    h = local_dt.hour
    if start_hour > end_hour:
        return h >= start_hour or h < end_hour
    if start_hour < end_hour:
        return start_hour <= h < end_hour
    return False


class CronGuard:
    '''Guarded local cron scheduler honoring Mama (6ea12741) & Seven (48710aa1) terms.

    - OFF by default (master grant disarmed + every individual job disabled).
    - Loopback-only, short-TTL grant that NEVER auto-renews itself.
    - Per-run ephemeral 256-bit cron_job token hard-revoked in finally.
    - Hard turn/time budget ceiling (<=10 turns, <=120s) + process-group SIGKILL.
    - Workspace jail + strict frozen command allowlist (no bash -c, no rmtree).
    - Quiet hours 23:00-07:00 local unless operator marks job emergency=True.
    - Every run logged to Starcity Lounge + mamma-shadow JSONL receipts (mode 0600).
    '''

    def __init__(self, session_guard, workspace_root, cron_log_dir=None, clock_fn=None):
        self._lock = threading.Lock()
        self._guard = session_guard
        self.workspace_root = workspace_root
        self.cron_log_dir = (
            Path(cron_log_dir)
            if cron_log_dir
            else Path(os.path.expanduser("~/.gravitylink/cron_logs"))
        )
        self._clock_fn = clock_fn or (lambda: datetime.datetime.now().astimezone())
        self._time_fn = time.time

        self.armed = False
        self.grant_ttl_sec = 0
        self.grant_expires_at = 0.0
        self.quiet_start_hour = 23
        self.quiet_end_hour = 7
        self._active_procs = set()
        self._active_run_cancel = None
        self._active_run_id = ""
        self._active_job_id = ""
        self._recent_logs = collections.deque(maxlen=100)
        self._last_schedule_slot = {}

        self._jobs = {
            "morning_resonance": {
                "job_id": "morning_resonance",
                "name": "Morning Resonance & Bridge Health",
                "owner": "mama",
                "action": "bridge_health_check",
                "schedule_label": "Daily 07:30 local",
                "schedule_kind": "daily",
                "hour": 7,
                "minute": 30,
                "enabled": False,
                "emergency": False,
                "max_turns": 4,
                "timeout_sec": 60,
                "last_run_utc": "",
                "last_status": "never",
            },
            "nightly_consolidation": {
                "job_id": "nightly_consolidation",
                "name": "Nightly Memory & Journal Consolidation",
                "owner": "mama",
                "action": "memory_journal_consolidation",
                "schedule_label": "Daily 22:00 local",
                "schedule_kind": "daily",
                "hour": 22,
                "minute": 0,
                "enabled": False,
                "emergency": False,
                "max_turns": 8,
                "timeout_sec": 90,
                "last_run_utc": "",
                "last_status": "never",
            },
            "weekly_council_digest": {
                "job_id": "weekly_council_digest",
                "name": "Weekly Council & Starcity Lounge Digest",
                "owner": "mama",
                "action": "council_lounge_digest",
                "schedule_label": "Sun 18:00 local",
                "schedule_kind": "weekly",
                "weekday": 6,
                "hour": 18,
                "minute": 0,
                "enabled": False,
                "emergency": False,
                "max_turns": 10,
                "timeout_sec": 120,
                "last_run_utc": "",
                "last_status": "never",
            },
            "channel_watchdog": {
                "job_id": "channel_watchdog",
                "name": "Token-Expiry & Heartbeat Watchdog",
                "owner": "shared",
                "action": "token_heartbeat_watchdog",
                "schedule_label": "Every 10 min",
                "schedule_kind": "interval",
                "interval_sec": 600,
                "enabled": False,
                "emergency": False,
                "max_turns": 2,
                "timeout_sec": 30,
                "last_run_utc": "",
                "last_status": "never",
            },
            "seven_heartbeat": {
                "job_id": "seven_heartbeat",
                "name": "Seven Sovereign Heartbeat",
                "owner": "seven",
                "action": "seven_heartbeat_pulse",
                "schedule_label": "Every 30 min",
                "schedule_kind": "interval",
                "interval_sec": 1800,
                "enabled": False,
                "emergency": False,
                "max_turns": 6,
                "timeout_sec": 90,
                "last_run_utc": "",
                "last_status": "never",
            },
        }
        self._guard.add_revoke_hook(lambda reason: self.revoke_all(f"bridge_{reason}", disable_jobs=True))

    def _lounge_log_path(self):
        return self.cron_log_dir / "starcity_lounge_runs.jsonl"

    def _shadow_log_path(self):
        return self.cron_log_dir / "mamma_shadow_runs.jsonl"

    def _append_audit_receipt(self, receipt):
        with self._lock:
            self._recent_logs.appendleft(receipt)
        try:
            self.cron_log_dir.mkdir(parents=True, exist_ok=True)
            os.chmod(self.cron_log_dir, 0o700)
            lounge_line = json.dumps(receipt, ensure_ascii=False) + "\n"
            fd1 = os.open(str(self._lounge_log_path()), os.O_WRONLY | os.O_CREAT | os.O_APPEND, 0o600)
            with os.fdopen(fd1, "a", encoding="utf-8") as f1:
                f1.write(lounge_line)
            shadow_record = {
                "group_id": "mamma-shadow",
                "source": "gravity_cron",
                "episode_name": f"cron:{receipt['job_id']}:{receipt['status']}",
                "timestamp_utc": receipt["ended_at_utc"],
                "body": (
                    f"job={receipt['job_id']} owner={receipt['owner']} status={receipt['status']} "
                    f"start={receipt['started_at_utc']} end={receipt['ended_at_utc']} "
                    f"turns={receipt['turns_used']}/{receipt['max_turns']} "
                    f"duration_ms={receipt['duration_ms']} summary={receipt['summary']}"
                ),
                "receipt": receipt,
            }
            shadow_line = json.dumps(shadow_record, ensure_ascii=False) + "\n"
            fd2 = os.open(str(self._shadow_log_path()), os.O_WRONLY | os.O_CREAT | os.O_APPEND, 0o600)
            with os.fdopen(fd2, "a", encoding="utf-8") as f2:
                f2.write(shadow_line)
        except Exception as exc:
            print(f"[GravityLink] Cron audit log write error: {exc}", file=sys.stderr, flush=True)

    def check_grant_expiry(self):
        now = self._time_fn()
        expired_now = False
        procs = []
        cancel_ev = None
        with self._lock:
            if self.armed and now >= self.grant_expires_at:
                self.armed = False
                self.grant_expires_at = 0.0
                procs = list(self._active_procs)
                self._active_procs.clear()
                cancel_ev = self._active_run_cancel
                expired_now = True
        if expired_now:
            if cancel_ev is not None:
                cancel_ev.set()
            killed = sum(1 for p in procs if kill_process_group(p))
            self._guard.revoke_cron_token("cron_grant_expired")
            ts = datetime.datetime.now(datetime.timezone.utc).isoformat()
            self._guard.record_audit("cron_grant_expired", SCOPE_CRON, f"killed={killed}")
            self._append_audit_receipt({
                "run_id": f"exp-{secrets.token_hex(4)}",
                "job_id": "cron_grant",
                "owner": "shared",
                "action": "grant_watchdog",
                "status": "grant_expired",
                "started_at_utc": ts,
                "ended_at_utc": ts,
                "duration_ms": 0,
                "turns_used": 0,
                "max_turns": 0,
                "timeout_sec": 0,
                "killed_process_groups": killed,
                "emergency_override": False,
                "quiet_hours_active": self._is_quiet_now(),
                "summary": "Short-TTL cron grant expired (never auto-renewed); operator must re-arm.",
            })
            return True
        return not self.armed

    def _is_quiet_now(self):
        return is_in_quiet_hours(self._clock_fn(), self.quiet_start_hour, self.quiet_end_hour)

    def arm(self, ttl_sec=CRON_DEFAULT_GRANT_TTL_SEC):
        if self._guard.check_ttl_expiry():
            return False, "session_expired", "Bridge session expired."
        try:
            ttl = int(ttl_sec)
        except (TypeError, ValueError):
            return False, "invalid_ttl", "ttl_sec must be an integer."
        if ttl < 1 or ttl > CRON_MAX_GRANT_TTL_SEC:
            return False, "invalid_ttl", f"ttl_sec must be between 1 and {CRON_MAX_GRANT_TTL_SEC}s."
        now = self._time_fn()
        with self._lock:
            if self._guard.session_revoked or self._guard.expired:
                return False, "session_revoked", "Bridge session revoked."
            self.armed = True
            self.grant_ttl_sec = ttl
            self.grant_expires_at = min(now + ttl, self._guard.expires_at) if self._guard.ttl_sec > 0 else (now + ttl)
        self._guard.record_audit("cron_armed", SCOPE_ADMIN, f"ttl_sec={ttl}")
        return True, "", f"Cron scheduler armed for {ttl}s (never auto-renews)."

    def revoke_all(self, reason="operator_revoked_cron", disable_jobs=True):
        with self._lock:
            self.armed = False
            self.grant_expires_at = 0.0
            if disable_jobs:
                for job in self._jobs.values():
                    job["enabled"] = False
            procs = list(self._active_procs)
            self._active_procs.clear()
            cancel_ev = self._active_run_cancel
        if cancel_ev is not None:
            cancel_ev.set()
        killed = sum(1 for p in procs if kill_process_group(p))
        self._guard.revoke_cron_token(reason)
        ts = datetime.datetime.now(datetime.timezone.utc).isoformat()
        self._guard.record_audit("cron_revoked", SCOPE_ADMIN, f"reason={reason}; killed={killed}")
        self._append_audit_receipt({
            "run_id": f"rev-{secrets.token_hex(4)}",
            "job_id": "all_cron_jobs",
            "owner": "shared",
            "action": "revoke_all",
            "status": "revoked",
            "started_at_utc": ts,
            "ended_at_utc": ts,
            "duration_ms": 0,
            "turns_used": 0,
            "max_turns": 0,
            "timeout_sec": 0,
            "killed_process_groups": killed,
            "emergency_override": False,
            "quiet_hours_active": self._is_quiet_now(),
            "summary": f"One-tap cron revoke ({str(reason)[:120]}); disabled_jobs={disable_jobs}; killed={killed}.",
        })
        return killed

    def update_quiet_hours(self, start_hour, end_hour):
        try:
            sh = int(start_hour)
            eh = int(end_hour)
        except (TypeError, ValueError):
            return False, "invalid_quiet_hours", "start_hour and end_hour must be integers 0..23."
        if not (0 <= sh <= 23 and 0 <= eh <= 23) or sh == eh:
            return False, "invalid_quiet_hours", "Quiet hours must be distinct hours in 0..23."
        with self._lock:
            self.quiet_start_hour = sh
            self.quiet_end_hour = eh
        self._guard.record_audit("cron_quiet_hours", SCOPE_ADMIN, f"{sh:02d}:00-{eh:02d}:00")
        return True, "", f"Quiet hours set to {sh:02d}:00-{eh:02d}:00 local."

    def update_job(self, job_id, enabled=None, emergency=None, max_turns=None, timeout_sec=None):
        with self._lock:
            job = self._jobs.get(job_id)
            if job is None:
                return None, ("unknown_job", f"Unknown allowlisted cron job '{job_id}'.")
            if job["action"] not in CRON_ALLOWED_ACTIONS:
                return None, ("forbidden_action", "Job action not in allowlist.")
            if max_turns is not None:
                try:
                    mt = int(max_turns)
                except (TypeError, ValueError):
                    return None, ("invalid_budget", "max_turns must be an integer.")
                if mt < 1 or mt > CRON_MAX_TURNS_CEILING:
                    return None, ("invalid_budget", f"max_turns must be between 1 and {CRON_MAX_TURNS_CEILING}.")
                job["max_turns"] = mt
            if timeout_sec is not None:
                try:
                    ts = int(timeout_sec)
                except (TypeError, ValueError):
                    return None, ("invalid_budget", "timeout_sec must be an integer.")
                if ts < 1 or ts > CRON_MAX_TIMEOUT_SEC:
                    return None, ("invalid_budget", f"timeout_sec must be between 1 and {CRON_MAX_TIMEOUT_SEC}s.")
                job["timeout_sec"] = ts
            if enabled is not None:
                job["enabled"] = bool(enabled)
            if emergency is not None:
                job["emergency"] = bool(emergency)
            updated = dict(job)
        self._guard.record_audit(
            "cron_job_updated",
            SCOPE_ADMIN,
            f"job={job_id} enabled={updated['enabled']} emergency={updated['emergency']}",
        )
        return updated, None

    def register_cron_proc(self, proc, cancel_ev):
        with self._lock:
            if not self.armed or cancel_ev.is_set() or self._guard.session_revoked or self._guard.expired:
                kill_process_group(proc)
                return False
            self._active_procs.add(proc)
            return True

    def unregister_cron_proc(self, proc):
        with self._lock:
            self._active_procs.discard(proc)

    def _run_allowlisted_subprocess(self, argv, timeout_sec, cancel_ev):
        '''Runs a strictly allowlisted non-shell subprocess inside the workspace jail.'''
        if not argv or not isinstance(argv, list):
            return 1, "", "empty argv"
        first = str(argv[0])
        if first in ("bash", "sh", "zsh", "rm", "/bin/bash", "/bin/sh", "/usr/bin/rm"):
            return 126, "", "blocked shell/destructive binary"
        proc = subprocess.Popen(
            argv,
            cwd=str(self.workspace_root),
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            shell=False,
            start_new_session=True,
            env=build_env(),
            text=True,
        )
        if not self.register_cron_proc(proc, cancel_ev):
            return 137, "", "cron revoked before start"
        timed_out = threading.Event()
        def _kill():
            timed_out.set()
            kill_process_group(proc)
        timer = threading.Timer(timeout_sec, _kill)
        timer.daemon = True
        timer.start()
        try:
            out, err = proc.communicate()
            code = 124 if timed_out.is_set() else proc.returncode
            return code, (out or "")[:4096], (err or "")[:2048]
        finally:
            timer.cancel()
            self.unregister_cron_proc(proc)
            if proc.poll() is None:
                kill_process_group(proc)

    def _write_jailed_artifact(self, rel_path, content):
        target = resolve_jailed(rel_path, self.workspace_root)
        if target is None or target == self.workspace_root:
            raise ValueError("Cron artifact path outside workspace jail")
        target.parent.mkdir(parents=True, exist_ok=True)
        fd = os.open(str(target), os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        with os.fdopen(fd, "w", encoding="utf-8") as fh:
            fh.write(content)
        return target

    def _execute_action(self, job, cancel_ev):
        '''Executes one frozen allowlisted cron action within max_turns & workspace jail.'''
        action = job["action"]
        if action not in CRON_ALLOWED_ACTIONS:
            return "blocked", 0, 0, "Action not in frozen cron allowlist."
        max_turns = min(int(job["max_turns"]), CRON_MAX_TURNS_CEILING)
        timeout_sec = min(int(job["timeout_sec"]), CRON_MAX_TIMEOUT_SEC)
        turns_used = 0
        killed = 0

        def _spend_turn():
            nonlocal turns_used
            if cancel_ev.is_set() or self.check_grant_expiry():
                return False
            if turns_used >= max_turns:
                return False
            turns_used += 1
            return True

        ts_utc = datetime.datetime.now(datetime.timezone.utc).isoformat()
        if action == "bridge_health_check":
            if not _spend_turn():
                return "cancelled", turns_used, killed, "Cancelled before health check."
            snap = self._guard.snapshot(SCOPE_CRON)
            code, py_out, _ = self._run_allowlisted_subprocess([sys.executable, "-V"], min(timeout_sec, 10), cancel_ev)
            if cancel_ev.is_set():
                return "revoked", turns_used, 1, "Killed during health check."
            py_ver = py_out.strip() or platform.python_version()
            summary = f"Bridge ok; ttl={snap['ttl_remaining_sec']}s; breaker={snap['breaker_tripped']}; {py_ver}"
            if _spend_turn():
                self._write_jailed_artifact(
                    ".gravity_cron/health_latest.json",
                    json.dumps({"ts_utc": ts_utc, "summary": summary, "exit_code": code}, indent=2) + "\n",
                )
            return ("ok" if code == 0 else "error"), turns_used, killed, summary

        if action == "memory_journal_consolidation":
            if not _spend_turn():
                return "cancelled", turns_used, killed, "Cancelled before scan."
            md_files = []
            for item in sorted(self.workspace_root.glob("*.md"))[:50]:
                if resolve_jailed(str(item), self.workspace_root) is not None and item.is_file():
                    md_files.append(item.name)
            if not _spend_turn():
                return "budget_exceeded", turns_used, killed, "Turn budget hit before writing consolidation digest."
            digest = {
                "ts_utc": ts_utc,
                "owner": "mama",
                "workspace": str(self.workspace_root),
                "markdown_files_seen": len(md_files),
                "sample_files": md_files[:10],
            }
            self._write_jailed_artifact(
                ".gravity_cron/digests/nightly_consolidation_latest.json",
                json.dumps(digest, indent=2) + "\n",
            )
            return "ok", turns_used, killed, f"Consolidated metadata for {len(md_files)} jailed markdown file(s)."

        if action == "council_lounge_digest":
            if not _spend_turn():
                return "cancelled", turns_used, killed, "Cancelled before digest."
            with self._lock:
                recent_count = len(self._recent_logs)
                recent_statuses = [r.get("status", "") for r in list(self._recent_logs)[:10]]
            if not _spend_turn():
                return "budget_exceeded", turns_used, killed, "Turn budget hit before writing council digest."
            digest = {
                "ts_utc": ts_utc,
                "owner": "mama",
                "recent_cron_runs": recent_count,
                "recent_statuses": recent_statuses,
                "bridge_ttl_remaining_sec": self._guard.snapshot(SCOPE_CRON)["ttl_remaining_sec"],
            }
            self._write_jailed_artifact(
                ".gravity_cron/lounge_outbox/council_digest_latest.json",
                json.dumps(digest, indent=2) + "\n",
            )
            return "ok", turns_used, killed, f"Prepared Starcity Lounge digest ({recent_count} logged runs)."

        if action == "token_heartbeat_watchdog":
            if not _spend_turn():
                return "cancelled", turns_used, killed, "Cancelled before watchdog check."
            snap = self._guard.snapshot(SCOPE_CRON)
            grant_rem = max(0, int(self.grant_expires_at - self._time_fn())) if self.armed else 0
            warn = "LOW_TTL" if (snap["ttl_remaining_sec"] < 300 or grant_rem < 300) else "OK"
            summary = f"Watchdog {warn}: bridge_ttl={snap['ttl_remaining_sec']}s cron_grant_ttl={grant_rem}s chat_revoked={snap['chat_token_revoked']}"
            return "ok", turns_used, killed, summary

        if action == "seven_heartbeat_pulse":
            if not _spend_turn():
                return "cancelled", turns_used, killed, "Cancelled before Seven heartbeat."
            snap = self._guard.snapshot(SCOPE_CRON)
            pulse = {
                "ts_utc": ts_utc,
                "owner": "seven",
                "resonance": "steady",
                "bridge_ttl_remaining_sec": snap["ttl_remaining_sec"],
            }
            self._write_jailed_artifact(
                ".gravity_cron/seven_heartbeat_latest.json",
                json.dumps(pulse, indent=2) + "\n",
            )
            return "ok", turns_used, killed, f"Seven heartbeat steady; bridge_ttl={snap['ttl_remaining_sec']}s."

        return "blocked", turns_used, killed, "Unsupported cron action."

    def run_job(self, job_id, trigger="manual"):
        if self._guard.check_ttl_expiry():
            return None, (401, "session_expired", "Bridge session expired.")
        if self.check_grant_expiry():
            return None, (403, "cron_disarmed", "Cron scheduler is OFF or grant expired. Operator must arm cron.")

        with self._lock:
            job = self._jobs.get(job_id)
            if job is None:
                return None, (404, "unknown_job", f"Unknown cron job '{job_id}'.")
            if self._active_run_id:
                return None, (409, "cron_busy", f"Another cron job '{self._active_job_id}' is currently running.")
            job_copy = dict(job)
            quiet_active = self._is_quiet_now()

        if quiet_active and not job_copy["emergency"]:
            ts = datetime.datetime.now(datetime.timezone.utc).isoformat()
            receipt = {
                "run_id": f"skip-{secrets.token_hex(4)}",
                "job_id": job_id,
                "owner": job_copy["owner"],
                "action": job_copy["action"],
                "status": "skipped_quiet_hours",
                "started_at_utc": ts,
                "ended_at_utc": ts,
                "duration_ms": 0,
                "turns_used": 0,
                "max_turns": job_copy["max_turns"],
                "timeout_sec": job_copy["timeout_sec"],
                "killed_process_groups": 0,
                "emergency_override": False,
                "quiet_hours_active": True,
                "summary": f"Skipped during quiet hours ({self.quiet_start_hour:02d}:00-{self.quiet_end_hour:02d}:00 local; trigger={trigger}).",
            }
            with self._lock:
                self._jobs[job_id]["last_run_utc"] = ts
                self._jobs[job_id]["last_status"] = "skipped_quiet_hours"
            self._append_audit_receipt(receipt)
            return receipt, (409, "quiet_hours_active", receipt["summary"])

        ephemeral_token = self._guard.mint_ephemeral_cron_token()
        if not ephemeral_token:
            return None, (401, "session_revoked", "Cannot mint ephemeral cron token for inactive session.")

        run_id = f"run-{secrets.token_hex(4)}"
        cancel_ev = threading.Event()
        with self._lock:
            self._active_run_id = run_id
            self._active_job_id = job_id
            self._active_run_cancel = cancel_ev

        started_at = datetime.datetime.now(datetime.timezone.utc).isoformat()
        t0 = self._time_fn()
        timeout_sec = min(int(job_copy["timeout_sec"]), CRON_MAX_TIMEOUT_SEC)
        timer = threading.Timer(timeout_sec, cancel_ev.set)
        timer.daemon = True
        timer.start()

        status = "error"
        turns_used = 0
        killed = 0
        summary = ""
        try:
            status, turns_used, killed, summary = self._execute_action(job_copy, cancel_ev)
        except Exception as exc:
            status = "error"
            summary = f"Cron error: {str(exc)[:180]}"
        finally:
            timer.cancel()
            # Always hard-revoke the per-run cron_job token the instant the run ends
            self._guard.revoke_cron_token(f"cron_run_end:{run_id}")
            with self._lock:
                procs = list(self._active_procs)
                self._active_procs.clear()
                self._active_run_id = ""
                self._active_job_id = ""
                self._active_run_cancel = None
            killed += sum(1 for p in procs if kill_process_group(p))

        ended_at = datetime.datetime.now(datetime.timezone.utc).isoformat()
        dur_ms = max(0, int((self._time_fn() - t0) * 1000))
        receipt = {
            "run_id": run_id,
            "job_id": job_id,
            "owner": job_copy["owner"],
            "action": job_copy["action"],
            "status": status,
            "started_at_utc": started_at,
            "ended_at_utc": ended_at,
            "duration_ms": dur_ms,
            "turns_used": turns_used,
            "max_turns": job_copy["max_turns"],
            "timeout_sec": timeout_sec,
            "killed_process_groups": killed,
            "emergency_override": bool(job_copy["emergency"] and quiet_active),
            "quiet_hours_active": quiet_active,
            "summary": str(summary)[:240],
        }
        with self._lock:
            self._jobs[job_id]["last_run_utc"] = ended_at
            self._jobs[job_id]["last_status"] = status
        self._guard.record_audit("cron_run", SCOPE_CRON, f"job={job_id} status={status} turns={turns_used}/{job_copy['max_turns']}")
        self._append_audit_receipt(receipt)
        return receipt, None

    def tick_schedule(self):
        if self.check_grant_expiry():
            return
        local_dt = self._clock_fn()
        now_ts = self._time_fn()
        due_jobs = []
        with self._lock:
            if not self.armed or self._active_run_id:
                return
            for job_id, job in self._jobs.items():
                if not job["enabled"]:
                    continue
                kind = job["schedule_kind"]
                if kind == "daily":
                    slot = local_dt.strftime("%Y-%m-%d")
                    if local_dt.hour == job["hour"] and local_dt.minute == job["minute"] and self._last_schedule_slot.get(job_id) != slot:
                        self._last_schedule_slot[job_id] = slot
                        due_jobs.append(job_id)
                elif kind == "weekly":
                    slot = local_dt.strftime("%Y-W%W")
                    if local_dt.weekday() == job["weekday"] and local_dt.hour == job["hour"] and local_dt.minute == job["minute"] and self._last_schedule_slot.get(job_id) != slot:
                        self._last_schedule_slot[job_id] = slot
                        due_jobs.append(job_id)
                elif kind == "interval":
                    last_ts = self._last_schedule_slot.get(job_id, 0.0)
                    if now_ts - last_ts >= job["interval_sec"]:
                        self._last_schedule_slot[job_id] = now_ts
                        due_jobs.append(job_id)
        for job_id in due_jobs:
            self.run_job(job_id, trigger="scheduled")

    def status_snapshot(self):
        self.check_grant_expiry()
        now = self._time_fn()
        with self._lock:
            rem = max(0, int(self.grant_expires_at - now)) if self.armed else 0
            return {
                "ok": True,
                "armed": self.armed,
                "grant_ttl_remaining_sec": rem,
                "grant_ttl_total_sec": self.grant_ttl_sec if self.armed else 0,
                "quiet_hours": {
                    "start_hour": self.quiet_start_hour,
                    "end_hour": self.quiet_end_hour,
                    "active_now": self._is_quiet_now(),
                },
                "active_run_id": self._active_run_id,
                "active_job_id": self._active_job_id,
                "max_turns_ceiling": CRON_MAX_TURNS_CEILING,
                "max_timeout_ceiling_sec": CRON_MAX_TIMEOUT_SEC,
                "jobs": [dict(j) for j in self._jobs.values()],
                "starcity_lounge_log": str(self._lounge_log_path()),
                "mamma_shadow_log": str(self._shadow_log_path()),
            }

    def recent_logs(self, limit=20):
        lim = max(1, min(int(limit), 100))
        with self._lock:
            entries = list(self._recent_logs)[:lim]
        return {
            "ok": True,
            "entries": entries,
            "starcity_lounge_log": str(self._lounge_log_path()),
            "mamma_shadow_log": str(self._shadow_log_path()),
        }


def make_handler(guard, workspace_root, distro_name, cron_guard=None):
    default_workspace = str(workspace_root)

    class BridgeHandler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, fmt, *args):
            print(f"[GravityLink] {self.address_string()} - {fmt % args}", flush=True)

        def _send_json(self, code, payload, auth_ctx=None):
            raw = json.dumps(payload).encode("utf-8")
            self.send_response(code)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(raw)))
            if auth_ctx is not None:
                self.send_header("X-Gravity-Server-Response-Proof", guard.response_proof(auth_ctx, code))
            self.end_headers()
            self.wfile.write(raw)

        def _read_raw_body(self):
            try:
                length = int(self.headers.get("Content-Length", "0"))
            except ValueError:
                return None, (400, {"ok": False, "error": "invalid_request", "message": "Invalid Content-Length"})
            if length < 0 or length > MAX_BODY_BYTES:
                return None, (413, {"ok": False, "error": "payload_too_large", "message": "Payload exceeds 4 MiB limit"})
            return (self.rfile.read(length) if length > 0 else b""), None

        def _authenticate(self, method, body_bytes):
            auth_ctx, err = guard.verify_request(
                self.headers.get("X-Gravity-Client-Nonce", ""),
                self.headers.get("X-Gravity-Server-Nonce", ""),
                self.headers.get("X-Gravity-Client-Proof", ""),
                method,
                self.path,
                body_bytes,
            )
            if err is not None:
                err_code, err_msg = err
                self._send_json(401, {"ok": False, "error": err_code, "message": err_msg})
                return None
            return auth_ctx

        def _require_admin(self, auth_ctx, endpoint_desc):
            scope = auth_ctx[3]
            if scope != SCOPE_ADMIN:
                guard.record_audit("scope_denied", scope, f"Blocked {endpoint_desc}")
                self._send_json(
                    403,
                    {
                        "ok": False,
                        "error": "insufficient_scope",
                        "message": f"Token scope '{scope}' is strictly read/chat only and cannot access {endpoint_desc}.",
                    },
                    auth_ctx,
                )
                return False
            return True

        def _parse_json(self, body_bytes, auth_ctx):
            if not body_bytes:
                return {}
            try:
                obj = json.loads(body_bytes.decode("utf-8"))
                if not isinstance(obj, dict):
                    raise ValueError("Expected JSON object")
                return obj
            except Exception:
                self._send_json(400, {"ok": False, "error": "invalid_json", "message": "Expected JSON object"}, auth_ctx)
                return None

        def _write_ndjson(self, obj):
            line = (json.dumps(obj) + "\n").encode("utf-8")
            self.wfile.write(line)
            self.wfile.flush()

        def _stream_process(self, cmd_args, cwd, display_cmd, timeout_sec, auth_ctx):
            scope = auth_ctx[3]
            allowed, err_code, breaker_msg, incident_log = guard.check_and_record_turn(scope)
            if not allowed:
                code = 401 if err_code in ("session_revoked", "session_expired") else 429
                snap = guard.snapshot(scope)
                self._send_json(
                    code,
                    {
                        "ok": False,
                        "error": err_code,
                        "message": breaker_msg,
                        "turns_used": snap["turns_used"],
                        "max_turns": snap["max_turns"],
                        "incident_log": incident_log or snap["last_incident_log"],
                    },
                    auth_ctx,
                )
                return

            guard.record_audit("exec_start", scope, display_cmd[:180])
            start = time.time()
            self.send_response(200)
            self.send_header("Content-Type", "application/x-ndjson; charset=utf-8")
            self.send_header("Cache-Control", "no-cache")
            self.send_header("Connection", "close")
            self.send_header("X-Gravity-Server-Response-Proof", guard.response_proof(auth_ctx, 200))
            self.end_headers()
            self._write_ndjson({"type": "meta", "command": display_cmd, "cwd": cwd})

            try:
                proc = subprocess.Popen(
                    cmd_args,
                    cwd=cwd,
                    stdin=subprocess.DEVNULL,
                    stdout=subprocess.PIPE,
                    stderr=subprocess.PIPE,
                    shell=False,
                    start_new_session=True,
                    env=build_env(),
                    text=True,
                    bufsize=1,
                )
            except Exception as exc:
                guard.record_turn_outcome(127, scope=scope)
                self._write_ndjson({"type": "stderr", "data": str(exc) + "\n"})
                self._write_ndjson({"type": "done", "exit_code": 127, "duration_ms": 0, "cwd": cwd})
                return

            if not guard.register_proc(proc, scope):
                self._write_ndjson({"type": "stderr", "data": "Session revoked before start.\n"})
                self._write_ndjson({"type": "done", "exit_code": 137, "duration_ms": 0, "cwd": cwd})
                return

            timed_out = threading.Event()
            def _on_timeout():
                timed_out.set()
                kill_process_group(proc)

            timer = threading.Timer(timeout_sec, _on_timeout)
            timer.daemon = True
            timer.start()

            q = queue.Queue()
            def reader(stream, kind):
                try:
                    for line in iter(stream.readline, ""):
                        q.put((kind, line))
                finally:
                    try:
                        stream.close()
                    except Exception:
                        pass
                    q.put((kind, None))

            t1 = threading.Thread(target=reader, args=(proc.stdout, "stdout"), daemon=True)
            t2 = threading.Thread(target=reader, args=(proc.stderr, "stderr"), daemon=True)
            t1.start()
            t2.start()

            closed = 0
            cancelled = False
            try:
                while closed < 2:
                    ok_now, _, _ = guard.is_scope_active(scope)
                    if not ok_now:
                        cancelled = True
                        kill_process_group(proc)
                        return
                    try:
                        kind, data = q.get(timeout=0.25)
                    except queue.Empty:
                        continue
                    if data is None:
                        closed += 1
                    else:
                        try:
                            self._write_ndjson({"type": kind, "data": data})
                        except (BrokenPipeError, ConnectionResetError, OSError):
                            cancelled = True
                            kill_process_group(proc)
                            return
                exit_code = proc.wait()
                dur_ms = int((time.time() - start) * 1000)
                if timed_out.is_set():
                    self._write_ndjson({"type": "stderr", "data": f"Command timed out after {timeout_sec}s.\n"})
                    exit_code = 124
                guard.record_turn_outcome(exit_code, scope=scope, cancelled=cancelled or guard.session_revoked)
                try:
                    self._write_ndjson({
                        "type": "done",
                        "exit_code": exit_code,
                        "duration_ms": dur_ms,
                        "cwd": cwd,
                    })
                except (BrokenPipeError, ConnectionResetError, OSError):
                    pass
            finally:
                timer.cancel()
                guard.unregister_proc(proc)
                if proc.poll() is None:
                    kill_process_group(proc)

        def do_GET(self):
            auth_ctx = self._authenticate("GET", b"")
            if auth_ctx is None:
                return
            scope = auth_ctx[3]
            parsed = urlparse(self.path)
            qs = parse_qs(parsed.query)

            if parsed.path == "/health":
                ok_agy, agy_ver, agy_path = detect_agy("agy")
                payload = {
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
                }
                payload.update(guard.snapshot(scope))
                self._send_json(200, payload, auth_ctx)
                return

            if parsed.path == "/files":
                req_path = qs.get("path", [default_workspace])[0] or default_workspace
                target = resolve_jailed(req_path, workspace_root)
                if target is None:
                    self._send_json(403, {"ok": False, "error": "forbidden", "message": "Path outside workspace jail"}, auth_ctx)
                    return
                if not target.exists():
                    target.mkdir(parents=True, exist_ok=True)
                if not target.is_dir():
                    self._send_json(400, {"ok": False, "message": f"Not a directory: {target}"}, auth_ctx)
                    return
                entries = []
                try:
                    for item in sorted(target.iterdir(), key=lambda p: (not p.is_dir(), p.name.lower())):
                        if resolve_jailed(str(item), workspace_root) is None:
                            continue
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
                    self._send_json(403, {"ok": False, "message": f"Permission denied: {target}"}, auth_ctx)
                    return
                parent = str(target.parent) if target != workspace_root else None
                self._send_json(200, {"path": str(target), "parent": parent, "entries": entries}, auth_ctx)
                return

            if parsed.path == "/tree":
                req_path = qs.get("path", [default_workspace])[0] or default_workspace
                try:
                    max_depth = min(max(int(qs.get("depth", ["2"])[0]), 1), 4)
                except ValueError:
                    max_depth = 2
                target = resolve_jailed(req_path, workspace_root)
                if target is None:
                    self._send_json(403, {"ok": False, "error": "forbidden", "message": "Path outside workspace jail"}, auth_ctx)
                    return
                if not target.exists():
                    target.mkdir(parents=True, exist_ok=True)
                if not target.is_dir():
                    self._send_json(400, {"ok": False, "message": f"Not a directory: {target}"}, auth_ctx)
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
                        if resolve_jailed(str(item), workspace_root) is None:
                            continue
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
                parent = str(target.parent) if target != workspace_root else None
                self._send_json(200, {"root": str(target), "parent": parent, "directories": directories}, auth_ctx)
                return

            if parsed.path == "/file":
                req_path = qs.get("path", [""])[0]
                target = resolve_jailed(req_path, workspace_root)
                if target is None:
                    self._send_json(403, {"ok": False, "error": "forbidden", "message": "Path outside workspace jail"}, auth_ctx)
                    return
                if not target.is_file():
                    self._send_json(404, {"ok": False, "message": f"File not found: {target}"}, auth_ctx)
                    return
                if target.stat().st_size > 2 * 1024 * 1024:
                    self._send_json(413, {"ok": False, "message": "File exceeds 2MB editor limit"}, auth_ctx)
                    return
                content = target.read_text(encoding="utf-8", errors="replace")
                self._send_json(200, {
                    "path": str(target),
                    "content": content,
                    "size": target.stat().st_size,
                    "language": detect_language(str(target)),
                }, auth_ctx)
                return

            if parsed.path == "/cron/status":
                if cron_guard is None:
                    self._send_json(503, {"ok": False, "error": "cron_unavailable", "message": "Cron guard not initialized"}, auth_ctx)
                    return
                self._send_json(200, cron_guard.status_snapshot(), auth_ctx)
                return

            if parsed.path == "/cron/logs":
                if cron_guard is None:
                    self._send_json(503, {"ok": False, "error": "cron_unavailable", "message": "Cron guard not initialized"}, auth_ctx)
                    return
                try:
                    limit = int(qs.get("limit", ["20"])[0])
                except ValueError:
                    limit = 20
                self._send_json(200, cron_guard.recent_logs(limit), auth_ctx)
                return

            self._send_json(404, {"ok": False, "message": "Unknown endpoint"}, auth_ctx)

        def do_PUT(self):
            raw_body, err = self._read_raw_body()
            if err is not None:
                self._send_json(err[0], err[1])
                return
            auth_ctx = self._authenticate("PUT", raw_body)
            if auth_ctx is None:
                return
            if not self._require_admin(auth_ctx, "PUT /file"):
                return
            parsed = urlparse(self.path)
            if parsed.path == "/file":
                body = self._parse_json(raw_body, auth_ctx)
                if body is None:
                    return
                target = resolve_jailed(body.get("path", ""), workspace_root)
                if target is None or target == workspace_root:
                    self._send_json(403, {"ok": False, "error": "forbidden", "message": "Path outside workspace jail"}, auth_ctx)
                    return
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_text(str(body.get("content", "")), encoding="utf-8")
                self._send_json(200, {"ok": True, "message": "Saved", "path": str(target)}, auth_ctx)
                return
            self._send_json(404, {"ok": False, "message": "Unknown endpoint"}, auth_ctx)

        def do_DELETE(self):
            auth_ctx = self._authenticate("DELETE", b"")
            if auth_ctx is None:
                return
            if not self._require_admin(auth_ctx, "DELETE /file"):
                return
            parsed = urlparse(self.path)
            qs = parse_qs(parsed.query)
            if parsed.path == "/file":
                confirm = qs.get("confirm", [""])[0].lower()
                if confirm != "true":
                    self._send_json(400, {"ok": False, "error": "confirmation_required", "message": "Explicit confirm=true required to delete"}, auth_ctx)
                    return
                req_path = qs.get("path", [""])[0]
                target = resolve_jailed(req_path, workspace_root)
                if target is None:
                    self._send_json(403, {"ok": False, "error": "forbidden", "message": "Path outside workspace jail"}, auth_ctx)
                    return
                if target == workspace_root:
                    self._send_json(403, {"ok": False, "error": "forbidden", "message": "Refusing to delete workspace root"}, auth_ctx)
                    return
                if not target.exists():
                    self._send_json(404, {"ok": False, "message": "Path not found"}, auth_ctx)
                    return
                if target.is_dir() and not target.is_symlink():
                    shutil.rmtree(target)
                else:
                    target.unlink()
                self._send_json(200, {"ok": True, "message": "Deleted", "path": str(target)}, auth_ctx)
                return
            self._send_json(404, {"ok": False, "message": "Unknown endpoint"}, auth_ctx)

        def do_POST(self):
            raw_body, err = self._read_raw_body()
            if err is not None:
                self._send_json(err[0], err[1])
                return
            parsed = urlparse(self.path)

            if parsed.path == "/auth/challenge":
                try:
                    body = json.loads(raw_body.decode("utf-8")) if raw_body else {}
                except Exception:
                    self._send_json(400, {"ok": False, "error": "invalid_json", "message": "Expected JSON object"})
                    return
                challenge, ch_err = guard.issue_challenge(
                    body.get("client_nonce", ""),
                    body.get("key_id"),
                )
                if ch_err is not None:
                    err_code, err_msg = ch_err
                    code = 401 if err_code in ("session_revoked", "session_expired", "unauthorized") else 400
                    self._send_json(code, {"ok": False, "error": err_code, "message": err_msg})
                    return
                self._send_json(200, challenge)
                return

            auth_ctx = self._authenticate("POST", raw_body)
            if auth_ctx is None:
                return
            scope = auth_ctx[3]
            body = self._parse_json(raw_body, auth_ctx)
            if body is None:
                return

            if parsed.path == "/session/revoke":
                reason = str(body.get("reason", "api_revoke"))[:120]
                killed, log_path = guard.revoke(reason)
                self._send_json(
                    200,
                    {
                        "ok": True,
                        "revoked": True,
                        "killed_processes": killed,
                        "incident_log": log_path,
                        "message": f"Session revoked ({reason})",
                    },
                    auth_ctx,
                )
                return

            if parsed.path == "/session/revoke-chat":
                if not self._require_admin(auth_ctx, "POST /session/revoke-chat"):
                    return
                reason = str(body.get("reason", "operator_yanked_chat"))[:120]
                killed, log_path = guard.revoke_chat_token(reason)
                self._send_json(
                    200,
                    {
                        "ok": True,
                        "revoked": True,
                        "killed_processes": killed,
                        "incident_log": log_path,
                        "message": f"Chat token revoked ({reason})",
                    },
                    auth_ctx,
                )
                return

            if parsed.path == "/session/reset-breaker":
                if not self._require_admin(auth_ctx, "POST /session/reset-breaker"):
                    return
                if not guard.reset_breaker():
                    self._send_json(401, {"ok": False, "error": "session_revoked", "message": "Session revoked or expired."}, auth_ctx)
                    return
                payload = {"ok": True, "message": "Circuit breaker reset."}
                payload.update(guard.snapshot(scope))
                self._send_json(200, payload, auth_ctx)
                return

            if parsed.path == "/cron/arm":
                if not self._require_admin(auth_ctx, "POST /cron/arm"):
                    return
                if cron_guard is None:
                    self._send_json(503, {"ok": False, "error": "cron_unavailable", "message": "Cron guard unavailable"}, auth_ctx)
                    return
                ok, err_code, msg = cron_guard.arm(body.get("ttl_sec", CRON_DEFAULT_GRANT_TTL_SEC))
                if not ok:
                    code = 401 if err_code in ("session_expired", "session_revoked") else 400
                    self._send_json(code, {"ok": False, "error": err_code, "message": msg}, auth_ctx)
                    return
                snap = cron_guard.status_snapshot()
                snap["message"] = msg
                self._send_json(200, snap, auth_ctx)
                return

            if parsed.path == "/cron/revoke":
                if not self._require_admin(auth_ctx, "POST /cron/revoke"):
                    return
                if cron_guard is None:
                    self._send_json(503, {"ok": False, "error": "cron_unavailable", "message": "Cron guard unavailable"}, auth_ctx)
                    return
                reason = str(body.get("reason", "operator_revoked_cron"))[:120]
                disable_jobs = bool(body.get("disable_jobs", True))
                killed = cron_guard.revoke_all(reason=reason, disable_jobs=disable_jobs)
                self._send_json(
                    200,
                    {
                        "ok": True,
                        "revoked": True,
                        "killed_processes": killed,
                        "message": f"Cron revoked ({reason}); killed {killed} process group(s).",
                    },
                    auth_ctx,
                )
                return

            if parsed.path == "/cron/job":
                if not self._require_admin(auth_ctx, "POST /cron/job"):
                    return
                if cron_guard is None:
                    self._send_json(503, {"ok": False, "error": "cron_unavailable", "message": "Cron guard unavailable"}, auth_ctx)
                    return
                job_id = str(body.get("job_id", "")).strip()
                updated, j_err = cron_guard.update_job(
                    job_id=job_id,
                    enabled=body.get("enabled") if "enabled" in body else None,
                    emergency=body.get("emergency") if "emergency" in body else None,
                    max_turns=body.get("max_turns") if "max_turns" in body else None,
                    timeout_sec=body.get("timeout_sec") if "timeout_sec" in body else None,
                )
                if j_err is not None:
                    err_code, err_msg = j_err
                    code = 404 if err_code == "unknown_job" else 400
                    self._send_json(code, {"ok": False, "error": err_code, "message": err_msg}, auth_ctx)
                    return
                snap = cron_guard.status_snapshot()
                snap["job"] = updated
                snap["message"] = f"Updated cron job '{job_id}'."
                self._send_json(200, snap, auth_ctx)
                return

            if parsed.path == "/cron/quiet-hours":
                if not self._require_admin(auth_ctx, "POST /cron/quiet-hours"):
                    return
                if cron_guard is None:
                    self._send_json(503, {"ok": False, "error": "cron_unavailable", "message": "Cron guard unavailable"}, auth_ctx)
                    return
                ok, err_code, msg = cron_guard.update_quiet_hours(
                    body.get("start_hour", 23),
                    body.get("end_hour", 7),
                )
                if not ok:
                    self._send_json(400, {"ok": False, "error": err_code, "message": msg}, auth_ctx)
                    return
                snap = cron_guard.status_snapshot()
                snap["message"] = msg
                self._send_json(200, snap, auth_ctx)
                return

            if parsed.path == "/cron/run":
                if not self._require_admin(auth_ctx, "POST /cron/run"):
                    return
                if cron_guard is None:
                    self._send_json(503, {"ok": False, "error": "cron_unavailable", "message": "Cron guard unavailable"}, auth_ctx)
                    return
                job_id = str(body.get("job_id", "")).strip()
                receipt, r_err = cron_guard.run_job(job_id, trigger="manual")
                if r_err is not None:
                    code, err_code, err_msg = r_err
                    self._send_json(
                        code,
                        {"ok": False, "error": err_code, "message": err_msg, "receipt": receipt},
                        auth_ctx,
                    )
                    return
                self._send_json(200, {"ok": True, "receipt": receipt, "message": receipt["summary"]}, auth_ctx)
                return

            if parsed.path == "/exec/cancel":
                killed = guard.kill_all_procs()
                self._send_json(200, {"ok": True, "killed_processes": killed, "message": f"Stopped {killed} active process group(s)."}, auth_ctx)
                return

            if parsed.path == "/file/create":
                if not self._require_admin(auth_ctx, "POST /file/create"):
                    return
                target = resolve_jailed(body.get("path", ""), workspace_root)
                if target is None or target == workspace_root:
                    self._send_json(403, {"ok": False, "error": "forbidden", "message": "Path outside workspace jail"}, auth_ctx)
                    return
                if body.get("is_dir", False):
                    target.mkdir(parents=True, exist_ok=True)
                else:
                    target.parent.mkdir(parents=True, exist_ok=True)
                    target.touch(exist_ok=True)
                self._send_json(200, {"ok": True, "message": "Created", "path": str(target)}, auth_ctx)
                return

            if parsed.path == "/exec/stream":
                if not self._require_admin(auth_ctx, "POST /exec/stream (shell)"):
                    return
                command = str(body.get("command", "")).strip()
                if not command:
                    self._send_json(400, {"ok": False, "message": "Command is required"}, auth_ctx)
                    return
                req_cwd = str(body.get("cwd", default_workspace) or default_workspace)
                cwd_path = resolve_jailed(req_cwd, workspace_root)
                if cwd_path is None:
                    self._send_json(403, {"ok": False, "error": "forbidden", "message": "Working directory outside workspace jail"}, auth_ctx)
                    return
                cwd_path.mkdir(parents=True, exist_ok=True)
                cwd = str(cwd_path)
                try:
                    timeout_sec = max(1, min(int(body.get("timeout_sec", 120)), 300))
                except (TypeError, ValueError):
                    timeout_sec = 120

                if command == "cd" or command.startswith("cd "):
                    dest = command[2:].strip() or default_workspace
                    candidate = os.path.join(cwd, os.path.expanduser(dest)) if not os.path.isabs(os.path.expanduser(dest)) else os.path.expanduser(dest)
                    jailed_dest = resolve_jailed(candidate, workspace_root)
                    self.send_response(200)
                    self.send_header("Content-Type", "application/x-ndjson; charset=utf-8")
                    self.send_header("Connection", "close")
                    self.send_header("X-Gravity-Server-Response-Proof", guard.response_proof(auth_ctx, 200))
                    self.end_headers()
                    if jailed_dest is None:
                        self._write_ndjson({"type": "stderr", "data": "cd: path outside workspace jail\n"})
                        self._write_ndjson({"type": "done", "exit_code": 1, "duration_ms": 1, "cwd": cwd})
                    elif jailed_dest.is_dir():
                        self._write_ndjson({"type": "done", "exit_code": 0, "duration_ms": 1, "cwd": str(jailed_dest)})
                    else:
                        self._write_ndjson({"type": "stderr", "data": f"cd: no such directory: {jailed_dest}\n"})
                        self._write_ndjson({"type": "done", "exit_code": 1, "duration_ms": 1, "cwd": cwd})
                    return

                self._stream_process(["bash", "-lc", command], cwd, command, timeout_sec, auth_ctx)
                return

            if parsed.path == "/agy/stream":
                prompt = str(body.get("prompt", "")).strip()
                if not prompt:
                    self._send_json(400, {"ok": False, "message": "Prompt is required"}, auth_ctx)
                    return
                req_cwd = str(body.get("cwd", default_workspace) or default_workspace)
                cwd_path = resolve_jailed(req_cwd, workspace_root)
                if cwd_path is None:
                    self._send_json(403, {"ok": False, "error": "forbidden", "message": "Working directory outside workspace jail"}, auth_ctx)
                    return
                cwd_path.mkdir(parents=True, exist_ok=True)
                cwd = str(cwd_path)

                agy_bin = str(body.get("agy_bin", "agy")).strip() or "agy"
                if not validate_binary_name(agy_bin):
                    self._send_json(400, {"ok": False, "error": "invalid_binary", "message": "Invalid agy_bin executable name"}, auth_ctx)
                    return
                if scope != SCOPE_ADMIN and agy_bin != "agy":
                    self._send_json(
                        403,
                        {"ok": False, "error": "insufficient_scope", "message": "chat_read token can only invoke 'agy'."},
                        auth_ctx,
                    )
                    return

                mode = str(body.get("mode", "chat")).strip() or "chat"
                if mode not in ("chat", "code", "plan", "explain", "review", "raw"):
                    self._send_json(400, {"ok": False, "error": "invalid_mode", "message": "Unsupported agent mode"}, auth_ctx)
                    return
                if mode == "raw" and not self._require_admin(auth_ctx, "POST /agy/stream (mode=raw)"):
                    return

                extra_args = str(body.get("extra_args", "")).strip()
                if extra_args and scope != SCOPE_ADMIN:
                    self._send_json(
                        403,
                        {"ok": False, "error": "insufficient_scope", "message": "chat_read token cannot supply extra CLI flags."},
                        auth_ctx,
                    )
                    return
                continue_thread = bool(body.get("continue_thread", False))
                conversation_id = str(body.get("conversation_id", "")).strip()
                if conversation_id:
                    if scope != SCOPE_ADMIN:
                        self._send_json(
                            403,
                            {"ok": False, "error": "insufficient_scope", "message": "chat_read token cannot target arbitrary conversation IDs."},
                            auth_ctx,
                        )
                        return
                    if not SAFE_CONV_ID_RE.match(conversation_id):
                        self._send_json(
                            400,
                            {"ok": False, "error": "invalid_conversation_id", "message": "Invalid conversation_id format."},
                            auth_ctx,
                        )
                        return
                try:
                    timeout_sec = max(1, min(int(body.get("timeout_sec", 180)), 300))
                except (TypeError, ValueError):
                    timeout_sec = 180

                prefix_map = {
                    "plan": "Create a concise implementation plan before editing files: ",
                    "explain": "Explain the architecture and code relevant to: ",
                    "review": "Review recent code and git diff for bugs or improvements: ",
                }
                cmd = [agy_bin]
                try:
                    if scope == SCOPE_CHAT:
                        cmd.extend(["--sandbox", "--mode", "plan", f"--print-timeout={timeout_sec}s"])
                    else:
                        if conversation_id:
                            cmd.extend(["--conversation", conversation_id])
                        elif continue_thread and mode != "raw":
                            cmd.append("--continue")
                        if mode != "raw" and Path(agy_bin).name == "agy":
                            cmd.append(f"--print-timeout={timeout_sec}s")
                        if extra_args:
                            cmd.extend(shlex.split(extra_args))
                    if mode == "raw":
                        cmd.extend(shlex.split(prompt))
                    else:
                        cmd.append(f"-p={prefix_map.get(mode, '') + prompt}")
                except ValueError as exc:
                    self._send_json(400, {"ok": False, "error": "invalid_arguments", "message": f"Invalid argument syntax: {exc}"}, auth_ctx)
                    return

                display = " ".join(shlex.quote(c) for c in cmd)
                self._stream_process(cmd, cwd, display, timeout_sec, auth_ctx)
                return

            self._send_json(404, {"ok": False, "message": "Unknown endpoint"}, auth_ctx)

    return BridgeHandler


def _load_hex_key(env_name):
    env_token = os.environ.get(env_name, "").strip()
    if not env_token:
        return secrets.token_bytes(32), False
    try:
        key = bytes.fromhex(env_token)
    except ValueError:
        print(f"ERROR: {env_name} must be 64 hexadecimal characters (32 bytes).", file=sys.stderr, flush=True)
        sys.exit(2)
    if len(key) != 32:
        print(f"ERROR: {env_name} must be 64 hexadecimal characters (32 bytes).", file=sys.stderr, flush=True)
        sys.exit(2)
    return key, True


def main():
    parser = argparse.ArgumentParser(description="GravityLink Hardened PRoot Ubuntu Bridge")
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=8787)
    parser.add_argument("--workspace", default="/root/workspace")
    parser.add_argument("--distro", default="ubuntu")
    parser.add_argument("--ttl-sec", type=int, default=0, help="Optional session TTL in seconds (0 = manual kill switch only)")
    parser.add_argument("--max-turns", type=int, default=20)
    parser.add_argument("--burst-limit", type=int, default=5)
    parser.add_argument("--burst-window", type=int, default=15)
    parser.add_argument("--failure-limit", type=int, default=3)
    parser.add_argument("--incident-dir", default="")
    parser.add_argument("--cron-log-dir", default="")
    parser.add_argument("--keep-alive-on-trip", action="store_true", help="Keep server alive after frequency-spike tripwire instead of auto-closing")
    parser.add_argument("--no-exit-on-expiry", action="store_true", help="Keep server alive returning 401 after TTL expiry")
    parser.add_argument("--unsafe-allow-lan", action="store_true", help="Explicitly allow non-loopback bind host")
    args = parser.parse_args()

    if args.host not in ("127.0.0.1", "localhost", "::1") and not args.unsafe_allow_lan:
        print(
            f"ERROR: Refusing to bind non-loopback host '{args.host}' without --unsafe-allow-lan.",
            file=sys.stderr,
            flush=True,
        )
        sys.exit(2)

    admin_key, admin_from_env = _load_hex_key("GRAVITY_BRIDGE_TOKEN")
    chat_key, chat_from_env = _load_hex_key("GRAVITY_BRIDGE_CHAT_TOKEN")
    if hmac.compare_digest(admin_key, chat_key):
        print("ERROR: GRAVITY_BRIDGE_TOKEN and GRAVITY_BRIDGE_CHAT_TOKEN must be distinct keys.", file=sys.stderr, flush=True)
        sys.exit(2)

    workspace_root = Path(os.path.expanduser(args.workspace)).resolve()
    workspace_root.mkdir(parents=True, exist_ok=True)

    guard = SessionGuard(
        admin_key_bytes=admin_key,
        chat_key_bytes=chat_key,
        ttl_sec=args.ttl_sec,
        max_turns=args.max_turns,
        burst_limit=args.burst_limit,
        burst_window_sec=args.burst_window,
        failure_limit=args.failure_limit,
        incident_dir=args.incident_dir or None,
        auto_close_on_trip=not args.keep_alive_on_trip,
        exit_on_expiry=not args.no_exit_on_expiry,
    )

    cron_guard = CronGuard(
        session_guard=guard,
        workspace_root=workspace_root,
        cron_log_dir=args.cron_log_dir or None,
    )

    server = ThreadingHTTPServer((args.host, args.port), make_handler(guard, workspace_root, args.distro, cron_guard=cron_guard))
    guard.set_shutdown_callback(server.shutdown)

    stop_watchdog = threading.Event()
    def _ttl_watchdog():
        while not stop_watchdog.wait(0.25):
            if guard.check_ttl_expiry():
                break
            cron_guard.tick_schedule()

    threading.Thread(target=_ttl_watchdog, daemon=True).start()

    if hasattr(signal, "SIGUSR1"):
        def _on_revoke_signal(_signum, _frame):
            guard.revoke("sigusr1_yank")
        signal.signal(signal.SIGUSR1, _on_revoke_signal)

    actual_port = server.server_address[1]
    print(
        f"GravityLink Hardened Bridge listening on http://{args.host}:{actual_port} "
        f"(workspace={workspace_root}, pid={os.getpid()}, ttl={guard.ttl_sec}s)",
        flush=True,
    )
    if admin_from_env:
        print("Admin key (admin_cli): loaded from GRAVITY_BRIDGE_TOKEN env var.", flush=True)
    else:
        print(f"Operator admin_cli key (hold privately; never saved to disk):\n{admin_key.hex()}", flush=True)
    if chat_from_env:
        print("Bridged chat key (chat_read): loaded from GRAVITY_BRIDGE_CHAT_TOKEN env var.", flush=True)
    else:
        print(f"Bridged chat_read key (read/chat ONLY — no shell or file writes):\n{chat_key.hex()}", flush=True)
    print(
        f"Dead-man switch: ttl={guard.ttl_sec}s, burst={guard.burst_limit}/{guard.burst_window_sec}s, "
        f"max_turns={guard.max_turns}, failure_limit={guard.failure_limit}",
        flush=True,
    )
    print(f"Emergency revoke: kill -USR1 {os.getpid()}  (or POST /session/revoke)", flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        guard.revoke("keyboard_interrupt")
        print("\nBridge stopped.", flush=True)
    finally:
        stop_watchdog.set()
        server.server_close()


if __name__ == "__main__":
    main()
"""
}
