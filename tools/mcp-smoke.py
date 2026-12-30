#!/usr/bin/env python3
"""Opt-in MCP transport smoke test for the local single-user demo.

Start the application against a dedicated synthetic database and local Ollama
as described in README.md, then run:
    python3 tools/mcp-smoke.py --port 8080

Checks the configured legacy Streamable HTTP transport (not MCP 2026-07-28).
Does not read documents, change state in the application database, or send mail.
Never run this against a public endpoint or a real customer database.
"""
import argparse
import http.client
import json


def post(port, message, *, session=None, version=None, origin=None, host=None):
    body = json.dumps(message).encode("utf-8")
    conn = http.client.HTTPConnection("127.0.0.1", port, timeout=15)
    try:
        headers = {
            "Host": host or f"127.0.0.1:{port}",
            "Content-Type": "application/json",
            "Accept": "application/json, text/event-stream",
        }
        if session:
            headers["Mcp-Session-Id"] = session
        if version:
            headers["MCP-Protocol-Version"] = version
        if origin:
            headers["Origin"] = origin
        conn.request("POST", "/mcp", body=body, headers=headers)
        response = conn.getresponse()
        status = response.status
        sid = response.getheader("Mcp-Session-Id")
        if status != 200 or "id" not in message:
            return status, sid, None
        content_type = response.getheader("Content-Type", "")
        if "application/json" in content_type:
            return status, sid, json.loads(response.read(1024 * 1024 + 1))
        if "text/event-stream" not in content_type:
            raise RuntimeError(f"Unexpected response type: {content_type}")
        # SSE events may contain multiple data lines and unrelated notifications.
        data = []
        for _ in range(4096):
            raw = response.readline(65537)
            if not raw or len(raw) > 65536:
                break
            line = raw.decode("utf-8").rstrip("\r\n")
            if line.startswith("data:"):
                data.append(line[5:].lstrip(" "))
            elif not line and data:
                event = json.loads("\n".join(data))
                data.clear()
                if event.get("id") == message["id"]:
                    return status, sid, event
        raise RuntimeError("No matching JSON-RPC response in SSE stream")
    finally:
        conn.close()


def require(condition, label):
    if not condition:
        raise RuntimeError(label)
    print(f"PASS: {label}")


def result_of(status, response, request_id):
    if status != 200 or not isinstance(response, dict):
        raise RuntimeError(f"Expected MCP JSON-RPC result, HTTP {status}")
    if response.get("id") != request_id or "error" in response:
        raise RuntimeError("MCP JSON-RPC response did not match successful request")
    return response["result"]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--port", type=int, default=8080)
    args = parser.parse_args()
    if not 1 <= args.port <= 65535:
        parser.error("port must be between 1 and 65535")
    port = args.port
    init = {
        "jsonrpc": "2.0", "id": 1, "method": "initialize",
        "params": {"protocolVersion": "2025-11-25", "capabilities": {},
                   "clientInfo": {"name": "local-mcp-smoke", "version": "1"}},
    }
    status, _, _ = post(port, init, origin="https://untrusted.example")
    require(status == 403, "foreign browser Origin rejected")
    status, _, _ = post(port, init, host=f"untrusted.example:{port}")
    require(status == 403, "non-local Host rejected")
    status, session, payload = post(port, init)
    result = result_of(status, payload, 1)
    version = result.get("protocolVersion")
    require(version in {"2025-11-25", "2025-06-18", "2025-03-26"},
            "legacy MCP initialization negotiated a supported version")
    require(isinstance(result.get("serverInfo"), dict), "server identity returned")
    status, _, _ = post(port, {"jsonrpc": "2.0", "method": "notifications/initialized"},
                        session=session, version=version)
    require(status == 202, "initialized notification accepted")
    status, _, payload = post(port, {"jsonrpc": "2.0", "id": 2, "method": "tools/list"},
                             session=session, version=version)
    tools = result_of(status, payload, 2)["tools"]
    matches = [tool for tool in tools if tool.get("name") == "search_documents"]
    require(len(matches) == 1, "search_documents advertised once")
    schema = matches[0].get("inputSchema", {})
    require(schema.get("properties", {}).get("query", {}).get("type") == "string"
            and "query" in schema.get("required", []), "query schema is required string")
    print("Transport smoke test passed; data retrieval, auth and tenant isolation are not tested.")


if __name__ == "__main__":
    main()
