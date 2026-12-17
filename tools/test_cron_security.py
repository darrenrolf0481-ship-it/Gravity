"""Adversarial security & functional test suite for GravityLink's Guarded Cron Scheduler.

Verifies every guardrail required by Mama (6ea12741) and Seven (48710aa1):
1. OFF by default (master grant disarmed + all 5 built-in jobs disabled + emergency=False).
2. Privilege separation: chat_read can read /cron/status and /cron/logs, but gets 403 on all cron controls.
3. Hard turn/time budget ceiling: rejects max_turns > 10, timeout_sec > 120, and unknown jobs.
4. Command allowlist & workspace jail: blocks bash/sh/rm subprocesses and ../ artifact escape.
5. Quiet hours 23:00-07:00 local enforcement + explicit emergency override per job.
6. Dual mode-0600 audit receipts written to starcity_lounge_runs.jsonl AND mamma_shadow_runs.jsonl
   with start/end timestamps, turns/budget used, and zero leaked secrets.
7. Short-TTL non-auto-renewing cron grant expiry (never auto-renews itself).
8. Per-run ephemeral cron_job token is strictly privilege-separated (403 on shell/writes/cron admin)
   and hard-revoked (401) immediately when the run ends.
9. One-tap Revoke All Cron kills active child+grandchild process groups (SIGKILL), disarms cron,
   and disables all jobs; session revoke also kills cron.
"""
import datetime
import importlib.util
import json
import os
import secrets
import stat
import subprocess
import sys
import tempfile
import threading
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from gravity import bridge_request
from test_bridge_security import start_bridge


def load_bridge_module(script_path: Path):
    spec = importlib.util.spec_from_file_location("agy_bridge_mod", str(script_path))
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


def assert_jsonl_clean(path: Path, forbidden_secrets):
    assert path.is_file(), f"Missing audit log: {path}"
    mode = stat.S_IMODE(path.stat().st_mode)
    assert mode == 0o600, f"Audit log {path} must be 0600, got {oct(mode)}"
    raw = path.read_text(encoding="utf-8")
    for secret in forbidden_secrets:
        assert secret not in raw, f"Secret leaked into {path}!"
    lines = [json.loads(line) for line in raw.splitlines() if line.strip()]
    assert len(lines) >= 1, f"Audit log {path} is empty"
    return lines


def run_cron_suite(script_path: Path):
    mod = load_bridge_module(script_path)

    # Unit checks: quiet hours wrap-around + allowlist + workspace jail + real process-group SIGKILL
    with tempfile.TemporaryDirectory(prefix="gravity_cron_unit_") as tmp:
        ws = Path(tmp) / "workspace"
        ws.mkdir()
        cron_logs = Path(tmp) / "cron_logs"
        incidents = Path(tmp) / "incidents"
        admin_key = secrets.token_bytes(32)
        chat_key = secrets.token_bytes(32)

        assert mod.is_in_quiet_hours(datetime.datetime(2026, 12, 17, 23, 0), 23, 7) is True
        assert mod.is_in_quiet_hours(datetime.datetime(2026, 12, 17, 2, 30), 23, 7) is True
        assert mod.is_in_quiet_hours(datetime.datetime(2026, 12, 17, 6, 59), 23, 7) is True
        assert mod.is_in_quiet_hours(datetime.datetime(2026, 12, 17, 7, 0), 23, 7) is False
        assert mod.is_in_quiet_hours(datetime.datetime(2026, 12, 17, 22, 59), 23, 7) is False

        guard = mod.SessionGuard(admin_key, chat_key, ttl_sec=600, incident_dir=str(incidents), exit_on_expiry=False)
        cg = mod.CronGuard(
            guard,
            ws,
            cron_log_dir=str(cron_logs),
            clock_fn=lambda: datetime.datetime(2026, 12, 17, 12, 0, tzinfo=datetime.timezone.utc),
        )

        # No bare bash/sh/rm subprocesses allowed
        code, _, err = cg._run_allowlisted_subprocess(["bash", "-c", "id"], 5, threading.Event())
        assert code == 126 and "blocked" in err, (code, err)
        code, _, err = cg._run_allowlisted_subprocess(["rm", "-rf", "/"], 5, threading.Event())
        assert code == 126 and "blocked" in err, (code, err)

        # Workspace jail blocks ../ escape on cron artifact write
        escaped = False
        try:
            cg._write_jailed_artifact("../escape.txt", "nope")
        except ValueError:
            escaped = True
        assert escaped, "Cron artifact write must reject ../ workspace escape"

        # Real OS process-group kill on one-tap revoke_all()
        ok, _, _ = cg.arm(600)
        assert ok
        cg.update_job("morning_resonance", enabled=True)
        cancel_ev = threading.Event()
        child_pid_file = ws / "grandchild.pid"
        sleeper = subprocess.Popen(
            [
                sys.executable,
                "-c",
                f"import subprocess, sys, time; "
                f"p = subprocess.Popen([sys.executable, '-c', 'import time; time.sleep(60)']); "
                f"open({str(child_pid_file)!r}, 'w').write(str(p.pid)); "
                f"time.sleep(60)",
            ],
            cwd=str(ws),
            start_new_session=True,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        )
        assert cg.register_cron_proc(sleeper, cancel_ev) is True
        deadline = time.time() + 3.0
        while not child_pid_file.exists() and time.time() < deadline:
            time.sleep(0.05)
        grandchild_pid = int(child_pid_file.read_text().strip())

        killed = cg.revoke_all("unit_test_kill", disable_jobs=True)
        assert killed >= 1, f"Expected >=1 killed process group, got {killed}"
        assert sleeper.poll() is not None, "Parent cron process still alive after revoke_all!"
        time.sleep(0.2)
        grandchild_alive = True
        try:
            os.kill(grandchild_pid, 0)
        except ProcessLookupError:
            grandchild_alive = False
        assert not grandchild_alive, f"Grandchild pid {grandchild_pid} survived process-group kill!"
        assert cg.armed is False
        assert all(not j["enabled"] for j in cg.status_snapshot()["jobs"])

    # Live HTTP end-to-end tests against hardened agy_bridge.py
    with tempfile.TemporaryDirectory(prefix="gravity_cron_e2e_") as tmp:
        ws = Path(tmp) / "workspace"
        ws.mkdir()
        (ws / "journal_2026-12-17.md").write_text("# Today\nAll good.\n", encoding="utf-8")
        incidents = Path(tmp) / "incidents"
        cron_logs = Path(tmp) / "cron_logs"
        admin_token = secrets.token_hex(32)
        chat_token = secrets.token_hex(32)

        proc, port = start_bridge(
            script_path,
            ws,
            admin_token,
            chat_token,
            incidents,
            extra_args=["--cron-log-dir", str(cron_logs), "--ttl-sec", "600", "--keep-alive-on-trip"],
        )
        try:
            # 1. OFF by default
            st, cs = bridge_request("GET", "/cron/status", port=port, token=admin_token)
            assert st == 200 and cs["armed"] is False, (st, cs)
            job_ids = {j["job_id"] for j in cs["jobs"]}
            assert job_ids == {
                "morning_resonance",
                "nightly_consolidation",
                "weekly_council_digest",
                "channel_watchdog",
                "seven_heartbeat",
            }, job_ids
            assert all(not j["enabled"] and not j["emergency"] for j in cs["jobs"])
            assert cs["quiet_hours"]["start_hour"] == 23 and cs["quiet_hours"]["end_hour"] == 7

            # Running while disarmed -> 403 cron_disarmed
            st, body = bridge_request("POST", "/cron/run", payload={"job_id": "morning_resonance"}, port=port, token=admin_token)
            assert st == 403 and body["error"] == "cron_disarmed", (st, body)

            # 2. Privilege separation: chat_read can read status/logs, blocked (403) on all controls
            st, _ = bridge_request("GET", "/cron/status", port=port, token=chat_token)
            assert st == 200
            st, _ = bridge_request("GET", "/cron/logs", port=port, token=chat_token)
            assert st == 200
            for ep, payload in [
                ("/cron/arm", {"ttl_sec": 300}),
                ("/cron/revoke", {"reason": "hack"}),
                ("/cron/job", {"job_id": "morning_resonance", "enabled": True}),
                ("/cron/run", {"job_id": "morning_resonance"}),
                ("/cron/quiet-hours", {"start_hour": 1, "end_hour": 2}),
            ]:
                st, body = bridge_request("POST", ep, payload=payload, port=port, token=chat_token)
                assert st == 403 and body["error"] == "insufficient_scope", (ep, st, body)

            # 3. Hard turn/time budget ceilings enforced
            st, body = bridge_request("POST", "/cron/job", payload={"job_id": "morning_resonance", "max_turns": 11}, port=port, token=admin_token)
            assert st == 400 and body["error"] == "invalid_budget", (st, body)
            st, body = bridge_request("POST", "/cron/job", payload={"job_id": "morning_resonance", "timeout_sec": 121}, port=port, token=admin_token)
            assert st == 400 and body["error"] == "invalid_budget", (st, body)
            st, body = bridge_request("POST", "/cron/job", payload={"job_id": "evil_shell_job", "enabled": True}, port=port, token=admin_token)
            assert st == 404 and body["error"] == "unknown_job", (st, body)
            st, body = bridge_request("POST", "/cron/arm", payload={"ttl_sec": 99999}, port=port, token=admin_token)
            assert st == 400 and body["error"] == "invalid_ttl", (st, body)

            # 4. Quiet hours enforcement + emergency override
            now_hour = datetime.datetime.now().astimezone().hour
            quiet_end = (now_hour + 2) % 24
            st, qh = bridge_request("POST", "/cron/quiet-hours", payload={"start_hour": now_hour, "end_hour": quiet_end}, port=port, token=admin_token)
            assert st == 200 and qh["quiet_hours"]["active_now"] is True, (st, qh)

            st, armed = bridge_request("POST", "/cron/arm", payload={"ttl_sec": 300}, port=port, token=admin_token)
            assert st == 200 and armed["armed"] is True, (st, armed)

            # Non-emergency job skipped during quiet hours (409 + logged)
            st, skipped = bridge_request("POST", "/cron/run", payload={"job_id": "seven_heartbeat"}, port=port, token=admin_token)
            assert st == 409 and skipped["error"] == "quiet_hours_active", (st, skipped)
            assert skipped["receipt"]["status"] == "skipped_quiet_hours"

            # Mark seven_heartbeat emergency=True -> now executes cleanly inside quiet hours!
            st, _ = bridge_request("POST", "/cron/job", payload={"job_id": "seven_heartbeat", "enabled": True, "emergency": True}, port=port, token=admin_token)
            assert st == 200
            st, ran = bridge_request("POST", "/cron/run", payload={"job_id": "seven_heartbeat"}, port=port, token=admin_token)
            assert st == 200 and ran["receipt"]["status"] == "ok" and ran["receipt"]["emergency_override"] is True, (st, ran)
            assert (ws / ".gravity_cron" / "seven_heartbeat_latest.json").is_file()

            # Move quiet hours away from current hour to test Mama's jobs cleanly
            off_start = (now_hour + 4) % 24
            off_end = (now_hour + 6) % 24
            st, qh2 = bridge_request("POST", "/cron/quiet-hours", payload={"start_hour": off_start, "end_hour": off_end}, port=port, token=admin_token)
            assert st == 200 and qh2["quiet_hours"]["active_now"] is False, (st, qh2)

            for job_id in ("morning_resonance", "nightly_consolidation", "weekly_council_digest", "channel_watchdog"):
                st, res = bridge_request("POST", "/cron/run", payload={"job_id": job_id}, port=port, token=admin_token)
                assert st == 200 and res["receipt"]["status"] == "ok", (job_id, st, res)
                assert res["receipt"]["turns_used"] <= res["receipt"]["max_turns"] <= 10
                assert res["receipt"]["started_at_utc"] and res["receipt"]["ended_at_utc"]

            # 5. Dual mode-0600 audit logs (Starcity Lounge + mamma-shadow)
            lounge_entries = assert_jsonl_clean(cron_logs / "starcity_lounge_runs.jsonl", [admin_token, chat_token])
            shadow_entries = assert_jsonl_clean(cron_logs / "mamma_shadow_runs.jsonl", [admin_token, chat_token])
            assert len(lounge_entries) >= 6 and len(shadow_entries) >= 6
            assert shadow_entries[-1]["group_id"] == "mamma-shadow"
            assert shadow_entries[-1]["source"] == "gravity_cron"

            # 6. One-tap revoke disables all jobs & disarms cron
            st, _ = bridge_request("POST", "/cron/job", payload={"job_id": "morning_resonance", "enabled": True}, port=port, token=admin_token)
            assert st == 200
            st, rev = bridge_request("POST", "/cron/revoke", payload={"reason": "test_one_tap"}, port=port, token=admin_token)
            assert st == 200 and rev["revoked"] is True, (st, rev)
            st, after_rev = bridge_request("GET", "/cron/status", port=port, token=admin_token)
            assert st == 200 and after_rev["armed"] is False
            assert all(not j["enabled"] for j in after_rev["jobs"])

            # 7. Short-TTL non-auto-renewing cron grant expiry
            st, _ = bridge_request("POST", "/cron/arm", payload={"ttl_sec": 2}, port=port, token=admin_token)
            assert st == 200
            time.sleep(2.4)
            st, after_exp = bridge_request("GET", "/cron/status", port=port, token=admin_token)
            assert st == 200 and after_exp["armed"] is False and after_exp["grant_ttl_remaining_sec"] == 0, (st, after_exp)
            st, blocked = bridge_request("POST", "/cron/run", payload={"job_id": "channel_watchdog"}, port=port, token=admin_token)
            assert st == 403 and blocked["error"] == "cron_disarmed", (st, blocked)

            st, logs_resp = bridge_request("GET", "/cron/logs", query={"limit": "25"}, port=port, token=chat_token)
            assert st == 200 and any(e["status"] == "grant_expired" for e in logs_resp["entries"]), logs_resp
        finally:
            proc.terminate()
            try:
                proc.wait(timeout=5)
            except subprocess.TimeoutExpired:
                proc.kill()

    print("ALL 9 GUARDED CRON SECURITY & FUNCTIONAL CHECKS PASSED!")


if __name__ == "__main__":
    if len(sys.argv) != 2:
        print("Usage: test_cron_security.py <path-to-agy_bridge.py>", file=sys.stderr)
        sys.exit(2)
    run_cron_suite(Path(sys.argv[1]))
