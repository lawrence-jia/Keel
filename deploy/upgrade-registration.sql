-- Apply offline to the previous schema. Re-provision callback credentials before resuming traffic.
BEGIN;
LOCK TABLE t_keel_agent, t_keel_run IN ACCESS EXCLUSIVE MODE;
DO $$
BEGIN
    IF EXISTS (SELECT FROM t_keel_run WHERE status='RUNNING') THEN
        RAISE EXCEPTION 'Drain active runs before migrating';
    END IF;
    IF EXISTS (SELECT FROM t_keel_agent a LEFT JOIN t_keel_release r USING(release_id)
        WHERE a.release_id IS NOT NULL AND (r.department_id IS DISTINCT FROM a.department_id
            OR r.manifest::jsonb->>'agentId' IS DISTINCT FROM a.agent_id)) THEN
        RAISE EXCEPTION 'Resolve ambiguous agent ownership before migrating';
    END IF;
END $$;

ALTER TABLE t_keel_agent ADD COLUMN hook_address varchar(260), ALTER COLUMN department_id SET NOT NULL;
UPDATE t_keel_agent a SET hook_address=r.manifest::jsonb->>'hookAddress'
    FROM t_keel_release r WHERE a.release_id=r.release_id;
ALTER TABLE t_keel_agent DROP COLUMN release_id, DROP COLUMN max_tool_steps, DROP COLUMN status, DROP COLUMN update_time;
ALTER TABLE t_keel_run DROP COLUMN release_id;
ALTER TABLE t_keel_event DROP COLUMN service_version;
ALTER TABLE t_keel_service_access RENAME COLUMN can_publish TO can_register;
DROP TABLE t_keel_release;
COMMIT;
