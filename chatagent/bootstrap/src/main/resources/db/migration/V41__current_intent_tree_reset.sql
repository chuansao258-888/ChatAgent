-- Collapse the intent tree to a single current state.
--
-- Draft/published copies, per-node versions and the assistant's active version
-- pointer are removed outright. Existing intent configuration has no retention
-- value, so rows are cleared before the structural change instead of being
-- backfilled, archived or dual-read.

DELETE FROM intent_knowledge_base;

DELETE FROM intent_node;

ALTER TABLE agent
    DROP COLUMN IF EXISTS active_intent_version;

DROP INDEX IF EXISTS idx_intent_node_agent_version;

ALTER TABLE intent_node
    DROP COLUMN IF EXISTS version,
    DROP COLUMN IF EXISTS status;

ALTER TABLE intent_node
    ADD COLUMN IF NOT EXISTS aliases JSONB NOT NULL DEFAULT '[]'::jsonb,
    ADD COLUMN IF NOT EXISTS negative_examples JSONB NOT NULL DEFAULT '[]'::jsonb;

CREATE INDEX IF NOT EXISTS idx_intent_node_agent_sort
    ON intent_node(agent_id, sort_order);
