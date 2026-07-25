import React from "react";
import { BookOutlined, FileSearchOutlined, GlobalOutlined } from "@ant-design/icons";
import type { CitationMetadata } from "../../../types";

interface CitationSourcePanelProps {
  messageId: string;
  citations: CitationMetadata[];
}

const buildSectionLabel = (citation: CitationMetadata): string => {
  // Web citations use their title (documentName) as the primary label and surface the
  // validated URL as a safe link below. KB/session-file citations keep the Parent/Child
  // sourceLocator-aware label.
  if (citation.sourceType === "WEB") {
    return citation.documentName || citation.url || "Web source";
  }
  const documentLabel = citation.documentName || citation.documentId || "Unknown source";
  // Evidence-preserving citations carry a parser-derived sourceLocator (PDF page, slide,
  // section, range). Prefer it for new citations; historical messages without a locator
  // continue to render via sectionPath so their stored JSON is unchanged.
  if (citation.sourceLocator) {
    return `${documentLabel} · ${citation.sourceLocator}`;
  }
  const parts = [documentLabel];
  if (citation.sectionPath) {
    parts.push(citation.sectionPath);
  }
  return parts.join(" > ");
};

const sourceTypeLabel = (citation: CitationMetadata): string => {
  switch (citation.sourceType) {
    case "KNOWLEDGE_BASE":
      return "Knowledge Base";
    case "WEB":
      return "Web";
    case "SESSION_FILE":
    default:
      return "Session File";
  }
};

const isSafeHttpUrl = (value: string | undefined): value is string => {
  if (!value) {
    return false;
  }
  try {
    const url = new URL(value);
    // ADR 0007: only public HTTP(S) URLs may render as links.
    return (url.protocol === "http:" || url.protocol === "https:") && !url.username && !url.password;
  } catch {
    return false;
  }
};

const formatPublishedAt = (value: string | undefined): string | null => {
  if (!value) {
    return null;
  }
  const date = new Date(value);
  if (Number.isNaN(date.getTime())) {
    return null;
  }
  return date.toLocaleDateString(undefined, { year: "numeric", month: "short", day: "numeric" });
};

const CitationSourcePanel: React.FC<CitationSourcePanelProps> = ({
  messageId,
  citations,
}) => {
  if (!citations.length) {
    return null;
  }

  return (
    <div className="mt-4 rounded-section border border-[var(--citation-panel-border)] bg-[var(--citation-panel-bg)] px-4 py-4 shadow-chat-panel">
      <div className="mb-3 flex items-center gap-2 text-xs uppercase tracking-[0.22em] text-[#cfa871]">
        <FileSearchOutlined />
        <span>Sources</span>
      </div>
      <div className="space-y-3">
        {citations.map((citation, index) => {
          const isWeb = citation.sourceType === "WEB";
          const rawUrl = citation.url;
          const safeUrl = rawUrl !== undefined && isSafeHttpUrl(rawUrl) ? rawUrl : undefined;
          const publishedLabel = formatPublishedAt(citation.publishedAt);
          return (
            <div
              key={`${messageId}-${index + 1}`}
              id={`citation-source-${messageId}-${index + 1}`}
              data-citation-index={index + 1}
              data-document-name={citation.documentName || citation.documentId || "Unknown source"}
              className="min-w-0 rounded-inset border border-white/6 bg-white/[0.03] px-4 py-3"
            >
              <div className="flex items-start gap-3">
                <div className="mt-0.5 flex h-7 w-7 shrink-0 items-center justify-center rounded-full bg-[#2b2218] text-[11px] font-semibold text-[#f3d7b2]">
                  {index + 1}
                </div>
                <div className="min-w-0 flex-1">
                  <div className="flex min-w-0 items-start gap-2 text-sm font-medium text-[#f5e3c2]">
                    {isWeb ? (
                      <GlobalOutlined className="mt-0.5 shrink-0 text-[#cfa871]" />
                    ) : (
                      <BookOutlined className="mt-0.5 shrink-0 text-[#cfa871]" />
                    )}
                    <span className="min-w-0 whitespace-normal break-words">
                      {buildSectionLabel(citation)}
                    </span>
                  </div>
                  {isWeb && safeUrl ? (
                    <a
                      href={safeUrl}
                      target="_blank"
                      rel="noreferrer noopener"
                      className="mt-1 inline-block max-w-full truncate text-xs text-[#9cc4e8] underline underline-offset-2 hover:text-[#b6d7f0]"
                    >
                      {safeUrl}
                    </a>
                  ) : null}
                  {citation.snippet ? (
                    <p className="mt-2 whitespace-pre-wrap break-words text-sm leading-6 text-slate-300">
                      {citation.snippet}
                    </p>
                  ) : null}
                  <div className="mt-2 flex flex-wrap items-center gap-2 text-xs text-slate-400">
                    <span className="rounded-full border border-white/8 bg-white/[0.03] px-2 py-1">
                      {sourceTypeLabel(citation)}
                    </span>
                    {isWeb && citation.provider ? (
                      <span className="rounded-full border border-white/8 bg-white/[0.03] px-2 py-1">
                        {citation.provider}
                      </span>
                    ) : null}
                    {isWeb && publishedLabel ? (
                      <span>Published {publishedLabel}</span>
                    ) : null}
                    {citation.isFallback ? (
                      <span className="rounded-full border border-amber-500/20 bg-amber-500/10 px-2 py-1 text-amber-300">
                        Fallback order
                      </span>
                    ) : citation.scoreType === "filtered" ? (
                      <span className="rounded-full border border-rose-400/20 bg-rose-400/10 px-2 py-1 text-rose-200">
                        Filtered by confidence
                      </span>
                    ) : citation.scoreType === "retrieval" ? (
                      <span className="rounded-full border border-slate-400/20 bg-slate-400/10 px-2 py-1 text-slate-300">
                        Retrieval order
                      </span>
                    ) : null}
                    {!isWeb && typeof citation.chunkIndex === "number" ? (
                      <span>Chunk {citation.chunkIndex}</span>
                    ) : null}
                    {typeof citation.score === "number" ? (
                      <span>Score {citation.score.toFixed(2)}</span>
                    ) : null}
                  </div>
                </div>
              </div>
            </div>
          );
        })}
      </div>
    </div>
  );
};

export default CitationSourcePanel;
