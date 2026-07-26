ALTER TABLE t_chat_turn_metric
    DROP CONSTRAINT IF EXISTS ck_t_chat_turn_metric_status;

ALTER TABLE t_chat_turn_metric
    ADD CONSTRAINT ck_t_chat_turn_metric_status
        CHECK (status IN ('SUCCESS', 'PARTIAL', 'BLOCKED', 'ERROR'));
