create table pipeline_run (
    id         uuid        primary key,
    stage      text        not null,
    state      jsonb       not null,
    created_at timestamptz not null default now(),
    updated_at timestamptz not null default now()
);
