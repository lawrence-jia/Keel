-- One-time, offline PostgreSQL migration. Back up the schema first.
-- All authoritative messages, runs, credentials and historical manifests are retained.
BEGIN;

-- The old compactor kept the complete change log. Refuse incomplete logs.
DO $$
BEGIN
    IF EXISTS (
        SELECT 1 FROM t_keel_memory m LEFT JOIN t_keel_memory_change c USING(scope)
        GROUP BY m.scope,m.head HAVING count(c.revision) <> m.head OR coalesce(max(c.revision),0) <> m.head
    ) THEN RAISE EXCEPTION 'Incomplete memory change log'; END IF;
    IF EXISTS (SELECT 1 FROM t_keel_run WHERE status='RUNNING')
        THEN RAISE EXCEPTION 'Drain active runs before migrating'; END IF;
END $$;

ALTER TABLE t_keel_memory ADD COLUMN facts jsonb NOT NULL DEFAULT '{}'::jsonb;
WITH latest AS (
    SELECT DISTINCT ON (scope,fact) scope,fact,revision,body
    FROM t_keel_memory_change ORDER BY scope,fact,revision DESC
), snapshots AS (
    SELECT scope,jsonb_object_agg(fact,jsonb_build_object('version',revision,'value',body)) AS facts
    FROM latest WHERE body IS NOT NULL GROUP BY scope
)
UPDATE t_keel_memory m SET facts=s.facts FROM snapshots s WHERE m.scope=s.scope;
DELETE FROM t_keel_memory WHERE head=0;
ALTER TABLE t_keel_memory DROP COLUMN applied, DROP COLUMN snapshot,
    ALTER COLUMN head DROP DEFAULT, ALTER COLUMN facts DROP DEFAULT,
    ADD CHECK (head > 0), ADD CHECK (jsonb_typeof(facts)='object');

CREATE TABLE t_keel_context_turn (
    run_id varchar(64) PRIMARY KEY REFERENCES t_keel_run(id) ON DELETE CASCADE,
    generation bigint GENERATED ALWAYS AS IDENTITY,
    revision bigint NOT NULL,
    dependencies bigint[] NOT NULL,
    input_bytes integer NOT NULL,
    dropped integer NOT NULL,
    tool_calls integer NOT NULL,
    proposal jsonb
);

-- v1 stamped the revision at commit, not recall. Reuse old short history only where
-- facts were never overwritten/deleted. Earlier dependencies cannot otherwise be proved.
WITH safe AS (
    SELECT scope FROM t_keel_memory_change GROUP BY scope
    HAVING count(*)=count(DISTINCT fact) AND count(*)=count(body)
), turns AS (
    SELECT r.id,r.scope,t.generation,t.reply::jsonb AS reply,(t.reply::jsonb->>'revision')::bigint AS revision,
           bool_or(t.reply::jsonb->>'proposal' IS NOT NULL)
              OVER (PARTITION BY t.scope,t.conversation ORDER BY t.generation) AS provisional
    FROM t_keel_memory_turn t JOIN t_keel_run r
        ON r.scope=t.scope AND r.conversation_id=t.conversation AND r.request_id=t.request_id
    WHERE r.status='SUCCESS' AND (t.scope IN (SELECT scope FROM safe)
        OR NOT EXISTS (SELECT 1 FROM t_keel_memory m WHERE m.scope=t.scope))
)
INSERT INTO t_keel_context_turn(run_id,revision,dependencies,input_bytes,dropped,tool_calls,proposal)
SELECT t.id,t.revision,
       ARRAY(SELECT c.revision FROM t_keel_memory_change c WHERE c.scope=t.scope AND c.revision<=t.revision)
           || CASE WHEN t.provisional THEN ARRAY[0::bigint] ELSE ARRAY[]::bigint[] END,
       (reply->>'inputBytes')::integer,(reply->>'dropped')::integer,(reply->>'toolCalls')::integer,
       nullif(reply->'proposal','null'::jsonb)
FROM turns t ORDER BY t.generation;

-- Remove exactly one internal prefix, including when the supplied ID itself began with agent-.
UPDATE t_keel_run SET request_id='!' || substr(request_id,7) WHERE request_id LIKE 'agent-%';
UPDATE t_keel_run SET request_id=substr(request_id,2) WHERE request_id LIKE '!%';

-- Never silently turn gated tools into direct tools. Revalidate trusted local bindings too.
UPDATE t_keel_release SET status='RETIRED'
WHERE status='READY' AND (manifest::jsonb->>'localHooks'='true' OR EXISTS (
    SELECT 1 FROM jsonb_array_elements(manifest::jsonb->'tools') tool WHERE tool->>'mcpCode' IS NOT NULL
));
UPDATE t_keel_agent a SET release_id=NULL FROM t_keel_release r
WHERE a.release_id=r.release_id AND r.status='RETIRED';

ALTER TABLE t_keel_agent DROP COLUMN requested_mcps_json, DROP COLUMN tools_json,
    DROP COLUMN system_prompt, DROP COLUMN enable_memory_proposals;
DROP TABLE t_keel_agent_mcp_grant, t_keel_mcp, t_keel_memory_change, t_keel_memory_turn;
COMMIT;
