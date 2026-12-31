-- Durable dispatch admission for sealed batches only. Internal trusted DB API.
-- This is a logical lease budget, not proof that expired workers stopped running.
-- A future dispatcher must reserve actual resources before calling, heartbeat,
-- cancel on lease loss and fence every output. Do not mix with V2 claims for batches.
create table pipeline_dispatch_budget (
    singleton boolean primary key default true check (singleton),
    max_active integer not null check (max_active between 1 and 256),
    dispatch_seq bigint not null default 0 check (dispatch_seq >= 0)
);
insert into pipeline_dispatch_budget(singleton,max_active) values(true,1);
alter table pipeline_batch add column last_dispatch_seq bigint not null default 0
    check (last_dispatch_seq >= 0);
create index pipeline_batch_dispatch_idx on pipeline_batch(last_dispatch_seq,created_at,id)
    where status='SEALED';

-- Lock scheduler, then batch, then job. Never hold these locks across inference.
-- Compatible configuration only. No new lease if the persisted window is full.
-- Unclaimed jobs remain in PostgreSQL. Existing work is not revoked on shrink.
create function pipeline_batch_claim(p_config text,p_lease_seconds integer)
returns setof pipeline_job language plpgsql as $$
declare budget pipeline_dispatch_budget%rowtype;
        chosen_batch uuid;
        chosen_job uuid;
begin
    if p_config is null or p_config !~ '^[0-9a-f]{64}$'
       or p_lease_seconds is null or p_lease_seconds not between 1 and 900 then
        raise exception 'invalid batch dispatch request' using errcode='22023';
    end if;
    select * into strict budget from pipeline_dispatch_budget where singleton for update;
    if (select count(*) from pipeline_job j join pipeline_batch_item i on i.job_id=j.id
        join pipeline_batch b on b.id=i.batch_id and b.status='SEALED'
        where j.status='LEASED' and j.lease_until > clock_timestamp()) >= budget.max_active then
        return;
    end if;
    select b.id into chosen_batch from pipeline_batch b
    where b.status='SEALED' and b.config_sha256=p_config
      and exists (
        select 1 from pipeline_batch_item i join pipeline_job j on j.id=i.job_id
        where i.batch_id=b.id and j.config_sha256=p_config and j.input_ref=i.job_id
          and j.input_sha256=i.input_sha256 and j.fence < j.max_attempts
          and ((j.status='QUEUED' and j.available_at <= clock_timestamp())
            or (j.status='LEASED' and j.lease_until <= clock_timestamp())))
    order by b.last_dispatch_seq,b.created_at,b.id limit 1 for update of b skip locked;
    if chosen_batch is null then return; end if;
    select j.id into chosen_job from pipeline_batch_item i join pipeline_job j on j.id=i.job_id
    where i.batch_id=chosen_batch and j.config_sha256=p_config and j.input_ref=i.job_id
      and j.input_sha256=i.input_sha256 and j.fence < j.max_attempts
      and ((j.status='QUEUED' and j.available_at <= clock_timestamp())
        or (j.status='LEASED' and j.lease_until <= clock_timestamp()))
    order by case when j.status='LEASED' then j.lease_until else j.available_at end,i.ordinal
    limit 1 for update of j skip locked;
    if chosen_job is null then return; end if;
    update pipeline_dispatch_budget set dispatch_seq=dispatch_seq+1 where singleton
        returning dispatch_seq into budget.dispatch_seq;
    update pipeline_batch set last_dispatch_seq=budget.dispatch_seq where id=chosen_batch;
    return query update pipeline_job j set status='LEASED',fence=j.fence+1,
        lease_until=clock_timestamp()+make_interval(secs=>p_lease_seconds)
        where j.id=chosen_job returning j.*;
end;
$$;

-- Route old callers away from batch-owned jobs: otherwise legacy V2 claim could
-- bypass fairness and the persisted dispatch window. Standalone V2 semantics remain.
create or replace function pipeline_job_claim(p_lease_seconds integer)
returns setof pipeline_job language plpgsql as $$
declare chosen uuid;
begin
    if p_lease_seconds is null or p_lease_seconds not between 1 and 900 then
        raise exception 'lease must be 1..900 seconds' using errcode='22023';
    end if;
    select j.id into chosen from pipeline_job j
    where not exists (select 1 from pipeline_batch_item i join pipeline_batch b on b.id=i.batch_id
        where i.job_id=j.id and b.status='SEALED')
      and j.fence < j.max_attempts and (
        (j.status='QUEUED' and j.available_at <= clock_timestamp())
        or (j.status='LEASED' and j.lease_until <= clock_timestamp()))
    order by case when j.status='LEASED' then j.lease_until else j.available_at end,
             j.created_at,j.id limit 1 for update skip locked;
    if chosen is null then return; end if;
    return query update pipeline_job j set status='LEASED',fence=j.fence+1,
        lease_until=clock_timestamp()+make_interval(secs=>p_lease_seconds)
        where j.id=chosen returning j.*;
end;
$$;
-- Status counts are operational only; no verified financial outcome is inferred.
create view pipeline_batch_progress as
select b.id,b.status,b.expected_documents,b.received_documents,
       count(j.id) filter(where j.status='QUEUED') as queued,
       count(j.id) filter(where j.status='LEASED' and j.lease_until>statement_timestamp()) as leased,
       count(j.id) filter(where j.status='LEASED' and j.lease_until<=statement_timestamp()) as expired,
       count(j.id) filter(where j.status='DEAD') as dead
from pipeline_batch b left join pipeline_batch_item i on i.batch_id=b.id
left join pipeline_job j on j.id=i.job_id and b.status='SEALED'
group by b.id;
