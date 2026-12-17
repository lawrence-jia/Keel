CREATE TABLE IF NOT EXISTS t_keel_agent (
    agent_id varchar(64) primary key,
    name varchar(128) not null,
    description varchar(500),
    system_prompt text,
    max_tool_steps integer not null default 4,
    enable_memory_proposals smallint not null default 1,
    tools_json text,
    requested_mcps_json text,
    status varchar(16) not null default 'ENABLED',
    create_time timestamp not null default current_timestamp,
    update_time timestamp not null default current_timestamp
);

CREATE TABLE IF NOT EXISTS t_keel_mcp (
    mcp_code varchar(64) primary key,
    name varchar(128) not null,
    description varchar(500),
    tools_json text,
    enabled smallint not null default 1,
    create_time timestamp not null default current_timestamp,
    update_time timestamp not null default current_timestamp
);

CREATE TABLE IF NOT EXISTS t_keel_agent_mcp_grant (
    agent_id varchar(64) not null,
    mcp_code varchar(64) not null,
    granted_by varchar(64),
    create_time timestamp not null default current_timestamp,
    primary key (agent_id, mcp_code)
);

CREATE TABLE IF NOT EXISTS t_keel_session_messages (
    conversation_id varchar(64) not null,
    agent_id varchar(64) not null,
    user_id varchar(64) not null,
    scope varchar(128) not null,
    scope_label varchar(255),
    messages_json text not null,
    update_time timestamp not null default current_timestamp,
    primary key (conversation_id, agent_id)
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

CREATE TABLE IF NOT EXISTS t_keel_release (
    release_id varchar(64) primary key,
    environment varchar(64) not null,
    department_id varchar(64) not null,
    manifest text not null,
    status varchar(16) not null,
    error varchar(500),
    create_time timestamp not null default current_timestamp
);
CREATE TABLE IF NOT EXISTS t_keel_service_access (
    department_id varchar(64) primary key,
    token_hash varchar(64) not null unique,
    can_publish boolean not null default false
);

-- Existing installations retain historical rows. Only explicitly bound agents can accept requests.
ALTER TABLE t_keel_agent ADD COLUMN IF NOT EXISTS release_id varchar(64);
ALTER TABLE t_keel_agent ADD COLUMN IF NOT EXISTS department_id varchar(64);
ALTER TABLE t_keel_mcp ADD COLUMN IF NOT EXISTS release_id varchar(64);
ALTER TABLE t_keel_mcp ADD COLUMN IF NOT EXISTS department_id varchar(64);

CREATE TABLE IF NOT EXISTS t_keel_credential (
    namespace varchar(64) not null,
    alias varchar(64) not null,
    nonce bytea not null,
    ciphertext bytea not null,
    update_time timestamptz not null default now(),
    primary key(namespace,alias)
);

-- Require a new explicit binding for releases predating the single-agent manifest.
UPDATE t_keel_agent a SET release_id=NULL FROM t_keel_release r
WHERE a.release_id=r.release_id AND (r.manifest::jsonb->>'agentId') IS DISTINCT FROM a.agent_id;
