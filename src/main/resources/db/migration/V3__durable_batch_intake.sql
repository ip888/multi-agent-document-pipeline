-- Internal, local-only durable batch intake. Not wired to HTTP or dispatcher.
-- Quotas are explicit operator-controlled storage budgets, not worker capacity.
-- Only unsealed reservations may be released by trusted local operators.
-- Aborted manifest tombstones are retained, bounded separately from live quota.
-- Sealed retention/purge and authenticated API ownership remain separate gates.
create table pipeline_batch_budget (
    singleton boolean primary key default true check (singleton),
    max_batches integer not null check (max_batches between 1 and 10000),
    max_documents integer not null check (max_documents between 1 and 1000000),
    max_bytes bigint not null check (max_bytes between 1 and 1099511627776),
    max_document_bytes integer not null check (max_document_bytes between 1 and 16777216),
    max_manifest_records integer not null default 100000 check (max_manifest_records between 1 and 1000000),
    used_manifest_records integer not null default 0 check (used_manifest_records >= 0),
    used_batches integer not null default 0 check (used_batches >= 0),
    used_documents integer not null default 0 check (used_documents >= 0),
    used_bytes bigint not null default 0 check (used_bytes >= 0)
);
insert into pipeline_batch_budget(singleton,max_batches,max_documents,max_bytes,max_document_bytes)
values (true,100,20000,268435456,1048576);

create table pipeline_batch (
    id uuid primary key,
    expected_documents integer not null check (expected_documents between 1 and 10000),
    config_sha256 text not null check (config_sha256 ~ '^[0-9a-f]{64}$'),
    max_attempts integer not null check (max_attempts between 1 and 5),
    status text not null default 'OPEN' check (status in ('OPEN','SEALED','ABORTED')),
    received_documents integer not null default 0 check (received_documents between 0 and expected_documents),
    received_bytes bigint not null default 0 check (received_bytes >= 0),
    created_at timestamptz not null default clock_timestamp(),
    sealed_at timestamptz,
    last_upload_at timestamptz not null default clock_timestamp(),
    aborted_at timestamptz,
    check ((status = 'ABORTED') = (aborted_at is not null)),
    check (status <> 'ABORTED' or (received_documents = 0 and received_bytes = 0)),
    check ((status = 'SEALED') = (sealed_at is not null)),
    check (status <> 'SEALED' or received_documents = expected_documents)
);
create table pipeline_batch_item (
    job_id uuid primary key,
    batch_id uuid not null references pipeline_batch(id),
    ordinal integer not null check (ordinal between 1 and 10000),
    payload bytea not null check (octet_length(payload) between 1 and 16777216),
    input_sha256 text not null check (input_sha256 = encode(sha256(payload),'hex')),
    unique(batch_id,ordinal)
);

-- All admission writes lock the singleton first, then the batch; no external
-- call or parsing under either lock. Identical replays consume no new quota.
-- A batch ID is an internal idempotency key, not an authorization credential.
create function pipeline_batch_create(p_id uuid, p_count integer, p_config text, p_attempts integer)
returns uuid language plpgsql as $$
declare budget pipeline_batch_budget%rowtype;
        b pipeline_batch%rowtype;
begin
    if p_id is null or p_count is null or p_count not between 1 and 10000
       or p_config is null or p_config !~ '^[0-9a-f]{64}$'
       or p_attempts is null or p_attempts not between 1 and 5 then
        raise exception 'invalid batch manifest' using errcode='22023';
    end if;
    select * into strict budget from pipeline_batch_budget where singleton for update;
    select * into b from pipeline_batch where id=p_id for update;
    if found then
        if b.expected_documents <> p_count or b.config_sha256 <> p_config or b.max_attempts <> p_attempts then
            raise exception 'batch manifest conflict' using errcode='22023';
        end if;
        if b.status = 'ABORTED' then
            raise exception 'batch reservation aborted; use a new batch ID' using errcode='22023';
        end if;
        return p_id;
    end if;
    -- Reserve document slots at manifest creation; bytes at actual upload.
    if budget.used_manifest_records >= budget.max_manifest_records
       or budget.used_batches >= budget.max_batches
       or budget.used_documents + p_count > budget.max_documents then
        raise exception 'batch storage quota exhausted' using errcode='54000';
    end if;
    insert into pipeline_batch(id,expected_documents,config_sha256,max_attempts)
    values(p_id,p_count,p_config,p_attempts);
    update pipeline_batch_budget set used_batches=used_batches+1,
        used_manifest_records=used_manifest_records+1,
        used_documents=used_documents+p_count where singleton;
    return p_id;
end;
$$;

-- One bounded artifact per call. A future API must stream in bounded chunks and
-- authorize the manifest before calling; never pass arbitrary URLs or paths.
create function pipeline_batch_put(p_batch uuid, p_ordinal integer, p_job uuid,
    p_payload bytea, p_hash text)
returns uuid language plpgsql as $$
declare budget pipeline_batch_budget%rowtype;
        b pipeline_batch%rowtype;
        item pipeline_batch_item%rowtype;
        n integer;
begin
    if p_batch is null or p_job is null or p_ordinal is null or p_payload is null
       or p_hash is null or p_hash !~ '^[0-9a-f]{64}$' then
        raise exception 'invalid batch artifact' using errcode='22023';
    end if;
    n := octet_length(p_payload);
    if n not between 1 and 16777216 or encode(sha256(p_payload),'hex') <> p_hash then
        raise exception 'artifact size or digest invalid' using errcode='22023';
    end if;
    select * into strict budget from pipeline_batch_budget where singleton for update;
    select * into b from pipeline_batch where id=p_batch for update;
    if not found or p_ordinal not between 1 and b.expected_documents then
        raise exception 'unknown batch or ordinal' using errcode='22023';
    end if;
    if b.status = 'ABORTED' then
        raise exception 'batch reservation aborted' using errcode='22023';
    end if;
    select * into item from pipeline_batch_item where batch_id=p_batch and ordinal=p_ordinal;
    if found then
        if item.job_id <> p_job or item.input_sha256 <> p_hash or item.payload <> p_payload then
            raise exception 'batch artifact replay conflict' using errcode='22023';
        end if;
        return item.job_id;
    end if;
    if b.status <> 'OPEN' then
        raise exception 'batch already sealed' using errcode='22023';
    end if;
    if n > budget.max_document_bytes or budget.used_bytes + n > budget.max_bytes then
        raise exception 'artifact storage quota exhausted' using errcode='54000';
    end if;
    insert into pipeline_batch_item(job_id,batch_id,ordinal,payload,input_sha256)
        values(p_job,p_batch,p_ordinal,p_payload,p_hash);
    update pipeline_batch set received_documents=received_documents+1,
        received_bytes=received_bytes+n,last_upload_at=clock_timestamp() where id=p_batch;
    update pipeline_batch_budget set used_bytes=used_bytes+n where singleton;
    return p_job;
end;
$$;

-- Atomically make the entire completed manifest claimable in the V2 durable
-- queue. No in-memory worker queue size is consulted. Any ID collision or
-- database failure rolls back the seal and all inserted jobs.
create function pipeline_batch_seal(p_batch uuid)
returns integer language plpgsql as $$
declare b pipeline_batch%rowtype;
        affected integer;
begin
    perform 1 from pipeline_batch_budget where singleton for update;
    if not found then raise exception 'batch budget missing'; end if;
    select * into b from pipeline_batch where id=p_batch for update;
    if not found then raise exception 'unknown batch' using errcode='22023'; end if;
    if b.status='SEALED' then return b.expected_documents; end if;
    if b.status='ABORTED' then raise exception 'batch reservation aborted' using errcode='22023'; end if;
    if b.received_documents <> b.expected_documents then
        raise exception 'batch upload incomplete' using errcode='22023';
    end if;
    insert into pipeline_job(id,idempotency_key,input_ref,input_sha256,config_sha256,max_attempts)
        select job_id,job_id,job_id,input_sha256,b.config_sha256,b.max_attempts
        from pipeline_batch_item where batch_id=p_batch order by ordinal;
    get diagnostics affected = row_count;
    if affected <> b.expected_documents then raise exception 'batch manifest inconsistent'; end if;
    update pipeline_batch set status='SEALED',sealed_at=clock_timestamp() where id=p_batch;
    return affected;
end;
$$;

-- Read only by the currently leased worker, checking both content identity
-- and fence. This is NOT tenant authorization or a terminal result commit.
-- Keep the transaction short and recheck fence on every checkpoint/result.
create function pipeline_batch_read_input(p_job uuid,p_fence bigint)
returns bytea language plpgsql as $$
declare j pipeline_job%rowtype;
        result bytea;
begin
    select * into j from pipeline_job where id=p_job for update;
    if not found or j.status <> 'LEASED' or p_fence is null or j.fence <> p_fence
       or j.lease_until <= clock_timestamp() then return null; end if;
    select i.payload into result from pipeline_batch_item i
        join pipeline_batch b on b.id=i.batch_id
        where i.job_id=j.input_ref and i.job_id=j.id and i.input_sha256=j.input_sha256
          and b.status='SEALED' and b.config_sha256=j.config_sha256
          and encode(sha256(i.payload),'hex')=j.input_sha256;
    return result;
end;
$$;

-- Trusted internal operator only. p_idle_seconds NULL = explicit cancellation;
-- otherwise require inactivity at lock acquisition (not stale sweep evidence).
-- The caller must authenticate/authorize before exposing this operation.
-- Never release a sealed batch. A tombstone prevents late upload/seal/replay
-- from resurrecting the same manifest ID; metadata has its own hard cap.
create function pipeline_batch_abort(p_batch uuid, p_idle_seconds integer default null)
returns boolean language plpgsql as $$
declare b pipeline_batch%rowtype;
        removed integer;
begin
    if p_batch is null or (p_idle_seconds is not null and p_idle_seconds not between 60 and 2592000) then
        raise exception 'invalid batch cancellation policy' using errcode='22023';
    end if;
    perform 1 from pipeline_batch_budget where singleton for update;
    if not found then raise exception 'batch budget missing'; end if;
    select * into b from pipeline_batch where id=p_batch for update;
    if not found then raise exception 'unknown batch' using errcode='22023'; end if;
    if b.status='ABORTED' then return true; end if;
    if b.status='SEALED' then return false; end if;
    if p_idle_seconds is not null and b.last_upload_at > clock_timestamp() - make_interval(secs => p_idle_seconds) then
        return false;
    end if;
    delete from pipeline_batch_item where batch_id=p_batch;
    get diagnostics removed = row_count;
    if removed <> b.received_documents then raise exception 'batch reservation inconsistent'; end if;
    update pipeline_batch_budget set used_batches=used_batches-1,
        used_documents=used_documents-b.expected_documents,
        used_bytes=used_bytes-b.received_bytes where singleton;
    update pipeline_batch set status='ABORTED',aborted_at=clock_timestamp(),
        received_documents=0,received_bytes=0 where id=p_batch;
    return true;
end;
$$;

-- Maintenance primitive: expire at most one OPEN reservation per transaction.
-- A caller can run a bounded number of short transactions per maintenance tick.
-- Use the same lock order as admission and recheck idle status in abort().
-- No scheduler or authorization is implied by this internal function.
create index pipeline_batch_open_idle_idx on pipeline_batch(last_upload_at,id)
    where status='OPEN';

create function pipeline_batch_expire_next(p_idle_seconds integer)
returns uuid language plpgsql as $$
declare candidate uuid;
        cutoff timestamptz;
begin
    if p_idle_seconds is null or p_idle_seconds not between 60 and 2592000 then
        raise exception 'invalid batch expiry policy' using errcode='22023';
    end if;
    perform 1 from pipeline_batch_budget where singleton for update;
    if not found then raise exception 'batch budget missing'; end if;
    cutoff := clock_timestamp() - make_interval(secs => p_idle_seconds);
    select id into candidate from pipeline_batch
        where status='OPEN' and last_upload_at <= cutoff
        order by last_upload_at,id limit 1;
    if candidate is null then return null; end if;
    if pipeline_batch_abort(candidate,p_idle_seconds) then return candidate; end if;
    return null;
end;
$$;
