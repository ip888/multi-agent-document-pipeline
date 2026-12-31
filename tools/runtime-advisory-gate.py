#!/usr/bin/env python3
"""Check resolved public Maven runtime coordinates against OSV.

No documents, source, credentials or environment data are sent.
This is an advisory inventory check, not a complete security assessment.
"""
import json
import sys
import time
import urllib.error
import urllib.request
from pathlib import Path

def coordinates(tree):
    found = set()
    pending = list(tree.get("children", []))
    while pending:
        node = pending.pop()
        pending.extend(node.get("children", []))
        if node["scope"] in ("compile", "runtime"):
            found.add((node["groupId"] + ":" + node["artifactId"], node["version"]))
    return sorted(found)

def query(rows):
    failures = []
    for start in range(0, len(rows), 50):
        batch = rows[start:start+50]
        request = urllib.request.Request(
            "https://api.osv.dev/v1/querybatch",
            data=json.dumps({"queries": [
                {"package": {"name": name, "ecosystem": "Maven"}, "version": version}
                for name, version in batch
            ]}).encode(), headers={"Content-Type": "application/json"}, method="POST")
        for attempt in range(3):
            try:
                with urllib.request.urlopen(request, timeout=25) as response:
                    raw = response.read(2_000_001)
                    if len(raw) > 2_000_000:
                        raise RuntimeError("OSV response exceeds bounded read")
                    results = json.loads(raw)["results"]
                break
            except urllib.error.HTTPError as exc:
                if attempt == 2 or exc.code not in (429, 500, 502, 503, 504):
                    raise
                time.sleep(2 ** attempt)
            except (urllib.error.URLError, TimeoutError):
                if attempt == 2:
                    raise
                time.sleep(2 ** attempt)
        if not isinstance(results, list) or len(results) != len(batch):
            raise RuntimeError("Incomplete OSV response")
        for (name, version), result in zip(batch, results):
            if not isinstance(result, dict) or result.get("next_page_token"):
                raise RuntimeError("Unreviewed OSV result or additional page")
            for vuln in result.get("vulns", []):
                failures.append((name, version, vuln["id"]))
    return failures

if __name__ == "__main__":
    rows = coordinates(json.loads(Path(sys.argv[1]).read_text()))
    if not rows or ("org.springframework.ai:mcp-spring-webmvc", "2.0.4") not in rows:
        raise SystemExit("Missing resolved runtime MCP transport")
    for name, version in rows:
        print(f"DEPENDENCY: {name}:{version}")
    findings = query(rows)
    for name, version, advisory in findings:
        print(f"ADVISORY: {name}:{version} {advisory}")
    if findings:
        raise SystemExit("FAIL: resolved runtime advisory matches require review")
    print(f"PASS: OSV returned no matches for {len(rows)} resolved runtime coordinates; not a complete security assessment")
