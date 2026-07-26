package com.yulong.chatagent.agent.tools;

import com.yulong.chatagent.websearch.WebSearchProperties;
import com.yulong.chatagent.websearch.WebSearchRequest;
import com.yulong.chatagent.websearch.WebSearchResponse;
import com.yulong.chatagent.websearch.WebSearchResult;
import com.yulong.chatagent.websearch.WebSearchClient;
import com.yulong.chatagent.agent.runtime.CurrentChatSessionHolder;
import com.yulong.chatagent.agent.runtime.CurrentToolDeadlineHolder;
import com.yulong.chatagent.agent.runtime.CurrentTurnCitationHolder;
import com.yulong.chatagent.agent.runtime.CurrentTurnHolder;
import com.yulong.chatagent.rag.model.CitationMetadata;
import com.yulong.chatagent.rag.model.CitationSourceType;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * Native optional web search tool backed solely by Brave LLM Context.
 */
@Component
public class WebSearchTools implements Tool {

    private static final Logger log = LoggerFactory.getLogger(WebSearchTools.class);

    private final WebSearchProperties properties;
    private final WebSearchClient searchClient;
    private final ObjectProvider<CurrentTurnCitationHolder> citationHolderProvider;

    public WebSearchTools(WebSearchProperties properties,
                          WebSearchClient searchClient,
                          ObjectProvider<CurrentTurnCitationHolder> citationHolderProvider) {
        this.properties = properties;
        this.searchClient = searchClient;
        this.citationHolderProvider = citationHolderProvider;
    }

    @Override
    public String getName() {
        return "webSearchTool";
    }

    @Override
    public String getDescription() {
        return "Search the public web through Brave LLM Context.";
    }

    @Override
    public ToolType getType() {
        return ToolType.OPTIONAL;
    }

    @Override
    public ToolEffectClass effectClass() {
        // 原生 Web 搜索是只读检索，按 owned adapter contract 无副作用（ARRB-DEC-009）。
        // Phase 4 将替换底层 provider，但只读语义不变。
        return ToolEffectClass.READ_ONLY;
    }

    @Override
    public DeadlineMode deadlineMode() {
        return DeadlineMode.ENFORCED;
    }

    @Override
    public int perRunDispatchCap() {
        return Math.max(1, properties.getMaxCallsPerRun());
    }

    /**
     * Runtime availability used by the tool catalog and optional tool pool.
     */
    public boolean isAvailable() {
        return properties.isEnabled() && properties.hasConfiguredCredential();
    }

    @org.springframework.ai.tool.annotation.Tool(
            name = "webSearch",
            description = "Search the public web for current or external information. Optional arguments: maxResults, freshness (ANY, DAY, MONTH, YEAR), and comma-separated domains."
    )
    public String webSearch(
            @org.springframework.ai.tool.annotation.ToolParam(description = "Web search query") String query,
            @org.springframework.ai.tool.annotation.ToolParam(description = "Maximum results", required = false) Integer maxResults,
            @org.springframework.ai.tool.annotation.ToolParam(description = "Freshness filter", required = false) String freshness,
            @org.springframework.ai.tool.annotation.ToolParam(description = "Comma-separated domains", required = false) String domains,
            @org.springframework.ai.tool.annotation.ToolParam(description = "Opaque backend-issued route key", required = false) String routeKey) {
        CurrentToolDeadlineHolder.remainingMillisOrDefault(30_000L);
        if (!properties.isEnabled()) {
            return "Error: web search is disabled.";
        }
        if (!properties.hasConfiguredCredential()) {
            return "Error: web search credentials are not configured.";
        }

        WebSearchRequest request;
        try {
            request = WebSearchRequest.validate(
                    query,
                    maxResults,
                    freshness,
                    domains,
                    properties.getMaxResults(),
                    properties.getMaxQueryChars(),
                    properties.getDefaultMaxResults()
            );
        } catch (IllegalArgumentException e) {
            return "Error: invalid web search request - " + e.getMessage();
        }

        try {
            WebSearchResponse response = searchClient.search(request);
            CurrentToolDeadlineHolder.remainingMillisOrDefault(30_000L);
            return formatResponse(response);
        } catch (Exception e) {
            log.warn("Web search tool execution failed unexpectedly: exception={}", e.getClass().getSimpleName());
            log.debug("Web search tool unexpected failure details", e);
            return "Error: web search is temporarily unavailable.";
        }
    }

    private String formatResponse(WebSearchResponse response) {
        if (response == null) {
            return "Error: web search is temporarily unavailable.";
        }
        if (!response.success()) {
            String message = response.errorMessage() == null || response.errorMessage().isBlank()
                    ? "web search is temporarily unavailable."
                    : response.errorMessage();
            return "Error: " + message;
        }

        List<WebSearchResult> results = response.results();
        if (results == null || results.isEmpty()) {
            return "No web search results found.";
        }

        // Record structured Web citations into the turn-wide holder so KB, session-file
        // and Web share one continuous [n] sequence (ADR 0010). Only validated public
        // HTTP(S) URLs from the Brave adapter are recorded (ADR 0007); credentials and raw
        // provider payloads never enter metadata.
        List<WebSearchResult> citable = new ArrayList<>();
        for (WebSearchResult result : results) {
            if ("Note".equalsIgnoreCase(result.title()) && result.url() == null) {
                continue;
            }
            citable.add(result);
        }
        int firstCitationNumber = recordWebCitations(citable);

        StringBuilder sb = new StringBuilder("Web search results:\n");
        // When the holder assigned turn-wide numbers, the model-visible text uses [n] so
        // the final answer's [n] maps back to the recorded Web citation. Otherwise fall
        // back to plain 1-based numbering for the model-only path.
        int nextNumber = firstCitationNumber > 0 ? firstCitationNumber : 1;
        boolean useTurnWideNumbers = firstCitationNumber > 0;
        for (WebSearchResult result : results) {
            if ("Note".equalsIgnoreCase(result.title()) && result.url() == null) {
                sb.append("Note: ").append(nullToEmpty(result.snippet())).append("\n");
                continue;
            }

            if (useTurnWideNumbers) {
                sb.append("[").append(nextNumber).append("] ");
            } else {
                sb.append(nextNumber).append(". ");
            }
            nextNumber++;
            sb.append(nullToEmpty(result.title())).append("\n");
            if (hasText(result.url())) {
                sb.append("   URL: ").append(result.url()).append("\n");
            }
            if (hasText(result.snippet())) {
                sb.append("   Snippet: ")
                        .append(trimForToolOutput(result.snippet(), properties.getEffectiveMaxResultSnippetChars()))
                        .append("\n");
            }
            if (hasText(result.engine())) {
                sb.append("   Source: ").append(result.engine()).append("\n");
            }
            if (result.publishedDate() != null) {
                sb.append("   Published: ")
                        .append(DateTimeFormatter.ISO_INSTANT.format(result.publishedDate()))
                        .append("\n");
            }
        }
        return sb.toString().trim();
    }

    /**
     * Append Web citations to the turn-wide holder and return the first citation number
     * assigned to this batch. Returns 0 when no holder or session/turn context is bound,
     * in which case the tool text falls back to plain 1-based numbering without metadata.
     */
    private int recordWebCitations(List<WebSearchResult> citable) {
        if (citable.isEmpty()) {
            return 0;
        }
        CurrentTurnCitationHolder holder = citationHolderProvider.getIfAvailable();
        if (holder == null) {
            return 0;
        }
        String sessionId;
        String turnId;
        try {
            sessionId = CurrentChatSessionHolder.require();
            turnId = CurrentTurnHolder.require();
        } catch (IllegalStateException noContext) {
            return 0;
        }
        List<CitationMetadata> webCitations = new ArrayList<>(citable.size());
        for (WebSearchResult result : citable) {
            Instant publishedAt = result.publishedDate();
            webCitations.add(new CitationMetadata(
                    CitationSourceType.WEB,
                    result.host().orElse(null),
                    null,
                    nullToEmpty(result.title()),
                    null,
                    null,
                    trimForToolOutput(result.snippet(), properties.getEffectiveMaxResultSnippetChars()),
                    result.score() <= 0d ? null : result.score(),
                    "web",
                    false,
                    null,
                    null,
                    null,
                    result.url(),
                    publishedAt,
                    hasText(result.engine()) ? result.engine() : null));
        }
        return holder.appendAndGetFirstCitationNumber(sessionId, turnId, webCitations);
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private static String trimForToolOutput(String value, int maxChars) {
        if (value == null || value.length() <= maxChars) {
            return value;
        }
        return value.substring(0, maxChars) + "...";
    }
}
