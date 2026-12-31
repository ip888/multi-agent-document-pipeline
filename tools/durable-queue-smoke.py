"""Real PostgreSQL storage contract on a disposable, CI-only Docker database.

The application is not connected to this queue. No model or notification calls.
Run only against the CI container; never point at a customer database.
"""
import select
import subprocess

DB = "pipeline_queue_ci"
CMD = ["docker", "exec", "-i", "pipeline-ci-postgres", "psql",
       "-X", "-qAt", "-v", "ON_ERROR_STOP=1", "-U", "pipeline_ci", "-d", DB]
HASH = "a" * 64
OTHER_HASH = "b" * 64
def uuid(n):
    return f"00000000-0000-0000-0000-{n:012d}"

def sql(statement, *, expect_error=False):
    result = subprocess.run(CMD, input=statement + "\n", text=True,
                            capture_output=True, timeout=20)
    if expect_error:
        assert result.returncode != 0 and "idempotency key reused" in result.stderr, result.stderr
    else:
        assert result.returncode == 0, result.stderr
    return result.stdout.strip()

def enqueue(i, key, ref, attempts=3, digest=HASH):
    return (f"select pipeline_job_enqueue('{uuid(i)}','{uuid(key)}',"
            f"'{uuid(ref)}','{digest}','{HASH}',{attempts});")

def claim():
    return sql("select id || ':' || fence from pipeline_job_claim(60);")

def checkpoint(i, fence, seq, ref, digest=HASH):
    return sql(f"select pipeline_job_checkpoint('{uuid(i)}',{fence},{seq},'{uuid(ref)}','{digest}');")

def renew(i, fence, seconds):
    return sql(f"select pipeline_job_renew('{uuid(i)}',{fence},{seconds});")

def retry(i, fence, delay):
    return sql(f"select pipeline_job_retry('{uuid(i)}',{fence},{delay});")

def expire(i):
    # Fixture-only clock manipulation, not a worker operation.
    sql(f"update pipeline_job set lease_until=clock_timestamp()-interval '1 second' where id='{uuid(i)}';")

def main():
    assert sql("select current_database();") == DB
    assert sql("select count(*) from pipeline_job;") == "0"
    assert sql(enqueue(1, 101, 201)) == uuid(1)
    assert sql(enqueue(2, 101, 201)) == uuid(1)
    sql(enqueue(3, 101, 201, digest=OTHER_HASH), expect_error=True)
    assert sql("select count(*) from pipeline_job;") == "1"
    assert claim() == uuid(1) + ":1"
    assert renew(1, 0, 120) == "f"
    assert renew(1, 1, 120) == "t"
    assert sql(f"select lease_until > clock_timestamp()+interval '90 seconds' from pipeline_job where id='{uuid(1)}';") == "t"
    assert renew(1, 1, 1) == "t"
    assert sql(f"select lease_until > clock_timestamp()+interval '90 seconds' from pipeline_job where id='{uuid(1)}';") == "t"
    assert checkpoint(1, 1, 1, 301) == "t"
    assert checkpoint(1, 1, 1, 301) == "t"
    assert checkpoint(1, 1, 1, 302) == "f"
    assert checkpoint(1, 1, 3, 303) == "f"
    expire(1)
    assert renew(1, 1, 120) == "f"
    assert checkpoint(1, 1, 2, 302) == "f"
    assert retry(1, 1, 0) == "f"
    assert claim() == uuid(1) + ":2"
    assert renew(1, 1, 120) == "f"
    assert renew(1, 2, 120) == "t"
    assert sql(f"select checkpoint_seq from pipeline_job where id='{uuid(1)}';") == "1"
    assert checkpoint(1, 1, 2, 302) == "f"
    assert checkpoint(1, 2, 2, 302) == "t"
    assert retry(1, 2, 30) == "t"
    assert claim() == ""
    sql(f"update pipeline_job set available_at=clock_timestamp()-interval '1 second' where id='{uuid(1)}';")
    assert claim() == uuid(1) + ":3"
    expire(1)
    assert claim() == ""
    assert sql("select pipeline_job_reap(1);") == "1"
    assert sql("select pipeline_job_reap(1);") == "0"
    assert sql(f"select status from pipeline_job where id='{uuid(1)}';") == "DEAD"
    assert renew(1, 3, 60) == "f"
    # Different connections: a transaction holds the first claim open.
    assert sql(enqueue(4, 104, 204, attempts=1)) == uuid(4)
    assert sql(enqueue(5, 105, 205, attempts=1)) == uuid(5)
    holder = subprocess.Popen(CMD, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                              stderr=subprocess.STDOUT, text=True)
    try:
        holder.stdin.write("begin;\nselect id || ':' || fence from pipeline_job_claim(60);\n")
        holder.stdin.flush()
        ready, _, _ = select.select([holder.stdout], [], [], 10)
        assert ready, "first transaction did not acquire claim"
        assert holder.stdout.readline().strip() == uuid(4) + ":1"
        # Must return without waiting for the first row lock.
        assert claim() == uuid(5) + ":1"
        holder.stdin.write("commit;\n\\q\n")
        holder.stdin.flush()
        assert holder.wait(timeout=10) == 0
    finally:
        if holder.poll() is None:
            holder.kill()
            holder.wait(timeout=10)
        holder.stdin.close()
        holder.stdout.close()
    assert claim() == ""
    assert renew(999, 1, 60) == "f"
    assert retry(4, 1, 0) == "t"
    assert retry(5, 1, 0) == "t"
    assert sql("select count(*) from pipeline_job where status='DEAD';") == "3"
    assert sql("select count(*) from pipeline_job where status='LEASED';") == "0"
    print("PASS: real PostgreSQL idempotency, bounded retries, checkpoint replay, stale fence, bounded heartbeat renewal, expired lease and concurrent SKIP LOCKED claims")

if __name__ == "__main__":
    main()
