-- Z.AI Coding now uses the documented glm-5.1 model identity for Agent rows.
-- Keep existing chat_options unchanged; this migration only normalizes model ids.

UPDATE agent
SET model = 'glm-5.1'
WHERE model = 'glm-5.2';

DO $$
BEGIN
    IF to_regclass('public.agent_template') IS NOT NULL THEN
        UPDATE agent_template
        SET model = 'glm-5.1'
        WHERE model = 'glm-5.2';
    END IF;
END $$;
