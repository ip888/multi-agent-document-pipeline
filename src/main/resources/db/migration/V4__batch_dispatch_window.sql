-- Batch dispatch window and fair claims. This is a database primitive, not yet
-- an active application dispatcher or a provider concurrency limiter.
alter table pipeline_batch add column last_dispatch_seq bigint not null default 0;
create table pipeline_batch_dispatch_budget (
    singleton boolean primary key default true check (singleton),
    max_leased integer not null check (max_leased between 1 and 128),
    dispatch_seq bigint not null default 0 check (dispatch_seq >= 0)
);
insert into pipeline_batch_dispatch_budget(singleton,max_leased) values(true,1);

-- Preserve legacy standalone claims but prevent bypass of batch dispatch window.
create or replace function pipeline_job_claim(p_lease_seconds integer)
returns setof pipeline_job language plpgsql as $$
declare chosen uuid;
begin
    if p_lease_seconds is null or p_lease_seconds not between 1 and 900 then
        raise exception 'lease must be 1..900 seconds' using errcode = '22023';
    end if;
    select j.id into chosen from pipeline_job j
    where not exists(select 1 from pipeline_batch_item i join pipeline_batch b
        on b.id=i.batch_id and b.status='SEALED' where i.job_id=j.id)
      and j.fence < j.max_attempts and (
        (j.status='QUEUED' and j.available_at <= clock_timestamp())
        or (j.status='LEASED' and j.lease_until <= clock_timestamp()))
    order by case when j.status='LEASED' then j.lease_until else j.available_at end,
             j.created_at,j.id
    limit 1 for update of j skip locked;
    if chosen is null then return; end if;
    return query update pipeline_job j set status='LEASED',fence=j.fence+1,
        lease_until=clock_timestamp()+make_interval(secs=>p_lease_seconds)
        where j.id=chosen returning j.*;
end;
$$;

-- Administrative window changes are serialized with claims. Shrinking does
-- not revoke existing leases; no new work starts until the count is below
-- the new limit. Saturation never consumes a pending job's attempt budget.
create function pipeline_batch_set_window(p_window integer)
returns integer language plpgsql as $$
begin
    if p_window is null or p_window not between 1 and 128 then
        raise exception 'dispatch window must be 1..128' using errcode='22023';
    end if;
    update pipeline_batch_dispatch_budget set max_leased=p_window where singleton;
    if not found then raise exception 'dispatch budget missing'; end if;
    return p_window;
end;
$$;

-- Serialize short claim transactions across cooperating callers, never hold
-- this lock during parsing/inference. Least-recently-dispatched eligible
-- batch wins; within a batch order by ready time and stable ordinal.
-- The count is of current DB leases, not actual running processes or LLM
-- requests: a stale worker must cancel/discard and resource permits are a
-- separate future gate. Use READ COMMITTED and commit before external work.
create function pipeline_batch_claim(p_lease_seconds integer)
returns setof pipeline_job language plpgsql as $$
declare budget pipeline_batch_dispatch_budget%rowtype;
        chosen uuid;
        chosen_batch uuid;
        checked_at timestamptz;
begin
    if p_lease_seconds is null or p_lease_seconds not between 1 and 900 then
        raise exception 'lease must be 1..900 seconds' using errcode='22023';
    end if;
    if current_setting('transaction_isolation') <> 'read committed' then
        raise exception 'batch claim requires read committed isolation' using errcode='22023';
    end if;
    select * into strict budget from pipeline_batch_dispatch_budget where singleton for update;
    checked_at := clock_timestamp();
    if (select count(*) from pipeline_job j join pipeline_batch_item i on i.job_id=j.id
        join pipeline_batch b on b.id=i.batch_id and b.status='SEALED'
        where j.status='LEASED' and j.lease_until>checked_at) >= budget.max_leased then
        return;
    end if;
    select j.id,b.id into chosen,chosen_batch
    from pipeline_job j join pipeline_batch_item i on i.job_id=j.id
    join pipeline_batch b on b.id=i.batch_id and b.status='SEALED'
    where j.fence<j.max_attempts and (
        (j.status='QUEUED' and j.available_at<=checked_at)
        or (j.status='LEASED' and j.lease_until<=checked_at))
    order by b.last_dispatch_seq,b.created_at,b.id,
        case when j.status='LEASED' then j.lease_until else j.available_at end,i.ordinal
    limit 1 for update of j skip locked;
    if chosen is null then return; end if;
    update pipeline_batch_dispatch_budget set dispatch_seq=dispatch_seq+1 where singleton;
    update pipeline_batch set last_dispatch_seq=budget.dispatch_seq+1 where id=chosen_batch;
    return query update pipeline_job j set status='LEASED',fence=j.fence+1,
        lease_until=clock_timestamp()+make_interval(secs=>p_lease_seconds)
        where j.id=chosen returning j.*;
end;
$$;

-- Serialize renewal with the dispatch count so an uncommitted renewal
-- cannot turn an apparently expired lease into an additional live lease.
-- Consistent order: dispatch budget before job. All callers use short
-- transactions and READ COMMITTED; this is not a physical worker cap.
create or replace function pipeline_job_renew(p_id uuid,p_fence bigint,p_lease_seconds integer)
returns boolean language plpgsql as $
declare job pipeline_job%rowtype;
        checked_at timestamptz;
begin
    if p_lease_seconds is null or p_lease_seconds not between 1 and 900 then
        raise exception 'lease must be 1..900 seconds' using errcode='22023';
    end if;
    if current_setting('transaction_isolation') <> 'read committed' then
        raise exception 'renewal requires read committed isolation' using errcode='22023';
    end if;
    perform 1 from pipeline_batch_dispatch_budget where singleton for update;
    if not found then raise exception 'dispatch budget missing'; end if;
    select * into job from pipeline_job where id=p_id for update;
    if not found then return false; end if;
    checked_at := clock_timestamp();
    if job.status<>'LEASED' or p_fence is null or job.fence<>p_fence
        or job.lease_until<=checked_at then return false; end if;
    update pipeline_job set lease_until=greatest(job.lease_until,
        checked_at+make_interval(secs=>p_lease_seconds)) where id=p_id;
    return true;
end;
$;

-- Storage progress only. No financial success or completion status exists
-- yet. Distinguish expired/exhausted leases from valid active leases.
create function pipeline_batch_progress(p_batch uuid)
returns table(expected integer,received integer,sealed boolean,queued bigint,
              leased bigint,expired bigint,dead bigint)
language sql stable as $$
    select b.expected_documents,b.received_documents,b.status='SEALED',
        count(*) filter(where j.status='QUEUED'),
        count(*) filter(where j.status='LEASED' and j.lease_until>statement_timestamp()),
        count(*) filter(where j.status='LEASED' and j.lease_until<=statement_timestamp()),
        count(*) filter(where j.status='DEAD')
    from pipeline_batch b left join pipeline_batch_item i on i.batch_id=b.id
    left join pipeline_job j on j.id=i.job_id
    where b.id=p_batch group by b.id;
$$;
