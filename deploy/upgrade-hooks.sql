-- One-time upgrade from the SDK instance registry. Run with the old servers stopped.
-- Keep messages, memory, release history and old credentials. No old credential is reused.
BEGIN;

CREATE UNIQUE INDEX IF NOT EXISTS t_keel_run_agent_id_user_id_request_id_key
    ON t_keel_run(agent_id,user_id,request_id);
ALTER TABLE t_keel_run DROP CONSTRAINT IF EXISTS t_keel_run_user_id_request_id_key;

-- Old default-only releases can keep serving the same Agent.
UPDATE t_keel_release SET manifest = (manifest::jsonb - 'hooks' - 'serviceName' - 'contractVersion')::text
WHERE manifest::jsonb->'hooks' = '[]'::jsonb AND manifest::jsonb->>'serviceName' IS NULL;

-- An instance name is not a trusted RPC address. Require an explicit new binding.
UPDATE t_keel_release SET status='RETIRED'
WHERE manifest::jsonb ? 'hooks' AND status IN ('READY','DEPLOYING');
UPDATE t_keel_agent a SET release_id=NULL FROM t_keel_release r
WHERE a.release_id=r.release_id AND r.status='RETIRED';

UPDATE t_keel_run SET status='FAILED', error_code='INTERRUPTED', error_message='基座升级',
    finished_at=now(), update_time=now()
WHERE status NOT IN ('SUCCESS','FAILED','CANCELLED','TIMEOUT');

COMMIT;
