#!/usr/bin/env python3
"""GravityLink local CLI, MCP stdio server, and bridge session controller.

Uses only the Python 3 standard library.
Supports privilege-separated tokens (chat_read / admin_cli), GL2 mutual HMAC-SHA256
handshake with hard 401 middleware revocation, and dead-man TTL awareness.
"""
import argparse
import hashlib
import hmac
import http.client
import json
import os
import secrets
import socket
import struct
import sys
from urllib.parse import urlencode


def _compute_key_id_bytes(key: bytes) -> bytes:
    return hashlib.sha256(b"gravity-key-id:" + key).digest()[:8]


def _read_exact(stream, n: int) -> bytes:
    buf = stream.read(n)
    return buf if buf is not None else b""


def call(name, arguments=None, port=None, token=None):
    try:
        resolved_port = int(port if port is not None else os.environ["GRAVITY_PORT"])
        raw_token = token if token is not None else os.environ["GRAVITY_TOKEN"]
        key = bytes.fromhex(raw_token.strip())
        if len(key) != 32 or not 1 <= resolved_port <= 65535:
            raise ValueError
    except (KeyError, ValueError):
        raise ValueError(
            "Set GRAVITY_PORT and GRAVITY_TOKEN (64 hex chars) from Connect -> Local Agent Gateway."
        ) from None
    request = {"name": name, "arguments": {} if arguments is None else arguments}
    data = json.dumps(request, ensure_ascii=False, allow_nan=False).encode()
    if len(data) > 12 * 1024 * 1024:
        raise ValueError("Request exceeds 12 MiB.")

    key_id = _compute_key_id_bytes(key)
    with socket.create_connection(("127.0.0.1", resolved_port), timeout=5) as sock:
        nonce = secrets.token_bytes(32)
        sock.sendall(b"GL2" + key_id + nonce)
        with sock.makefile("rb") as stream:
            tag = _read_exact(stream, 3)
            if tag == b"ERR":
                len_bytes = _read_exact(stream, 4)
                if len(len_bytes) != 4:
                    raise ValueError("Session rejected by gateway.")
                err_len = struct.unpack(">I", len_bytes)[0]
                err_raw = _read_exact(stream, err_len)
                return json.loads(err_raw.decode("utf-8"))
            if tag != b"OK!":
                raise ValueError("Session authentication failed. Check port and token.")
            hello = _read_exact(stream, 64)
            if len(hello) != 64:
                raise ValueError("Session authentication failed. Check port and token.")
            challenge = nonce + hello[:32]
            expected = hmac.digest(key, b"server" + challenge, "sha256")
            if not hmac.compare_digest(hello[32:], expected):
                raise ValueError("Session authentication failed. Check port and token.")
            proof = hmac.digest(key, b"client" + challenge, "sha256")
            sock.sendall(proof + struct.pack(">I", len(data)) + data)
            sock.settimeout(100)
            body = stream.read()
            if not body:
                raise ValueError("Session closed. Check status before retrying writes.")
            return json.loads(body)


def bridge_request(method, path, payload=None, query=None, port=None, token=None, timeout=15):
    """Send a mutually authenticated HMAC-SHA256 request to agy_bridge.py on 127.0.0.1."""
    try:
        resolved_port = int(port if port is not None else os.environ["GRAVITY_BRIDGE_PORT"])
        raw_token = token if token is not None else os.environ["GRAVITY_BRIDGE_TOKEN"]
        key = bytes.fromhex(raw_token.strip())
        if len(key) != 32 or not 1 <= resolved_port <= 65535:
            raise ValueError
    except (KeyError, ValueError):
        raise ValueError(
            "Set GRAVITY_BRIDGE_PORT and GRAVITY_BRIDGE_TOKEN (64 hex chars)."
        ) from None

    full_path = path if path.startswith("/") else f"/{path}"
    if query:
        full_path = f"{full_path}?{urlencode(query)}"

    body_bytes = (
        json.dumps(payload, ensure_ascii=False, allow_nan=False).encode("utf-8")
        if payload is not None
        else b""
    )
    body_sha = hashlib.sha256(body_bytes).hexdigest()

    client_nonce = secrets.token_bytes(32)
    key_id_hex = _compute_key_id_bytes(key).hex()
    challenge_body = json.dumps(
        {"client_nonce": client_nonce.hex(), "key_id": key_id_hex}
    ).encode("utf-8")

    conn = http.client.HTTPConnection("127.0.0.1", resolved_port, timeout=timeout)
    try:
        conn.request(
            "POST",
            "/auth/challenge",
            body=challenge_body,
            headers={"Content-Type": "application/json"},
        )
        ch_resp = conn.getresponse()
        ch_raw = ch_resp.read()
        if ch_resp.status != 200:
            try:
                err = json.loads(ch_raw.decode("utf-8"))
            except ValueError:
                err = {"ok": False, "error": "unauthorized", "message": ch_raw.decode("utf-8", errors="replace")}
            return ch_resp.status, err

        ch_data = json.loads(ch_raw.decode("utf-8"))
        server_nonce_hex = ch_data.get("server_nonce", "")
        server_proof_hex = ch_data.get("server_proof", "")
        server_nonce = bytes.fromhex(server_nonce_hex)
        server_proof = bytes.fromhex(server_proof_hex)
        if len(server_nonce) != 32 or len(server_proof) != 32:
            raise ValueError("Malformed server challenge.")

        expected_server = hmac.digest(key, b"server" + client_nonce + server_nonce, "sha256")
        if not hmac.compare_digest(server_proof, expected_server):
            raise ValueError("Bridge authentication failed. Check port and session token.")

        proof_msg = (
            b"client"
            + client_nonce
            + server_nonce
            + f"{method.upper()}\n{full_path}\n{body_sha}".encode("utf-8")
        )
        client_proof = hmac.digest(key, proof_msg, "sha256").hex()

        headers = {
            "X-Gravity-Client-Nonce": client_nonce.hex(),
            "X-Gravity-Server-Nonce": server_nonce_hex,
            "X-Gravity-Client-Proof": client_proof,
        }
        if payload is not None:
            headers["Content-Type"] = "application/json; charset=utf-8"

        conn.request(method.upper(), full_path, body=body_bytes if body_bytes else None, headers=headers)
        resp = conn.getresponse()
        raw = resp.read()
        resp_proof = resp.getheader("X-Gravity-Server-Response-Proof", "")
        expected_resp = hmac.digest(
            key,
            b"response" + client_nonce + server_nonce + str(resp.status).encode("utf-8"),
            "sha256",
        ).hex()
        if resp.status == 200 and not hmac.compare_digest(resp_proof, expected_resp):
            raise ValueError("Bridge response authentication failed.")
        data = json.loads(raw.decode("utf-8")) if raw else {}
        return resp.status, data
    finally:
        conn.close()


def handle_rpc(request):
    if not isinstance(request, dict) or request.get("jsonrpc") != "2.0":
        return rpc_error(None, -32600, "Invalid JSON-RPC request.")
    if "id" not in request:
        return None
    uid = request["id"]
    method = request.get("method")
    params = request.get("params", {})
    if not isinstance(params, dict):
        return rpc_error(uid, -32602, "Expected object parameters.")
    if method == "initialize":
        supported = ("2025-11-25", "2025-06-18", "2025-03-26", "2024-11-05")
        version = params.get("protocolVersion")
        result = {
            "protocolVersion": version if version in supported else supported[0],
            "capabilities": {"tools": {}},
            "serverInfo": {"name": "gravitylink", "version": "2.0"},
        }
    elif method == "ping":
        result = {}
    elif method == "tools/list":
        response = call("discover")
        if not response["ok"]:
            return rpc_error(uid, -32000, response["message"])
        result = response["result"]
    elif method == "tools/call":
        name = params.get("name")
        args = params.get("arguments", {})
        if not isinstance(name, str) or name == "discover" or not isinstance(args, dict):
            return rpc_error(uid, -32602, "Expected a tool name and argument object.")
        response = call(name, args)
        content = response["result"] if response["ok"] else response
        result = {
            "isError": not response["ok"],
            "content": [{"type": "text", "text": json.dumps(content, ensure_ascii=False)}],
        }
    else:
        return rpc_error(uid, -32601, "Unknown method.")
    return {"jsonrpc": "2.0", "id": uid, "result": result}


def rpc_error(uid, code, message):
    return {"jsonrpc": "2.0", "id": uid, "error": {"code": code, "message": message}}


def serve():
    for line in sys.stdin:
        try:
            request = json.loads(line)
        except ValueError:
            reply = rpc_error(None, -32700, "Invalid JSON.")
        else:
            try:
                reply = handle_rpc(request)
            except (ValueError, OSError) as exc:
                reply = rpc_error(request.get("id"), -32000, str(exc))
        if reply is not None:
            print(json.dumps(reply), flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "name",
        nargs="?",
        default="discover",
        help="tool name, discover, mcp, bridge-health, bridge-revoke, bridge-revoke-chat, bridge-reset-breaker, cron-status, cron-arm, cron-revoke, cron-job, cron-run, or cron-logs",
    )
    parser.add_argument("arguments", nargs="?", default="{}", help="JSON object or - for stdin")
    args = parser.parse_args()
    if args.name == "mcp":
        serve()
        return 0
    bridge_cmds = (
        "bridge-health",
        "bridge-revoke",
        "bridge-revoke-chat",
        "bridge-reset-breaker",
        "cron-status",
        "cron-arm",
        "cron-revoke",
        "cron-job",
        "cron-run",
        "cron-logs",
    )
    if args.name in bridge_cmds:
        try:
            extra = json.load(sys.stdin) if args.arguments == "-" else json.loads(args.arguments)
            if not isinstance(extra, dict):
                raise ValueError("Arguments must be a JSON object.")
            if args.name == "bridge-health":
                status, data = bridge_request("GET", "/health")
            elif args.name == "bridge-revoke":
                status, data = bridge_request("POST", "/session/revoke", payload={"reason": "cli_revoke"})
            elif args.name == "bridge-revoke-chat":
                status, data = bridge_request("POST", "/session/revoke-chat", payload={"reason": "cli_yank_chat"})
            elif args.name == "bridge-reset-breaker":
                status, data = bridge_request("POST", "/session/reset-breaker", payload={})
            elif args.name == "cron-status":
                status, data = bridge_request("GET", "/cron/status")
            elif args.name == "cron-arm":
                status, data = bridge_request("POST", "/cron/arm", payload=extra or {"ttl_sec": 1200})
            elif args.name == "cron-revoke":
                status, data = bridge_request("POST", "/cron/revoke", payload=extra or {"reason": "cli_revoke_cron"})
            elif args.name == "cron-job":
                status, data = bridge_request("POST", "/cron/job", payload=extra)
            elif args.name == "cron-run":
                status, data = bridge_request("POST", "/cron/run", payload=extra)
            else:
                limit = int(extra.get("limit", 20))
                status, data = bridge_request("GET", "/cron/logs", query={"limit": str(limit)})
            ok = 200 <= status < 300 and data.get("ok", True)
            out = {"ok": ok, "status": status, "result": data}
        except (ValueError, OSError) as exc:
            out = {"ok": False, "error": "client", "message": str(exc)}
        print(json.dumps(out, ensure_ascii=False))
        return 0 if out["ok"] else 1
    try:
        payload = json.load(sys.stdin) if args.arguments == "-" else json.loads(args.arguments)
        if not isinstance(payload, dict):
            raise ValueError("Arguments must be a JSON object.")
        response = call(args.name, payload)
    except (ValueError, OSError) as exc:
        response = {"ok": False, "error": "client", "message": str(exc)}
    print(json.dumps(response, ensure_ascii=False))
    return 0 if response["ok"] else 1


if __name__ == "__main__":
    sys.exit(main())
