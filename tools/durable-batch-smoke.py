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
    # Release only unsealed reservations, including the unsealable collision.
    def abort(batch, idle="NULL"):
        return f"select pipeline_batch_abort('{uid(batch)}',{idle});"
    assert sql(abort(4)) == "f"
    assert sql(abort(2, "60")) == "f"
    before_bytes = int(sql("select used_bytes from pipeline_batch_budget;"))
    assert sql(abort(2)) == "t"
    assert sql(abort(2)) == "t"
    assert sql("select used_documents from pipeline_batch_budget;") == "6002"
    assert int(sql("select used_bytes from pipeline_batch_budget;")) == before_bytes - len("synthetic input")
    assert sql("select count(*) from pipeline_job;") == "6003"
    sql(seal(2), "reservation aborted")
    sql(put(2, 1, 201), "reservation aborted")
    sql(f"select pipeline_batch_create('{uid(2)}',1,'{HASH}',3);", "reservation aborted")
    assert create(5, 1) == uid(5)  # quota actually reusable
    sql(f"update pipeline_batch set last_upload_at=clock_timestamp()-interval '2 minutes' where id='{uid(5)}';")
    assert sql(abort(5, "60")) == "t"
    assert sql("select used_documents from pipeline_batch_budget;") == "6002"

    # Competing put/abort and seal/abort use independent real connections.
    # Either serial order is valid; no admitted jobs may disappear.
    def outcome(statement):
        r = subprocess.run(CMD, input=statement + "\n", text=True,
                           capture_output=True, timeout=60)
        return r.returncode, r.stdout.strip(), r.stderr
    assert create(6, 1) == uid(6)
    with concurrent.futures.ThreadPoolExecutor(max_workers=2) as executor:
        uploaded, aborted = list(executor.map(outcome, [put(6, 1, 60001), abort(6)]))
    assert aborted[:2] == (0, "t"), aborted
    assert uploaded[:2] == (0, uid(60001)) or (uploaded[0] != 0 and "reservation aborted" in uploaded[2]), uploaded
    assert sql(f"select count(*) from pipeline_batch_item where batch_id='{uid(6)}';") == "0"
    assert create(7, 1) == uid(7)
    assert sql(put(7, 1, 70001)) == uid(70001)
    with concurrent.futures.ThreadPoolExecutor(max_workers=2) as executor:
        sealed, aborted = list(executor.map(outcome, [seal(7), abort(7)]))
    if sealed[0] == 0:
        assert sealed[1] == "1" and aborted[:2] == (0, "f"), (sealed, aborted)
        assert sql(f"select count(*) from pipeline_job where id='{uid(70001)}';") == "1"
    else:
        assert "reservation aborted" in sealed[2] and aborted[:2] == (0, "t"), (sealed, aborted)
        assert sql(f"select count(*) from pipeline_job where id='{uid(70001)}';") == "0"
    assert sql("""select used_batches=(select count(*) from pipeline_batch where status<>'ABORTED')
        and used_documents=(select sum(expected_documents) from pipeline_batch where status<>'ABORTED')
        and used_bytes=(select sum(octet_length(payload)) from pipeline_batch_item)
        and used_manifest_records=(select count(*) from pipeline_batch)
        from pipeline_batch_budget;""") == "t"
    # Real bounded maintenance primitive: oldest first, at most one reservation
    # per transaction, no fresh/sealed loss, concurrent sweepers cannot double-release.
    sql("update pipeline_batch_budget set max_documents=20000 where singleton;")
    for batch in (8, 9, 10):
        assert create(batch, 1) == uid(batch)
        assert sql(put(batch, 1, 80000+batch)) == uid(80000+batch)
    sql(f"update pipeline_batch set last_upload_at=clock_timestamp()-interval '4 minutes' where id='{uid(8)}';")
    sql(f"update pipeline_batch set last_upload_at=clock_timestamp()-interval '3 minutes' where id='{uid(9)}';")
    sql(f"update pipeline_batch set last_upload_at=clock_timestamp()-interval '5 minutes' where id='{uid(4)}';")
    sql("select pipeline_batch_expire_next(NULL);", "invalid batch expiry policy")
    sql("select pipeline_batch_expire_next(59);", "invalid batch expiry policy")
    before = int(sql("select used_documents from pipeline_batch_budget;"))
    sweep = "select coalesce(pipeline_batch_expire_next(60)::text,'none');"
    assert sql(sweep) == uid(8)
    assert int(sql("select used_documents from pipeline_batch_budget;")) == before-1
    assert sql(f"select status from pipeline_batch where id='{uid(9)}';") == "OPEN"
    with concurrent.futures.ThreadPoolExecutor(max_workers=2) as executor:
        expired = list(executor.map(sql, [sweep, sweep]))
    assert sorted(expired) == sorted([uid(9), "none"]), expired
    assert sql(sweep) == "none"
    assert sql(f"select status from pipeline_batch where id='{uid(10)}';") == "OPEN"
    assert sql(f"select status from pipeline_batch where id='{uid(4)}';") == "SEALED"
    assert sql(f"select count(*) from pipeline_job j join pipeline_batch_item i on j.id=i.job_id where i.batch_id='{uid(4)}';") == "5000"
    assert int(sql("select used_documents from pipeline_batch_budget;")) == before-2
    assert sql("""select used_batches=(select count(*) from pipeline_batch where status<>'ABORTED')
        and used_documents=(select sum(expected_documents) from pipeline_batch where status<>'ABORTED')
        and used_bytes=(select sum(octet_length(payload)) from pipeline_batch_item)
        and used_manifest_records=(select count(*) from pipeline_batch)
        from pipeline_batch_budget;""") == "t"
    print("PASS: bounded oldest-first expiry, concurrent sweeps, fresh and sealed preservation (real PostgreSQL)")
    # Isolate the tombstone cap from the document quota in either race outcome.
    sql("update pipeline_batch_budget set max_documents=20000, max_manifest_records=used_manifest_records where singleton;")
    sql(f"select pipeline_batch_create('{uid(11)}',1,'{HASH}',3);", "storage quota exhausted")
    print("PASS: unsealed reservation release, expiry, tombstone, quota reuse and concurrent seal/put/abort (real PostgreSQL)")
    print("PASS: real PostgreSQL replay, digest, fencing, quota and atomic seal contract; no LLM test claimed")

if __name__ == "__main__":
    main()
