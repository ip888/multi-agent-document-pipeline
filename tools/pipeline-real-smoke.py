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

class UnsettledRun(RuntimeError):
    """Cannot establish that the submitted job is terminal; don't start another."""


def await_terminal(fixture, label, started):
    # A submission or poll failure may leave actual inference running.
    try:
        run_id = str(UUID(request("-F", f"file=@{fixture}", BASE + "/run")["id"]))
        deadline = started + 720
        while time.monotonic() < deadline:
            state = request(BASE + "/runs/" + run_id)
            check(str(state["id"]) == run_id, "Run identity changed")
            check(state["emailSent"] is False, "Unexpected email delivery")
            if state["stage"] in ("COMPLETED", "FAILED"):
                return state
            time.sleep(2)
    except Exception as exc:
        raise UnsettledRun(f"{label}: submission/poll or safety check failed ({type(exc).__name__})") from exc
    raise UnsettledRun(f"{label}: terminal state not observed within 720 s")


def terminal_evidence(label, state, expected, total, started):
    # Only the explicit generated/checked-in synthetic cases in this disposable
    # CI service. Do not log raw documents, prompts, headers or report bodies.
    def bounded(value):
        return str(value)[:512]
    analysis = state.get("analysis") or {}
    print("SYNTHETIC_TERMINAL_EVIDENCE " + json.dumps({
        "case": label, "id": state.get("id"), "stage": state.get("stage"),
        "failed_stage": state.get("failedStage"),
        "reviews": [{k: bounded(v) for k, v in review.items()
                     if k in ("approved", "verification", "issues")}
                    for review in (state.get("reviews") or [])[:5]],
        "expected": [list(map(str, row)) for row in expected.elements()],
        "actual": [{k: bounded(item.get(k)) for k in ("item", "quantity", "unitPrice", "amount")}
                   for item in (analysis.get("lineItems") or [])[:100]],
        "expected_total": str(total),
        "actual_total": bounded(analysis.get("statedTotal")),
        "source_stated_amount_due": bounded(analysis.get("statedAmountDue")),
        "paid_receipt_evidence": {k: bounded(v) for k, v in
                                  (state.get("paidReceiptEvidence") or {}).items()
                                  if k in ("invoiceId", "receiptId", "currency", "sourceStatedAmountPaid",
                                           "historicalInvoiceAmountDue", "currentPayableStatus",
                                           "paymentActionAllowed")},
        "draft_present": bool((state.get("emailDraft") or "").strip()),
        "email_sent": state.get("emailSent"),
        "elapsed_seconds": round(time.monotonic() - started, 3),
    }, ensure_ascii=True), flush=True)


def receipt():
    import os
    check(os.environ.get("PIPELINE_NOTIFICATION_TEST_SINK_ENABLED") == "false",
          "Explicit dry-run environment required")
    check(os.environ.get("SPRING_MAIL_HOST") == "127.0.0.1"
          and os.environ.get("SPRING_MAIL_PORT") == "1", "Inert SMTP configuration required")
    started = time.monotonic()
    expected_rows = Counter((name, Decimal(qty), Decimal(price), Decimal(amount))
                            for name, qty, price, amount in (
        ("Shared CPU VM shared-1x-256mb", "720", "0.002670", "1.92"),
        ("Dedicated IPv4 address", "1", "2.00", "2.00"),
        ("Volume storage", "40", "0.15", "6.00"),
        ("Outbound data transfer (North America)", "120", "0.02", "2.40"),
        ("Performance VM performance-2x", "100000", "0.000111", "11.10"),
    ))
    state = await_terminal(FIXTURE, "receipt", started)
    terminal_evidence("receipt", state, expected_rows, Decimal("23.42"), started)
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
    actual_rows = Counter((" ".join(item["item"].split()), Decimal(str(item["quantity"])),
                           Decimal(str(item["unitPrice"])), Decimal(str(item["amount"])))
                          for item in analysis["lineItems"])
    check(actual_rows == expected_rows, "Receipt source tuple mismatch")
    check(Decimal(str(analysis["statedAmountDue"])) == Decimal("23.42"), "Incorrect historical invoice due")
    evidence = state.get("paidReceiptEvidence") or {}
    check(evidence.get("invoiceId") == "CC8F3K2Q-0008" and evidence.get("receiptId") == "4100-2291",
          "Incorrect source payment references")
    check(evidence.get("currency") == "USD", "Incorrect payment currency")
    check(Decimal(str(evidence.get("sourceStatedAmountPaid"))) == Decimal("23.42"), "Incorrect source payment")
    check(Decimal(str(evidence.get("historicalInvoiceAmountDue"))) == Decimal("23.42"), "Incorrect historical due evidence")
    check(evidence.get("currentPayableStatus") == "UNVERIFIED"
          and evidence.get("paymentActionAllowed") is False, "Unexpected payment authorization")
    draft = state.get("emailDraft") or ""
    check("states amount paid: USD 23.42" in draft, "Missing verified receipt payment evidence")
    check("Original invoice amount due (historical): USD 23.42" in draft, "Historical due not distinguished")
    check("Current ledger balance has not been verified" in draft, "Unverified ledger balance")
    check("Do not initiate another payment" in draft, "Missing duplicate payment guard")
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
        state = await_terminal(fixture, "structured_invoice", started)
    terminal_evidence("structured_invoice", state, expected, total, started)
    check(state["stage"] == "COMPLETED", "Structured invoice did not pass final review")
    check(state["reviews"] and state["reviews"][-1]["approved"] is True, "Review missing")
    analysis = state["analysis"]
    actual = Counter((item["item"].strip(), Decimal(str(item["quantity"])),
                      Decimal(str(item["unitPrice"])), Decimal(str(item["amount"])))
                     for item in analysis["lineItems"])
    check(actual == expected, "Structured invoice source mismatch")
    check(Decimal(str(analysis["statedTotal"])) == total, "Wrong total")
    check(Decimal(str(analysis["statedAmountDue"])) == total, "Wrong amount due")
    check(state.get("paidReceiptEvidence") is None, "Invoice must not claim receipt payment evidence")
    check(bool(state.get("emailDraft", "").strip()), "Missing report draft")
    print(f"PASS: structured real-model invoice, exact item/quantity/price/amount multiset, totals and review, no email; elapsed={time.monotonic()-started:.3f}s")

if __name__ == "__main__":
    import os
    check(os.environ.get("PIPELINE_NOTIFICATION_TEST_SINK_ENABLED") == "false",
          "Explicit dry-run environment required")
    check(os.environ.get("SPRING_MAIL_HOST") == "127.0.0.1"
          and os.environ.get("SPRING_MAIL_PORT") == "1", "Inert SMTP configuration required")
    outcomes = {}
    unsettled = False
    for label, case in (("receipt", receipt), ("structured_invoice", structured_invoice)):
        if unsettled:
            outcomes[label] = "NOT_RUN_PREVIOUS_JOB_UNSETTLED"
            continue
        try:
            case()
            outcomes[label] = "PASS"
        except UnsettledRun as exc:
            outcomes[label] = "FAIL_UNSETTLED"
            unsettled = True
            print(f"FAIL {label}: {exc}", flush=True)
        except Exception as exc:
            outcomes[label] = "FAIL"
            print(f"FAIL {label}: {type(exc).__name__}: {str(exc)[:512]}", flush=True)
    print("SYNTHETIC_CASE_OUTCOMES " + json.dumps(outcomes), flush=True)
    if any(result != "PASS" for result in outcomes.values()):
        raise SystemExit(1)
