export type MessageType = "user" | "assistant" | "system" | "tool";

export interface ToolCall {
  id: string;
  type: string;
  name: string;
  arguments: string;
}

export interface ToolResponse {
  id: string;
  name: string;
  responseData: string;
}

export interface CitationMetadata {
  sourceType: "SESSION_FILE" | "KNOWLEDGE_BASE" | "WEB";
  sourceId?: string;
  documentId?: string;
  documentName?: string;
  sectionPath?: string;
  chunkIndex?: number;
  snippet?: string;
  score?: number | null;
  scoreType?: "reranker" | "fallback" | "retrieval" | "filtered" | "web";
  isFallback?: boolean;
  // Evidence-preserving Parent/Child citation fields (ADR 0009 / PHASE-01). Optional so
  // historical assistant messages that predate the refactor still render through
  // sectionPath/chunkIndex. New citations populate sourceLocator and prefer it for the
  // source-panel label.
  childId?: string;
  parentId?: string;
  sourceLocator?: string;
  // Web-only citation fields (ADR 0007 / PHASE-03). url is a backend-validated public
  // HTTP(S) address; publishedAt/provider are optional Web metadata.
  url?: string;
  publishedAt?: string;
  provider?: string;
}

export interface ChatMessageVOMetadata {
  toolCalls?: ToolCall[];
  toolResponse?: ToolResponse;
  citations?: CitationMetadata[];
  taskClarification?: TaskClarificationMetadata;
}

export interface TaskClarificationChoice {
  choiceId: string;
  label: string;
  description?: string;
  path?: string;
}

export interface TaskClarificationMetadata {
  protocolMessage: boolean;
  clarificationId: string;
  kind: "ROUTE_CHOICE" | "MISSING_DETAIL_FREE_TEXT";
  status: "PENDING" | "REPLIED" | "RESOLVED" | "CANCELLED";
  choices: TaskClarificationChoice[];
  selectedChoiceId?: string;
  /** Durable semantic request for resolved replies; never used as a UI command. */
  effectiveRequest?: string;
}

export interface ChatMessageVO {
  id: string;
  sessionId: string;
  turnId?: string;
  role: MessageType;
  content: string;
  metadata?: ChatMessageVOMetadata;
  seqNo?: number;
}

export type SseMessageType =
  | "AI_GENERATED_CONTENT"
  | "AI_THINKING"
  | "AI_EXECUTING"
  | "AI_ERROR"
  | "AI_DONE"
  | "TURN_ROLLBACK";

export interface SseMessagePayload {
  /** 消息快照；status-only 事件（AI_THINKING / AI_EXECUTING）不含此字段 */
  message?: ChatMessageVO;
  /** 状态文本；content 事件不含此字段 */
  statusText?: string;
  /** 完成标志；AI_DONE 为 true */
  done?: boolean;
  turnId?: string;
}

export interface SseMessageMetadata {
  /** 消息 ID；status-only 事件不含此字段 */
  chatMessageId?: string;
}

export interface SseMessage {
  type: SseMessageType;
  payload: SseMessagePayload;
  /** status-only 事件为 null */
  metadata: SseMessageMetadata | null;
}
