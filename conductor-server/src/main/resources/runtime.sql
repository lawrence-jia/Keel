create table if not exists t_conductor_user (
    id varchar(64) primary key, username varchar(128) not null, role varchar(16) not null default 'user',
    token_hash varchar(64) not null unique, enabled smallint not null default 1
);
create table if not exists t_conductor_session (
    conversation_id varchar(64) primary key, user_id varchar(64) not null, title varchar(128) not null,
    last_time timestamp not null, create_time timestamp not null, update_time timestamp not null
);
create index if not exists idx_session_user on t_conductor_session(user_id, last_time);
create table if not exists t_conductor_message (
    id varchar(64) primary key, conversation_id varchar(64) not null references t_conductor_session(conversation_id),
    role varchar(16) not null, content text not null, sources text not null default '[]',
    create_time timestamp not null, update_time timestamp not null
);
create index if not exists idx_message_session on t_conductor_message(conversation_id, create_time);
create table if not exists t_conductor_run (
    id varchar(64) primary key, user_id varchar(64) not null,
    conversation_id varchar(64) not null references t_conductor_session(conversation_id),
    agent_id varchar(64) not null, scope varchar(128) not null,
    request_id varchar(64) not null, request_fingerprint varchar(64) not null,
    user_message_id varchar(64) not null, assistant_message_id varchar(64) not null,
    status varchar(16) not null, error_code varchar(32), error_message varchar(255),
    deadline_at timestamp not null, finished_at timestamp, create_time timestamp not null, update_time timestamp not null,
    unique (user_id, request_id)
);
create index if not exists idx_run_session on t_conductor_run(conversation_id, status);
