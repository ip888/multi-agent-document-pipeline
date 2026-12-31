#!/usr/bin/env python3
"""Real-model batch evidence for disposable loopback CI. Only synthetic invoices."""
import argparse
import collections
import json
import math
import os
import subprocess
import tempfile
import time
from decimal import Decimal
from email.message import EmailMessage
from email.policy import SMTP
from pathlib import Path
from uuid import UUID

BASE = "http://127.0.0.1:18080/api/pipeline"
TERMINAL = {"COMPLETED", "FAILED"}

def req(*args):
    p = subprocess.run(["curl", "--silent", "--show-error", "--noproxy", "*",
                        "--max-time", "30", "--write-out", "\n%{http_code}", *args],
                       capture_output=True, check=True, timeout=35)
    payload, status = p.stdout.rsplit(b"\n", 1)
    return int(status), json.loads(payload, parse_float=Decimal) if status in (b"200", b"202") else None

def money(cents):
    return Decimal(cents) / 100

def fixture(index, batch):
    key = f"BENCH-{batch}-{index:04d}"
    lines = [(name, qty, cents + ((index * (j + 1)) % 37))
             for j, (name, qty, cents) in enumerate([
                  ("Storage", 2, 120), ("Network", 3, 80), ("Compute", 4, 125),
                  ("Support", 1, 210), ("Backup", 2, 175)])]
    amounts = [money(qty * cents) for _, qty, cents in lines]
    total = sum(amounts)
    text = [f"Synthetic invoice {key}", "Currency: USD", "Item | Quantity | Unit price | Amount"]
    text += [f"{name} | {qty} | {money(cents):.2f} | {money(qty*cents):.2f}"
             for name, qty, cents in lines]
    text += ["Tax: 0.00", f"Total: {total:.2f}", f"Amount due: {total:.2f}"]
    message = EmailMessage(policy=SMTP)
    message["From"] = "billing@example.invalid"
    message["To"] = "accounts@example.invalid"
    message["Subject"] = "Synthetic invoice " + key
    message["Message-ID"] = f"<{key.lower()}@example.invalid>"
    message.set_content("\n".join(text))
    return key, message.as_bytes(), total, sorted(amounts)

def percentile(values, p):
    return round(sorted(values)[max(0, math.ceil(len(values) * p)-1)], 3) if values else None

def memory_used_kib():
    try:
        vals = {k: int(v.split()[0]) for k, v in
                (line.split(":", 1) for line in Path("/proc/meminfo").read_text().splitlines())}
        return vals["MemTotal"] - vals["MemAvailable"]
    except (OSError, ValueError, KeyError):
        return None

def validate(state, entry):
    if state["stage"] == "FAILED":
        return "pipeline_failed_" + str(state.get("failedStage", "unknown"))
    if state.get("emailSent") is not False:
        return "unexpected_email"
    if not state.get("reviews") or state["reviews"][-1].get("approved") is not True:
        return "review_not_approved"
    try:
        analysis = state["analysis"]
        amounts = sorted(Decimal(str(x["amount"])) for x in analysis["lineItems"])
        if (amounts != entry["amounts"] or sum(amounts) != entry["total"]
                or Decimal(str(analysis["statedTotal"])) != entry["total"]
                or Decimal(str(analysis["statedAmountDue"])) != entry["total"]):
            return "financial_mismatch"
        if any(str(a).startswith("[verified by code]") for a in analysis.get("anomalies", [])):
            return "deterministic_anomaly"
    except (KeyError, TypeError, ArithmeticError, ValueError):
        return "invalid_analysis"
    if not state.get("emailDraft", "").strip():
        return "missing_report"
    return "verified"

def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--count", required=True, type=int, choices=[50, 100, 200])
    parser.add_argument("--seconds", type=int, default=16800)
    parser.add_argument("--out", required=True, type=Path)
    args = parser.parse_args()
    if not 1 <= args.seconds <= 16800:
        raise ValueError("bounded time budget required")
    if (os.environ.get("PIPELINE_NOTIFICATION_TEST_SINK_ENABLED") != "false"
        or os.environ.get("SPRING_MAIL_HOST") != "127.0.0.1"
        or os.environ.get("SPRING_MAIL_PORT") != "1"
        or os.environ.get("PIPELINE_EXECUTION_WORKERS") != "1"
        or os.environ.get("PIPELINE_EXECUTION_QUEUE_CAPACITY") != "5"
        or os.environ.get("SPRING_AI_OLLAMA_BASE_URL") != "http://127.0.0.1:11434"):
        raise RuntimeError("disposable loopback dry-run, one worker, queue five required")
    args.out.mkdir(parents=True, exist_ok=True)
    start = time.monotonic()
    deadline = start + args.seconds
    pending, seen, results = {}, set(), []
    index = 0
    peak_inflight = 0
    peak_mem = memory_used_kib() or 0
    stopped = False
    def record(entry, result, stage=None):
        result_row = {"fixture": entry["key"], "run_id": entry.get("id"),
                      "result": result, "terminal_stage": stage,
                      "elapsed_s": round(time.monotonic() - entry["start"], 3),
                      "observed_stages_s": entry.get("stages", {})}
        results.append(result_row)
        with (args.out / "jobs.jsonl").open("a", encoding="utf-8") as f:
            f.write(json.dumps(result_row) + "\n")
        print(json.dumps(result_row), flush=True)
    with tempfile.TemporaryDirectory() as tmp:
        while time.monotonic() < deadline and (pending or (index < args.count and not stopped)):
            peak_mem = max(peak_mem, memory_used_kib() or 0)
            while len(pending) < 4 and index < args.count and not stopped and time.monotonic() + 40 < deadline:
                index += 1
                key, data, total, amounts = fixture(index, args.count)
                entry = {"key": key, "total": total, "amounts": amounts, "start": time.monotonic(),
                         "stages": {}}
                path = Path(tmp) / (key + ".eml")
                path.write_bytes(data)
                try:
                    status, obj = req("-F", f"file=@{path}", BASE + "/run")
                    if status != 202:
                        record(entry, f"submission_http_{status}")
                        if status != 503:
                            stopped = True
                        continue
                    run_id = str(UUID(obj["id"]))
                    if run_id in seen:
                        record(entry, "duplicate_id")
                        stopped = True
                        break
                    seen.add(run_id)
                    entry["id"] = run_id
                    pending[run_id] = entry
                    peak_inflight = max(peak_inflight, len(pending))
                except (OSError, subprocess.SubprocessError, ValueError, KeyError, TypeError):
                    # Unknown submission may have been accepted; do not blindly retry.
                    record(entry, "submission_unknown")
                    stopped = True
            for run_id, entry in list(pending.items()):
                if time.monotonic() + 35 >= deadline:
                    break
                try:
                    status, state = req(BASE + "/runs/" + run_id)
                    if status != 200 or str(state["id"]) != run_id:
                        raise ValueError("invalid status/identity")
                    stage = state["stage"]
                    entry["stages"].setdefault(stage, round(time.monotonic()-entry["start"], 3))
                    if state.get("emailSent") is not False:
                        record(entry, "unexpected_email", stage)
                        del pending[run_id]
                        stopped = True
                    elif stage in TERMINAL:
                        record(entry, validate(state, entry), stage)
                        del pending[run_id]
                except (OSError, subprocess.SubprocessError, ValueError, KeyError, TypeError):
                    # Stop admission but let existing accepted jobs drain if possible.
                    stopped = True
            if pending or (index < args.count and not stopped):
                time.sleep(2)
    for entry in pending.values():
        record(entry, "unfinished_at_deadline_or_stop")
    elapsed = time.monotonic() - start
    counts = collections.Counter(row["result"] for row in results)
    verified = [row["elapsed_s"] for row in results if row["result"] == "verified"]
    summary = {
        "target": args.count, "attempted": index, "not_attempted": args.count-index,
        "accepted_unique_ids": len(seen), "outcomes": dict(counts), "elapsed_s": round(elapsed, 3),
        "verified_per_min": round(len(verified)*60/elapsed, 3), "verified_p50_s": percentile(verified,.5),
        "verified_p95_s": percentile(verified,.95), "peak_client_inflight": peak_inflight,
        "peak_sampled_host_mem_used_kib": peak_mem, "workers": 1, "queue_capacity": 5,
        "model": os.environ.get("SPRING_AI_OLLAMA_CHAT_MODEL"),
        "note": "Client-observed end-to-end latency including queue/polling; actual service-only, queue-only, token and model-call metrics not instrumented. Peak client in-flight is not active model concurrency. Synthetic standalone EML invoices; real local LLM."
    }
    (args.out / "summary.json").write_text(json.dumps(summary, indent=2) + "\n")
    print(json.dumps(summary), flush=True)
    if len(verified) != args.count:
        raise SystemExit(1)

if __name__ == "__main__":
    main()
