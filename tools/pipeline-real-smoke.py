#!/usr/bin/env python3
"""Real local synthetic-receipt acceptance; only for the disposable CI service.

No credentials, arbitrary URLs, real documents, or SMTP. The workflow sets
PIPELINE_NOTIFICATION_TEST_SINK_ENABLED=false and an unused loopback SMTP port.
Failure or review rejection must never count as a successful financial result.
"""
import json
import subprocess
import time
from decimal import Decimal
from pathlib import Path
from email.message import EmailMessage
from tempfile import TemporaryDirectory
from collections import Counter
from uuid import UUID

BASE = "http://127.0.0.1:18080/api/pipeline"
FIXTURE = Path("src/test/resources/contoso-cloud-receipt.eml")

def check(condition, message):
    if not condition:
        raise RuntimeError(message)

def request(*args):
    result = subprocess.run(
        ["curl", "--fail", "--silent", "--show-error", "--noproxy", "*",
         "--max-time", "30", *args],
        check=True, capture_output=True, timeout=35)
    return json.loads(result.stdout, parse_float=Decimal)

def receipt():
    import os
    check(os.environ.get("PIPELINE_NOTIFICATION_TEST_SINK_ENABLED") == "false",
          "Explicit dry-run environment required")
    check(os.environ.get("SPRING_MAIL_HOST") == "127.0.0.1"
          and os.environ.get("SPRING_MAIL_PORT") == "1", "Inert SMTP configuration required")
    started = time.monotonic()
    run_id = str(UUID(request("-F", f"file=@{FIXTURE}", BASE + "/run")["id"]))
    deadline = started + 720
    while time.monotonic() < deadline:
        state = request(BASE + "/runs/" + run_id)
        check(str(state["id"]) == run_id, "Run identity changed")
        check(state["emailSent"] is False, "Unexpected email delivery")
        if state["stage"] in ("COMPLETED", "FAILED"):
            break
        time.sleep(2)
    else:
        raise RuntimeError("Pipeline did not reach a terminal stage within 720 s")
    if state["stage"] != "COMPLETED":
        raise RuntimeError(f"Real receipt failed closed: {state.get('failedStage')}; no success claim")
    check(state["reviews"] and state["reviews"][-1]["approved"] is True,
          "Final review must approve")
    analysis = state["analysis"]
    check(Decimal(str(analysis["statedTotal"])) == Decimal("23.42"), "Incorrect total")
    amounts = sorted(Decimal(str(item["amount"])) for item in analysis["lineItems"])
    expected = sorted(map(Decimal, ("1.92", "2.00", "6.00", "2.40", "11.10")))
    check(amounts == expected, "Missing, duplicated or incorrect extracted line amounts")
    check(sum(amounts) == Decimal("23.42"), "Exact reconciliation failed")
    check(bool(state.get("emailDraft", "").strip()), "No draft generated")
    check(state["emailSent"] is False, "Expected dry run")
    print(f"PASS: real multi-agent receipt, 5 line amounts, total USD 23.42, approved review, draft only; elapsed={time.monotonic()-started:.3f}s")

def structured_invoice():
    # Same schema as the overnight workload, but one bounded positive case.
    # A failed REVIEW is safe, not an acceptance pass.
    expected = Counter([
        ("Storage", Decimal("2"), Decimal("1.25"), Decimal("2.50")),
        ("Network", Decimal("3"), Decimal("0.80"), Decimal("2.40")),
        ("Compute", Decimal("4"), Decimal("1.25"), Decimal("5.00")),
        ("Support", Decimal("1"), Decimal("2.10"), Decimal("2.10")),
        ("Backup", Decimal("2"), Decimal("1.75"), Decimal("3.50")),
    ])
    total = sum(row[3] * n for row, n in expected.items())
    msg = EmailMessage()
    msg["From"] = "billing@example.invalid"
    msg["To"] = "accounts@example.invalid"
    msg["Subject"] = "Synthetic invoice source-check-ci"
    msg["Message-ID"] = "<source-check-ci@example.invalid>"
    body = ["Synthetic invoice source-check-ci", "Currency: USD",
            "Item | Quantity | Unit price | Amount"]
    body += [" | ".join(map(str, row)) for row in expected.elements()]
    body += ["Tax: 0.00", f"Total: {total}", f"Amount due: {total}"]
    msg.set_content("\n".join(body))
    started = time.monotonic()
    with TemporaryDirectory() as temp:
        fixture = Path(temp) / "source-check-ci.eml"
        fixture.write_bytes(msg.as_bytes())
        run_id = str(UUID(request("-F", f"file=@{fixture}", BASE + "/run")["id"]))
    while time.monotonic() - started < 720:
        state = request(BASE + "/runs/" + run_id)
        check(str(state["id"]) == run_id, "Run identity changed")
        check(state["emailSent"] is False, "Unexpected email delivery")
        if state["stage"] in ("COMPLETED", "FAILED"):
            break
        time.sleep(2)
    else:
        raise RuntimeError("Structured invoice acceptance deadline")
    # Log only the explicit synthetic CI fixture's terminal evidence, never raw
    # prompts, arbitrary document content or the complete application state.
    analysis_evidence = state.get("analysis") or {}
    def bounded(value):
        return str(value)[:512]
    evidence = {
        "run_id": run_id, "stage": state.get("stage"),
        "failed_stage": state.get("failedStage"),
        "error": bounded(state.get("error")),
        "reviews": [
            {k: bounded(v) for k, v in review.items()
             if k in ("approved", "reason", "feedback", "issues", "comments", "critique")}
            for review in (state.get("reviews") or [])[:5]
        ],
        "expected": [list(map(str, row)) for row in expected.elements()],
        "actual": [{k: bounded(item.get(k)) for k in ("item", "quantity", "unitPrice", "amount")}
                   for item in (analysis_evidence.get("lineItems") or [])[:100]],
        "expected_total": str(total),
        "actual_total": bounded(analysis_evidence.get("statedTotal")),
        "actual_due": bounded(analysis_evidence.get("statedAmountDue")),
        "draft_present": bool((state.get("emailDraft") or "").strip()),
        "email_sent": state.get("emailSent"),
        "elapsed_seconds": round(time.monotonic()-started, 3),
    }
    print("STRUCTURED_SYNTHETIC_EVIDENCE " + json.dumps(evidence, ensure_ascii=True), flush=True)
    check(state["stage"] == "COMPLETED", "Structured invoice did not pass final review")
    check(state["reviews"] and state["reviews"][-1]["approved"] is True, "Review missing")
    analysis = state["analysis"]
    actual = Counter((item["item"].strip(), Decimal(str(item["quantity"])),
                      Decimal(str(item["unitPrice"])), Decimal(str(item["amount"])))
                     for item in analysis["lineItems"])
    check(actual == expected, "Structured invoice source mismatch")
    check(Decimal(str(analysis["statedTotal"])) == total, "Wrong total")
    check(Decimal(str(analysis["statedAmountDue"])) == total, "Wrong amount due")
    check(bool(state.get("emailDraft", "").strip()), "Missing report draft")
    print(f"PASS: structured real-model invoice, exact item/quantity/price/amount multiset, totals and review, no email; elapsed={time.monotonic()-started:.3f}s")

if __name__ == "__main__":
    receipt()
    structured_invoice()
