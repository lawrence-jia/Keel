-- Optional, run once after Keel's core schema is initialized on a pgvector-enabled server.
CREATE EXTENSION IF NOT EXISTS vector;

-- Completed turns are immutable. Generation identifies the original, even after a rebuild.
CREATE TABLE IF NOT EXISTS t_keel_episode (
    run_id varchar(64) PRIMARY KEY REFERENCES t_keel_context_turn(run_id) ON DELETE CASCADE,
    generation bigint NOT NULL,
    model text NOT NULL,
    embedding vector NOT NULL
);
