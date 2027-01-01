#!/usr/bin/env python3
"""Real disposable PostgreSQL checkpoint payload contract, not LLM E2E."""
import subprocess
import time

DB = "pipeline_checkpoint_ci"
CMD = ["docker", "exec", "-i", "pipeline-ci-postgres", "psql",
       "-X", "-qAt", "-v", "ON_ERROR_STOP=1", "-U", "pipeline_ci", "-d", DB]
BATCH = "40000000-0000-0000-0000-000000000001"
JOB = "40000000-0000-0000-0000-000000000002"
CONFIG = "c" * 64

def sql(query, expected_error=None):
    result = subprocess.run(CMD, input=query + "\n", text=True, capture_output=True, timeout=60)
    if expected_error:
        assert result.returncode != 0 and expected_error in result.stderr, result
        return None
    assert result.returncode == 0, result.stderr
    return result.stdout.strip()

def save(fence, seq, value, expected_error=None):
    # Only synthetic constants, never untrusted SQL input.
    payload = f"convert_to('{value}','UTF8')"
    return sql(f"select pipeline_batch_save_checkpoint('{JOB}',{fence},{seq},"
               f"{payload},encode(sha256({payload}),'hex'))", expected_error)

def read(fence):
    return sql(f"select coalesce(convert_from(pipeline_batch_read_checkpoint('{JOB}',{fence}),"
               "'UTF8'),'<absent>')")

def claim(seconds):
    return sql(f"select id || ':' || fence from pipeline_batch_claim('{CONFIG}',{seconds})")

def main():
    assert sql("select current_database()") == DB
    assert sql("select count(*) from pipeline_job") == "0"
    assert sql(f"select pipeline_batch_create('{BATCH}',1,'{CONFIG}',3)") == BATCH
    payload = "convert_to('synthetic invoice','UTF8')"
    assert sql(f"select pipeline_batch_put('{BATCH}',1,'{JOB}',{payload},"
               f"encode(sha256({payload}),'hex'))") == JOB
    assert sql(f"select pipeline_batch_seal('{BATCH}')") == "1"
    assert claim(10) == JOB + ":1"
    assert read(1) == "<absent>"
    assert save(1, 2, "skipped") == "f"
    assert save(1, 1, "stage-one") == "t"
    assert save(1, 1, "stage-one") == "t"
    assert save(1, 1, "conflicting") == "f"
    assert read(1) == "stage-one"
    assert sql("select used_bytes from pipeline_checkpoint_budget") == str(len("stage-one"))
    # Simulate real worker loss by ceasing renewals; no replacement worker
    # receives authority before PostgreSQL's lease deadline.
    time.sleep(10.5)
    assert save(1, 2, "stale") == "f"
    assert read(1) == "<absent>"
    assert claim(60) == JOB + ":2"
    assert read(2) == "stage-one"
    assert save(1, 2, "stale") == "f"
    sql("update pipeline_checkpoint_budget set max_bytes=used_bytes where singleton")
    assert save(2, 2, "larger-stage-two", "quota exhausted") is None
    assert read(2) == "stage-one"
    assert sql(f"select checkpoint_seq from pipeline_job where id='{JOB}'") == "1"
    sql("update pipeline_checkpoint_budget set max_bytes=268435456 where singleton")
    assert save(2, 2, "stage-two") == "t"
    assert read(2) == "stage-two"
    assert sql("select count(*) from pipeline_batch_checkpoint") == "1"
    assert sql("select used_bytes from pipeline_checkpoint_budget") == str(len("stage-two"))
    assert sql(f"select pipeline_job_finish('{JOB}',2,2,'RESULT_RECORDED',"
               f"{payload},encode(sha256({payload}),'hex'))") == "t"
    assert read(2) == "<absent>"
    assert save(2, 3, "terminal") == "f"
    assert claim(60) == ""
    print("PASS: actual PostgreSQL atomic checkpoint payload/pointer, replay, lease loss/reclaim, quota rollback and terminal fencing; no LLM claim")

if __name__ == "__main__":
    main()
