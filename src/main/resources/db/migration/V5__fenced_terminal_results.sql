-- Internal durable terminal-result storage, not a financial approval mechanism.
-- A trusted caller must validate business evidence and stop external work before
-- committing. RESULT_RECORDED deliberately does not mean VERIFIED or COMPLETED.
-- All writes use a short transaction: result budget -> job row.
alter table pipeline_job drop constraint pipeline_job_status_check;
alter table pipeline_job add constraint pipeline_job_status_check
    check (status in ('QUEUED','LEASED','DEAD','FINISHED'));

create table pipeline_result_budget (
    singleton boolean primary key default true check(singleton),
    max_bytes bigint not null check(max_bytes between 1 and 1099511627776),
    max_result_bytes integer not null check(max_result_bytes between 1 and 16777216),
    used_bytes bigint not null default 0 check(used_bytes >= 0)
);
insert into pipeline_result_budget(singleton,max_bytes,max_result_bytes)
values(true,268435456,1048576);

create table pipeline_job_result (
    job_id uuid primary key references pipeline_job(id),
    fence bigint not null check(fence > 0),
    disposition text not null check(disposition in
        ('RESULT_RECORDED','REVIEW_REJECTED','PROCESSING_FAILED','CANCELLED')),
    checkpoint_seq integer not null check(checkpoint_seq between 0 and 100),
    payload bytea not null check(octet_length(payload) between 1 and 16777216),
    payload_sha256 text not null check(payload_sha256 = encode(sha256(payload),'hex')),
    recorded_at timestamptz not null default clock_timestamp()
);

-- Return false on stale/expired claim or conflicting replay. A matching replay
-- after commit succeeds without a second row or quota debit. A quota error
-- leaves the lease and all durable state unchanged; caller must defer/retry
-- within its deadline, never report financial success.
create function pipeline_job_finish(p_job uuid,p_fence bigint,p_checkpoint integer,
    p_disposition text,p_payload bytea,p_hash text)
returns boolean language plpgsql as $$
declare budget pipeline_result_budget%rowtype;
        j pipeline_job%rowtype;
        existing pipeline_job_result%rowtype;
        n integer;
begin
    if p_job is null or p_fence is null or p_fence <= 0
       or p_checkpoint is null or p_checkpoint not between 0 and 100
       or p_disposition is null or p_disposition not in
          ('RESULT_RECORDED','REVIEW_REJECTED','PROCESSING_FAILED','CANCELLED')
       or p_payload is null or p_hash is null or p_hash !~ '^[0-9a-f]{64}$' then
        raise exception 'invalid terminal result' using errcode='22023';
    end if;
    n := octet_length(p_payload);
    if n not between 1 and 16777216 or encode(sha256(p_payload),'hex') <> p_hash then
        raise exception 'terminal result size or digest invalid' using errcode='22023';
    end if;
    select * into strict budget from pipeline_result_budget where singleton for update;
    select * into j from pipeline_job where id=p_job for update;
    if not found then return false; end if;
    if j.status='FINISHED' then
        select * into existing from pipeline_job_result where job_id=p_job;
        if not found then return false; end if;
        return existing.fence=p_fence and existing.checkpoint_seq=p_checkpoint
            and existing.disposition=p_disposition and existing.payload_sha256=p_hash
            and existing.payload=p_payload;
    end if;
    if j.status <> 'LEASED' or j.fence <> p_fence
       or j.lease_until <= clock_timestamp() or j.checkpoint_seq <> p_checkpoint then
        return false;
    end if;
    if p_disposition='RESULT_RECORDED' and p_checkpoint=0 then
        raise exception 'recorded result requires a checkpoint' using errcode='22023';
    end if;
    if n > budget.max_result_bytes or budget.used_bytes+n > budget.max_bytes then
        raise exception 'result storage quota exhausted' using errcode='54000';
    end if;
    insert into pipeline_job_result(job_id,fence,disposition,checkpoint_seq,payload,payload_sha256)
    values(p_job,p_fence,p_disposition,p_checkpoint,p_payload,p_hash);
    update pipeline_job set status='FINISHED',lease_until=null where id=p_job;
    update pipeline_result_budget set used_bytes=used_bytes+n where singleton;
    return true;
end;
$$;

-- Distinguish operational terminal counts from application-verified outcomes.
-- DEAD is exhausted retry, not an approved financial result.
create view pipeline_batch_terminal_progress as
select b.id,
       count(r.job_id) filter(where r.disposition='RESULT_RECORDED') as recorded,
       count(r.job_id) filter(where r.disposition='REVIEW_REJECTED') as review_rejected,
       count(r.job_id) filter(where r.disposition='PROCESSING_FAILED') as processing_failed,
       count(r.job_id) filter(where r.disposition='CANCELLED') as cancelled
from pipeline_batch b left join pipeline_batch_item i on i.batch_id=b.id
left join pipeline_job_result r on r.job_id=i.job_id
where b.status='SEALED' group by b.id;
