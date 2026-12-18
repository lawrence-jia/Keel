-- Run offline after upgrade-memory.sql, if needed. Any malformed snapshot aborts the transaction.
BEGIN;
LOCK TABLE t_keel_memory IN ACCESS EXCLUSIVE MODE;
CREATE TABLE t_keel_memory_item (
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

INSERT INTO t_keel_memory_item(scope,kind,item_key,version,body)
SELECT scope,'FACT',e.key,(e.value->>'version')::bigint,e.value->'value'
FROM t_keel_memory CROSS JOIN LATERAL jsonb_each(facts) e;

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM t_keel_memory_item JOIN t_keel_memory USING(scope) WHERE version>head)
        THEN RAISE EXCEPTION 'Fact version exceeds memory revision'; END IF;
    IF EXISTS (SELECT 1 FROM t_keel_run WHERE status='RUNNING')
        THEN RAISE EXCEPTION 'Drain active runs before migrating'; END IF;
END $$;
ALTER TABLE t_keel_context_turn ADD COLUMN conversation_id varchar(64);
UPDATE t_keel_context_turn c SET conversation_id=r.conversation_id FROM t_keel_run r WHERE r.id=c.run_id;
ALTER TABLE t_keel_context_turn ALTER COLUMN conversation_id SET NOT NULL;
ALTER TABLE t_keel_memory DROP COLUMN facts;
COMMIT;
