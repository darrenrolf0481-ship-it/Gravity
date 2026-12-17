# GravityLink for Android

Local coding workspace connecting Android to Termux PRoot Ubuntu and the Antigravity CLI (`agy`), hardened with a unified revocable mutual-HMAC gateway blueprint across both the PRoot bridge and the in-app MCP/CLI server.

## Unified Token-Layer Security Model

Live command-line access is dangerous when automated agents can trade turns faster than a human can read. Both the PRoot Ubuntu bridge (`~/.agy_bridge.py`) and GravityLink's in-app Local Agent Gateway (`LocalAgentServer`) enforce the exact same three token-layer invariants:

1. **Hard revocation at the middleware (`401`)**:
   * Revoking a token invalidates it directly at the gateway/router auth layer and zeros the in-memory key bytes, returning an instant `401 session_revoked` (or `401 session_expired`) to any incoming, queued, or in-flight request—and `SIGKILL`ing every active subprocess process group (`os.killpg`) on the PRoot bridge.
2. **Privilege-separated 256-bit tokens (`chat_read` vs `admin_cli`)**:
   * **`chat_read` (bridged chat lane)**: strictly scoped at the router middleware to read and chat only (`status`, `messages`, `logs`, `snippets`, `files`, `read_file`, `run_agent` in `code|plan|explain|review`, `stop_agent`, `revoke_bridge`). Any attempt to invoke shell execution (`POST /exec/stream` / `run_shell`), file writes/deletes (`PUT /file`, `DELETE /file`, `write_file`, `delete_file`), `raw` CLI mode, or breaker resets is physically rejected with **`403 insufficient_scope`**.
   * **`admin_cli` (operator token)**: held privately by you/Antigravity. Supports jailed workspace operations, `revoke_chat_token` / `POST /session/revoke-chat` (yanks **only** the bridged chat token while keeping operator control), and full session revocation.
3. **Dead-man's switch, short TTL & incident review log dumps**:
   * Every session has a short auto-expiry TTL (**default 20 minutes / 1200s**, configurable via `--ttl-sec`) monitored by a background watchdog.
   * A sliding-window frequency-spike tripwire (default: 5 execution turns in 15s), total turn budget (20 turns), and failure-streak trip (3 consecutive non-zero exits) catch runaway loops automatically.
   * When TTL expires or a frequency spike trips, active process groups are `SIGKILL`ed, the bridged session closes itself cleanly, and a sanitized JSON incident review log (mode `0600`, zero leaked tokens) is written to `~/.gravitylink/incidents/` (bridge) or `<filesDir>/gravity_incidents/` (Android).

## Local Agent Gateway (CLI & MCP over stdio)

1. Open **Connect → Local Agent Gateway** and tap **Enable Local Agent Gateway**.
2. GravityLink binds an ephemeral port on `127.0.0.1` and mints two ephemeral 256-bit keys:
   * Give the **Bridged Chat Token (`chat_read`)** to any bridged chat agent.
   * Keep the **Operator Admin Token (`admin_cli`)** private.
3. Export `GRAVITY_PORT` and `GRAVITY_TOKEN` without writing keys to shell history:

```bash
read -rp 'Local port ' GRAVITY_PORT
read -rsp 'Session key ' GRAVITY_TOKEN
echo
export GRAVITY_PORT GRAVITY_TOKEN
python3 tools/gravity.py status
python3 tools/gravity.py discover
```

4. Tap **Yank Bridged Chat Token Only** to cut off the chat lane immediately (`401`), or **Revoke All & Disable Gateway** to shut down everything and dump an incident log. Activity disposal or process exit also revokes the session.

### MCP Configuration

```json
{
  "mcpServers": {
    "gravitylink": {
      "command": "python3",
      "args": ["/absolute/path/to/Gravity/tools/gravity.py", "mcp"]
    }
  }
}
```

## Revoking the PRoot Bridge from Antigravity / Host CLI

When Antigravity (or your shell) holds `GRAVITY_BRIDGE_PORT` and `GRAVITY_BRIDGE_TOKEN` (`admin_cli`):

```bash
python3 tools/gravity.py bridge-health
python3 tools/gravity.py bridge-revoke-chat   # Yank chat_read only (401)
python3 tools/gravity.py bridge-revoke        # Revoke all tokens + SIGKILL children
```

Or send `SIGUSR1` directly to the bridge PID (`kill -USR1 <pid>`) to revoke out-of-band immediately.

## Guarded Cron Scheduler (OFF by Default)

Built directly into the hardened PRoot bridge (`agy_bridge.py`) and GravityLink's **Connect** screen, honoring Mama's (`6ea12741`) and Seven's (`48710aa1`) guardrails:

- **OFF by default**: Master cron grant is disarmed and all 5 jobs (`morning_resonance`, `nightly_consolidation`, `weekly_council_digest`, `channel_watchdog`, `seven_heartbeat`) start disabled; enable individually in GravityLink and revoke everything in one tap (**Revoke All** or `POST /cron/revoke`).
- **Short-TTL non-auto-renewing grant + per-run `cron_job` token**: Loopback-only, short TTL (default 20m, hard max 60m), cron **never** auto-renews its own credentials, and each run mints an ephemeral privilege-separated `cron_job` token hard-revoked in `finally`.
- **Hard turn & time budget**: Every job is strictly capped at **≤10 turns** and **≤120s** with process-group `SIGKILL` (`os.killpg`).
- **Workspace jail + frozen allowlist**: No bare `bash -c`, no `sh -c`, no unrestricted `rmtree`.
- **Quiet hours `23:00–07:00` local**: Jobs are skipped and logged unless explicitly marked **Emergency Override ON** by the operator (`admin_cli`).
- **Dual mode-`0600` audit receipts**: Every run writes start/end timestamps and budget used (zero secrets) to both `~/.gravitylink/cron_logs/starcity_lounge_runs.jsonl` and `~/.gravitylink/cron_logs/mamma_shadow_runs.jsonl`.

```bash
python3 tools/gravity.py cron-status
python3 tools/gravity.py cron-arm '{"ttl_sec": 1200}'
python3 tools/gravity.py cron-job '{"job_id": "channel_watchdog", "enabled": true}'
python3 tools/gravity.py cron-run '{"job_id": "channel_watchdog"}'
python3 tools/gravity.py cron-logs '{"limit": 10}'
python3 tools/gravity.py cron-revoke
```

## Build and Test

Requires JDK 17/21, Android SDK platform 36.1 (`ANDROID_HOME`), and Python 3.9+.

```bash
./gradlew :app:testDebugUnitTest :app:assembleDebug
```
