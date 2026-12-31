-- Storage primitives only. The HTTP endpoint and local executor do not use this
-- queue yet. No external operations or successful financial outcomes are recorded here.
create table pipeline_job (
    id uuid primary key,
    idempotency_key uuid not null unique,
    input_ref uuid not null,
    input_sha256 text not null check (input_sha256 ~ '^[0-9a-f]{64}$'),
    config_sha256 text not null check (config_sha256 ~ '^[0-9a-f]{64}$'),
    status text not null default 'QUEUED' check (status in ('QUEUED','LEASED','DEAD')),
    available_at timestamptz not null default clock_timestamp(),
    lease_until timestamptz,
    fence bigint not null default 0,
    max_attempts integer not null check (max_attempts between 1 and 5),
    checkpoint_seq integer not null default 0 check (checkpoint_seq between 0 and 100),
    checkpoint_ref uuid,
    checkpoint_sha256 text check (checkpoint_sha256 ~ '^[0-9a-f]{64}$'),
    created_at timestamptz not null default clock_timestamp(),
    check (fence between 0 and max_attempts),
    check ((status = 'LEASED') = (lease_until is not null)),
    check ((checkpoint_seq = 0 and checkpoint_ref is null and checkpoint_sha256 is null)
        or (checkpoint_seq > 0 and checkpoint_ref is not null and checkpoint_sha256 is not null))
);
create index pipeline_job_ready_idx on pipeline_job (available_at, created_at, id)
    where status = 'QUEUED';
create index pipeline_job_lease_idx on pipeline_job (lease_until, id)
    where status = 'LEASED';

-- Only opaque, content-addressed references are accepted; no path, URL, payload,
-- tenant identifier or secret is resolved by these primitives.
create function pipeline_job_enqueue(
    p_id uuid, p_key uuid, p_input uuid, p_input_hash text,
    p_config_hash text, p_max_attempts integer
) returns uuid language plpgsql as $$
declare result_id uuid;
begin
    insert into pipeline_job (id, idempotency_key, input_ref, input_sha256, config_sha256, max_attempts)
    values (p_id, p_key, p_input, p_input_hash, p_config_hash, p_max_attempts)
    on conflict (idempotency_key) do update set idempotency_key = excluded.idempotency_key
    where pipeline_job.input_ref = excluded.input_ref
      and pipeline_job.input_sha256 = excluded.input_sha256
      and pipeline_job.config_sha256 = excluded.config_sha256
      and pipeline_job.max_attempts = excluded.max_attempts
    returning id into result_id;
    if result_id is null then
        raise exception 'idempotency key reused for different input or configuration' using errcode = '22023';
    end if;
    return result_id;
end;
$$;

-- A new fence is issued on every claim, including reclaim after lease expiration.
-- Keep the transaction short: commit before resolving inputs or executing a stage.
create function pipeline_job_claim(p_lease_seconds integer)
returns setof pipeline_job language plpgsql as $$
declare chosen uuid;
begin
    if p_lease_seconds is null or p_lease_seconds not between 1 and 900 then
        raise exception 'lease must be 1..900 seconds' using errcode = '22023';
    end if;
    select j.id into chosen from pipeline_job j
    where j.fence < j.max_attempts and (
        (j.status = 'QUEUED' and j.available_at <= clock_timestamp())
        or (j.status = 'LEASED' and j.lease_until <= clock_timestamp()))
    order by case when j.status = 'LEASED' then j.lease_until else j.available_at end,
             j.created_at, j.id
    limit 1 for update skip locked;
    if chosen is null then return; end if;
    return query update pipeline_job j
        set status = 'LEASED', fence = j.fence + 1,
            lease_until = clock_timestamp() + make_interval(secs => p_lease_seconds)
        where j.id = chosen returning j.*;
end;
$$;

-- Acquire the row lock before checking the database clock. A caller waiting for
-- the lock cannot commit using an already expired lease.
create function pipeline_job_checkpoint(
    p_id uuid, p_fence bigint, p_seq integer, p_ref uuid, p_hash text
) returns boolean language plpgsql as $$
declare job pipeline_job%rowtype;
begin
    select * into job from pipeline_job where id = p_id for update;
    if not found or job.status <> 'LEASED' or p_fence is null
        or job.fence <> p_fence or job.lease_until <= clock_timestamp() then
        return false;
    end if;
    if p_seq is null or p_seq not between 1 and 100
        or p_ref is null or p_hash is null or p_hash !~ '^[0-9a-f]{64}$' then
        raise exception 'invalid checkpoint reference' using errcode = '22023';
    end if;
    if p_seq = job.checkpoint_seq then
        return job.checkpoint_ref = p_ref and job.checkpoint_sha256 = p_hash;
    end if;
    if p_seq <> job.checkpoint_seq + 1 then return false; end if;
    update pipeline_job set checkpoint_seq = p_seq, checkpoint_ref = p_ref,
        checkpoint_sha256 = p_hash where id = p_id;
    return true;
end;
$$;

create function pipeline_job_retry(p_id uuid, p_fence bigint, p_delay_seconds integer)
returns boolean language plpgsql as $$
declare job pipeline_job%rowtype;
begin
    if p_delay_seconds is null or p_delay_seconds not between 0 and 300 then
        raise exception 'retry delay must be 0..300 seconds' using errcode = '22023';
    end if;
    select * into job from pipeline_job where id = p_id for update;
    if not found or job.status <> 'LEASED' or p_fence is null
        or job.fence <> p_fence or job.lease_until <= clock_timestamp() then
        return false;
    end if;
    update pipeline_job set status = case when fence = max_attempts then 'DEAD' else 'QUEUED' end,
        available_at = clock_timestamp() + make_interval(secs => p_delay_seconds),
        lease_until = null where id = p_id;
    return true;
end;
$$;

-- Exhausted crashed jobs cannot be reclaimed; a bounded sweep terminalizes them.
create function pipeline_job_reap(p_limit integer)
returns integer language plpgsql as $$
declare affected integer;
begin
    if p_limit is null or p_limit not between 1 and 100 then
        raise exception 'reap limit must be 1..100' using errcode = '22023';
    end if;
    with expired as (
        select id from pipeline_job
        where status = 'LEASED' and fence = max_attempts and lease_until <= clock_timestamp()
        order by lease_until, id limit p_limit for update skip locked
    )
    update pipeline_job j set status = 'DEAD', lease_until = null
    from expired where j.id = expired.id;
    get diagnostics affected = row_count;
    return affected;
end;
$$;

-- Heartbeats do not issue a new fence or revive an expired lease. A worker
-- must stop external work if renewal is refused. Use short transactions.
create function pipeline_job_renew(p_id uuid, p_fence bigint, p_lease_seconds integer)
returns boolean language plpgsql as $$
declare job pipeline_job%rowtype;
        checked_at timestamptz;
begin
    if p_lease_seconds is null or p_lease_seconds not between 1 and 900 then
        raise exception 'lease must be 1..900 seconds' using errcode = '22023';
    end if;
    select * into job from pipeline_job where id = p_id for update;
    if not found then return false; end if;
    checked_at := clock_timestamp();
    if job.status <> 'LEASED' or p_fence is null or job.fence <> p_fence
        or job.lease_until <= checked_at then return false; end if;
    update pipeline_job set lease_until = greatest(job.lease_until,
        checked_at + make_interval(secs => p_lease_seconds)) where id = p_id;
    return true;
end;
$$;
