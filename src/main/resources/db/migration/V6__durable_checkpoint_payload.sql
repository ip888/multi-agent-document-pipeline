-- Retain the latest immutable-at-sequence checkpoint for a sealed batch job.
-- Internal trusted DB API. No model, financial success or external side effect.
-- Lock order for writes: checkpoint budget -> job -> checkpoint row.
create table pipeline_checkpoint_budget (
    singleton boolean primary key default true check(singleton),
    max_bytes bigint not null check(max_bytes between 1 and 1099511627776),
    max_checkpoint_bytes integer not null check(max_checkpoint_bytes between 1 and 16777216),
    used_bytes bigint not null default 0 check(used_bytes >= 0)
);
insert into pipeline_checkpoint_budget(singleton,max_bytes,max_checkpoint_bytes)
values(true,268435456,1048576);

create table pipeline_batch_checkpoint (
    job_id uuid primary key references pipeline_job(id),
    checkpoint_seq integer not null check(checkpoint_seq between 1 and 100),
    payload bytea not null check(octet_length(payload) between 1 and 16777216),
    payload_sha256 text not null check(payload_sha256=encode(sha256(payload),'hex')),
    recorded_at timestamptz not null default clock_timestamp()
);

-- Atomic payload + queue pointer advancement. A current lease can replay only
-- the same sequence and bytes. Reclaim reads the prior committed payload, not
-- work from an expired worker. Application must validate version/schema.
create function pipeline_batch_save_checkpoint(p_job uuid,p_fence bigint,p_seq integer,
    p_payload bytea,p_hash text)
returns boolean language plpgsql as $$
declare budget pipeline_checkpoint_budget%rowtype;
        j pipeline_job%rowtype;
        previous pipeline_batch_checkpoint%rowtype;
        n integer;
        delta bigint;
begin
    if p_job is null or p_fence is null or p_fence<=0 or p_seq is null
       or p_seq not between 1 and 100 or p_payload is null or p_hash is null
       or p_hash !~ '^[0-9a-f]{64}$' then
        raise exception 'invalid checkpoint' using errcode='22023';
    end if;
    n := octet_length(p_payload);
    if n not between 1 and 16777216 or encode(sha256(p_payload),'hex')<>p_hash then
        raise exception 'checkpoint size or digest invalid' using errcode='22023';
    end if;
    select * into strict budget from pipeline_checkpoint_budget where singleton for update;
    select * into j from pipeline_job where id=p_job for update;
    if not found or j.status<>'LEASED' or j.fence<>p_fence
       or j.lease_until<=clock_timestamp() then return false; end if;
    if not exists(select 1 from pipeline_batch_item i join pipeline_batch b on b.id=i.batch_id
        where i.job_id=j.id and b.status='SEALED' and b.config_sha256=j.config_sha256
          and i.job_id=j.input_ref and i.input_sha256=j.input_sha256) then return false; end if;
    select * into previous from pipeline_batch_checkpoint where job_id=p_job;
    if j.checkpoint_seq=0 then
        if found then return false; end if;
    elsif not found or j.checkpoint_ref<>p_job or previous.checkpoint_seq<>j.checkpoint_seq
        or previous.payload_sha256<>j.checkpoint_sha256 then
        -- Never silently overwrite an unresolved legacy opaque reference.
        return false;
    end if;
    if p_seq=j.checkpoint_seq then
        return previous.payload_sha256=p_hash and previous.payload=p_payload;
    end if;
    if p_seq<>j.checkpoint_seq+1 then return false; end if;
    delta := n-coalesce(octet_length(previous.payload),0);
    if n>budget.max_checkpoint_bytes or budget.used_bytes+delta>budget.max_bytes then
        raise exception 'checkpoint storage quota exhausted' using errcode='54000';
    end if;
    insert into pipeline_batch_checkpoint(job_id,checkpoint_seq,payload,payload_sha256)
    values(p_job,p_seq,p_payload,p_hash)
    on conflict(job_id) do update set checkpoint_seq=excluded.checkpoint_seq,
        payload=excluded.payload,payload_sha256=excluded.payload_sha256,recorded_at=clock_timestamp();
    update pipeline_job set checkpoint_seq=p_seq,checkpoint_ref=p_job,checkpoint_sha256=p_hash
        where id=p_job;
    update pipeline_checkpoint_budget set used_bytes=used_bytes+delta where singleton;
    return true;
end;
$$;

-- Only the current lease can retrieve the checkpoint. No active transaction
-- may be held while invoking inference or other external services.
create function pipeline_batch_read_checkpoint(p_job uuid,p_fence bigint)
returns bytea language plpgsql as $$
declare j pipeline_job%rowtype;
        result bytea;
begin
    select * into j from pipeline_job where id=p_job for update;
    if not found or j.status<>'LEASED' or p_fence is null or j.fence<>p_fence
       or j.lease_until<=clock_timestamp() or j.checkpoint_seq=0
       or j.checkpoint_ref<>p_job then return null; end if;
    select c.payload into result from pipeline_batch_checkpoint c
        join pipeline_batch_item i on i.job_id=c.job_id
        join pipeline_batch b on b.id=i.batch_id
        where c.job_id=p_job and c.checkpoint_seq=j.checkpoint_seq
          and c.payload_sha256=j.checkpoint_sha256
          and encode(sha256(c.payload),'hex')=j.checkpoint_sha256
          and b.status='SEALED' and b.config_sha256=j.config_sha256
          and i.job_id=j.input_ref and i.input_sha256=j.input_sha256;
    return result;
end;
$$;
