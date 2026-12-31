"""Real PostgreSQL fair dispatch contract; no LLM throughput claim."""
from concurrent.futures import ThreadPoolExecutor
import subprocess
import time

DB = "pipeline_dispatch_ci"
CMD = ["docker", "exec", "-i", "pipeline-ci-postgres", "psql",
       "-X", "-qAt", "-v", "ON_ERROR_STOP=1", "-U", "pipeline_ci", "-d", DB]
CONFIG = "b" * 64

def sql(query):
    r = subprocess.run(CMD, input=query + "\n", text=True, capture_output=True, timeout=60)
    assert r.returncode == 0, r.stderr
    return r.stdout.strip()

def uid(n):
    return f"20000000-0000-0000-0000-{n:012d}"

def batch(n, count, offset, config=CONFIG):
    assert sql(f"select pipeline_batch_create('{uid(n)}',{count},'{config}',3)") == uid(n)
    for first in range(1, count+1, 100):
        last = min(first+99,count)
        payload = f"convert_to('Synthetic invoice {n}:' || i,'UTF8')"
        job = f"('20000000-0000-0000-0000-' || lpad(({offset}+i)::text,12,'0'))::uuid"
        assert sql(f"""select count(pipeline_batch_put('{uid(n)}',i,{job},
          {payload},encode(sha256({payload}),'hex'))) from generate_series({first},{last}) i""") == str(last-first+1)
    assert sql(f"select pipeline_batch_seal('{uid(n)}')") == str(count)

def claim(seconds=60,config=CONFIG):
    return sql(f"select id || ':' || fence from pipeline_batch_claim('{config}',{seconds})")

def retry(job):
    ident,fence = job.split(":")
    assert sql(f"select pipeline_job_retry('{ident}',{fence},0)") == "t"

def main():
    assert sql("select current_database()") == DB
    assert sql("select count(*) from pipeline_job") == "0"
    batch(1,1000,10000)
    batch(2,5000,20000)
    batch(3,1,30000,"c"*64)
    assert sql("select count(*) from pipeline_job_claim(60)") == "0"
    assert claim(config="d"*64) == ""
    # One active lease; a full window defers without changing queued jobs.
    a = claim()
    assert a == uid(10001)+":1", a
    assert claim() == ""
    assert sql("select sum(queued) from pipeline_batch_progress") == "6000"
    retry(a)
    b = claim()
    assert b == uid(20001)+":1", b
    retry(b)
    # Real concurrent connections cannot oversubscribe the persisted lease window.
    sql("update pipeline_dispatch_budget set max_active=4 where singleton")
    with ThreadPoolExecutor(max_workers=8) as pool:
        leases = list(filter(None,pool.map(lambda _: claim(), range(8))))
    assert len(leases) == 4 and len(set(leases)) == 4, leases
    assert sum(x.startswith("20000000-0000-0000-0000-00000001") for x in leases) == 2, leases
    assert sql("select sum(leased) from pipeline_batch_progress") == "4"
    # Shrink safely: outstanding leases drain rather than being revoked.
    sql("update pipeline_dispatch_budget set max_active=1 where singleton")
    assert claim() == ""
    for lease in leases:
        retry(lease)
    # Isolate a config with a single job: real lease expiry and reclaim.
    first = claim(1, "c"*64)
    assert first == uid(30001)+":1", first
    time.sleep(1.2)
    second = claim(60, "c"*64)
    assert second == uid(30001)+":2", second
    assert sql(f"select pipeline_batch_read_input('{uid(30001)}',1) is null") == "t"
    assert sql(f"select pipeline_batch_read_input('{uid(30001)}',2) is not null") == "t"
    assert sql(f"select pipeline_job_retry('{uid(30001)}',1,0)") == "f"
    retry(second)
    assert sql("select count(*) from pipeline_job") == "6001"
    assert sql("select sum(queued) from pipeline_batch_progress") == "6001"
    print("PASS: real PostgreSQL 1000/5000 backlog, fair claims, concurrent window, shrink/defer, config fencing, expiry/reclaim; no inference performed")

if __name__ == "__main__":
    main()
