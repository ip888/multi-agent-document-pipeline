"""Real PostgreSQL admission contract, not LLM throughput acceptance.

Only the disposable CI database is used. 1,000/5,000 small distinct input
artifacts exercise durable storage and atomic queue admission, not inference.
"""
import concurrent.futures
import subprocess
import time

DB = "pipeline_batch_ci"
CMD = ["docker", "exec", "-i", "pipeline-ci-postgres", "psql",
       "-X", "-qAt", "-v", "ON_ERROR_STOP=1", "-U", "pipeline_ci", "-d", DB]
HASH = "a" * 64

def sql(statement, error=None):
    r = subprocess.run(CMD, input=statement + "\n", text=True,
                       capture_output=True, timeout=60)
    if error:
        assert r.returncode != 0 and error in r.stderr, r.stderr
    else:
        assert r.returncode == 0, r.stderr
    return r.stdout.strip()

def uid(n):
    return f"10000000-0000-0000-0000-{n:012d}"

def create(n, count):
    return sql(f"select pipeline_batch_create('{uid(n)}',{count},'{HASH}',3);")

def put(batch, ordinal, job, payload="synthetic input"):
    data = f"convert_to('{payload}','UTF8')"
    return f"select pipeline_batch_put('{uid(batch)}',{ordinal},'{uid(job)}',{data},encode(sha256({data}),'hex'));"

def seal(batch):
    return f"select pipeline_batch_seal('{uid(batch)}');"

def main():
    assert sql("select current_database();") == DB
    assert sql("select count(*) from pipeline_batch;") == "0"
    assert create(1, 2) == uid(1)
    assert create(1, 2) == uid(1)
    sql(f"select pipeline_batch_create('{uid(1)}',3,'{HASH}',3);", "manifest conflict")
    sql(seal(1), "upload incomplete")
    with concurrent.futures.ThreadPoolExecutor(max_workers=2) as executor:
        replays = list(executor.map(sql, [put(1, 1, 101), put(1, 1, 101)]))
    assert replays == [uid(101), uid(101)]
    assert sql("select received_documents from pipeline_batch;") == "1"
    sql(put(1, 1, 101, "different"), "replay conflict")
    sql(f"select pipeline_batch_put('{uid(1)}',2,'{uid(102)}',convert_to('x','UTF8'),'{HASH}');", "digest invalid")
    assert sql("select count(*) from pipeline_job;") == "0"
    assert sql(put(1, 2, 102)) == uid(102)
    assert sql(seal(1)) == "2"
    assert sql(seal(1)) == "2"
    assert sql(put(1, 1, 101)) == uid(101)
    assert sql("select count(*) from pipeline_job;") == "2"
    assert sql("select id || ':' || fence from pipeline_job_claim(60);") == uid(101) + ":1"
    assert sql(f"select pipeline_batch_read_input('{uid(101)}',0) is null;") == "t"
    assert sql(f"select convert_from(pipeline_batch_read_input('{uid(101)}',1),'UTF8');") == "synthetic input"
    assert sql(f"select pipeline_batch_read_input('{uid(102)}',1) is null;") == "t"

    # Check a real transaction rollback when a staged job collides with V2.
    assert create(2, 1) == uid(2)
    assert sql(put(2, 1, 201)) == uid(201)
    sql(f"select pipeline_job_enqueue('{uid(201)}','{uid(201)}','{uid(201)}','{HASH}','{HASH}',3);")
    sql(seal(2), "duplicate key")
    assert sql(f"select status from pipeline_batch where id='{uid(2)}';") == "OPEN"
    assert sql("select count(*) from pipeline_job;") == "3"

    # Submit bounded chunks to PostgreSQL, not 5,000 active worker threads.
    for batch, count, offset in [(3, 1000, 10000), (4, 5000, 20000)]:
        start = time.monotonic()
        assert create(batch, count) == uid(batch)
        for first in range(1, count+1, 100):
            last = min(count, first+99)
            data = f"convert_to('Synthetic batch {batch} document ' || i,'UTF8')"
            key = f"('10000000-0000-0000-0000-' || lpad(({offset}+i)::text,12,'0'))::uuid"
            assert sql(f"""select count(pipeline_batch_put('{uid(batch)}',i,{key},
                {data},encode(sha256({data}),'hex'))) from generate_series({first},{last}) i;""") == str(last-first+1)
        assert sql(f"select count(*) from pipeline_job j join pipeline_batch_item i on j.id=i.job_id where i.batch_id='{uid(batch)}';") == "0"
        assert sql(seal(batch)) == str(count)
        assert sql(seal(batch)) == str(count)
        assert sql(f"select count(*) from pipeline_job j join pipeline_batch_item i on j.id=i.job_id where i.batch_id='{uid(batch)}' and j.status='QUEUED';") == str(count)
        print(f"PASS: {count} distinct artifacts durably admitted in chunks, sealed once, elapsed={time.monotonic()-start:.3f}s (storage only)")
    assert sql("select used_documents from pipeline_batch_budget;") == "6003"
    assert sql("select used_bytes=(select sum(octet_length(payload)) from pipeline_batch_item) from pipeline_batch_budget;") == "t"
    # Real configured quota exhaustion; accepted documents remain intact.
    sql("update pipeline_batch_budget set max_documents=used_documents where singleton;")
    sql(f"select pipeline_batch_create('{uid(5)}',1,'{HASH}',3);", "storage quota exhausted")
    assert create(4, 5000) == uid(4)
    assert sql("select count(*) from pipeline_batch;") == "4"
    assert sql("select count(*) from pipeline_job;") == "6003"
    print("PASS: real PostgreSQL replay, digest, fencing, quota and atomic seal contract; no LLM test claimed")

if __name__ == "__main__":
    main()
