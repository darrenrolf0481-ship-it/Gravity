"""End-to-end adversarial security & functional test suite for GravityLink's agy_bridge.py.

Verifies:
1. Startup hardening (weak tokens, 0.0.0.0 bind, identical admin/chat tokens rejected).
2. Mutual HMAC-SHA256, legacy Bearer rejection, single-use nonce replay rejection.
3. Privilege-separated tokens (chat_read physically blocked with 403 on shell & mutations).
4. Workspace root jail (outside path, .. traversal, symlink escape -> 403).
5. Destructive delete confirm=true enforcement and workspace root protection.
6. Safe /agy/stream invocation (no bash -lc shell injection).
7. Hard middleware 401 revocation of chat_read via /session/revoke-chat + sanitized incident log.
8. Failure-streak circuit breaker + reset (when --keep-alive-on-trip).
9. Frequency-spike tripwire: auto-revokes chat_read, dumps mode-0600 incident log, and closes bridge!
10. Instant /session/revoke + SIGUSR1: kills active child process group (SIGKILL) + instant 401.
11. Dead-man's switch TTL auto-expiry: kills active child process group, dumps review log, exits cleanly!
"""
import hashlib
import hmac
import http.client
import json
import os
import secrets
import signal
import socket
import stat
import subprocess
import sys
import tempfile
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from gravity import bridge_request


def free_port():
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


def wait_port(port, timeout=5.0):
    deadline = time.time() + timeout
    while time.time() < deadline:
        try:
            with socket.create_connection(("127.0.0.1", port), timeout=0.2):
                return True
        except OSError:
            time.sleep(0.05)
    return False


def start_bridge(script_path, workspace, admin_token, chat_token, incident_dir, extra_args=None):
    port = free_port()
    cmd = [
        sys.executable,
        str(script_path),
        "--host",
        "127.0.0.1",
        "--port",
        str(port),
        "--workspace",
        str(workspace),
        "--distro",
        "ubuntu",
        "--incident-dir",
        str(incident_dir),
    ]
    if extra_args:
        cmd.extend(extra_args)
    env = {
        **os.environ,
        "GRAVITY_BRIDGE_TOKEN": admin_token,
        "GRAVITY_BRIDGE_CHAT_TOKEN": chat_token,
    }
    proc = subprocess.Popen(
        cmd,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
        env=env,
    )
    assert wait_port(port), f"Bridge failed to listen on {port}: {proc.stderr.read()}"
    return proc, port


def signed_stream(port, token, path, payload):
    key = bytes.fromhex(token)
    key_id = hashlib.sha256(b"gravity-key-id:" + key).hexdigest()[:16]
    body_bytes = json.dumps(payload).encode("utf-8")
    body_sha = hashlib.sha256(body_bytes).hexdigest()
    client_nonce = secrets.token_bytes(32)
    conn = http.client.HTTPConnection("127.0.0.1", port, timeout=15)
    conn.request(
        "POST",
        "/auth/challenge",
        body=json.dumps({"client_nonce": client_nonce.hex(), "key_id": key_id}).encode("utf-8"),
        headers={"Content-Type": "application/json"},
    )
    ch_resp = conn.getresponse()
    ch_raw = ch_resp.read().decode("utf-8")
    if ch_resp.status != 200:
        conn.close()
        return None, (ch_resp.status, json.loads(ch_raw))
    ch_data = json.loads(ch_raw)
    server_nonce_hex = ch_data["server_nonce"]
    server_nonce = bytes.fromhex(server_nonce_hex)
    expected_server = hmac.digest(key, b"server" + client_nonce + server_nonce, "sha256")
    assert hmac.compare_digest(bytes.fromhex(ch_data["server_proof"]), expected_server)

    proof_msg = (
        b"client"
        + client_nonce
        + server_nonce
        + f"POST\n{path}\n{body_sha}".encode("utf-8")
    )
    client_proof = hmac.digest(key, proof_msg, "sha256").hex()
    conn.request(
        "POST",
        path,
        body=body_bytes,
        headers={
            "Content-Type": "application/json",
            "X-Gravity-Client-Nonce": client_nonce.hex(),
            "X-Gravity-Server-Nonce": server_nonce_hex,
            "X-Gravity-Client-Proof": client_proof,
        },
    )
    resp = conn.getresponse()
    return conn, resp


def assert_incident_log_clean(log_path_str, forbidden_secrets):
    p = Path(log_path_str)
    assert p.is_file(), f"Incident log missing: {log_path_str}"
    mode = stat.S_IMODE(p.stat().st_mode)
    assert mode == 0o600, f"Incident log must be 0600, got {oct(mode)}"
    content = p.read_text(encoding="utf-8")
    parsed = json.loads(content)
    assert "trigger" in parsed and "recent_events" in parsed
    for secret in forbidden_secrets:
        assert secret not in content, "Secret leaked into incident log!"


def run_suite(script_path: Path):
    with tempfile.TemporaryDirectory(prefix="gravity_bridge_test_") as tmp:
        workspace = Path(tmp) / "workspace"
        workspace.mkdir()
        incidents = Path(tmp) / "incidents"
        outside_file = Path(tmp) / "outside_secret.txt"
        outside_file.write_text("TOP_SECRET_OUTSIDE")

        # 1. Startup hardening
        weak = subprocess.run(
            [sys.executable, str(script_path), "--port", str(free_port()), "--workspace", str(workspace)],
            env={**os.environ, "GRAVITY_BRIDGE_TOKEN": "short"},
            capture_output=True,
            text=True,
            timeout=10,
        )
        assert weak.returncode != 0, "Must reject short token"

        same_tok = secrets.token_hex(32)
        dup = subprocess.run(
            [sys.executable, str(script_path), "--port", str(free_port()), "--workspace", str(workspace)],
            env={**os.environ, "GRAVITY_BRIDGE_TOKEN": same_tok, "GRAVITY_BRIDGE_CHAT_TOKEN": same_tok},
            capture_output=True,
            text=True,
            timeout=10,
        )
        assert dup.returncode != 0, "Must reject identical admin and chat tokens"

        lan = subprocess.run(
            [sys.executable, str(script_path), "--host", "0.0.0.0", "--port", str(free_port()), "--workspace", str(workspace)],
            env={**os.environ, "GRAVITY_BRIDGE_TOKEN": secrets.token_hex(32)},
            capture_output=True,
            text=True,
            timeout=10,
        )
        assert lan.returncode != 0, "Must refuse 0.0.0.0 without --unsafe-allow-lan"

        # 2. Main bridge instance (keep-alive-on-trip for interactive testing)
        admin_token = secrets.token_hex(32)
        chat_token = secrets.token_hex(32)
        proc, port = start_bridge(
            script_path,
            workspace,
            admin_token,
            chat_token,
            incidents,
            extra_args=["--max-turns", "10", "--burst-limit", "3", "--burst-window", "30", "--failure-limit", "2", "--keep-alive-on-trip"],
        )
        try:
            # 2a. Unauthenticated & legacy Bearer rejected with 401
            conn = http.client.HTTPConnection("127.0.0.1", port, timeout=5)
            conn.request("GET", "/health")
            r = conn.getresponse()
            r.read()
            assert r.status == 401
            conn.request("GET", "/health", headers={"Authorization": f"Bearer {admin_token}"})
            r = conn.getresponse()
            r.read()
            assert r.status == 401
            conn.close()

            # 2b. Valid admin_cli & chat_read health probes report accurate scopes & TTL
            st, h_admin = bridge_request("GET", "/health", port=port, token=admin_token)
            assert st == 200 and h_admin["token_scope"] == "admin_cli" and h_admin["ttl_total_sec"] == 0 and h_admin["ttl_remaining_sec"] == -1, (st, h_admin)

            st, h_chat = bridge_request("GET", "/health", port=port, token=chat_token)
            assert st == 200 and h_chat["token_scope"] == "chat_read", (st, h_chat)

            # 2c. Replay protection: reusing server_nonce fails with 401
            key = bytes.fromhex(admin_token)
            kid = hashlib.sha256(b"gravity-key-id:" + key).hexdigest()[:16]
            cn = secrets.token_bytes(32)
            c2 = http.client.HTTPConnection("127.0.0.1", port, timeout=5)
            c2.request(
                "POST",
                "/auth/challenge",
                body=json.dumps({"client_nonce": cn.hex(), "key_id": kid}).encode(),
                headers={"Content-Type": "application/json"},
            )
            ch = json.loads(c2.getresponse().read().decode())
            sn = bytes.fromhex(ch["server_nonce"])
            body_sha = hashlib.sha256(b"").hexdigest()
            proof = hmac.digest(key, b"client" + cn + sn + f"GET\n/health\n{body_sha}".encode(), "sha256").hex()
            hdrs = {
                "X-Gravity-Client-Nonce": cn.hex(),
                "X-Gravity-Server-Nonce": ch["server_nonce"],
                "X-Gravity-Client-Proof": proof,
            }
            c2.request("GET", "/health", headers=hdrs)
            first_resp = c2.getresponse()
            first_resp.read()
            assert first_resp.status == 200
            c2.request("GET", "/health", headers=hdrs)
            replay = c2.getresponse()
            replay.read()
            assert replay.status == 401
            c2.close()

            # 3. Privilege separation: chat_read CANNOT touch shell, writes, deletes, raw mode, or breaker reset
            inside_file = workspace / "hello.txt"
            st, body = bridge_request("PUT", "/file", payload={"path": str(inside_file), "content": "nope"}, port=port, token=chat_token)
            assert st == 403 and body["error"] == "insufficient_scope", (st, body)
            assert not inside_file.exists()

            st, body = bridge_request("POST", "/file/create", payload={"path": str(inside_file), "is_dir": False}, port=port, token=chat_token)
            assert st == 403 and body["error"] == "insufficient_scope", (st, body)

            sc, sr = signed_stream(port, chat_token, "/exec/stream", {"command": "id", "cwd": str(workspace)})
            shell_body = json.loads(sr.read().decode("utf-8"))
            sc.close()
            assert sr.status == 403 and shell_body["error"] == "insufficient_scope", (sr.status, shell_body)

            sc, sr = signed_stream(port, chat_token, "/agy/stream", {"prompt": "--version", "cwd": str(workspace), "agy_bin": "echo", "mode": "raw"})
            raw_body = json.loads(sr.read().decode("utf-8"))
            sc.close()
            assert sr.status == 403 and raw_body["error"] == "insufficient_scope", (sr.status, raw_body)

            st, body = bridge_request("POST", "/session/reset-breaker", payload={}, port=port, token=chat_token)
            assert st == 403 and body["error"] == "insufficient_scope", (st, body)

            # Admin writes file; chat_read CAN read it, CANNOT delete it
            st, _ = bridge_request("PUT", "/file", payload={"path": str(inside_file), "content": "safe content"}, port=port, token=admin_token)
            assert st == 200
            st, body = bridge_request("GET", "/file", query={"path": str(inside_file)}, port=port, token=chat_token)
            assert st == 200 and body["content"] == "safe content", (st, body)
            st, body = bridge_request("DELETE", "/file", query={"path": str(inside_file), "confirm": "true"}, port=port, token=chat_token)
            assert st == 403 and body["error"] == "insufficient_scope" and inside_file.exists(), (st, body)

            # 4. Workspace jail blocks outside, .., and symlinks even for admin_cli
            for bad_path in [str(outside_file), str(workspace / ".." / "outside_secret.txt")]:
                st, _ = bridge_request("GET", "/file", query={"path": bad_path}, port=port, token=admin_token)
                assert st == 403, bad_path
            escape_link = workspace / "evil_link.txt"
            escape_link.symlink_to(outside_file)
            st, _ = bridge_request("GET", "/file", query={"path": str(escape_link)}, port=port, token=admin_token)
            assert st == 403
            escape_link.unlink()

            # 5. Destructive delete confirm=true + workspace root protection
            st, _ = bridge_request("DELETE", "/file", query={"path": str(inside_file)}, port=port, token=admin_token)
            assert st == 400 and inside_file.exists()
            st, _ = bridge_request("DELETE", "/file", query={"path": str(workspace), "confirm": "true"}, port=port, token=admin_token)
            assert st == 403 and workspace.exists()
            st, _ = bridge_request("DELETE", "/file", query={"path": str(inside_file), "confirm": "true"}, port=port, token=admin_token)
            assert st == 200 and not inside_file.exists()

            # 6. Safe /agy/stream (no bash -lc injection)
            pwn_marker = workspace / "pwned_marker"
            sc, sr = signed_stream(port, admin_token, "/agy/stream", {"prompt": "hi", "cwd": str(workspace), "agy_bin": "agy; id", "mode": "code"})
            assert sr.status == 400
            sr.read()
            sc.close()
            sc, sr = signed_stream(port, admin_token, "/agy/stream", {"prompt": f"--version; touch {pwn_marker}", "cwd": str(workspace), "agy_bin": "echo", "mode": "raw"})
            assert sr.status == 200
            sr.read()
            sc.close()
            assert not pwn_marker.exists()

            # 7. Hard middleware 401 revocation of chat_read via /session/revoke-chat
            st, rev_chat = bridge_request("POST", "/session/revoke-chat", payload={"reason": "smelled_off"}, port=port, token=admin_token)
            assert st == 200 and rev_chat["revoked"], (st, rev_chat)
            assert_incident_log_clean(rev_chat["incident_log"], [admin_token, chat_token])
            st, chat_after = bridge_request("GET", "/health", port=port, token=chat_token)
            assert st == 401 and chat_after["error"] == "session_revoked", (st, chat_after)
            # Admin still active!
            st, admin_after = bridge_request("GET", "/health", port=port, token=admin_token)
            assert st == 200 and admin_after["chat_token_revoked"] is True, (st, admin_after)

            # 8. Consecutive failure breaker trips (failure-limit=2) and resets
            st, _ = bridge_request("POST", "/session/reset-breaker", payload={}, port=port, token=admin_token)
            assert st == 200
            for _ in range(2):
                sc, sr = signed_stream(port, admin_token, "/exec/stream", {"command": "exit 1", "cwd": str(workspace)})
                assert sr.status == 200
                sr.read()
                sc.close()
            sc, sr = signed_stream(port, admin_token, "/exec/stream", {"command": "echo blocked", "cwd": str(workspace)})
            body = json.loads(sr.read().decode("utf-8"))
            sc.close()
            assert sr.status == 429 and body["error"] == "circuit_breaker_tripped", (sr.status, body)

            # 10a. Instant /session/revoke kills active child process group (SIGKILL) + instant 401
            st, _ = bridge_request("POST", "/session/reset-breaker", payload={}, port=port, token=admin_token)
            assert st == 200
            spawn_cmd = (
                "python3 -c \"import subprocess, time; "
                "p = subprocess.Popen(['sleep', '60']); "
                "print(f'CHILD_PID={p.pid}', flush=True); "
                "time.sleep(60)\""
            )
            sc, sr = signed_stream(port, admin_token, "/exec/stream", {"command": spawn_cmd, "cwd": str(workspace)})
            assert sr.status == 200
            child_pid = None
            for _ in range(20):
                line = sr.readline().decode("utf-8")
                if not line:
                    break
                ev = json.loads(line)
                if ev.get("type") == "stdout" and "CHILD_PID=" in ev.get("data", ""):
                    child_pid = int(ev["data"].strip().split("=", 1)[1])
                    break
            assert child_pid is not None
            os.kill(child_pid, 0)

            st, rev = bridge_request("POST", "/session/revoke", payload={"reason": "test_yank"}, port=port, token=admin_token)
            assert st == 200 and rev["revoked"], (st, rev)
            assert_incident_log_clean(rev["incident_log"], [admin_token, chat_token])
            sc.close()

            dead = False
            for _ in range(30):
                try:
                    os.kill(child_pid, 0)
                    time.sleep(0.1)
                except ProcessLookupError:
                    dead = True
                    break
            assert dead, f"Child process {child_pid} survived revocation!"

            st, after = bridge_request("GET", "/health", port=port, token=admin_token)
            assert st == 401 and after["error"] == "session_revoked", (st, after)
        finally:
            proc.terminate()
            proc.wait(timeout=5)

        # 9. Default frequency-spike tripwire: revokes chat, dumps mode-0600 log, AND auto-closes bridge!
        a2, c2_tok = secrets.token_hex(32), secrets.token_hex(32)
        proc_spike, port_spike = start_bridge(
            script_path,
            workspace,
            a2,
            c2_tok,
            incidents,
            extra_args=["--burst-limit", "2", "--burst-window", "30"],
        )
        try:
            for i in range(2):
                sc, sr = signed_stream(port_spike, a2, "/exec/stream", {"command": f"echo s{i}", "cwd": str(workspace)})
                assert sr.status == 200
                sr.read()
                sc.close()
            sc, sr = signed_stream(port_spike, a2, "/exec/stream", {"command": "echo spike", "cwd": str(workspace)})
            body = json.loads(sr.read().decode("utf-8"))
            sc.close()
            assert sr.status == 429 and body["error"] == "circuit_breaker_tripped", (sr.status, body)
            assert_incident_log_clean(body["incident_log"], [a2, c2_tok])
            # Bridge MUST auto-close itself after frequency spike!
            rc = proc_spike.wait(timeout=5)
            assert rc == 0, f"Expected clean auto-close exit 0 on frequency spike, got {rc}"
        finally:
            if proc_spike.poll() is None:
                proc_spike.terminate()
                proc_spike.wait(timeout=5)

        # 10b. Out-of-band SIGUSR1 revocation
        a3, c3 = secrets.token_hex(32), secrets.token_hex(32)
        proc_sig, port_sig = start_bridge(script_path, workspace, a3, c3, incidents)
        try:
            st, _ = bridge_request("GET", "/health", port=port_sig, token=a3)
            assert st == 200
            os.kill(proc_sig.pid, signal.SIGUSR1)
            time.sleep(0.2)
            st, err = bridge_request("GET", "/health", port=port_sig, token=a3)
            assert st == 401 and err["error"] == "session_revoked", (st, err)
        finally:
            proc_sig.terminate()
            proc_sig.wait(timeout=5)

        # 11. Dead-man's switch TTL auto-expiry (--ttl-sec 2): kills active child, dumps log, auto-exits!
        a4, c4 = secrets.token_hex(32), secrets.token_hex(32)
        ttl_incidents = Path(tmp) / "ttl_incidents"
        proc_ttl, port_ttl = start_bridge(
            script_path,
            workspace,
            a4,
            c4,
            ttl_incidents,
            extra_args=["--ttl-sec", "2"],
        )
        try:
            spawn_cmd = (
                "python3 -c \"import subprocess, time; "
                "p = subprocess.Popen(['sleep', '60']); "
                "print(f'TTL_CHILD={p.pid}', flush=True); "
                "time.sleep(60)\""
            )
            sc, sr = signed_stream(port_ttl, a4, "/exec/stream", {"command": spawn_cmd, "cwd": str(workspace)})
            assert sr.status == 200
            ttl_child = None
            for _ in range(20):
                line = sr.readline().decode("utf-8")
                if not line:
                    break
                ev = json.loads(line)
                if ev.get("type") == "stdout" and "TTL_CHILD=" in ev.get("data", ""):
                    ttl_child = int(ev["data"].strip().split("=", 1)[1])
                    break
            assert ttl_child is not None
            os.kill(ttl_child, 0)

            # Wait for 2s dead-man TTL to auto-expire and shut down the bridge
            rc = proc_ttl.wait(timeout=6)
            sc.close()
            assert rc == 0, f"Expected bridge auto-exit on TTL expiry, got {rc}"

            # Child process group MUST be dead!
            dead = False
            for _ in range(20):
                try:
                    os.kill(ttl_child, 0)
                    time.sleep(0.1)
                except ProcessLookupError:
                    dead = True
                    break
            assert dead, f"TTL child {ttl_child} survived dead-man TTL expiry!"

            ttl_logs = list(ttl_incidents.glob("incident_*_ttl_expired.log"))
            assert len(ttl_logs) == 1, f"Expected 1 TTL incident log, found {ttl_logs}"
            assert_incident_log_clean(str(ttl_logs[0]), [a4, c4])
        finally:
            if proc_ttl.poll() is None:
                proc_ttl.terminate()
                proc_ttl.wait(timeout=5)

    print("test_bridge_security.py PASSED (all 11 security invariants verified)")


if __name__ == "__main__":
    if len(sys.argv) != 2:
        print("Usage: test_bridge_security.py /path/to/agy_bridge.py", file=sys.stderr)
        sys.exit(2)
    run_suite(Path(sys.argv[1]))
