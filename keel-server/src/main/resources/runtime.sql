create table if not exists t_keel_session (
    conversation_id varchar(64) primary key, user_id varchar(64) not null, title varchar(128) not null,
    last_time timestamp not null, create_time timestamp not null, update_time timestamp not null
);
create index if not exists idx_session_user on t_keel_session(user_id, last_time);
create table if not exists t_keel_message (
    id varchar(64) primary key, conversation_id varchar(64) not null references t_keel_session(conversation_id),
    role varchar(16) not null, content text not null,
    create_time timestamp not null, update_time timestamp not null
);
create index if not exists idx_message_session on t_keel_message(conversation_id, create_time);
create table if not exists t_keel_run (
    id varchar(64) primary key, user_id varchar(64) not null,
    conversation_id varchar(64) not null references t_keel_session(conversation_id),
    agent_id varchar(64) not null, scope varchar(128) not null,
    request_id varchar(64) not null, request_fingerprint varchar(64) not null,
    user_message_id varchar(64) not null, assistant_message_id varchar(64) not null,
    status varchar(16) not null, error_code varchar(32), error_message varchar(255),
    deadline_at timestamp, finished_at timestamp, create_time timestamp not null, update_time timestamp not null,
    unique (agent_id, user_id, request_id)
);
create index if not exists idx_run_session on t_keel_run(conversation_id, status);
create index if not exists idx_run_status_recent on t_keel_run(status, create_time desc, id desc);
create index if not exists idx_run_recent on t_keel_run(create_time desc, id desc);

alter table t_keel_session add column if not exists agent_id varchar(64);
alter table t_keel_session add column if not exists context_cutoff bigint not null default 0;
-- Only explicit Hook reads pin an entire snapshot, including those served by another instance.
alter table t_keel_run add column if not exists memory_revision bigint;
alter table t_keel_run add column if not exists trace_id varchar(32);
alter table t_keel_run alter column deadline_at drop not null;
create table if not exists t_keel_event (
    sequence bigint generated always as identity primary key,
    run_id varchar(64) not null references t_keel_run(id) on delete cascade,
    kind varchar(48) not null, step integer not null,
    tool varchar(64) not null, elapsed_ms bigint not null,
    input_tokens bigint not null default 0, output_tokens bigint not null default 0,
    created_at timestamptz not null default clock_timestamp()
);
create index if not exists idx_keel_event_run on t_keel_event(run_id,sequence);
alter table t_keel_event add column if not exists hook varchar(32);
alter table t_keel_event add column if not exists action varchar(32);
alter table t_keel_event add column if not exists duration_ms bigint;
alter table t_keel_event add column if not exists model_source varchar(16);
create index if not exists idx_keel_running_deadline on t_keel_run(deadline_at) where status='RUNNING';
