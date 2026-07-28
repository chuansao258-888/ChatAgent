import { render, screen, fireEvent } from "@testing-library/react";
import { describe, expect, it, vi } from "vitest";
import type { ChatMessageVO } from "../../../types";
import AgentChatHistory from "./AgentChatHistory.tsx";

function makeMessage(overrides: Partial<ChatMessageVO> & { id: string }): ChatMessageVO {
  return {
    sessionId: "session-1",
    role: "assistant",
    content: "",
    ...overrides,
  };
}

describe("AgentChatHistory", () => {
  it("renders assistant messages without a trace panel", () => {
    const messages: ChatMessageVO[] = [
      makeMessage({
        id: "assistant-1",
        role: "assistant",
        content: "普通回答",
      }),
    ];

    render(
      <AgentChatHistory messages={messages} />,
    );

    expect(screen.getByText("普通回答")).toBeDefined();
    expect(screen.queryByText("深度思考详情")).toBeNull();
  });

  it("renders durable opaque clarification choices and submits only the selected choice", () => {
    const onSelect = vi.fn();
    const clarification = {
      protocolMessage: true as const,
      clarificationId: "clarification-1",
      kind: "ROUTE_CHOICE" as const,
      status: "PENDING" as const,
      choices: [
        { choiceId: "c1", label: "Orders", path: "Business / Orders" },
        { choiceId: "c2", label: "Inventory", path: "Business / Inventory" },
      ],
    };
    render(
      <AgentChatHistory
        messages={[makeMessage({
          id: "clarification-prompt",
          content: "Please choose",
          metadata: { taskClarification: clarification },
        })]}
        onSelectClarification={onSelect}
      />,
    );

    fireEvent.click(screen.getByRole("button", { name: /Inventory/ }));

    expect(onSelect).toHaveBeenCalledWith(clarification, clarification.choices[1]);
    expect(document.body.textContent).not.toContain("nodeId");
  });

  it("does not render stale choices after a persisted reply for the clarification", () => {
    const clarification = {
      protocolMessage: true as const,
      clarificationId: "clarification-1",
      kind: "ROUTE_CHOICE" as const,
      status: "PENDING" as const,
      choices: [{ choiceId: "opaque-1", label: "Orders" }],
    };

    render(
      <AgentChatHistory messages={[
        makeMessage({
          id: "clarification-prompt",
          content: "Please choose",
          metadata: { taskClarification: clarification },
        }),
        makeMessage({
          id: "clarification-reply",
          role: "user",
          content: "Orders",
          metadata: {
            taskClarification: {
              ...clarification,
              status: "REPLIED",
              choices: [],
              selectedChoiceId: "opaque-1",
            },
          },
        }),
      ]} />,
    );

    expect(screen.queryByRole("button", { name: "Orders" })).toBeNull();
  });

  it("keeps pending choices after a non-terminal failed clarification reply", () => {
    const onSelect = vi.fn();
    const clarification = {
      protocolMessage: true as const,
      clarificationId: "clarification-1",
      kind: "ROUTE_CHOICE" as const,
      status: "PENDING" as const,
      choices: [{ choiceId: "opaque-1", label: "Orders" }],
    };

    render(
      <AgentChatHistory
        messages={[
          makeMessage({
            id: "clarification-prompt",
            content: "Please choose",
            metadata: { taskClarification: clarification },
          }),
          makeMessage({
            id: "clarification-failed-reply",
            role: "user",
            content: "the orders option",
            metadata: {
              taskClarification: {
                ...clarification,
                status: "PENDING",
                choices: [],
              },
            },
          }),
        ]}
        onSelectClarification={onSelect}
      />,
    );

    fireEvent.click(screen.getByRole("button", { name: "Orders" }));

    expect(onSelect).toHaveBeenCalledWith(clarification, clarification.choices[0]);
  });

  it("groups consecutive tool activity messages into one collapsible row", () => {
    const messages: ChatMessageVO[] = [
      makeMessage({ id: "user-1", role: "user", content: "Check current status" }),
      makeMessage({
        id: "assistant-tool-call-1",
        role: "assistant",
        content: "",
        metadata: {
          toolCalls: [
            {
              id: "call-1",
              type: "function",
              name: "webSearch",
              arguments: "{\"query\":\"status\"}",
            },
          ],
        },
      }),
      makeMessage({
        id: "tool-1",
        role: "tool",
        content: "first raw tool output",
        metadata: {
          toolResponse: {
            id: "call-1",
            name: "webSearch",
            responseData: "first public result payload",
          },
        },
      }),
      makeMessage({
        id: "assistant-tool-call-2",
        role: "assistant",
        content: "",
        metadata: {
          toolCalls: [
            {
              id: "call-2",
              type: "function",
              name: "webSearch",
              arguments: "{\"query\":\"status followup\"}",
            },
          ],
        },
      }),
      makeMessage({
        id: "tool-2",
        role: "tool",
        content: "second raw tool output",
        metadata: {
          toolResponse: {
            id: "call-2",
            name: "webSearch",
            responseData: "second public result payload",
          },
        },
      }),
      makeMessage({
        id: "assistant-1",
        role: "assistant",
        content: "The source-backed answer is ready.",
      }),
    ];

    const { container } = render(<AgentChatHistory messages={messages} />);

    const activity = screen.getByRole("button", {
      name: /Tool activity 2 calls webSearch x2/,
    });
    expect(activity).toBeDefined();
    expect(screen.queryByText(/first public result payload/)).toBeNull();
    expect(container.querySelector("[data-chat-message-id='tool-1']")).toBeNull();

    fireEvent.click(activity);

    expect(screen.getByText(/first public result payload/)).toBeDefined();
    expect(screen.getByText(/second public result payload/)).toBeDefined();
    expect(container.querySelector("[data-chat-message-id='tool-1']")).not.toBeNull();
    expect(container.querySelector("[data-chat-message-id='tool-2']")).not.toBeNull();
  });

  it("keeps citation indexes, source order, and click navigation aligned", () => {
    const scrollIntoView = vi.fn();
    HTMLElement.prototype.scrollIntoView = scrollIntoView;
    const longName = `${"quarterly-evidence-".repeat(8)}.md`;
    const messages: ChatMessageVO[] = [
      makeMessage({
        id: "assistant-citations",
        content: "**Claim one** [1][2]",
        metadata: {
          citations: [
            {
              sourceType: "KNOWLEDGE_BASE",
              sourceId: "kb-1",
              documentId: "doc-1",
              documentName: longName,
              sectionPath: "Policy > Review",
              childId: "child-1",
              parentId: "parent-1",
              sourceLocator: "Page 12 > block 1",
              chunkIndex: 0,
              snippet: "A long snippet with **literal Markdown** and enough evidence to wrap without being hidden.",
              score: 0.91,
              scoreType: "reranker",
            },
            {
              sourceType: "SESSION_FILE",
              sourceId: "file-2",
              documentId: "doc-2",
              documentName: "notes.txt",
              sectionPath: "chunk[1]",
              chunkIndex: 1,
              snippet: "Second source snippet.",
              score: 0.82,
              scoreType: "retrieval",
            },
          ],
        },
      }),
    ];

    const { container } = render(<AgentChatHistory messages={messages} />);

    const inlineTags = screen.getAllByRole("button", { name: /Citation \d:/ });
    expect(inlineTags.map((tag) => tag.textContent)).toEqual(["[1]", "[2]"]);

    const sourceCards = Array.from(
      container.querySelectorAll<HTMLElement>("[id^='citation-source-assistant-citations-']"),
    );
    expect(sourceCards.map((card) => card.dataset.citationIndex)).toEqual(["1", "2"]);
    expect(sourceCards[0].textContent).toContain("Page 12 > block 1");
    expect(sourceCards.map((card) => card.dataset.documentName)).toEqual([
      longName,
      "notes.txt",
    ]);
    expect(screen.getByText(/literal Markdown/).textContent).toContain("**literal Markdown**");
    expect(screen.getByText("Knowledge Base")).toBeDefined();
    expect(screen.getByText("Session File")).toBeDefined();
    expect(screen.getByText("Chunk 0")).toBeDefined();
    expect(screen.getByText("Score 0.91")).toBeDefined();
    expect(screen.getByText(`${longName} · Page 12 > block 1`)).toBeDefined();
    expect(screen.getByText("notes.txt > chunk[1]")).toBeDefined();

    fireEvent.click(inlineTags[1]);
    expect(scrollIntoView).toHaveBeenCalledTimes(1);
    expect(scrollIntoView.mock.instances[0]).toBe(sourceCards[1]);
  });

  it("navigates citations by rendered tag index when citations appear out of order", () => {
    const scrollIntoView = vi.fn();
    HTMLElement.prototype.scrollIntoView = scrollIntoView;
    const messages: ChatMessageVO[] = [
      makeMessage({
        id: "assistant-reordered-citations",
        content: "Second source first [2], then first source [1].",
        metadata: {
          citations: [
            {
              sourceType: "KNOWLEDGE_BASE",
              sourceId: "kb-1",
              documentId: "doc-1",
              documentName: "first.md",
              chunkIndex: 0,
              snippet: "First source.",
              score: 0.91,
              scoreType: "reranker",
            },
            {
              sourceType: "KNOWLEDGE_BASE",
              sourceId: "kb-1",
              documentId: "doc-2",
              documentName: "second.md",
              chunkIndex: 1,
              snippet: "Second source.",
              score: 0.87,
              scoreType: "reranker",
            },
          ],
        },
      }),
    ];

    const { container } = render(<AgentChatHistory messages={messages} />);

    const inlineTags = screen.getAllByRole("button", { name: /Citation \d:/ });
    expect(inlineTags.map((tag) => tag.textContent)).toEqual(["[2]", "[1]"]);
    expect(inlineTags.map((tag) => tag.getAttribute("data-citation-index"))).toEqual([
      "2",
      "1",
    ]);

    const sourceCards = Array.from(
      container.querySelectorAll<HTMLElement>(
        "[id^='citation-source-assistant-reordered-citations-']",
      ),
    );
    fireEvent.click(inlineTags[0]);
    fireEvent.click(inlineTags[1]);
    expect(scrollIntoView).toHaveBeenCalledTimes(2);
    expect(scrollIntoView.mock.instances[0]).toBe(sourceCards[1]);
    expect(scrollIntoView.mock.instances[1]).toBe(sourceCards[0]);
  });

  it("renders Web citations with a safe public link and provider/published metadata", () => {
    const messages: ChatMessageVO[] = [
      makeMessage({
        id: "assistant-web-citation",
        content: "External update [1]",
        metadata: {
          citations: [
            {
              sourceType: "WEB",
              documentName: "Spring Boot Reference",
              url: "https://spring.io/reference",
              publishedAt: "2026-01-15T00:00:00Z",
              provider: "Brave",
              snippet: "Official framework docs",
            },
          ],
        },
      }),
    ];

    const { container } = render(<AgentChatHistory messages={messages} />);

    const sourceCards = Array.from(
      container.querySelectorAll<HTMLElement>(
        "[id^='citation-source-assistant-web-citation-']",
      ),
    );
    expect(sourceCards).toHaveLength(1);
    expect(screen.getByText("Web")).toBeDefined();
    expect(screen.getByText("Brave")).toBeDefined();
    expect(screen.getByText(/Published /)).toBeDefined();

    const link = screen.getByRole("link", { name: "https://spring.io/reference" }) as HTMLAnchorElement;
    expect(link.href).toBe("https://spring.io/reference");
    expect(link.target).toBe("_blank");
    expect(link.rel).toBe("noreferrer noopener");
  });

  it("does not render a link for a Web citation whose URL is not public HTTP(S)", () => {
    const messages: ChatMessageVO[] = [
      makeMessage({
        id: "assistant-web-unsafe",
        content: "Local reference [1]",
        metadata: {
          citations: [
            {
              sourceType: "WEB",
              documentName: "Internal Note",
              url: "file:///etc/passwd",
              provider: "Brave",
            },
          ],
        },
      }),
    ];

    render(<AgentChatHistory messages={messages} />);

    expect(screen.queryByRole("link")).toBeNull();
    expect(screen.getByText("Internal Note")).toBeDefined();
  });
});
