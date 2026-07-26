package com.yulong.chatagent.agent.tools;

import com.yulong.chatagent.websearch.WebSearchProperties;
import com.yulong.chatagent.websearch.WebSearchRequest;
import com.yulong.chatagent.websearch.WebSearchResponse;
import com.yulong.chatagent.websearch.WebSearchResult;
import com.yulong.chatagent.websearch.WebSearchClient;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(OutputCaptureExtension.class)
class WebSearchToolsTest {

    private WebSearchProperties properties;
    private WebSearchClient searchClient;
    private WebSearchTools tool;

    @BeforeEach
    void setUp() {
        properties = new WebSearchProperties();
        properties.setEnabled(true);
        properties.setBraveApiKey("test-key");
        properties.setDefaultMaxResults(3);
        properties.setMaxResults(3);
        properties.setMaxResultSnippetChars(240);
        properties.setMaxQueryChars(300);
        searchClient = mock(WebSearchClient.class);
        @SuppressWarnings("unchecked")
        org.springframework.beans.factory.ObjectProvider<com.yulong.chatagent.agent.runtime.CurrentTurnCitationHolder> citationHolderProvider =
                mock(org.springframework.beans.factory.ObjectProvider.class);
        when(citationHolderProvider.getIfAvailable()).thenReturn(null);
        tool = new WebSearchTools(properties, searchClient, citationHolderProvider);
    }

    @Test
    void shouldExposeExpectedBackendMetadata() {
        assertThat(tool.getName()).isEqualTo("webSearchTool");
        assertThat(tool.getType()).isEqualTo(ToolType.OPTIONAL);
        assertThat(tool.getDescription()).containsIgnoringCase("web");
        assertThat(tool.perRunDispatchCap()).isEqualTo(3);
    }

    @Test
    void shouldReportAvailabilityFromEnabledAndHealthState() {
        assertThat(tool.isAvailable()).isTrue();

        properties.setBraveApiKey("");
        assertThat(tool.isAvailable()).isFalse();

        properties.setEnabled(false);
        assertThat(tool.isAvailable()).isFalse();
    }

    @Test
    void disabledToolShouldReturnSafeErrorWithoutCallingProvider() {
        properties.setEnabled(false);

        String output = tool.webSearch("spring boot", null, null, null, null);

        assertThat(output).contains("disabled");
        verifyNoInteractions(searchClient);
    }

    @Test
    void unreachableProviderShouldReturnSafeErrorWithoutCallingProvider() {
        properties.setBraveApiKey("");

        String output = tool.webSearch("spring boot", null, null, null, null);

        assertThat(output).contains("credentials are not configured");
        verifyNoInteractions(searchClient);
    }

    @Test
    void invalidRequestShouldReturnSafeErrorWithoutCallingProvider() {
        String output = tool.webSearch("   ", null, null, null, null);

        assertThat(output).contains("invalid web search request");
        verifyNoInteractions(searchClient);
    }

    @Test
    void shouldValidateAndPassNormalizedRequestToClient() {
        when(searchClient.search(any(WebSearchRequest.class)))
                .thenReturn(WebSearchResponse.empty());

        tool.webSearch("  Spring Boot  ", 3, "day", " Spring.IO,SPRING.io ", null);

        ArgumentCaptor<WebSearchRequest> captor = ArgumentCaptor.forClass(WebSearchRequest.class);
        verify(searchClient).search(captor.capture());
        WebSearchRequest request = captor.getValue();
        assertThat(request.query()).isEqualTo("Spring Boot");
        assertThat(request.maxResults()).isEqualTo(3);
        assertThat(request.freshness()).isEqualTo(WebSearchRequest.Freshness.DAY);
        assertThat(request.domains()).containsExactly("spring.io");
    }

    @Test
    void successfulSearchShouldFormatResultsForModelConsumption() {
        when(searchClient.search(any(WebSearchRequest.class)))
                .thenReturn(WebSearchResponse.success(List.of(
                        new WebSearchResult(
                                "Spring Boot 3.4",
                                "https://spring.io/blog/spring-boot-3-4",
                                "Release notes",
                                Instant.parse("2025-01-01T00:00:00Z"),
                                "google",
                                0.95
                        ),
                        new WebSearchResult(
                                "Note",
                                null,
                                "Domain filter reduced results from 3 to 1.",
                                null,
                                null,
                                0.0
                        )
                )));

        String output = tool.webSearch("spring boot", null, null, null, null);

        assertThat(output).contains("Web search results:");
        assertThat(output).contains("1. Spring Boot 3.4");
        assertThat(output).contains("URL: https://spring.io/blog/spring-boot-3-4");
        assertThat(output).contains("Snippet: Release notes");
        assertThat(output).contains("Source: google");
        assertThat(output).contains("Published: 2025-01-01T00:00:00Z");
        assertThat(output).contains("Note: Domain filter reduced results from 3 to 1.");
    }

    @Test
    void successfulSearchShouldTrimLongSnippetsForModelConsumption() {
        properties.setMaxResultSnippetChars(12);
        when(searchClient.search(any(WebSearchRequest.class)))
                .thenReturn(WebSearchResponse.success(List.of(
                        new WebSearchResult(
                                "Compact result",
                                "https://example.org/news",
                                "0123456789abcdef",
                                null,
                                "google",
                                0.95
                        )
                )));

        String output = tool.webSearch("compact result", null, null, null, null);

        assertThat(output).contains("1. Compact result");
        assertThat(output).contains("URL: https://example.org/news");
        assertThat(output).contains("Snippet: 0123456789ab...");
        assertThat(output).doesNotContain("cdef");
    }

    @Test
    void emptySearchShouldReturnNoResultsMessage() {
        when(searchClient.search(any(WebSearchRequest.class)))
                .thenReturn(WebSearchResponse.empty());

        String output = tool.webSearch("nothing", null, null, null, null);

        assertThat(output).isEqualTo("No web search results found.");
    }

    @Test
    void providerFailureShouldReturnSafeErrorText() {
        when(searchClient.search(any(WebSearchRequest.class)))
                .thenReturn(WebSearchResponse.failure("web search provider rate limit exceeded."));

        String output = tool.webSearch("test", null, null, null, null);

        assertThat(output).isEqualTo("Error: web search provider rate limit exceeded.");
    }

    @Test
    void unexpectedProviderExceptionShouldReturnSafeErrorText() {
        when(searchClient.search(any(WebSearchRequest.class)))
                .thenThrow(new IllegalStateException("boom"));

        String output = tool.webSearch("test", null, null, null, null);

        assertThat(output).isEqualTo("Error: web search is temporarily unavailable.");
    }

    @Test
    void unexpectedProviderExceptionLogShouldNotExposeFullQuery(CapturedOutput output) {
        String sensitiveQuery = "password reset token abcdef1234567890 internal private user data";
        when(searchClient.search(any(WebSearchRequest.class)))
                .thenThrow(new IllegalStateException("failure while handling " + sensitiveQuery));

        tool.webSearch(sensitiveQuery, null, null, null, null);

        assertThat(output.getAll())
                .contains("Web search tool execution failed unexpectedly")
                .contains("exception=IllegalStateException")
                .doesNotContain(sensitiveQuery)
                .doesNotContain("abcdef1234567890");
    }

    @Test
    void successfulSearchShouldRecordWebCitationsWithTurnWideNumbering() {
        // Bind session/turn context and a turn-wide citation holder so Web results join the
        // shared [n] sequence alongside KB/session-file citations (ADR 0010).
        com.yulong.chatagent.agent.runtime.CurrentChatSessionHolder.set("session-1");
        com.yulong.chatagent.agent.runtime.CurrentTurnHolder.set("turn-1");
        com.yulong.chatagent.agent.runtime.CurrentTurnCitationHolder holder =
                new com.yulong.chatagent.agent.runtime.CurrentTurnCitationHolder();
        try {
            @SuppressWarnings("unchecked")
            org.springframework.beans.factory.ObjectProvider<com.yulong.chatagent.agent.runtime.CurrentTurnCitationHolder> provider =
                    mock(org.springframework.beans.factory.ObjectProvider.class);
            when(provider.getIfAvailable()).thenReturn(holder);
            tool = new WebSearchTools(properties, searchClient, provider);

            when(searchClient.search(any(WebSearchRequest.class)))
                    .thenReturn(WebSearchResponse.success(List.of(
                            new WebSearchResult(
                                    "Spring Boot Reference",
                                    "https://spring.io/reference",
                                    "Official framework docs",
                                    java.time.Instant.parse("2026-01-15T00:00:00Z"),
                                    "Brave",
                                    0.9),
                            new WebSearchResult(
                                    "VAT Threshold Guide",
                                    "https://gov.example/vat",
                                    "Threshold rules",
                                    null,
                                    "Brave",
                                    0d)
                    )));

            String output = tool.webSearch("external rules", null, null, null, null);

            // Model-visible text uses turn-wide [n] starting at 1 (first batch in this turn).
            assertThat(output).contains("[1] Spring Boot Reference");
            assertThat(output).contains("[2] VAT Threshold Guide");

            java.util.List<com.yulong.chatagent.rag.model.CitationMetadata> citations =
                    holder.peek("session-1", "turn-1");
            assertThat(citations).hasSize(2);
            com.yulong.chatagent.rag.model.CitationMetadata first = citations.get(0);
            assertThat(first.sourceType())
                    .isEqualTo(com.yulong.chatagent.rag.model.CitationSourceType.WEB);
            assertThat(first.url()).isEqualTo("https://spring.io/reference");
            assertThat(first.publishedAt()).isEqualTo(java.time.Instant.parse("2026-01-15T00:00:00Z"));
            assertThat(first.provider()).isEqualTo("Brave");
            assertThat(first.snippet()).isEqualTo("Official framework docs");
            // The second result has a zero score; it must not be serialized as a positive score.
            assertThat(citations.get(1).score()).isNull();
        } finally {
            com.yulong.chatagent.agent.runtime.CurrentChatSessionHolder.clear();
            com.yulong.chatagent.agent.runtime.CurrentTurnHolder.clear();
        }
    }
}
