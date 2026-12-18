-- Optional, run once after Keel's core schema is initialized on a pgvector-enabled server.
CREATE EXTENSION IF NOT EXISTS vector;

-- Completed turns are immutable. Generation identifies the original, even after a rebuild.
CREATE TABLE IF NOT EXISTS t_keel_episode (
    run_id varchar(64) PRIMARY KEY REFERENCES t_keel_context_turn(run_id) ON DELETE CASCADE,
    generation bigint NOT NULL,
    model text NOT NULL,
    embedding vector NOT NULL
);

-- Replacing an item deletes its old version and its embedding in the same transaction.
CREATE TABLE IF NOT EXISTS t_keel_item_embedding (
    scope varchar(160) NOT NULL,
    version bigint NOT NULL,
    model text NOT NULL,
    embedding vector NOT NULL,
    PRIMARY KEY(scope,version),
    FOREIGN KEY(scope,version) REFERENCES t_keel_memory_item(scope,version) ON DELETE CASCADE
);

-- Only runs explicitly opted into indexing may be rebuilt. Preserve existing eligibility.
UPDATE t_keel_context_turn c SET indexable=true
FROM t_keel_episode e WHERE e.run_id=c.run_id AND e.generation=c.generation AND NOT c.indexable;

CREATE OR REPLACE VIEW v_keel_live_episode AS
SELECT t.run_id,t.generation,t.user_message_id,t.assistant_message_id,t.scope,t.conversation_id
FROM v_keel_visible_turn t
WHERE t.indexable AND NOT EXISTS (
    SELECT 1 FROM unnest(t.dependencies) dep(version)
    WHERE NOT EXISTS (SELECT 1 FROM t_keel_memory_item i WHERE i.scope=t.scope AND i.version=dep.version)
);
