-- The header serializes edits only. A read or an ordinary Run never creates it.
CREATE TABLE IF NOT EXISTS t_keel_memory (
    scope varchar(160) PRIMARY KEY,
    head bigint NOT NULL CHECK (head > 0)
);

-- Fail closed on legacy schemas. The error names the required offline migration.
SELECT (CASE WHEN attname='facts' THEN 'Run deploy/upgrade-memory-items.sql'
             ELSE 'Run deploy/upgrade-memory.sql' END)::integer
FROM pg_attribute WHERE attrelid='t_keel_memory'::regclass AND NOT attisdropped
    AND attname IN ('facts','applied');

CREATE TABLE IF NOT EXISTS t_keel_memory_item (
    scope varchar(160) REFERENCES t_keel_memory(scope) ON DELETE CASCADE,
    kind text NOT NULL CHECK (kind IN ('FACT','DOCUMENT')),
    item_key varchar(100) NOT NULL,
    version bigint NOT NULL CHECK (version > 0),
    body jsonb NOT NULL CHECK (kind <> 'FACT' OR jsonb_typeof(body) = 'string'),
    source_run_id varchar(64),
    dependencies bigint[] NOT NULL DEFAULT '{}',
    PRIMARY KEY (scope,kind,item_key),
    UNIQUE (scope,version)
);

CREATE INDEX IF NOT EXISTS idx_keel_item_dependencies ON t_keel_memory_item USING gin(dependencies)
    WHERE cardinality(dependencies)>0;
CREATE INDEX IF NOT EXISTS idx_keel_item_text ON t_keel_memory_item
    USING gin(to_tsvector('simple',item_key || ' ' || body::text));

-- Only references and metadata. The original question and answer live in t_keel_message.
CREATE TABLE IF NOT EXISTS t_keel_context_turn (
    run_id varchar(64) PRIMARY KEY REFERENCES t_keel_run(id) ON DELETE CASCADE,
    conversation_id varchar(64) NOT NULL,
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
ALTER TABLE t_keel_context_turn ADD COLUMN IF NOT EXISTS exchanges jsonb NOT NULL DEFAULT '[]';
ALTER TABLE t_keel_context_turn ADD COLUMN IF NOT EXISTS indexable boolean NOT NULL DEFAULT false;

CREATE INDEX IF NOT EXISTS idx_keel_context_session ON t_keel_context_turn(conversation_id,generation DESC);
CREATE INDEX IF NOT EXISTS idx_keel_context_indexable ON t_keel_context_turn(generation) WHERE indexable;
CREATE INDEX IF NOT EXISTS idx_keel_context_recent ON t_keel_context_turn(generation DESC);
CREATE INDEX IF NOT EXISTS idx_keel_pending ON t_keel_context_turn(revision, generation DESC)
    WHERE proposal IS NOT NULL;
CREATE INDEX IF NOT EXISTS idx_keel_session_success ON t_keel_run(conversation_id, finished_at DESC, id DESC)
    WHERE status = 'SUCCESS';
CREATE INDEX IF NOT EXISTS idx_keel_scope_success ON t_keel_run(scope, finished_at DESC, id DESC)
    WHERE status = 'SUCCESS';

-- Shared visibility boundary. A clear or expiry hides a turn from every recall path.
CREATE OR REPLACE VIEW v_keel_visible_turn AS
SELECT c.run_id,c.conversation_id,r.scope,r.user_message_id,r.assistant_message_id,
       c.generation,c.revision,c.dependencies,c.exchanges,c.indexable
FROM t_keel_context_turn c JOIN t_keel_run r ON r.id=c.run_id AND r.conversation_id=c.conversation_id
JOIN t_keel_session s ON s.conversation_id=c.conversation_id
WHERE r.status='SUCCESS' AND c.generation>s.context_cutoff
    AND (c.expires_at IS NULL OR c.expires_at>now());
