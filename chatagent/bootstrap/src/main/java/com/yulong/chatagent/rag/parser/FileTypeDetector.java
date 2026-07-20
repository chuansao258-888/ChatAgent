package com.yulong.chatagent.rag.parser;

import lombok.extern.slf4j.Slf4j;
import org.apache.tika.Tika;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;

/**
 * Lightweight file-type detection that relies on upload metadata plus a small magic prefix.
 */
@Component
@Slf4j
public class FileTypeDetector {

    private static final Set<String> SUPPORTED_EXTENSIONS = Set.of("md", "markdown", "txt", "pdf", "doc", "docx", "pptx", "xls", "xlsx", "html", "htm", "csv");
    private static final Set<String> SESSION_IMAGE_EXTENSIONS = Set.of("jpg", "jpeg", "png", "gif", "webp", "bmp");
    private static final Set<String> REJECTED_EXTENSIONS = Set.of(
            "exe", "dll", "bin", "zip", "rar", "7z", "tar", "gz",
            // Raster image formats are handled by the imageCandidate branch above.
            "svg", "ico",
            "mp3", "wav", "flac", "aac", "ogg",
            "mp4", "mov", "avi", "mkv", "wmv",
            "ppt",
            "jar", "war", "class", "apk", "iso", "db", "sqlite"
    );
    private static final Set<String> REJECTED_MIMES = Set.of(
            "application/zip",
            "application/x-zip-compressed",
            "application/x-rar-compressed",
            "application/x-7z-compressed",
            "application/java-archive",
            "application/x-msdownload"
    );
    private static final Set<String> SUPPORTED_MIMES = Set.of(
            "text/markdown",
            "text/x-markdown",
            "text/plain",
            "text/html",
            "text/csv",
            "application/pdf",
            "application/msword",
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "application/vnd.openxmlformats-officedocument.presentationml.presentation",
            "application/vnd.ms-excel",
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
    );
    private static final Set<String> SESSION_IMAGE_MIMES = Set.of(
            "image/jpeg",
            "image/png",
            "image/gif",
            "image/webp",
            "image/bmp"
    );
    private static final String PDF_MIME = "application/pdf";
    private static final String DOC_MIME = "application/msword";
    private static final String DOCX_MIME = "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
    private static final String PPT_MIME = "application/vnd.ms-powerpoint";
    private static final String PPTX_MIME = "application/vnd.openxmlformats-officedocument.presentationml.presentation";
    private static final String XLS_MIME = "application/vnd.ms-excel";
    private static final String XLSX_MIME = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
    private static final String XLSM_MIME = "application/vnd.ms-excel.sheet.macroenabled.12";
    private static final String XLSM_PROJECT_ENTRY = "xl/vbaProject.bin";

    private final Tika tika = new Tika();

    public DetectedFileType detect(byte[] prefix, String originalFilename, String declaredMimeType) {
        return detect(prefix, originalFilename, declaredMimeType, PipelineSource.KNOWLEDGE);
    }

    public DetectedFileType detect(byte[] prefix,
                                   String originalFilename,
                                   String declaredMimeType,
                                   PipelineSource pipelineSource) {
        String extension = extensionOf(originalFilename);
        String normalizedDeclaredMime = normalizeMime(declaredMimeType);
        String detectedMime = detectMime(prefix, originalFilename);
        PipelineSource source = pipelineSource == null ? PipelineSource.KNOWLEDGE : pipelineSource;

        String strongContentMime = detectStrongContentMime(prefix);
        if (StringUtils.hasText(strongContentMime)) {
            String conflictingClaim = conflictingBinaryClaim(extension, normalizedDeclaredMime, strongContentMime);
            if (StringUtils.hasText(conflictingClaim)) {
                return DetectedFileType.rejected(
                        extension,
                        strongContentMime,
                        "Strong file content type " + strongContentMime + " conflicts with claimed type " + conflictingClaim
                );
            }
            if (!SUPPORTED_MIMES.contains(strongContentMime)) {
                return DetectedFileType.rejected(
                        extension,
                        strongContentMime,
                        "Unsupported binary mime type: " + strongContentMime
                );
            }
            return DetectedFileType.accepted(canonicalExtension(strongContentMime), strongContentMime);
        }

        boolean imageCandidate = SESSION_IMAGE_EXTENSIONS.contains(extension)
                || SESSION_IMAGE_MIMES.contains(normalizedDeclaredMime)
                || SESSION_IMAGE_MIMES.contains(detectedMime)
                || (StringUtils.hasText(detectedMime) && detectedMime.startsWith("image/"))
                || (StringUtils.hasText(normalizedDeclaredMime) && normalizedDeclaredMime.startsWith("image/"));

        if (imageCandidate) {
            if (source == PipelineSource.KNOWLEDGE) {
                return DetectedFileType.rejected(
                        extension,
                        preferredMimeForImage(normalizedDeclaredMime, detectedMime),
                        "Knowledge-base uploads do not accept standalone images; please use session upload or convert the image into a document first"
                );
            }
            if (isStrongBinaryMime(detectedMime) && !isCompatibleImage(extension, detectedMime)) {
                return DetectedFileType.rejected(extension, detectedMime, "File content does not match image extension " + extension);
            }
            return DetectedFileType.accepted(extension, preferredMimeForImage(normalizedDeclaredMime, detectedMime));
        }

        if (REJECTED_EXTENSIONS.contains(extension)) {
            return DetectedFileType.rejected(extension, detectedMime, "Unsupported file extension: " + extension);
        }

        // CSV has no binary signature. An explicit CSV MIME is therefore authoritative even
        // when generic text inspection reports text/plain and the upload has no extension.
        if ("text/csv".equals(normalizedDeclaredMime)) {
            return DetectedFileType.accepted(extension, "text/csv");
        }

        if (SUPPORTED_EXTENSIONS.contains(extension)) {
            if (isStrongBinaryMime(detectedMime) && !isCompatibleWithExtension(extension, detectedMime)) {
                return DetectedFileType.rejected(extension, detectedMime, "File content does not match extension " + extension);
            }
            return DetectedFileType.accepted(extension, preferredMimeForExtension(extension, normalizedDeclaredMime, detectedMime));
        }

        if (SUPPORTED_MIMES.contains(detectedMime)) {
            return DetectedFileType.accepted(extension, detectedMime);
        }
        if (SUPPORTED_MIMES.contains(normalizedDeclaredMime)) {
            return DetectedFileType.accepted(extension, normalizedDeclaredMime);
        }

        String rejectionMime = StringUtils.hasText(detectedMime) ? detectedMime : normalizedDeclaredMime;
        if (isStrongBinaryMime(rejectionMime)) {
            return DetectedFileType.rejected(extension, rejectionMime, "Unsupported binary mime type: " + rejectionMime);
        }
        return DetectedFileType.rejected(extension, rejectionMime, "Unsupported file type");
    }

    private boolean isCompatibleImage(String extension, String detectedMime) {
        if (!StringUtils.hasText(detectedMime) || "application/octet-stream".equals(detectedMime)) {
            return true;
        }
        return switch (extension) {
            case "jpg", "jpeg" -> "image/jpeg".equals(detectedMime);
            case "png" -> "image/png".equals(detectedMime);
            case "gif" -> "image/gif".equals(detectedMime);
            case "webp" -> "image/webp".equals(detectedMime);
            case "bmp" -> "image/bmp".equals(detectedMime);
            default -> detectedMime.startsWith("image/");
        };
    }

    private String preferredMimeForImage(String declaredMimeType, String detectedMime) {
        if (StringUtils.hasText(detectedMime) && detectedMime.startsWith("image/")) {
            return detectedMime;
        }
        if (StringUtils.hasText(declaredMimeType) && declaredMimeType.startsWith("image/")) {
            return declaredMimeType;
        }
        return "image/png";
    }

    private String detectMime(byte[] prefix, String originalFilename) {
        try {
            if (prefix != null && prefix.length > 0) {
                return normalizeMime(tika.detect(prefix, originalFilename));
            }
            return normalizeMime(tika.detect(originalFilename));
        } catch (Exception e) {
            log.warn("File-type detection fallback triggered: filename={}, reason={}",
                    originalFilename, e.getMessage());
            return "application/octet-stream";
        }
    }

    /**
     * Returns a type only when the uploaded bytes contain deterministic format evidence.
     * ZIP magic alone is deliberately insufficient because arbitrary archives are not Office documents.
     */
    private String detectStrongContentMime(byte[] prefix) {
        if (startsWith(prefix, "%PDF-".getBytes(StandardCharsets.US_ASCII))) {
            return PDF_MIME;
        }
        if (isZip(prefix) && containsAscii(prefix, "[Content_Types].xml")) {
            if (containsAscii(prefix, "word/document.xml")) {
                return DOCX_MIME;
            }
            if (containsAscii(prefix, "ppt/presentation.xml")) {
                return PPTX_MIME;
            }
            if (containsAscii(prefix, XLSM_PROJECT_ENTRY)) {
                return XLSM_MIME;
            }
            if (containsAscii(prefix, "xl/workbook.xml")) {
                return XLSX_MIME;
            }
        }
        if (isOle2(prefix)) {
            if (containsUtf16Le(prefix, "WordDocument")) {
                return DOC_MIME;
            }
            if (containsUtf16Le(prefix, "Workbook") || containsUtf16Le(prefix, "Book")) {
                return XLS_MIME;
            }
            if (containsUtf16Le(prefix, "PowerPoint Document")) {
                return PPT_MIME;
            }
        }
        return "";
    }

    private String conflictingBinaryClaim(String extension, String declaredMime, String contentMime) {
        String extensionClaim = binaryMimeForExtension(extension);
        if (StringUtils.hasText(extensionClaim) && !extensionClaim.equals(contentMime)) {
            return extensionClaim;
        }
        String mimeClaim = normalizeBinaryClaim(declaredMime);
        if (StringUtils.hasText(mimeClaim) && !mimeClaim.equals(contentMime)) {
            return mimeClaim;
        }
        return "";
    }

    private String binaryMimeForExtension(String extension) {
        return switch (extension) {
            case "pdf" -> PDF_MIME;
            case "doc" -> DOC_MIME;
            case "docx" -> DOCX_MIME;
            case "ppt" -> PPT_MIME;
            case "pptx" -> PPTX_MIME;
            case "xls" -> XLS_MIME;
            case "xlsx" -> XLSX_MIME;
            case "jpg", "jpeg" -> "image/jpeg";
            case "png" -> "image/png";
            case "gif" -> "image/gif";
            case "webp" -> "image/webp";
            case "bmp" -> "image/bmp";
            default -> "";
        };
    }

    private String normalizeBinaryClaim(String mimeType) {
        if (Set.of(PDF_MIME, DOC_MIME, DOCX_MIME, PPT_MIME, PPTX_MIME, XLS_MIME, XLSX_MIME, XLSM_MIME).contains(mimeType)
                || mimeType.startsWith("image/")
                || mimeType.startsWith("audio/")
                || mimeType.startsWith("video/")) {
            return mimeType;
        }
        return "";
    }

    private String canonicalExtension(String mimeType) {
        return switch (mimeType) {
            case PDF_MIME -> "pdf";
            case DOC_MIME -> "doc";
            case DOCX_MIME -> "docx";
            case PPTX_MIME -> "pptx";
            case XLS_MIME -> "xls";
            case XLSX_MIME -> "xlsx";
            default -> "";
        };
    }

    private boolean isZip(byte[] bytes) {
        return bytes != null
                && bytes.length >= 4
                && bytes[0] == 0x50
                && bytes[1] == 0x4B
                && (bytes[2] == 0x03 || bytes[2] == 0x05 || bytes[2] == 0x07)
                && (bytes[3] == 0x04 || bytes[3] == 0x06 || bytes[3] == 0x08);
    }

    private boolean isOle2(byte[] bytes) {
        return startsWith(bytes, new byte[]{
                (byte) 0xD0, (byte) 0xCF, 0x11, (byte) 0xE0,
                (byte) 0xA1, (byte) 0xB1, 0x1A, (byte) 0xE1
        });
    }

    private boolean containsAscii(byte[] bytes, String value) {
        return contains(bytes, value.getBytes(StandardCharsets.US_ASCII));
    }

    private boolean containsUtf16Le(byte[] bytes, String value) {
        return contains(bytes, value.getBytes(StandardCharsets.UTF_16LE));
    }

    private boolean startsWith(byte[] bytes, byte[] expected) {
        if (bytes == null || bytes.length < expected.length) {
            return false;
        }
        for (int i = 0; i < expected.length; i++) {
            if (bytes[i] != expected[i]) {
                return false;
            }
        }
        return true;
    }

    private boolean contains(byte[] bytes, byte[] expected) {
        if (bytes == null || expected.length == 0 || bytes.length < expected.length) {
            return false;
        }
        for (int offset = 0; offset <= bytes.length - expected.length; offset++) {
            boolean matched = true;
            for (int i = 0; i < expected.length; i++) {
                if (bytes[offset + i] != expected[i]) {
                    matched = false;
                    break;
                }
            }
            if (matched) {
                return true;
            }
        }
        return false;
    }

    private boolean isStrongBinaryMime(String mimeType) {
        if (!StringUtils.hasText(mimeType)) {
            return false;
        }
        return mimeType.startsWith("image/")
                || mimeType.startsWith("video/")
                || mimeType.startsWith("audio/")
                || REJECTED_MIMES.contains(mimeType);
    }

    private boolean isCompatibleWithExtension(String extension, String detectedMime) {
        if (!StringUtils.hasText(detectedMime)) {
            return true;
        }
        return switch (extension) {
            case "md", "markdown" -> detectedMime.startsWith("text/") || "application/octet-stream".equals(detectedMime);
            case "txt" -> "text/plain".equals(detectedMime) || "application/octet-stream".equals(detectedMime);
            case "pdf" -> "application/pdf".equals(detectedMime);
            case "doc" -> "application/msword".equals(detectedMime) || "application/octet-stream".equals(detectedMime);
            case "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document".equals(detectedMime)
                    || "application/zip".equals(detectedMime)
                    || "application/x-zip-compressed".equals(detectedMime)
                    || "application/octet-stream".equals(detectedMime);
            case "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation".equals(detectedMime)
                    || "application/zip".equals(detectedMime)
                    || "application/x-zip-compressed".equals(detectedMime)
                    || "application/octet-stream".equals(detectedMime);
            case "xls" -> "application/vnd.ms-excel".equals(detectedMime)
                    || "application/octet-stream".equals(detectedMime);
            case "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet".equals(detectedMime)
                    || "application/zip".equals(detectedMime)
                    || "application/x-zip-compressed".equals(detectedMime)
                    || "application/octet-stream".equals(detectedMime);
            case "html", "htm" -> "text/html".equals(detectedMime)
                    || detectedMime.startsWith("text/")
                    || "application/xhtml+xml".equals(detectedMime)
                    || "application/octet-stream".equals(detectedMime);
            case "csv" -> "text/csv".equals(detectedMime)
                    || "text/plain".equals(detectedMime)
                    || "application/octet-stream".equals(detectedMime);
            default -> false;
        };
    }

    private String preferredMimeForExtension(String extension, String declaredMimeType, String detectedMime) {
        return switch (extension) {
            case "md", "markdown" -> "text/markdown";
            case "txt" -> "text/plain";
            case "pdf" -> "application/pdf";
            case "doc" -> "application/msword";
            case "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
            case "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation";
            case "xls" -> "application/vnd.ms-excel";
            case "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
            case "html", "htm" -> "text/html";
            case "csv" -> "text/csv";
            default -> StringUtils.hasText(detectedMime) ? detectedMime : declaredMimeType;
        };
    }

    private String extensionOf(String originalFilename) {
        if (!StringUtils.hasText(originalFilename) || !originalFilename.contains(".")) {
            return "";
        }
        return originalFilename.substring(originalFilename.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
    }

    private String normalizeMime(String mimeType) {
        if (!StringUtils.hasText(mimeType)) {
            return "application/octet-stream";
        }
        return mimeType.toLowerCase(Locale.ROOT);
    }
}
