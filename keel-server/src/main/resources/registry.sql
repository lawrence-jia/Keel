CREATE TABLE IF NOT EXISTS t_keel_agent (
    agent_id varchar(64) primary key,
    name varchar(128) not null,
    description varchar(500),
    department_id varchar(64) not null,
    hook_address varchar(260),
    create_time timestamp not null default current_timestamp
);

CREATE TABLE IF NOT EXISTS t_keel_audit_log (
    id varchar(32) primary key,
    actor varchar(64) not null,
    action varchar(64) not null,
    target_type varchar(32) not null,
    target_id varchar(128) not null,
    detail varchar(500),
    create_time timestamp not null default current_timestamp
);

CREATE TABLE IF NOT EXISTS t_keel_service_access (
    department_id varchar(64) primary key,
    token_hash varchar(64) not null unique,
    can_register boolean not null default false
);

CREATE TABLE IF NOT EXISTS t_keel_credential (
    namespace varchar(64) not null,
    alias varchar(64) not null,
    nonce bytea not null,
    ciphertext bytea not null,
    update_time timestamptz not null default now(),
    primary key(namespace,alias)
);
