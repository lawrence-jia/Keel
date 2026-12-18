-- One small current snapshot per (agentId, userId). Only explicit fact edits write this row.
CREATE TABLE IF NOT EXISTS t_keel_memory (
    scope varchar(160) PRIMARY KEY,
    head bigint NOT NULL CHECK (head > 0),
    facts jsonb NOT NULL CHECK (jsonb_typeof(facts) = 'object')
);

-- Fail startup on an unmigrated database. See deploy/upgrade-memory.sql.
SELECT facts FROM t_keel_memory WHERE false;

-- Only references and metadata. The original question and answer live in t_keel_message.
CREATE TABLE IF NOT EXISTS t_keel_context_turn (
    run_id varchar(64) PRIMARY KEY REFERENCES t_keel_run(id) ON DELETE CASCADE,
    generation bigint GENERATED ALWAYS AS IDENTITY,
    revision bigint NOT NULL,
    dependencies bigint[] NOT NULL,
    input_bytes integer NOT NULL,
    dropped integer NOT NULL,
    tool_calls integer NOT NULL,
    proposal jsonb
);

-- Expiry removes a source from recall, preserving the transcript and replay.
ALTER TABLE t_keel_context_turn ADD COLUMN IF NOT EXISTS expires_at timestamptz;

CREATE INDEX IF NOT EXISTS idx_keel_context_recent ON t_keel_context_turn(generation DESC);
CREATE INDEX IF NOT EXISTS idx_keel_pending ON t_keel_context_turn(revision, generation DESC)
    WHERE proposal IS NOT NULL;
CREATE INDEX IF NOT EXISTS idx_keel_session_success ON t_keel_run(conversation_id, finished_at DESC, id DESC)
    WHERE status = 'SUCCESS';
CREATE INDEX IF NOT EXISTS idx_keel_scope_success ON t_keel_run(scope, finished_at DESC, id DESC)
    WHERE status = 'SUCCESS';
