package com.yulong.chatagent.rag.ingestion;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yulong.chatagent.rag.ingestion.model.KnowledgeChunkDraft;
import com.yulong.chatagent.rag.ingestion.model.ParentChildChunkDraft;
import com.yulong.chatagent.rag.model.RagSourceType;
import com.yulong.chatagent.rag.parser.ParseSegment;
import com.yulong.chatagent.rag.parser.SegmentType;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Unified adapter that consumes immutable ParseSegments and delegates format-specific
 * Parent/Child formation to the existing text/table chunkers.
 */
@Component
@RequiredArgsConstructor
public class SegmentAwareChunkerRouter implements DocumentChunker {

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    private final StructureAwareMarkdownChunker markdownChunker;
    private final PlainTextChunker plainTextChunker;
    private final TableAwareChunker tableAwareChunker;
    private final ObjectMapper objectMapper;

    @Value("${chatagent.rag.chunk.page.target-chars:1200}")
    private int pageTargetChars;

    @Value("${chatagent.rag.chunk.page.max-chars:1800}")
    private int pageMaxChars;

    /**
     * Unified document window bound: limits both the document LLM input window and the
     * deterministic size of an oversized/structureless Parent. It does not decide whether
     * an LLM is called and introduces no new gate; it only bounds already-required input.
     */
    @Value("${chatagent.rag.ingestion.document-window-max-chars:6000}")
    private int documentWindowMaxChars;

    @Override
    public List<ParentChildChunkDraft> chunkParentChild(String ingestionRevision,
                                                         RagSourceType sourceType,
                                                         String sourceId,
                                                         String documentId,
                                                         List<ParseSegment> segments) {
        if (segments == null || segments.isEmpty()) {
            return List.of();
        }
        SegmentType dominantType = segments.get(0).type();
        return switch (dominantType) {
            case FULL -> formFullSegmentParentChild(
                    ingestionRevision, sourceType, sourceId, documentId, segments.get(0));
            case PAGE -> {
                if (segments.stream().allMatch(this::isPowerPointSegment)) {
                    yield formSlideParentChild(ingestionRevision, sourceType, sourceId, documentId, segments);
                }
                if (segments.stream().allMatch(this::isPdfPageSegment)) {
                    yield formPdfPageParentChild(ingestionRevision, sourceType, sourceId, documentId, segments);
                }
                throw unsupportedParentChild(dominantType);
            }
            case FIGURE -> {
                if (!segments.stream().allMatch(this::isStandaloneImageSegment)) {
                    throw unsupportedParentChild(dominantType);
                }
                yield formImageParentChild(ingestionRevision, sourceType, sourceId, documentId, segments);
            }
            case TABLE -> {
                if (!segments.stream().allMatch(this::isSpreadsheetSegment)) {
                    throw unsupportedParentChild(dominantType);
                }
                yield tableAwareChunker.chunkParentChild(
                        ingestionRevision, sourceType, sourceId, documentId, segments);
            }
            case SECTION -> throw unsupportedParentChild(dominantType);
        };
    }

    private UnsupportedOperationException unsupportedParentChild(SegmentType segmentType) {
        return new UnsupportedOperationException(
                "Parent/Child formation for segment type " + segmentType
                        + " is not enabled for this format in the current phase");
    }

    @Override
    public List<KnowledgeChunkDraft> chunk(List<ParseSegment> segments) {
        if (segments == null || segments.isEmpty()) {
            return List.of();
        }

        SegmentType dominantType = segments.get(0).type();
        return switch (dominantType) {
            case FULL -> chunkFullSegment(segments.get(0));
            case PAGE -> chunkPageSegments(segments);
            case FIGURE -> chunkStandaloneSegments(segments);
            case TABLE -> isSpreadsheetSegment(segments.get(0))
                    ? chunkSpreadsheetTables(segments)
                    : plainTextChunker.chunk(
                    segments.stream()
                            .map(ParseSegment::text)
                            .filter(StringUtils::hasText)
                            .collect(Collectors.joining("\n\n"))
            );
            case SECTION -> plainTextChunker.chunk(
                    segments.stream()
                            .map(ParseSegment::text)
                            .filter(StringUtils::hasText)
                            .collect(Collectors.joining("\n\n"))
            );
        };
    }

    private List<KnowledgeChunkDraft> chunkFullSegment(ParseSegment segment) {
        String text = segment.text();
        if (!StringUtils.hasText(text)) {
            return List.of();
        }
        List<KnowledgeChunkDraft> raw;
        if (isMarkdownSegment(segment) || looksLikeMarkdown(text)) {
            raw = markdownChunker.chunk(text);
        } else {
            raw = plainTextChunker.chunk(text);
        }
        return attachSegmentMetadata(raw, List.of(segment), SegmentType.FULL);
    }

    private boolean isMarkdownSegment(ParseSegment segment) {
        if (segment == null || segment.metadata() == null) {
            return false;
        }
        Object contentFormat = segment.metadata().get("contentFormat");
        if (contentFormat instanceof String value && "MARKDOWN".equalsIgnoreCase(value.trim())) {
            return true;
        }
        Object parserType = segment.metadata().get("parserType");
        return parserType instanceof String value && "markdown".equalsIgnoreCase(value.trim());
    }

    private boolean looksLikeMarkdown(String text) {
        if (!StringUtils.hasText(text) || text.length() < 10) {
            return false;
        }
        return text.contains("\n#")
                || text.contains("\n```")
                || text.startsWith("#")
                || text.contains("\n|")
                || text.contains("|---");
    }

    private List<KnowledgeChunkDraft> chunkPageSegments(List<ParseSegment> pages) {
        if (shouldChunkPagesAsLogicalMarkdown(pages)) {
            return chunkLogicalMarkdownPages(pages);
        }

        List<KnowledgeChunkDraft> drafts = new ArrayList<>();
        StringBuilder buffer = new StringBuilder();
        List<ParseSegment> bufferedSegments = new ArrayList<>();

        for (ParseSegment page : pages) {
            if (!StringUtils.hasText(page.text())) {
                continue;
            }

            if (isStandaloneVisual(page)) {
                flushPageBuffer(buffer, bufferedSegments, drafts);
                resetPageBuffer(buffer, bufferedSegments);
                drafts.addAll(chunkStandaloneSegment(page));
                continue;
            }

            if (page.charCount() > pageMaxChars) {
                flushPageBuffer(buffer, bufferedSegments, drafts);
                List<KnowledgeChunkDraft> chunked = looksLikeMarkdown(page.text())
                        ? markdownChunker.chunk(page.text())
                        : plainTextChunker.chunk(page.text());
                drafts.addAll(attachSegmentMetadata(chunked, List.of(page), SegmentType.PAGE));
                resetPageBuffer(buffer, bufferedSegments);
                continue;
            }

            int nextLength = buffer.length() + (buffer.length() > 0 ? 2 : 0) + page.charCount();
            if (nextLength > pageTargetChars && buffer.length() > 0) {
                flushPageBuffer(buffer, bufferedSegments, drafts);
                resetPageBuffer(buffer, bufferedSegments);
            }

            if (buffer.length() > 0) {
                buffer.append("\n\n");
            }
            buffer.append(page.text());
            bufferedSegments.add(page);
        }

        flushPageBuffer(buffer, bufferedSegments, drafts);
        return reindexChunkMetadata(drafts);
    }

    private boolean shouldChunkPagesAsLogicalMarkdown(List<ParseSegment> pages) {
        if (pages == null || pages.isEmpty()) {
            return false;
        }
        List<ParseSegment> textPages = pages.stream()
                .filter(page -> page != null && StringUtils.hasText(page.text()))
                .toList();
        if (textPages.isEmpty()) {
            return false;
        }
        if (textPages.stream().allMatch(this::isMinerUMarkdownPage)) {
            return true;
        }
        long explicitMarkdownPages = textPages.stream()
                .filter(page -> !isStandaloneVisual(page))
                .filter(this::isPageMarkdownSegment)
                .count();
        if (explicitMarkdownPages > 0) {
            return true;
        }
        long markdownLikePages = textPages.stream()
                .filter(page -> !isStandaloneVisual(page))
                .filter(page -> looksLikeMarkdown(page.text()))
                .count();
        if (textPages.size() == 1) {
            return markdownLikePages == 1;
        }
        return markdownLikePages >= 2 && markdownLikePages * 2 >= textPages.size();
    }

    private boolean isPageMarkdownSegment(ParseSegment page) {
        if (isMarkdownSegment(page) || isMinerUMarkdownPage(page)) {
            return true;
        }
        if (page == null || page.metadata() == null) {
            return false;
        }
        Object restored = page.metadata().get("fontAwareStructureRestored");
        if (restored instanceof Boolean value && value) {
            return true;
        }
        if (restored instanceof String value && "true".equalsIgnoreCase(value.trim())) {
            return true;
        }
        Object headingCount = page.metadata().get("restoredHeadingCount");
        if (headingCount instanceof Number number && number.intValue() > 0) {
            return true;
        }
        if (headingCount != null && StringUtils.hasText(headingCount.toString())) {
            try {
                return Integer.parseInt(headingCount.toString()) > 0;
            } catch (NumberFormatException ignored) {
                return false;
            }
        }
        return false;
    }

    private boolean isMinerUMarkdownPage(ParseSegment page) {
        if (page == null || page.metadata() == null) {
            return false;
        }
        Object engineId = page.metadata().get("engineId");
        return engineId instanceof String value && "mineru".equalsIgnoreCase(value.trim());
    }

    private List<KnowledgeChunkDraft> chunkLogicalMarkdownPages(List<ParseSegment> pages) {
        StringBuilder combined = new StringBuilder();
        List<PageTextRange> pageRanges = new ArrayList<>();

        for (ParseSegment page : pages) {
            if (page == null || !StringUtils.hasText(page.text())) {
                continue;
            }
            if (combined.length() > 0) {
                combined.append("\n\n");
            }
            int start = combined.length();
            combined.append(page.text().trim());
            int end = combined.length();
            pageRanges.add(new PageTextRange(start, end, page));
        }

        if (combined.isEmpty()) {
            return List.of();
        }

        List<KnowledgeChunkDraft> markdownDrafts = markdownChunker.chunk(combined.toString());
        List<KnowledgeChunkDraft> drafts = new ArrayList<>(markdownDrafts.size());
        for (KnowledgeChunkDraft draft : markdownDrafts) {
            Map<String, Object> metadata = parseMetadata(draft.metadata());
            List<ParseSegment> sourceSegments = overlappingPageSegments(metadata, pageRanges);
            if (sourceSegments.isEmpty()) {
                sourceSegments = pageRanges.stream().map(PageTextRange::segment).toList();
            }
            metadata.put("sourceSegmentType", SegmentType.PAGE.name());
            metadata.put("logicalPageMarkdown", true);
            metadata.putAll(buildPageStats(sourceSegments));
            metadata.put("contentLength", draft.content() == null ? 0 : draft.content().length());
            if (sourceSegments.size() == 1) {
                metadata.putAll(sourceSegments.get(0).metadata());
            } else {
                metadata.putAll(sharedSegmentMetadata(sourceSegments));
            }
            drafts.add(new KnowledgeChunkDraft(draft.content(), writeMetadata(metadata)));
        }
        return reindexChunkMetadata(drafts);
    }

    private List<ParseSegment> overlappingPageSegments(Map<String, Object> metadata, List<PageTextRange> pageRanges) {
        Integer sourceStart = metadataInt(metadata, "sourceStart");
        Integer sourceEnd = metadataInt(metadata, "sourceEnd");
        if (sourceStart == null || sourceEnd == null || sourceEnd <= sourceStart) {
            return List.of();
        }
        return pageRanges.stream()
                .filter(range -> range.end() > sourceStart && range.start() < sourceEnd)
                .map(PageTextRange::segment)
                .toList();
    }

    private boolean isStandaloneVisual(ParseSegment segment) {
        if (segment == null) {
            return false;
        }
        if (segment.type() == SegmentType.FIGURE) {
            return true;
        }
        Object visualType = segment.metadata().get("visualType");
        return visualType instanceof String value && "TABLE".equalsIgnoreCase(value.trim());
    }

    private List<KnowledgeChunkDraft> chunkStandaloneSegment(ParseSegment segment) {
        List<KnowledgeChunkDraft> chunked = looksLikeMarkdown(segment.text())
                ? markdownChunker.chunk(segment.text())
                : plainTextChunker.chunk(segment.text());
        return attachSegmentMetadata(chunked, List.of(segment), segment.type());
    }

    private List<KnowledgeChunkDraft> chunkStandaloneSegments(List<ParseSegment> segments) {
        List<KnowledgeChunkDraft> drafts = new ArrayList<>();
        for (ParseSegment segment : segments) {
            drafts.addAll(chunkStandaloneSegment(segment));
        }
        return reindexChunkMetadata(drafts);
    }

    private void resetPageBuffer(StringBuilder buffer, List<ParseSegment> bufferedSegments) {
        if (buffer != null) {
            buffer.setLength(0);
        }
        if (bufferedSegments != null) {
            bufferedSegments.clear();
        }
    }

    private void flushPageBuffer(StringBuilder buffer,
                                 List<ParseSegment> sourceSegments,
                                 List<KnowledgeChunkDraft> drafts) {
        String text = buffer == null ? "" : buffer.toString().trim();
        if (!StringUtils.hasText(text)) {
            return;
        }
        if (text.length() > pageMaxChars && looksLikeMarkdown(text)) {
            drafts.addAll(attachSegmentMetadata(markdownChunker.chunk(text), sourceSegments, SegmentType.PAGE));
            return;
        }
        drafts.add(new KnowledgeChunkDraft(text, buildPageMetadata(text, sourceSegments)));
    }

    private List<KnowledgeChunkDraft> attachSegmentMetadata(List<KnowledgeChunkDraft> drafts,
                                                            List<ParseSegment> sourceSegments,
                                                            SegmentType sourceType) {
        if (drafts == null || drafts.isEmpty()) {
            return List.of();
        }
        List<KnowledgeChunkDraft> result = new ArrayList<>(drafts.size());
        for (KnowledgeChunkDraft draft : drafts) {
            Map<String, Object> metadata = parseMetadata(draft.metadata());
            metadata.put("sourceSegmentType", sourceType.name());
            metadata.putAll(buildPageStats(sourceSegments));
            metadata.put("contentLength", draft.content() == null ? 0 : draft.content().length());
            if (sourceSegments != null && sourceSegments.size() == 1) {
                metadata.putAll(sourceSegments.get(0).metadata());
            }
            result.add(new KnowledgeChunkDraft(draft.content(), writeMetadata(metadata)));
        }
        return result;
    }

    private String buildPageMetadata(String text, List<ParseSegment> sourceSegments) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("chunkStrategy", "page_aware_segment");
        metadata.put("contentLength", text.length());
        metadata.put("sourceSegmentType", SegmentType.PAGE.name());
        metadata.putAll(buildPageStats(sourceSegments));
        return writeMetadata(metadata);
    }

    private Map<String, Object> buildPageStats(List<ParseSegment> sourceSegments) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        List<Integer> pageNumbers = sourceSegments == null ? List.of() : sourceSegments.stream()
                .map(segment -> segment.metadata().get("pageNumber"))
                .filter(Integer.class::isInstance)
                .map(Integer.class::cast)
                .sorted()
                .toList();
        if (!pageNumbers.isEmpty()) {
            metadata.put("pageStart", pageNumbers.get(0));
            metadata.put("pageEnd", pageNumbers.get(pageNumbers.size() - 1));
            metadata.put("sourcePages", pageNumbers);
        }
        return metadata;
    }

    private List<KnowledgeChunkDraft> reindexChunkMetadata(List<KnowledgeChunkDraft> drafts) {
        List<KnowledgeChunkDraft> reindexed = new ArrayList<>(drafts.size());
        for (int i = 0; i < drafts.size(); i++) {
            KnowledgeChunkDraft draft = drafts.get(i);
            Map<String, Object> metadata = parseMetadata(draft.metadata());
            metadata.put("chunkIndex", i);
            metadata.put("contentLength", draft.content() == null ? 0 : draft.content().length());
            reindexed.add(new KnowledgeChunkDraft(draft.content(), writeMetadata(metadata)));
        }
        return reindexed;
    }

    private Map<String, Object> parseMetadata(String metadataJson) {
        if (!StringUtils.hasText(metadataJson)) {
            return new LinkedHashMap<>();
        }
        try {
            return new LinkedHashMap<>(objectMapper.readValue(metadataJson, MAP_TYPE));
        } catch (JsonProcessingException e) {
            return new LinkedHashMap<>();
        }
    }

    private Integer metadataInt(Map<String, Object> metadata, String key) {
        Object value = metadata == null ? null : metadata.get(key);
        if (value instanceof Number number) {
            return number.intValue();
        }
        if (value != null && StringUtils.hasText(value.toString())) {
            try {
                return Integer.parseInt(value.toString());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private String writeMetadata(Map<String, Object> metadata) {
        try {
            return objectMapper.writeValueAsString(metadata);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize segment chunk metadata", e);
        }
    }

    private boolean isSpreadsheetSegment(ParseSegment segment) {
        if (segment == null || segment.metadata() == null) {
            return false;
        }
        String sourceFormat = String.valueOf(segment.metadata().get("sourceFormat"));
        return "spreadsheet".equals(segment.metadata().get("docType"))
                && ("xls".equalsIgnoreCase(sourceFormat)
                || "xlsx".equalsIgnoreCase(sourceFormat)
                || "csv".equalsIgnoreCase(sourceFormat));
    }

    private List<KnowledgeChunkDraft> chunkSpreadsheetTables(List<ParseSegment> segments) {
        List<KnowledgeChunkDraft> drafts = new ArrayList<>();
        for (ParseSegment segment : segments) {
            if (!StringUtils.hasText(segment.text())) {
                continue;
            }
            drafts.addAll(tableAwareChunker.chunk(segment.text(), segment.metadata()));
        }
        return reindexChunkMetadata(drafts);
    }

    private Map<String, Object> sharedSegmentMetadata(List<ParseSegment> sourceSegments) {
        if (sourceSegments == null || sourceSegments.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> result = new LinkedHashMap<>(sourceSegments.get(0).metadata());
        Set<String> keysToKeep = new java.util.HashSet<>(result.keySet());
        for (int i = 1; i < sourceSegments.size(); i++) {
            Map<String, Object> other = sourceSegments.get(i).metadata();
            keysToKeep.removeIf(key -> !other.containsKey(key) || !java.util.Objects.equals(result.get(key), other.get(key)));
        }
        result.keySet().retainAll(keysToKeep);
        return result;
    }

    private record PageTextRange(int start, int end, ParseSegment segment) {
    }

    // ── Parent/Child formation ───────────────────────────────────────────────

    private boolean isPowerPointSegment(ParseSegment segment) {
        return segment != null && "powerpoint".equals(segment.metadata().get("docType"));
    }

    private boolean isPdfPageSegment(ParseSegment segment) {
        return segment != null && "pdf".equals(segment.metadata().get("docType"));
    }

    /** Each PDF page is an ordered Markdown semantic container with page-scoped locators. */
    private List<ParentChildChunkDraft> formPdfPageParentChild(String ingestionRevision,
                                                                RagSourceType sourceType,
                                                                String sourceId,
                                                                String documentId,
                                                                List<ParseSegment> pages) {
        List<ParentChildChunkDraft> result = new ArrayList<>();
        int parentOrdinal = 0;
        int childOrdinal = 0;
        for (ParseSegment page : pages) {
            if (page == null || !StringUtils.hasText(page.text())) {
                continue;
            }
            List<ParentChildChunkDraft> pageDrafts = formMarkdownParentChild(
                    ingestionRevision,
                    sourceType,
                    sourceId,
                    documentId,
                    page,
                    page.text(),
                    parentOrdinal,
                    childOrdinal
            );
            result.addAll(pageDrafts);
            if (!pageDrafts.isEmpty()) {
                parentOrdinal = pageDrafts.stream()
                        .mapToInt(ParentChildChunkDraft::parentOrdinal)
                        .max()
                        .orElse(parentOrdinal) + 1;
                childOrdinal += pageDrafts.size();
            }
        }
        return result;
    }

    private boolean isStandaloneImageSegment(ParseSegment segment) {
        if (segment == null) {
            return false;
        }
        if ("IMAGE".equalsIgnoreCase(String.valueOf(segment.metadata().get("visualType")))) {
            return true;
        }
        return "VDP_TRANSCRIBED".equals(segment.metadata().get("contentOrigin"))
                && String.valueOf(segment.metadata().get("mimeType")).startsWith("image/");
    }

    /** One slide is one locally complete Parent; its existing Markdown chunks are Children. */
    private List<ParentChildChunkDraft> formSlideParentChild(String ingestionRevision,
                                                              RagSourceType sourceType,
                                                              String sourceId,
                                                              String documentId,
                                                              List<ParseSegment> slides) {
        List<ParentChildChunkDraft> result = new ArrayList<>();
        int parentOrdinal = 0;
        int childOrdinal = 0;
        for (ParseSegment slide : slides) {
            if (slide == null || !StringUtils.hasText(slide.text())) {
                continue;
            }
            String rawParent = slide.text().trim();
            String parentLocator = StringUtils.hasText(slide.sourceLocator())
                    ? slide.sourceLocator()
                    : "Slide " + (slide.index() + 1);
            String parentId = ParentChildIdentity.parentId(
                    sourceType, sourceId, documentId, ingestionRevision,
                    parentOrdinal, parentLocator, rawParent);
            List<KnowledgeChunkDraft> children = looksLikeMarkdown(rawParent)
                    ? markdownChunker.chunk(rawParent)
                    : plainTextChunker.chunk(rawParent);
            int childOrdinalInParent = 0;
            for (KnowledgeChunkDraft child : children) {
                String rawChild = child.content() == null ? "" : child.content();
                if (!StringUtils.hasText(rawChild)) {
                    continue;
                }
                Map<String, Object> metadata = parseMetadata(child.metadata());
                metadata.putAll(slide.metadata());
                String childLocator = parentLocator + " > block " + (childOrdinalInParent + 1);
                String childId = ParentChildIdentity.childId(parentId, childOrdinal, childLocator, rawChild);
                metadata.put("chunkStrategy", "slide_parent_child");
                metadata.put("parentOrdinal", parentOrdinal);
                metadata.put("childOrdinal", childOrdinal);
                metadata.put("childOrdinalInParent", childOrdinalInParent);
                metadata.put("sourceLocator", childLocator);
                metadata.put("parentId", parentId);
                metadata.put("ingestionRevision", ingestionRevision);
                result.add(new ParentChildChunkDraft(
                        childId, parentId, parentOrdinal, childOrdinal, childLocator,
                        rawChild, rawParent, null, writeMetadata(metadata)));
                childOrdinalInParent++;
                childOrdinal++;
            }
            parentOrdinal++;
        }
        return result;
    }

    /** Existing non-empty image text is projected to exactly one Parent and one Child. */
    private List<ParentChildChunkDraft> formImageParentChild(String ingestionRevision,
                                                              RagSourceType sourceType,
                                                              String sourceId,
                                                              String documentId,
                                                              List<ParseSegment> imageSegments) {
        List<ParentChildChunkDraft> result = new ArrayList<>();
        int ordinal = 0;
        for (ParseSegment image : imageSegments) {
            if (image == null || !StringUtils.hasText(image.text())) {
                continue;
            }
            String rawText = image.text().trim();
            String locator = StringUtils.hasText(image.sourceLocator()) ? image.sourceLocator() : "Image";
            String parentId = ParentChildIdentity.parentId(
                    sourceType, sourceId, documentId, ingestionRevision, ordinal, locator, rawText);
            String childId = ParentChildIdentity.childId(parentId, ordinal, locator, rawText);
            Map<String, Object> metadata = new LinkedHashMap<>(image.metadata());
            metadata.put("chunkStrategy", "image_text_parent_child");
            metadata.put("parentOrdinal", ordinal);
            metadata.put("childOrdinal", ordinal);
            metadata.put("childOrdinalInParent", 0);
            metadata.put("sourceLocator", locator);
            metadata.put("parentId", parentId);
            metadata.put("ingestionRevision", ingestionRevision);
            result.add(new ParentChildChunkDraft(
                    childId, parentId, ordinal, ordinal, locator,
                    rawText, rawText, null, writeMetadata(metadata)));
            ordinal++;
        }
        return result;
    }

    /**
     * Deterministic Parent/Child formation for a single FULL segment per plan §13.6.
     *
     * <p>Each FULL segment is one semantic container. If it fits the document window it is
     * a single Parent; otherwise it is greedily split at paragraph boundaries into multiple
     * Parents, each no larger than the window. Inside each Parent the existing format
     * chunker (plain text for TXT, structure-aware markdown for MD) creates Children with
     * its current target/max behaviour. Every Child repeats its raw Parent text and carries
     * a Child-scoped source locator derived from the Parent locator.</p>
     */
    private List<ParentChildChunkDraft> formFullSegmentParentChild(String ingestionRevision,
                                                                    RagSourceType sourceType,
                                                                    String sourceId,
                                                                    String documentId,
                                                                    ParseSegment segment) {
        String text = segment == null ? null : segment.text();
        if (!StringUtils.hasText(text)) {
            return List.of();
        }
        String parentLocator = segment.sourceLocator();
        boolean markdown = isMarkdownSegment(segment) || looksLikeMarkdown(text);
        if (markdown) {
            return formMarkdownParentChild(
                    ingestionRevision, sourceType, sourceId, documentId, segment, text);
        }
        List<String> parentTexts = splitIntoParentWindows(text);
        List<ParentChildChunkDraft> drafts = new ArrayList<>();
        int childOrdinalGlobal = 0;
        for (int parentOrdinal = 0; parentOrdinal < parentTexts.size(); parentOrdinal++) {
            String parentText = parentTexts.get(parentOrdinal).trim();
            if (!StringUtils.hasText(parentText)) {
                continue;
            }
            String parentId = ParentChildIdentity.parentId(sourceType, sourceId, documentId,
                    ingestionRevision, parentOrdinal, parentLocator, parentText);
            List<KnowledgeChunkDraft> childDrafts = plainTextChunker.chunk(parentText);
            if (childDrafts.isEmpty()) {
                continue;
            }
            int localChildOrdinal = 0;
            for (KnowledgeChunkDraft child : childDrafts) {
                String childContent = child.content() == null ? "" : child.content();
                if (!StringUtils.hasText(childContent)) {
                    continue;
                }
                Map<String, Object> childMetadata = parseMetadata(child.metadata());
                String childLocator = childScopedLocator(parentLocator, childMetadata, localChildOrdinal);
                String childId = ParentChildIdentity.childId(parentId, childOrdinalGlobal, childLocator, childContent);
                childMetadata.put("chunkStrategy", "plain_parent_child");
                childMetadata.put("parentOrdinal", parentOrdinal);
                childMetadata.put("childOrdinal", childOrdinalGlobal);
                childMetadata.put("childOrdinalInParent", localChildOrdinal);
                childMetadata.put("sourceLocator", childLocator);
                childMetadata.put("parentId", parentId);
                childMetadata.put("ingestionRevision", ingestionRevision);
                drafts.add(new ParentChildChunkDraft(
                        childId,
                        parentId,
                        parentOrdinal,
                        childOrdinalGlobal,
                        childLocator,
                        childContent,
                        parentText,
                        null,
                        writeMetadata(childMetadata)
                ));
                localChildOrdinal++;
                childOrdinalGlobal++;
            }
        }
        return drafts;
    }

    /**
     * Uses the existing Markdown AST chunker as the block-boundary authority. Consecutive
     * Children with the same heading path form one semantic Parent until adding the next
     * Child's source range would exceed the shared document window. This preserves heading
     * sections and applies the size bound after semantic parsing instead of cutting Markdown
     * source at an arbitrary character first.
     */
    private List<ParentChildChunkDraft> formMarkdownParentChild(String ingestionRevision,
                                                                 RagSourceType sourceType,
                                                                 String sourceId,
                                                                 String documentId,
                                                                 ParseSegment segment,
                                                                 String text) {
        return formMarkdownParentChild(
                ingestionRevision, sourceType, sourceId, documentId, segment, text, 0, 0);
    }

    private List<ParentChildChunkDraft> formMarkdownParentChild(String ingestionRevision,
                                                                 RagSourceType sourceType,
                                                                 String sourceId,
                                                                 String documentId,
                                                                 ParseSegment segment,
                                                                 String text,
                                                                 int parentOrdinalStart,
                                                                 int childOrdinalStart) {
        List<KnowledgeChunkDraft> children = markdownChunker.chunk(text);
        if (children.isEmpty()) {
            return List.of();
        }
        List<ParentChildChunkDraft> result = new ArrayList<>(children.size());
        int parentOrdinal = parentOrdinalStart;
        int childOrdinal = childOrdinalStart;
        int cursor = 0;
        while (cursor < children.size()) {
            Map<String, Object> firstMetadata = parseMetadata(children.get(cursor).metadata());
            Integer parentStart = metadataInt(firstMetadata, "sourceStart");
            Integer parentEnd = metadataInt(firstMetadata, "sourceEnd");
            if (!validSourceRange(parentStart, parentEnd, text.length())) {
                // The AST chunker always emits source ranges. Treat their absence as an
                // invalid deterministic contract instead of inventing a second grouping rule.
                throw new IllegalStateException("Markdown Child is missing a valid source range");
            }
            String sectionPath = metadataText(firstMetadata, "sectionPath");
            int groupEnd = cursor + 1;
            int boundedEnd = parentEnd;
            while (groupEnd < children.size()) {
                Map<String, Object> candidateMetadata = parseMetadata(children.get(groupEnd).metadata());
                Integer candidateStart = metadataInt(candidateMetadata, "sourceStart");
                Integer candidateEnd = metadataInt(candidateMetadata, "sourceEnd");
                if (!validSourceRange(candidateStart, candidateEnd, text.length())
                        || !java.util.Objects.equals(sectionPath, metadataText(candidateMetadata, "sectionPath"))
                        || candidateStart < parentStart
                        || candidateEnd - parentStart > Math.max(1, documentWindowMaxChars)) {
                    break;
                }
                boundedEnd = candidateEnd;
                groupEnd++;
            }

            String rawParent = text.substring(parentStart, boundedEnd).trim();
            if (!StringUtils.hasText(rawParent)) {
                throw new IllegalStateException("Markdown Parent source range is empty");
            }
            String parentLocator = markdownParentLocator(segment, sectionPath);
            String parentId = ParentChildIdentity.parentId(
                    sourceType, sourceId, documentId, ingestionRevision,
                    parentOrdinal, parentLocator, rawParent);
            int childOrdinalInParent = 0;
            for (int i = cursor; i < groupEnd; i++) {
                KnowledgeChunkDraft child = children.get(i);
                String rawChild = child.content() == null ? "" : child.content();
                if (!StringUtils.hasText(rawChild)) {
                    continue;
                }
                if (!rawParent.contains(rawChild.trim())) {
                    throw new IllegalStateException("Markdown Child is not contained in its raw Parent");
                }
                boolean pdfPage = isPdfPageSegment(segment);
                Map<String, Object> childMetadata = pdfPage
                        ? new LinkedHashMap<>(segment.metadata())
                        : new LinkedHashMap<>();
                childMetadata.putAll(parseMetadata(child.metadata()));
                String childLocator = childScopedLocator(
                        parentLocator, childMetadata, childOrdinalInParent, pdfPage);
                String childId = ParentChildIdentity.childId(parentId, childOrdinal, childLocator, rawChild);
                childMetadata.put("chunkStrategy", "markdown_parent_child");
                childMetadata.put("parentOrdinal", parentOrdinal);
                childMetadata.put("childOrdinal", childOrdinal);
                childMetadata.put("childOrdinalInParent", childOrdinalInParent);
                childMetadata.put("sourceLocator", childLocator);
                childMetadata.put("parentId", parentId);
                childMetadata.put("ingestionRevision", ingestionRevision);
                result.add(new ParentChildChunkDraft(
                        childId,
                        parentId,
                        parentOrdinal,
                        childOrdinal,
                        childLocator,
                        rawChild,
                        rawParent,
                        null,
                        writeMetadata(childMetadata)
                ));
                childOrdinalInParent++;
                childOrdinal++;
            }
            parentOrdinal++;
            cursor = groupEnd;
        }
        return result;
    }

    private boolean validSourceRange(Integer start, Integer end, int textLength) {
        return start != null && end != null && start >= 0 && end > start && end <= textLength;
    }

    /**
     * Greedily splits the FULL-segment text into Parent windows no larger than the document
     * window, preferring paragraph boundaries. A single indivisible block larger than the
     * window remains one Parent (the format chunker will hard-split it into Children).
     */
    private List<String> splitIntoParentWindows(String text) {
        int window = Math.max(1, documentWindowMaxChars);
        if (text.length() <= window) {
            return List.of(text);
        }
        List<String> windows = new ArrayList<>();
        int start = 0;
        while (start < text.length()) {
            int candidateEnd = Math.min(start + window, text.length());
            if (candidateEnd == text.length()) {
                windows.add(text.substring(start, candidateEnd));
                break;
            }
            int boundary = text.lastIndexOf("\n\n", candidateEnd);
            if (boundary <= start) {
                boundary = text.lastIndexOf('\n', candidateEnd);
            }
            if (boundary <= start) {
                // No soft boundary available; keep the hard window so a Parent never exceeds
                // the document window. The format chunker will still split this into Children.
                windows.add(text.substring(start, candidateEnd));
                start = candidateEnd;
            } else {
                windows.add(text.substring(start, boundary));
                start = boundary + 1;
            }
        }
        return windows;
    }

    private String childScopedLocator(String parentLocator,
                                      Map<String, Object> childMetadata,
                                      int childOrdinalInParent) {
        return childScopedLocator(parentLocator, childMetadata, childOrdinalInParent, false);
    }

    private String childScopedLocator(String parentLocator,
                                      Map<String, Object> childMetadata,
                                      int childOrdinalInParent,
                                      boolean preserveParentLocator) {
        if (preserveParentLocator && StringUtils.hasText(parentLocator)) {
            return parentLocator + " > block " + (childOrdinalInParent + 1);
        }
        String sectionPath = metadataText(childMetadata, "sectionPath");
        if (!StringUtils.hasText(sectionPath)) {
            sectionPath = metadataText(childMetadata, "headingPath");
        }
        if (StringUtils.hasText(sectionPath)) {
            return sectionPath + " > block " + (childOrdinalInParent + 1);
        }
        if (!StringUtils.hasText(parentLocator)) {
            return "Text block " + (childOrdinalInParent + 1);
        }
        return parentLocator + " > block " + (childOrdinalInParent + 1);
    }

    private String markdownParentLocator(ParseSegment segment, String sectionPath) {
        if (!isPdfPageSegment(segment)) {
            return StringUtils.hasText(sectionPath) ? sectionPath : segment.sourceLocator();
        }
        String pageLocator = StringUtils.hasText(segment.sourceLocator())
                ? segment.sourceLocator()
                : "Page " + (segment.index() + 1);
        return StringUtils.hasText(sectionPath)
                ? pageLocator + " > " + sectionPath
                : pageLocator;
    }

    private String metadataText(Map<String, Object> metadata, String key) {
        Object value = metadata == null ? null : metadata.get(key);
        return value == null ? null : String.valueOf(value);
    }
}
