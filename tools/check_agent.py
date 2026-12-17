"""Exercise the real stdio CLI & MCP client against Gravity's hardened LocalAgentServer.

Verifies:
1. Wrong token -> hard 401 unauthorized at middleware.
2. Privilege-separated chat_read token -> read/chat works, shell & file mutations physically blocked (403 insufficient_scope).
3. Admin operator token -> can yank chat_read token via revoke_chat_token, writing a sanitized incident log.
4. Hard middleware revocation -> chat_read immediately gets 401 session_revoked while admin_cli remains active.
5. Secret redaction -> zero tokens leaked in status responses or incident logs.
"""
import json
import os
import subprocess
import sys
from pathlib import Path

from gravity import call

cli = [sys.executable, str(Path(__file__).with_name("gravity.py"))]
admin_token = os.environ["GRAVITY_TOKEN"]
chat_token = os.environ["GRAVITY_CHAT_TOKEN"]
port = int(os.environ["GRAVITY_PORT"])

# 1. Wrong token must be rejected with structured 401
bad = subprocess.run(
    cli + ["status"],
    capture_output=True,
    text=True,
    env={**os.environ, "GRAVITY_TOKEN": "00" * 32},
    timeout=10,
)
bad_json = json.loads(bad.stdout)
assert bad.returncode == 1 and bad_json["status"] == 401 and bad_json["error"] == "unauthorized", bad_json

# 2. Bridged chat_read token: read/chat allowed, shell/writes/admin physically blocked (403)
chat_status = call("status", port=port, token=chat_token)
assert chat_status["ok"] and chat_status["result"]["tokenScope"] == "chat_read", chat_status
assert chat_status["result"]["ttlRemainingSec"] == -1, chat_status
assert admin_token not in json.dumps(chat_status)
assert chat_token not in json.dumps(chat_status)
if os.environ.get("GRAVITY_BRIDGE_TOKEN"):
    assert os.environ["GRAVITY_BRIDGE_TOKEN"] not in json.dumps(chat_status)

# chat_read discover must NOT expose admin_cli tools
chat_disc = call("discover", port=port, token=chat_token)
chat_tools = {t["name"] for t in chat_disc["result"]["tools"]}
assert "status" in chat_tools and "run_agent" in chat_tools
assert "run_shell" not in chat_tools
assert "write_file" not in chat_tools
assert "delete_file" not in chat_tools
assert "revoke_chat_token" not in chat_tools

# chat_read attempting to invoke shell or file mutation directly gets hard 403 insufficient_scope
for blocked_tool, blocked_args in [
    ("run_shell", {"command": "id", "confirm": True}),
    ("stop_shell", {}),
    ("write_file", {"path": "x.txt", "content": "hi", "confirm": True}),
    ("delete_file", {"path": "x.txt", "confirm": True}),
    ("revoke_chat_token", {"reason": "self"}),
]:
    res = call(blocked_tool, blocked_args, port=port, token=chat_token)
    assert not res["ok"] and res["status"] == 403 and res["error"] == "insufficient_scope", (blocked_tool, res)

# 3. MCP stdio protocol handshake & schema checks with admin_cli token
with subprocess.Popen(cli + ["mcp"], stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True) as mcp:
    def rpc(method, **params):
        payload = {"jsonrpc": "2.0", "id": 7, "method": method, "params": params}
        print(json.dumps(payload), file=mcp.stdin, flush=True)
        reply = json.loads(mcp.stdout.readline())
        assert reply["id"] == 7 and "result" in reply, reply
        return reply["result"]

    init_res = rpc("initialize", protocolVersion="2025-11-25")
    assert "tools" in init_res["capabilities"]
    print('{"jsonrpc":"2.0","method":"notifications/initialized"}', file=mcp.stdin, flush=True)

    tools = rpc("tools/list")["tools"]
    tool_names = {t["name"] for t in tools}
    assert tool_names >= {
        "status", "messages", "logs", "snippets", "files", "read_file",
        "write_file", "delete_file", "run_agent", "stop_agent",
        "run_shell", "stop_shell", "revoke_chat_token", "revoke_bridge",
    }, tool_names
    assert all(t["inputSchema"]["additionalProperties"] is False for t in tools)

    def invoke(name, **arguments):
        result = rpc("tools/call", name=name, arguments=arguments)
        return result["isError"], json.loads(result["content"][0]["text"])

    is_err, st = invoke("status")
    assert not is_err and st["tokenScope"] == "admin_cli" and st["allowShell"] is False, st

    # Shell execution blocked even for admin_cli when allowShell UI switch is OFF
    is_err, shell_denied = invoke("run_shell", command="echo hi", confirm=True)
    assert is_err and shell_denied["error"] == "forbidden", shell_denied

    # Raw mode rejected by strict enum on run_agent
    is_err, raw_denied = invoke("run_agent", prompt="test", mode="raw")
    assert is_err and raw_denied["error"] == "invalid_arguments", raw_denied

    # Destructive confirm must be boolean true
    is_err, del_denied = invoke("delete_file", path="/tmp/x", confirm="true")
    assert is_err and del_denied["error"] == "invalid_arguments", del_denied
    is_err, del_false = invoke("delete_file", path="/tmp/x", confirm=False)
    assert is_err and del_false["error"] == "invalid_arguments", del_false

    # 4. Operator yanks ONLY the bridged chat_read token via MCP!
    is_err, yank = invoke("revoke_chat_token", reason="smelled_off")
    assert not is_err and yank["revoked"] is True, yank
    incident_path = yank.get("incidentLog", "")
    assert incident_path and Path(incident_path).is_file(), yank
    log_text = Path(incident_path).read_text(encoding="utf-8")
    assert "smelled_off" in log_text
    assert admin_token not in log_text and chat_token not in log_text

    mcp.stdin.close()
    assert mcp.wait(timeout=10) == 0

# 5. Hard middleware revocation: chat_read now gets instant 401 session_revoked while admin_cli still works!
revoked_chat = call("status", port=port, token=chat_token)
assert not revoked_chat["ok"] and revoked_chat["status"] == 401 and revoked_chat["error"] == "session_revoked", revoked_chat

still_admin = call("status", port=port, token=admin_token)
assert still_admin["ok"] and still_admin["result"]["tokenScope"] == "admin_cli", still_admin

assert call("bogus")["error"] == "unknown_tool"
assert call("status", {"extra": "nope"})["error"] == "invalid_arguments"
print("check_agent.py PASSED (scopes, hard 401 revocation, incident log, MCP verified)")
