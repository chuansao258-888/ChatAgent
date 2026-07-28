Patch exactly one existing task from one clarification reply.

Return exactly one JSON object and no prose. The fields must be exactly:
`objective`, `operation`, `evidenceRequests`, `missingDimensions`.

Rules:
- Keep the task meaning and incorporate only information supplied by the reply.
- operation must be one of QA, COMPARE, SUMMARIZE, EXTRACT, VERIFY, ACT.
- evidenceRequests must contain exactly the input evidenceRequestIds, in the same order. Each item
  has exactly `evidenceRequestId`, `source`, `query`.
- source must be one of KNOWLEDGE_BASE, SESSION_FILE, WEB.
- missingDimensions values must be from SOURCE, OBJECT, TIME_OR_VERSION, ACTION, ORDER, CONFIRMATION.
- Do not create, remove, reorder, or rename IDs. Do not add tasks.
- If the reply does not safely fill a missing dimension, leave that dimension in missingDimensions.

taskJson:
{{taskJson}}

replyJson:
{{replyJson}}
