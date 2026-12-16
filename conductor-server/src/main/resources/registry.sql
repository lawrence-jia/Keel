CREATE TABLE IF NOT EXISTS t_conductor_agent (
    agent_id varchar(64) primary key,
    name varchar(128) not null,
    description varchar(500),
    system_prompt text,
    max_tool_steps integer not null default 4,
    enable_memory_proposals smallint not null default 1,
    tools_json text,
    requested_mcps_json text,
    status varchar(16) not null default 'ENABLED',
    access_mode varchar(16) not null default 'PUBLIC',
    worker_id varchar(64),
    last_seen timestamp,
    create_time timestamp not null default current_timestamp,
    update_time timestamp not null default current_timestamp
);

CREATE TABLE IF NOT EXISTS t_conductor_mcp (
    mcp_code varchar(64) primary key,
    name varchar(128) not null,
    description varchar(500),
    tools_json text,
    enabled smallint not null default 1,
    worker_id varchar(64),
    last_seen timestamp,
    create_time timestamp not null default current_timestamp,
    update_time timestamp not null default current_timestamp
);

CREATE TABLE IF NOT EXISTS t_conductor_agent_mcp_grant (
    agent_id varchar(64) not null,
    mcp_code varchar(64) not null,
    granted_by varchar(64),
    create_time timestamp not null default current_timestamp,
    primary key (agent_id, mcp_code)
);

CREATE TABLE IF NOT EXISTS t_conductor_user_agent_grant (
    user_id varchar(64) not null,
    agent_id varchar(64) not null,
    granted_by varchar(64),
    remark varchar(255),
    create_time timestamp not null default current_timestamp,
    primary key (user_id, agent_id)
);

CREATE TABLE IF NOT EXISTS t_conductor_session_messages (
    conversation_id varchar(64) not null,
    agent_id varchar(64) not null,
    user_id varchar(64) not null,
    scope varchar(128) not null,
    scope_label varchar(255),
    messages_json text not null,
    artifacts_json text,
    mutation_logs_json text,
    version bigint not null default 0,
    proactive_dirty smallint not null default 0,
    update_time timestamp not null default current_timestamp,
    primary key (conversation_id, agent_id)
);

CREATE TABLE IF NOT EXISTS t_conductor_audit_log (
    id varchar(32) primary key,
    actor varchar(64) not null,
    action varchar(64) not null,
    target_type varchar(32) not null,
    target_id varchar(128) not null,
    detail varchar(500),
    create_time timestamp not null default current_timestamp
);
