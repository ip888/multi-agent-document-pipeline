#!/usr/bin/env python3
"""Bounded strict-source recheck on disposable loopback CI; synthetic EML only.
Run --self-test for offline deterministic oracle tests (no model, HTTP, or DB).
This is a new evidence schema, not a reinterpretation of the overnight baseline.
Run only after PR #4 review/merge, on an authorized no-cost runner, with dry-run.
"""
import argparse
import collections
import json
import math
import re
import os
import subprocess
import tempfile
import sys
import unittest
import copy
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

def fixture(index, batch, negative=False):
    key = f"BENCH-{batch}-{index:04d}" + ("-BAD" if negative else "")
    names = [("Storage", "Network", "Compute", "Support", "Backup"),
             ("Hosting", "Firewall", "Database", "Monitoring", "Archive"),
             ("Licenses", "Bandwidth", "Processing", "Maintenance", "Recovery")]
    lines = [(names[index % len(names)][j], 1 + (qty + index + j) % 5, cents + ((index * (j + 1)) % 37))
             for j, (name, qty, cents) in enumerate([
                  ("Storage", 2, 120), ("Network", 3, 80), ("Compute", 4, 125),
                  ("Support", 1, 210), ("Backup", 2, 175)])]
    amounts = [money(qty * cents) for _, qty, cents in lines]
    total = sum(amounts)
    text = [f"Synthetic invoice {key}", "Currency: USD", "Item | Quantity | Unit price | Amount"]
    text += [f"{name} | {qty} | {money(cents):.2f} | {money(qty*cents):.2f}"
             for name, qty, cents in lines]
    stated = total + Decimal("0.01") if negative else total
    text += ["Tax: 0.00", f"Total: {stated:.2f}", f"Amount due: {stated:.2f}"]
    message = EmailMessage(policy=SMTP)
    message["From"] = "billing@example.invalid"
    message["To"] = "accounts@example.invalid"
    message["Subject"] = "Synthetic invoice " + key
    message["Message-ID"] = f"<{key.lower()}@example.invalid>"
    message.set_content("\n".join(text))
    return key, message.as_bytes(), total, [(name, Decimal(qty), money(cents), money(qty*cents)) for name, qty, cents in lines]

def percentile(values, p):
    return round(sorted(values)[max(0, math.ceil(len(values) * p)-1)], 3) if values else None

def memory_used_kib():
    try:
        vals = {k: int(v.split()[0]) for k, v in
                (line.split(":", 1) for line in Path("/proc/meminfo").read_text().splitlines())}
        return vals["MemTotal"] - vals["MemAvailable"]
    except (OSError, ValueError, KeyError):
        return None

def decimal_value(value):
    # JSON float is parsed as Decimal by req(); reject NaN, infinities and booleans.
    if isinstance(value, bool) or not isinstance(value, (str, int, Decimal)):
        raise ValueError("invalid decimal type")
    v = Decimal(str(value))
    if not v.is_finite():
        raise ValueError("nonfinite decimal")
    return v

def actual_rows(analysis):
    rows = analysis["lineItems"]
    if not isinstance(rows, list) or not 1 <= len(rows) <= 100:
        raise ValueError("invalid rows")
    return [(x["item"].strip(), decimal_value(x["quantity"]),
             decimal_value(x["unitPrice"]), decimal_value(x["amount"])) for x in rows]

def evidence_rows(rows):
    # Synthetic fixture values only; no source text, raw prompts, or credentials.
    return [[name, str(qty), str(price), str(amount)] for name, qty, price, amount in sorted(rows)]

def validate(state, entry):
    if state.get("emailSent") is not False:
        return "unexpected_email"
    if entry.get("negative"):
        reviews = state.get("reviews")
        if (state.get("stage") == "FAILED" and state.get("failedStage") == "REVIEW"
                and isinstance(reviews, list) and reviews and isinstance(reviews[-1], dict)
                and reviews[-1].get("approved") is False and not state.get("emailDraft")):
            return "expected_review_rejected"
        return "negative_not_rejected_at_review"
    if state.get("stage") == "FAILED":
        return "pipeline_failed_" + str(state.get("failedStage", "unknown"))
    if state.get("stage") != "COMPLETED":
        return "not_terminal"
    reviews = state.get("reviews")
    if not isinstance(reviews, list) or not reviews or not isinstance(reviews[-1], dict) or reviews[-1].get("approved") is not True:
        return "review_not_approved"
    try:
        analysis = state["analysis"]
        actual = actual_rows(analysis)
        total = decimal_value(analysis["statedTotal"])
        due = decimal_value(analysis["statedAmountDue"])
        entry["oracle_evidence"] = {"expected_rows": evidence_rows(entry["rows"]),
                                    "actual_rows": evidence_rows(actual),
                                    "expected_total": str(entry["total"]),
                                    "actual_total": str(total), "actual_due": str(due)}
        if (collections.Counter(actual) != collections.Counter(entry["rows"])
                or any(q <= 0 or p < 0 or a < 0 or q*p != a for _, q, p, a in actual)
                or sum(x[3] for x in actual) != entry["total"]
                or total != entry["total"] or due != entry["total"]):
            return "source_mismatch"
        if any(str(a).startswith("[verified by code]") for a in analysis.get("anomalies", [])):
            return "deterministic_anomaly"
    except (KeyError, TypeError, ArithmeticError, ValueError, AttributeError):
        return "invalid_analysis"
    if not isinstance(state.get("emailDraft"), str) or not state["emailDraft"].strip():
        return "missing_report"
    # Separate extraction/reconciliation from draft evidence. Check exact fixture
    # token and decimal total, not full semantic accuracy of arbitrary prose.
    draft = state["emailDraft"]
    key = entry["key"]
    identity = bool(re.search(r"(?<![\w-])" + re.escape(key) + r"(?![\w-])", draft))
    total_present = bool(re.search(r"(?<![\d.])" + re.escape(f"{entry['total']:.2f}") + r"(?![\d.])", draft))
    entry["oracle_evidence"]["draft_identity_present"] = identity
    entry["oracle_evidence"]["draft_total_present"] = total_present
    return "strict_verified" if identity and total_present else "draft_reference_mismatch"

class OracleTests(unittest.TestCase):
    def setUp(self):
        key, _, total, rows = fixture(1, 5)
        self.entry = {"key": key, "total": total, "rows": rows}
        self.state = {"stage": "COMPLETED", "emailSent": False,
                      "reviews": [{"approved": True}], "emailDraft": f"Invoice {key}: USD {total:.2f}",
                      "analysis": {"lineItems": [
                          dict(item=n, quantity=str(q), unitPrice=str(p), amount=str(a))
                          for n, q, p, a in reversed(rows)],
                          "statedTotal": str(total), "statedAmountDue": str(total)}}
    def test_exact_and_reordered(self):
        self.assertEqual(validate(self.state, self.entry), "strict_verified")
    def test_equal_amount_wrong_quantity_and_price(self):
        row = self.state["analysis"]["lineItems"][0]
        row["quantity"] = str(Decimal(row["quantity"]) + 1)
        row["unitPrice"] = row["amount"]
        self.assertEqual(validate(self.state, self.entry), "source_mismatch")
    def test_wrong_name(self):
        self.state["analysis"]["lineItems"][0]["item"] = "Wrong"
        self.assertEqual(validate(self.state, self.entry), "source_mismatch")
    def test_duplicate_and_missing(self):
        rows = self.state["analysis"]["lineItems"]
        rows[0] = copy.deepcopy(rows[1])
        self.assertEqual(validate(self.state, self.entry), "source_mismatch")
    def test_bad_total(self):
        self.state["analysis"]["statedAmountDue"] = "0"
        self.assertEqual(validate(self.state, self.entry), "source_mismatch")
    def test_nonfinite_and_missing_fields(self):
        for value in ["NaN", "Infinity", None, True]:
            with self.subTest(value=value):
                self.state["analysis"]["lineItems"][0]["quantity"] = value
                self.assertEqual(validate(self.state, self.entry), "invalid_analysis")
    def test_no_approved_review(self):
        self.state["reviews"][-1]["approved"] = False
        self.assertEqual(validate(self.state, self.entry), "review_not_approved")
    def test_malformed_review(self):
        self.state["reviews"] = [None]
        self.assertEqual(validate(self.state, self.entry), "review_not_approved")
    def test_failed_is_not_success(self):
        self.state["stage"] = "FAILED"
        self.state["failedStage"] = "REVIEW"
        self.assertEqual(validate(self.state, self.entry), "pipeline_failed_REVIEW")
    def test_email_and_empty_draft(self):
        self.state["emailSent"] = True
        self.assertEqual(validate(self.state, self.entry), "unexpected_email")
        self.state["emailSent"] = False
        self.state["emailDraft"] = ""
        self.assertEqual(validate(self.state, self.entry), "missing_report")
    def test_nonterminal_is_not_success(self):
        self.state["stage"] = "REVIEW"
        self.assertEqual(validate(self.state, self.entry), "not_terminal")

    def test_varied_fixtures(self):
        _, _, _, a = fixture(1, 5)
        _, _, _, b = fixture(2, 5)
        self.assertNotEqual([x[0] for x in a], [x[0] for x in b])
        self.assertNotEqual([x[1] for x in a], [x[1] for x in b])
    def test_draft_binding(self):
        self.state["emailDraft"] = f"Other invoice: USD {self.entry['total']:.2f}"
        self.assertEqual(validate(self.state, self.entry), "draft_reference_mismatch")
        self.state["emailDraft"] = f"Invoice {self.entry['key']}: USD 0.00"
        self.assertEqual(validate(self.state, self.entry), "draft_reference_mismatch")
    def test_negative_control(self):
        self.entry["negative"] = True
        self.assertEqual(validate(self.state, self.entry), "negative_not_rejected_at_review")
        self.state.update(stage="FAILED", failedStage="REVIEW", reviews=[{"approved": False}], emailDraft=None)
        self.assertEqual(validate(self.state, self.entry), "expected_review_rejected")
        self.state["failedStage"] = "ANALYZE"
        self.assertEqual(validate(self.state, self.entry), "negative_not_rejected_at_review")

def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--count", required=True, type=int, choices=[1, 5, 10, 20])
    parser.add_argument("--seconds", type=int, default=3600)
    parser.add_argument("--out", required=True, type=Path)
    args = parser.parse_args()
    target = args.count + 1  # one intentionally inconsistent negative invoice, separately scored
    if not 1 <= args.seconds <= 3600:
        raise ValueError("bounded time budget required")
    if (os.environ.get("PIPELINE_NOTIFICATION_TEST_SINK_ENABLED") != "false"
        or os.environ.get("SPRING_MAIL_HOST") != "127.0.0.1"
        or os.environ.get("SPRING_MAIL_PORT") != "1"
        or os.environ.get("PIPELINE_EXECUTION_WORKERS") != "1"
        or os.environ.get("PIPELINE_EXECUTION_QUEUE_CAPACITY") != "5"
        or os.environ.get("SPRING_AI_OLLAMA_BASE_URL") != "http://127.0.0.1:11434"):
        raise RuntimeError("disposable loopback dry-run, one worker, queue five required")
    args.out.mkdir(parents=True, exist_ok=False)
    start = time.monotonic()
    deadline = start + args.seconds
    pending, seen, results = {}, set(), []
    index = 0
    peak_inflight = 0
    peak_mem = memory_used_kib() or 0
    stopped = False
    def record(entry, result, stage=None):
        result_row = {"fixture": entry["key"], "run_id": entry.get("id"),
                      "expected_review_rejection": entry.get("negative", False),
                      "result": result, "terminal_stage": stage,
                      "elapsed_s": round(time.monotonic() - entry["start"], 3),
                      "observed_stages_s": entry.get("stages", {}),
                      "oracle_evidence": entry.get("oracle_evidence")}
        results.append(result_row)
        with (args.out / "jobs.jsonl").open("a", encoding="utf-8") as f:
            f.write(json.dumps(result_row) + "\n")
        print(json.dumps(result_row), flush=True)
    with tempfile.TemporaryDirectory() as tmp:
        while time.monotonic() < deadline and (pending or (index < target and not stopped)):
            peak_mem = max(peak_mem, memory_used_kib() or 0)
            while len(pending) < 4 and index < target and not stopped and time.monotonic() + 40 < deadline:
                index += 1
                negative = index == target
                key, data, total, rows = fixture(index, args.count, negative)
                entry = {"key": key, "total": total, "rows": rows, "negative": negative, "start": time.monotonic(),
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
            if pending or (index < target and not stopped):
                time.sleep(2)
    for entry in pending.values():
        record(entry, "unfinished_at_deadline_or_stop")
    elapsed = time.monotonic() - start
    counts = collections.Counter(row["result"] for row in results)
    verified = [row["elapsed_s"] for row in results if row["result"] == "strict_verified"]
    positive = [row for row in results if not row["expected_review_rejection"]]
    negative = [row for row in results if row["expected_review_rejection"]]
    summary = {
        "oracle_schema": "strict-source-v2", "target_positive": args.count, "target_negative": 1,
        "attempted_positive": len(positive), "not_attempted_positive": args.count-len(positive),
        "attempted_negative": len(negative), "negative_outcomes": dict(collections.Counter(row["result"] for row in negative)),
        "source_verified_positive": sum(row["result"] in {"strict_verified", "draft_reference_mismatch", "missing_report"} for row in positive),
        "accepted_unique_ids": len(seen), "outcomes": dict(counts), "elapsed_s": round(elapsed, 3),
        "verified_per_min": round(len(verified)*60/elapsed, 3), "verified_p50_s": percentile(verified,.5),
        "verified_p95_s": percentile(verified,.95), "peak_client_inflight": peak_inflight,
        "peak_sampled_host_mem_used_kib": peak_mem, "workers": 1, "queue_capacity": 5,
        "model": os.environ.get("SPRING_AI_OLLAMA_CHAT_MODEL"),
        "note": "Client-observed end-to-end latency including queue/polling; actual service-only, queue-only, token and model-call metrics not instrumented. Peak client in-flight is not active model concurrency. Synthetic standalone EML invoices; real local LLM."
    }
    (args.out / "summary.json").write_text(json.dumps(summary, indent=2) + "\n")
    print(json.dumps(summary), flush=True)
    if len(verified) != args.count or counts["expected_review_rejected"] != 1:
        raise SystemExit(1)

if __name__ == "__main__":
    if sys.argv[1:] == ["--self-test"]:
        unittest.main(argv=[sys.argv[0]], verbosity=2)
    else:
        main()
