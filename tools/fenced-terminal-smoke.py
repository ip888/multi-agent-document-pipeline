#!/usr/bin/env python3
"""Real disposable PostgreSQL terminal contract. No LLM or mock; not E2E."""
from concurrent.futures import ThreadPoolExecutor
import subprocess
import time

DB = "pipeline_terminal_ci"
CMD = ["docker", "exec", "-i", "pipeline-ci-postgres", "psql",
       "-X", "-qAt", "-v", "ON_ERROR_STOP=1", "-U", "pipeline_ci", "-d", DB]
CONFIG = "b" * 64
def sql(query, expected_error=None):
    result = subprocess.run(CMD, input=query+"\n", text=True, capture_output=True, timeout=60)
    if expected_error:
        assert result.returncode != 0 and expected_error in result.stderr, result
        return
    assert result.returncode == 0, result.stderr
    return result.stdout.strip()

def uid(n):
    return f"30000000-0000-0000-0000-{n:012d}"

def finish(n, fence, seq, kind, value="synthetic result", expected_error=None):
    # Only hardcoded synthetic literals are passed here.
    payload = f"convert_to('{value}','UTF8')"
    return sql(f"select pipeline_job_finish('{uid(n)}',{fence},{seq},'{kind}',"
               f"{payload},encode(sha256({payload}),'hex'))", expected_error)

def main():
    assert sql("select current_database()") == DB
    assert sql("select count(*) from pipeline_job") == "0"
    def batch(n, first, last):
        count = last-first+1
        assert sql(f"select pipeline_batch_create('{uid(n)}',{count},'{CONFIG}',3)") == uid(n)
        for i in range(first,last+1):
            payload = f"convert_to('Synthetic invoice {i}','UTF8')"
            assert sql(f"select pipeline_batch_put('{uid(n)}',{i-first+1},'{uid(100+i)}',"
                       f"{payload},encode(sha256({payload}),'hex'))") == uid(100+i)
        assert sql(f"select pipeline_batch_seal('{uid(n)}')") == str(count)
    # Isolate the expiring job so normal FIFO ordering cannot pick a different job.
    batch(1,1,1)
    # Expired worker must not persist a result even before reclaim.
    def claim(seconds):
        return sql(f"select id || ':' || fence from pipeline_batch_claim('{CONFIG}',{seconds})")
    assert claim(1) == uid(101)+":1"
    time.sleep(1.2)
    assert finish(101,1,0,"PROCESSING_FAILED") == "f"
    assert claim(60) == uid(101)+":2"
    assert finish(101,1,0,"PROCESSING_FAILED") == "f"
    assert finish(101,2,0,"RESULT_RECORDED",expected_error="requires a checkpoint") is None
    assert sql(f"select pipeline_job_checkpoint('{uid(101)}',2,1,'{uid(900)}','{'a'*64}')") == "t"
    assert finish(101,2,0,"PROCESSING_FAILED") == "f"
    # Concurrent identical terminal commits debit storage once.
    with ThreadPoolExecutor(max_workers=4) as pool:
        assert list(pool.map(lambda _: finish(101,2,1,"RESULT_RECORDED"),range(4))) == ["t"]*4
    assert finish(101,1,1,"RESULT_RECORDED") == "f"
    assert finish(101,2,1,"RESULT_RECORDED","conflicting result") == "f"
    assert sql("select count(*) from pipeline_job_result") == "1"
    assert sql("select used_bytes from pipeline_result_budget") == str(len("synthetic result"))
    batch(2,2,4)
    assert claim(60) == uid(102)+":1"
    sql("update pipeline_result_budget set max_bytes=used_bytes where singleton")
    assert finish(102,1,0,"REVIEW_REJECTED",expected_error="quota exhausted") is None
    assert sql(f"select status from pipeline_job where id='{uid(102)}'") == "LEASED"
    assert sql("select count(*) from pipeline_job_result") == "1"
    sql("update pipeline_result_budget set max_bytes=268435456 where singleton")
    assert finish(102,1,0,"REVIEW_REJECTED") == "t"
    assert claim(60) == uid(103)+":1"
    assert finish(103,1,0,"CANCELLED") == "t"
    assert claim(60) == uid(104)+":1"
    assert finish(104,1,0,"PROCESSING_FAILED") == "t"
    assert claim(60) == ""
    assert sql("select count(*) from pipeline_job where status='FINISHED' and lease_until is null") == "4"
    assert sql("select sum(recorded) || ':' || sum(review_rejected) || ':' || sum(processing_failed) || ':' || sum(cancelled) "
               "from pipeline_batch_terminal_progress") == "1:1:1:1"
    assert sql("select used_bytes from pipeline_result_budget") == str(4*len("synthetic result"))
    assert sql(f"select pipeline_batch_seal('{uid(1)}')") == "1"
    assert sql(f"select pipeline_batch_seal('{uid(2)}')") == "3"
    assert sql("select count(*) from pipeline_job_result") == "4"
    print("PASS: real PostgreSQL fenced terminal storage, expired/stale rejection, concurrent replay, quota rollback, dispositions and reseal; no inference or financial success claim")

if __name__ == "__main__":
    main()
