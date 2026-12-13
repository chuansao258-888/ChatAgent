-- Only synthetic keys go into a connection-local table. All application reads
-- use one read-only snapshot, after the runner has verified queue drainage.
SET statement_timeout = '30s';
CREATE TEMP TABLE bp_keys (
    session_id text PRIMARY KEY, turn_id text NOT NULL, username text NOT NULL UNIQUE
);
COPY bp_keys FROM STDIN;
__COPY_ROWS__
\.
BEGIN READ ONLY;
WITH owners AS (
    SELECT id, username FROM t_user WHERE username ~ '^__PREFIX__-[0-9a-f]{8}-[0-9a-f]{3}$'
), sessions AS (
    SELECT s.id AS session_id, u.id AS user_id, u.username
    FROM owners u JOIN chat_session s ON s.user_id = u.id
), messages AS (
    SELECT session_id, turn_id, count(*) AS messages,
           count(*) FILTER (WHERE role = 'user') AS users,
           count(*) FILTER (WHERE role = 'assistant') AS assistants,
           count(*) FILTER (WHERE role = 'assistant' AND content ~ '[^[:space:]]') AS nonblank,
           count(*) FILTER (WHERE turn_completed) AS completed
    FROM chat_message JOIN sessions USING (session_id)
    GROUP BY session_id, turn_id
), metrics AS (
    SELECT m.session_id, m.turn_id, count(*) AS metrics, min(m.status) AS status,
           bool_and(m.user_id = s.user_id) AS same_user
    FROM t_chat_turn_metric m LEFT JOIN sessions s ON m.session_id = s.session_id
    WHERE s.session_id IS NOT NULL OR m.user_id IN (SELECT id FROM owners)
    GROUP BY m.session_id, m.turn_id
), dispatch AS (
    SELECT payload ->> 'sessionId' AS session_id, payload ->> 'turnId' AS turn_id,
           headers ->> 'x-idempotency-key' AS idem, status
    FROM t_mq_outbox
    WHERE event_type = 'agent.run' AND (
        payload ->> 'sessionId' IN (SELECT session_id FROM sessions)
        OR split_part(headers ->> 'x-idempotency-key', ':', 1) IN (SELECT session_id FROM sessions)
        OR payload ->> 'userId' IN (SELECT id::text FROM owners)
    )
), outboxes AS (
    SELECT session_id, turn_id, count(*) AS outboxes,
           count(*) FILTER (WHERE status = 'SENT' AND idem = session_id || ':' || turn_id) AS sent
    FROM dispatch GROUP BY session_id, turn_id
), all_keys AS (
    SELECT session_id, turn_id FROM bp_keys
    UNION SELECT session_id, turn_id FROM messages
    UNION SELECT session_id, turn_id FROM metrics
    UNION SELECT session_id, turn_id FROM outboxes
)
SELECT json_build_object(
    'sessionId', k.session_id, 'turnId', k.turn_id, 'username', s.username,
    'users', m.users, 'assistants', m.assistants, 'nonblank', m.nonblank,
    'messages', m.messages, 'completed', m.completed,
    'metrics', t.metrics, 'status', t.status, 'sameUser', t.same_user,
    'outboxes', o.outboxes, 'sent', o.sent
)
FROM all_keys k
LEFT JOIN sessions s USING (session_id)
LEFT JOIN messages m USING (session_id, turn_id)
LEFT JOIN metrics t USING (session_id, turn_id)
LEFT JOIN outboxes o USING (session_id, turn_id);
COMMIT;
