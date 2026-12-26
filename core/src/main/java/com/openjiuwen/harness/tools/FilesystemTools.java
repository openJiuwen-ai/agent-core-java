/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.tools;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.sysop.BaseFsOperation;
import com.openjiuwen.core.sysop.OperationMode;
import com.openjiuwen.core.sysop.SysOperation;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletionException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageInputStream;
import javax.imageio.stream.ImageOutputStream;

/**
 * Local filesystem tool helpers and lightweight tool facades.
 *
 * <p>Mirrors Python's {@code ReadFileTool}, {@code WriteFileTool},
 * {@code EditFileTool}, {@code GlobTool}, {@code ListDirTool}, and
 * {@code GrepTool} in {@code openjiuwen/harness/tools/filesystem.py}.</p>
 */
public final class FilesystemTools {
    public static final int MAX_HISTORY_PER_FILE = 100;
    private static final Logger LOGGER = LoggerFactory.getLogger(FilesystemTools.class);
    private static final Object HISTORY_LOCK = new Object();
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private static final TypeReference<LinkedHashMap<String, List<LinkedHashMap<String, Object>>>> HISTORY_TYPE =
            new TypeReference<>() {
            };

    private FilesystemTools() {
    }

    @FunctionalInterface
    interface FileContentReader {
        String read(Path path) throws IOException;
    }

    public static Path resolveWorkspacePath(String workspaceRoot, String requestedPath) {
        Path root = Path.of(workspaceRoot == null || workspaceRoot.isBlank() ? "." : workspaceRoot)
                .toAbsolutePath()
                .normalize();
        Path requested = Path.of(requestedPath == null ? "" : requestedPath);
        if (requested.isAbsolute()) {
            return requested.normalize();
        }
        Path resolved = root.resolve(requested).normalize();
        if (!resolved.startsWith(root)) {
            throw new IllegalArgumentException("path escapes workspace root");
        }
        return resolved;
    }

    static void appendOpHistory(String historyPath, String filePath, String action,
                                String oldContent, String newContent) {
        appendOpHistory(Path.of(historyPath), filePath, action, oldContent, newContent);
    }

    static void appendOpHistory(Path historyPath, String filePath, String action,
                                String oldContent, String newContent) {
        try {
            synchronized (HISTORY_LOCK) {
                LinkedHashMap<String, List<LinkedHashMap<String, Object>>> history = readHistory(historyPath);
                LinkedHashMap<String, Object> entry = new LinkedHashMap<>();
                entry.put("action", action);
                entry.put("timestamp", Instant.now().toString());
                entry.put("old_content", oldContent);
                entry.put("new_content", newContent);

                List<LinkedHashMap<String, Object>> entries =
                        history.computeIfAbsent(filePath, ignored -> new ArrayList<>());
                entries.add(entry);
                if (entries.size() > MAX_HISTORY_PER_FILE) {
                    history.put(filePath, new ArrayList<>(entries.subList(entries.size() - MAX_HISTORY_PER_FILE,
                            entries.size())));
                }
                writeHistory(historyPath, history);
            }
        } catch (Exception ignored) {
            // Mirrors Python: history persistence failures are logged there, never raised to callers.
        }
    }

    static List<String> parseRmTargets(String command) {
        String stripped = command == null ? "" : command.trim();
        if (stripped.isEmpty() || containsAny(stripped, "|", ";", "&&", "||", "\n", "`", "$(")) {
            return List.of();
        }

        List<String> parts = splitCommand(stripped);
        if (parts.isEmpty() || !"rm".equals(lastPathSegment(parts.get(0)))) {
            return List.of();
        }

        List<String> targets = new ArrayList<>();
        for (int i = 1; i < parts.size(); i++) {
            String part = parts.get(i);
            if (part.startsWith("-")) {
                if (part.indexOf('r') >= 0 || part.indexOf('R') >= 0) {
                    return List.of();
                }
                continue;
            }
            if (containsAny(part, "*", "?", "[", "{")) {
                continue;
            }
            targets.add(part);
        }
        return targets;
    }

    static List<String> parsePsRemoveTargets(String command) {
        String stripped = command == null ? "" : command.trim();
        if (stripped.isEmpty() || containsAny(stripped, "|", ";", "\n", "`")) {
            return List.of();
        }

        String lower = stripped.toLowerCase();
        String matchedAlias = null;
        for (String alias : List.of("remove-item", "ri", "rm", "del", "erase")) {
            if (lower.equals(alias) || lower.startsWith(alias + " ")) {
                matchedAlias = alias;
                break;
            }
        }
        if (matchedAlias == null) {
            return List.of();
        }

        String rest = stripped.substring(matchedAlias.length()).trim();
        if (Pattern.compile("-Recurse\\b", Pattern.CASE_INSENSITIVE).matcher(rest).find()) {
            return List.of();
        }
        rest = rest.replaceAll("(?i)-(?:Force|WhatIf|Confirm|Verbose)\\b", "").trim();
        rest = rest.replaceAll("(?i)-ErrorAction\\s+\\S+", "").trim();

        Matcher pathMatcher = Pattern.compile("(?i)-(?:Path|LiteralPath)\\s+([\"']?)(.+?)\\1(?:\\s|$)")
                .matcher(rest);
        if (pathMatcher.find()) {
            String path = pathMatcher.group(2).trim();
            return containsAny(path, "*", "?", "[") ? List.of() : List.of(path);
        }

        List<String> targets = new ArrayList<>();
        for (String token : splitCommand(rest)) {
            if (token.startsWith("-")) {
                continue;
            }
            if (containsAny(token, "*", "?", "[")) {
                continue;
            }
            targets.add(token);
        }
        return targets;
    }

    static void recordRmTargetsBeforeDeletion(Path historyPath, List<String> filePaths,
                                              FileContentReader contentReader) {
        for (String rawPath : filePaths) {
            try {
                Path path = Path.of(rawPath).toAbsolutePath().normalize();
                if (!Files.isRegularFile(path)) {
                    continue;
                }
                Path realPath = path.toRealPath();
                appendOpHistory(historyPath, realPath.toString(), "delete", contentReader.read(realPath), null);
            } catch (Exception ignored) {
                // Mirrors Python: per-target failures are skipped and do not abort command execution.
            }
        }
    }

    static void detectAndRecordDeletions(Path historyPath) {
        try {
            synchronized (HISTORY_LOCK) {
                if (!Files.exists(historyPath)) {
                    return;
                }
                LinkedHashMap<String, List<LinkedHashMap<String, Object>>> history = readHistory(historyPath);
                boolean changed = false;
                for (Map.Entry<String, List<LinkedHashMap<String, Object>>> item : history.entrySet()) {
                    List<LinkedHashMap<String, Object>> entries = item.getValue();
                    if (entries == null || entries.isEmpty()) {
                        continue;
                    }
                    LinkedHashMap<String, Object> last = entries.get(entries.size() - 1);
                    if ("delete".equals(last.get("action")) || exists(item.getKey())) {
                        continue;
                    }
                    LinkedHashMap<String, Object> deleteEntry = new LinkedHashMap<>();
                    deleteEntry.put("action", "delete");
                    deleteEntry.put("timestamp", Instant.now().toString());
                    deleteEntry.put("old_content", last.get("new_content"));
                    deleteEntry.put("new_content", null);
                    entries.add(deleteEntry);
                    if (entries.size() > MAX_HISTORY_PER_FILE) {
                        history.put(item.getKey(), new ArrayList<>(entries.subList(entries.size() - MAX_HISTORY_PER_FILE,
                                entries.size())));
                    }
                    changed = true;
                }
                if (changed) {
                    writeHistory(historyPath, history);
                }
            }
        } catch (Exception ignored) {
            // Mirrors Python: corrupted history files and IO failures are warning-only.
        }
    }

    /**
     * Mirrors Python's file read state in {@code openjiuwen/harness/tools/filesystem.py}.
     */
    public record FileReadState(String path, String content) {
    }

    /**
     * Mirrors Python's read_file tool in {@code openjiuwen/harness/tools/filesystem.py}.
     *
     * <p>Image files follow Python's {@code ReadFileTool._read_image}: the tool result
     * text carries metadata only, while the image travels in {@code data.multimodal} as
     * a {@code data:image/...;base64} URI that {@code ReActAgent} injects into the next
     * model request (see {@code AbilityManager.buildToolMessageContent} for the
     * no-duplicate contract).</p>
     */
    public static class ReadFileTool extends AbstractHarnessTool {
        /** Extensions dispatched to the image branch; mirrors Python's _IMAGE_EXTENSIONS. */
        private static final Set<String> IMAGE_EXTENSIONS = Set.of(
                "png", "jpg", "jpeg", "gif", "bmp", "webp", "tif", "tiff");

        /** Tier-1 cap on the longest edge, matching Python's 1536x1536 thumbnail. */
        private static final int MAX_IMAGE_DIMENSION = 1536;

        /** Token budget for the base64 payload; mirrors Python's MAX_TOKENS = 25_000. */
        private static final int MAX_IMAGE_TOKENS = 25_000;

        private final String workspaceRoot;
        private final boolean enableImageMultimodal;

        private final java.util.function.Supplier<SysOperation> sandbox;

        public ReadFileTool(String workspaceRoot) {
            this(workspaceRoot, true);
        }

        public ReadFileTool(String workspaceRoot, boolean enableImageMultimodal) {
            this(workspaceRoot, enableImageMultimodal, () -> null);
        }

        /**
         * Reads from the active skill sandbox when available.
         *
         * @param workspaceRoot local workspace used when no sandbox is active
         * @param isImageMultimodalEnabled whether to attach image inputs
         * @param sandbox supplies the active sandbox operation when configured
         */
        public ReadFileTool(String workspaceRoot, boolean isImageMultimodalEnabled,
                            java.util.function.Supplier<SysOperation> sandbox) {
            super(toolCard("read_file", "ReadFileTool", "Read a UTF-8 file from the workspace."));
            this.workspaceRoot = workspaceRoot;
            this.enableImageMultimodal = isImageMultimodalEnabled;
            this.sandbox = sandbox;
        }

        public boolean isEnableImageMultimodal() {
            return enableImageMultimodal;
        }

        @Override
        protected Object invokeInternal(Map<String, Object> inputs, Map<String, Object> kwargs) throws IOException {
            String requested = requiredString(inputs, "file_path");
            try {
                var target = sandbox.get();
                if (target != null) {
                    return readSandboxFile(target, requested);
                }
            } catch (IllegalStateException | IllegalArgumentException | CompletionException | IOException failure) {
                return ToolOutput.failure("Sandbox read failed: " + requested + " (" + failure + ")");
            }
            Path path = resolveWorkspacePath(workspaceRoot, requested);
            String extension = fileExtension(path);
            if (IMAGE_EXTENSIONS.contains(extension)) {
                return readImage(path, extension);
            }
            String content = Files.readString(path, StandardCharsets.UTF_8);
            return ToolOutput.success(Map.of("file_path", path.toString(), "content", content));
        }

        private Object readSandboxFile(SysOperation target, String requested) throws IOException {
            var fs = target.fs();
            if (fs == null || fs.getMode() != OperationMode.SANDBOX) {
                return ToolOutput.failure("Sandbox filesystem is unavailable");
            }
            String extension = fileExtension(Path.of(requested));
            boolean isImage = IMAGE_EXTENSIONS.contains(extension);
            var mode = isImage ? BaseFsOperation.FileMode.BYTES
                    : BaseFsOperation.FileMode.TEXT;
            var result = fs.readFile(requested, mode, null, null, null, null, 0, null).join();
            if (result == null || result.getCode() != 0 || result.getData() == null
                    || result.getData().getContent() == null) {
                return ToolOutput.failure("Sandbox read failed: " + requested);
            }
            Object content = result.getData().getContent();
            if (isImage) {
                if (content instanceof byte[] bytes) {
                    return renderImage(Path.of(requested), extension, bytes);
                }
                if (content instanceof String encoded) {
                    return renderImage(Path.of(requested), extension, Base64.getDecoder().decode(encoded));
                }
                return ToolOutput.failure("Unexpected sandbox image content: " + requested);
            }
            return ToolOutput.success(Map.of("file_path", requested, "content", content));
        }

        /**
         * Mirrors Python's {@code ReadFileTool._read_image}: shrink within the token
         * budget, then return metadata plus a {@code data.multimodal} item for
         * {@code ReActAgent} to inject. The image bytes never enter the tool text.
         *
         * <p>Decoding is best-effort, matching Python's Pillow fallback: when no decoder
         * is available (for example JDK ImageIO ships no WebP plugin) or decoding fails,
         * the raw file bytes are transmitted and the MIME type is inferred from the file
         * extension instead of failing the whole tool call.</p>
         *
         * @param path image file path inside the workspace
         * @param extension lower-case file extension used as the format fallback
         * @return a successful tool output carrying metadata and the multimodal item;
         *     when native image multimodal is disabled the metadata is still returned
         *     with an empty multimodal list and a hint to use a vision tool
         * @throws IOException when the file cannot be read
         */
        private Object readImage(Path path, String extension) throws IOException {
            return renderImage(path, extension, Files.readAllBytes(path));
        }

        private Object renderImage(Path path, String extension, byte[] raw) throws IOException {
            if (raw.length == 0) {
                // 对齐 Python：空文件才是真正的错误，解码失败一律退回原始字节。
                return ToolOutput.failure("Image file is empty: " + path);
            }
            Optional<DecodedImage> decoded = decodeImage(raw, path);
            // 解码成功以真实格式为准，失败才按扩展名兜底（如 JDK 无 WebP 解码器时的 webp）。
            String imageType = decoded.map(DecodedImage::formatName).orElseGet(() -> sourceFormat(extension));
            EncodedImage encoded = decoded.map(value -> shrinkImage(value.image(), raw, imageType))
                    .orElseGet(() -> new EncodedImage(raw, imageType));
            List<String> parts = imageMetadata(path, raw, encoded);
            decoded.map(value -> value.image().getWidth() + "x" + value.image().getHeight())
                    .ifPresent(dimensions -> parts.add("dimensions: " + dimensions));
            return buildImageOutput(path, encoded, parts);
        }

        /**
         * Decodes the first frame and reports the format detected from the byte stream,
         * mirroring how Python prefers {@code PIL.Image.format} over the file extension.
         *
         * @param raw image bytes read from the workspace file
         * @param path workspace path used for debug logging only
         * @return the decoded image with its normalized format name, or an empty optional
         *     when no decoder accepts the bytes or decoding fails
         */
        private static Optional<DecodedImage> decodeImage(byte[] raw, Path path) {
            try (ImageInputStream input = ImageIO.createImageInputStream(new ByteArrayInputStream(raw))) {
                if (input == null) {
                    return Optional.empty();
                }
                Iterator<ImageReader> readers = ImageIO.getImageReaders(input);
                if (!readers.hasNext()) {
                    return Optional.empty();
                }
                ImageReader reader = readers.next();
                try {
                    reader.setInput(input, true, true);
                    Optional<String> formatName = normalizeFormatName(reader.getFormatName());
                    if (formatName.isEmpty()) {
                        return Optional.empty();
                    }
                    return Optional.of(new DecodedImage(reader.read(0), formatName.get()));
                } finally {
                    reader.dispose();
                }
            } catch (IOException | RuntimeException exception) {
                // 对齐 Python：解码失败只记录调试日志，仍退回原始字节，不判整个工具调用失败。
                LOGGER.debug("Failed to parse image metadata ({}): {}", path, exception.toString());
                return Optional.empty();
            }
        }

        /**
         * Shrinks the decoded image within the token budget, mirroring Python's Tier 1/2/3
         * degradation: same-format resize first, then JPEG compression only while over budget.
         *
         * @param source decoded source image
         * @param raw original file bytes kept when re-encoding does not make the payload smaller
         * @param imageType decoded format name used for the Tier 1 re-encode
         * @return the encoded payload, or the original bytes when no tier produces a smaller result
         */
        private static EncodedImage shrinkImage(BufferedImage source, byte[] raw, String imageType) {
            EncodedImage encoded = new EncodedImage(raw, imageType);
            // Tier 1：按解码出的真实格式做尺寸归一化。重编码没有变小就保留原始字节，避免二次有损和体积膨胀。
            Optional<EncodedImage> tier1 = tryEncodeImage(source, MAX_IMAGE_DIMENSION, imageType, 0.75f);
            if (tier1.isPresent() && tier1.get().bytes().length < raw.length) {
                encoded = tier1.get();
            }
            if (estimateImageTokens(encoded.bytes()) <= MAX_IMAGE_TOKENS) {
                return encoded;
            }
            // Tier 2/3：仍超预算才继续压缩，且只有压进预算才采纳（对齐 Python 的降级条件）。
            Optional<EncodedImage> compressed = tryEncodeImage(source, 800, "jpeg", 0.4f);
            if (compressed.isPresent() && estimateImageTokens(compressed.get().bytes()) <= MAX_IMAGE_TOKENS) {
                return compressed.get();
            }
            return tryEncodeImage(source, 400, "jpeg", 0.2f).orElse(encoded);
        }

        /**
         * Builds the metadata lines shared by the multimodal and disabled branches.
         *
         * @param path workspace path of the image file
         * @param raw original file bytes
         * @param encoded payload that will be transmitted
         * @return mutable metadata lines in the same order as Python's {@code parts}
         */
        private static List<String> imageMetadata(Path path, byte[] raw, EncodedImage encoded) {
            List<String> parts = new ArrayList<>();
            parts.add("Image file read: " + path);
            parts.add("format: " + encoded.formatName());
            parts.add("size_bytes: " + raw.length);
            parts.add("transmitted_size_bytes: " + encoded.bytes().length);
            return parts;
        }

        /**
         * Builds the tool output, honoring the native image multimodal switch.
         *
         * @param path workspace path of the image file
         * @param encoded payload that will be transmitted
         * @param parts metadata lines already collected for the content field
         * @return a successful tool output with an empty multimodal list when disabled,
         *     or with the {@code data:} URL item when enabled
         */
        private Object buildImageOutput(Path path, EncodedImage encoded, List<String> parts) {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("file_path", path.toString());
            if (!enableImageMultimodal) {
                // 对齐 Python：多模态关闭仍返回成功，让模型拿到元数据并被引导改用视觉工具。
                parts.add("Image bytes are not attached because read_file native image multimodal input is disabled.");
                parts.add("If a vision tool is configured, call image_ocr or visual_question_answering "
                        + "with this file path.");
                data.put("content", String.join("\n", parts));
                data.put("multimodal", List.of());
                return ToolOutput.success(data);
            }

            String mimeType = "image/" + encoded.formatName();
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("type", "image");
            item.put("source", "read_file");
            item.put("source_path", path.toString());
            item.put("mime_type", mimeType);
            item.put("data_url", "data:" + mimeType + ";base64,"
                    + Base64.getEncoder().encodeToString(encoded.bytes()));
            parts.add("Image bytes are attached as multimodal input and omitted from this tool result.");
            data.put("content", String.join("\n", parts));
            data.put("multimodal", List.of(item));
            return ToolOutput.success(data);
        }

        private static long estimateImageTokens(byte[] bytes) {
            // 对齐 Python 的 _estimate_base64_tokens：先算精确 base64 长度（3 字节 -> 4 字符），再按 8 字符约 1 token 估算。
            long encodedLength = ((long) bytes.length + 2) / 3 * 4;
            return Math.max(1, encodedLength / 8);
        }

        /**
         * Encodes a resized copy of the decoded image in the given format, treating encoder
         * failures as an absent result so callers keep the raw bytes (Python's fallback).
         *
         * @param source decoded source image
         * @param maxDimension longest edge cap applied before encoding
         * @param format target format name, for example {@code png} or {@code jpeg}
         * @param quality JPEG compression quality, ignored by lossless formats
         * @return the encoded image, or an empty optional when no writer is available or
         *     the encoder rejects the image
         */
        private static Optional<EncodedImage> tryEncodeImage(BufferedImage source, int maxDimension, String format,
                float quality) {
            try {
                return encodeImage(source, maxDimension, format, quality);
            } catch (IOException | RuntimeException exception) {
                // 对齐 Python：重编码失败只记录调试日志，继续使用原始字节。
                LOGGER.debug("Failed to encode image as {}: {}", format, exception.toString());
                return Optional.empty();
            }
        }

        /**
         * Encodes a resized copy in the given format.
         *
         * @param source decoded source image
         * @param maxDimension longest edge cap applied before encoding
         * @param format target format name, for example {@code png} or {@code jpeg}
         * @param quality JPEG compression quality, ignored by lossless formats
         * @return the encoded image, or an empty optional when ImageIO has no writer for the format
         * @throws IOException when the encoder fails while writing the image
         */
        private static Optional<EncodedImage> encodeImage(BufferedImage source, int maxDimension, String format,
                float quality) throws IOException {
            BufferedImage scaled = scaleToFit(source, maxDimension);
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            // JPEG 需要转 RGB 并显式控制质量；其他格式按解码出的真实格式写回（如 png/gif/bmp/tiff）。
            if ("jpeg".equals(format) || "jpg".equals(format)) {
                writeJpeg(toRgb(scaled), buffer, quality);
                return Optional.of(new EncodedImage(buffer.toByteArray(), "jpeg"));
            }
            if (!ImageIO.write(scaled, format, buffer)) {
                return Optional.empty();
            }
            return Optional.of(new EncodedImage(buffer.toByteArray(), format));
        }

        private static BufferedImage scaleToFit(BufferedImage source, int maxDimension) {
            int longest = Math.max(source.getWidth(), source.getHeight());
            if (longest <= maxDimension) {
                return source;
            }
            double ratio = (double) maxDimension / (double) longest;
            int width = Math.max(1, (int) Math.round(source.getWidth() * ratio));
            int height = Math.max(1, (int) Math.round(source.getHeight() * ratio));
            // 保留源图 alpha，PNG 分支才能维持透明；JPEG 分支在 encodeImage 里再转 RGB。
            int type = source.getColorModel().hasAlpha()
                    ? BufferedImage.TYPE_INT_ARGB
                    : BufferedImage.TYPE_INT_RGB;
            BufferedImage scaled = new BufferedImage(width, height, type);
            Graphics2D graphics = scaled.createGraphics();
            try {
                graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION,
                        RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                graphics.drawImage(source, 0, 0, width, height, null);
            } finally {
                graphics.dispose();
            }
            return scaled;
        }

        private static BufferedImage toRgb(BufferedImage source) {
            if (source.getType() == BufferedImage.TYPE_INT_RGB) {
                return source;
            }
            BufferedImage rgb = new BufferedImage(source.getWidth(), source.getHeight(),
                    BufferedImage.TYPE_INT_RGB);
            Graphics2D graphics = rgb.createGraphics();
            try {
                graphics.drawImage(source, 0, 0, null);
            } finally {
                graphics.dispose();
            }
            return rgb;
        }

        private static void writeJpeg(BufferedImage image, OutputStream output, float quality) throws IOException {
            Iterator<ImageWriter> writers = ImageIO.getImageWritersByFormatName("jpeg");
            if (!writers.hasNext()) {
                throw new NoSuchElementException("No JPEG writer available");
            }
            ImageWriter writer = writers.next();
            try (ImageOutputStream stream = ImageIO.createImageOutputStream(output)) {
                writer.setOutput(stream);
                ImageWriteParam params = writer.getDefaultWriteParam();
                params.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
                params.setCompressionQuality(quality);
                writer.write(null, new IIOImage(image, null, null), params);
            } finally {
                writer.dispose();
            }
        }

        /**
         * Maps a file extension to the format name used in {@code mime_type} when the
         * bytes cannot be decoded. When decoding succeeds the format detected from the
         * stream takes precedence, mirroring Python's {@code img.format}.
         *
         * @param extension lower-case file extension of the source image
         * @return the format name reported in {@code mime_type}
         */
        private static String sourceFormat(String extension) {
            return switch (extension) {
                case "png" -> "png";
                case "jpg", "jpeg" -> "jpeg";
                case "tif", "tiff" -> "tiff";
                default -> extension;
            };
        }

        /**
         * Normalizes a decoder-reported format name to the lower-case token used in
         * {@code mime_type}; ImageIO may report names such as {@code JPEG}.
         *
         * @param formatName format name returned by the decoder, possibly {@code null}
         * @return the normalized format name, or an empty optional when it is unknown
         */
        private static Optional<String> normalizeFormatName(String formatName) {
            if (formatName == null || formatName.isBlank()) {
                return Optional.empty();
            }
            String normalized = formatName.toLowerCase(Locale.ROOT);
            return Optional.of("jpg".equals(normalized) ? "jpeg" : normalized);
        }

        private static String fileExtension(Path path) {
            Path fileName = path.getFileName();
            if (fileName == null) {
                return "";
            }
            String name = fileName.toString();
            int dot = name.lastIndexOf('.');
            // No extension, hidden file (.gitignore), or trailing dot yields no extension.
            if (dot <= 0 || dot == name.length() - 1) {
                return "";
            }
            return name.substring(dot + 1).toLowerCase(Locale.ROOT);
        }

        private record DecodedImage(BufferedImage image, String formatName) {
        }

        private record EncodedImage(byte[] bytes, String formatName) {
        }
    }

    /**
     * Mirrors Python's write_file tool in {@code openjiuwen/harness/tools/filesystem.py}.
     */
    public static class WriteFileTool extends AbstractHarnessTool {
        private final String workspaceRoot;
        private final java.util.function.Supplier<SysOperation> sandbox;

        public WriteFileTool(String workspaceRoot) {
            this(workspaceRoot, () -> null);
        }

        /**
         * Writes through the active sandbox when the agent is in sandbox mode.
         *
         * @param workspaceRoot local workspace used when no sandbox is active
         * @param sandbox supplies the active sandbox operation when configured
         */
        public WriteFileTool(String workspaceRoot, java.util.function.Supplier<SysOperation> sandbox) {
            super(toolCard("write_file", "WriteFileTool", "Write UTF-8 content into a workspace file."));
            this.workspaceRoot = workspaceRoot;
            this.sandbox = sandbox == null ? () -> null : sandbox;
        }

        @Override
        protected Object invokeInternal(Map<String, Object> inputs, Map<String, Object> kwargs) throws IOException {
            String requested = requiredString(inputs, "file_path");
            String content = stringValue(inputs == null ? null : inputs.get("content"));
            try {
                SysOperation target = sandbox.get();
                if (target != null) {
                    return writeSandboxFile(target, requested, content);
                }
            } catch (IllegalStateException | IllegalArgumentException | CompletionException failure) {
                return ToolOutput.failure("Sandbox write failed: " + requested + " (" + failure + ")");
            }
            Path path = resolveWorkspacePath(workspaceRoot, requested);
            Files.createDirectories(path.getParent());
            Files.writeString(path, content, StandardCharsets.UTF_8);
            return ToolOutput.success(Map.of("file_path", path.toString(),
                    "bytes_written", content.getBytes(StandardCharsets.UTF_8).length));
        }

        private static Object writeSandboxFile(SysOperation target, String requested, String content) {
            var result = SandboxFilesystemAccess.writeText(
                    SandboxFilesystemAccess.requireFs(target), requested, content);
            if (result == null || result.getCode() != 0) {
                return ToolOutput.failure(sandboxWriteFailure(
                        "Sandbox write failed: " + requested,
                        result == null ? null : result.getMessage()));
            }
            int bytesWritten = result.getData() == null
                    ? content.getBytes(StandardCharsets.UTF_8).length
                    : result.getData().getSize();
            return ToolOutput.success(Map.of("file_path", requested, "bytes_written", bytesWritten));
        }
    }

    /**
     * Mirrors Python's edit_file string replacement path in
     * {@code openjiuwen/harness/tools/filesystem.py}.
     */
    public static class EditFileTool extends AbstractHarnessTool {
        private final String workspaceRoot;
        private final java.util.function.Supplier<SysOperation> sandbox;

        public EditFileTool(String workspaceRoot) {
            this(workspaceRoot, () -> null);
        }

        /**
         * Edits through the active sandbox when the agent is in sandbox mode.
         *
         * @param workspaceRoot local workspace used when no sandbox is active
         * @param sandbox supplies the active sandbox operation when configured
         */
        public EditFileTool(String workspaceRoot, java.util.function.Supplier<SysOperation> sandbox) {
            super(toolCard("edit_file", "EditFileTool", "Replace text inside a workspace file."));
            this.workspaceRoot = workspaceRoot;
            this.sandbox = sandbox == null ? () -> null : sandbox;
        }

        @Override
        protected Object invokeInternal(Map<String, Object> inputs, Map<String, Object> kwargs) throws IOException {
            String requested = requiredString(inputs, "file_path");
            String oldText = requiredString(inputs, "old_string");
            String newText = stringValue(inputs == null ? null : inputs.get("new_string"));
            try {
                SysOperation target = sandbox.get();
                if (target != null) {
                    return editSandboxFile(target, requested, oldText, newText);
                }
            } catch (IllegalStateException | IllegalArgumentException | CompletionException failure) {
                return ToolOutput.failure("Sandbox edit failed: " + requested + " (" + failure + ")");
            }
            Path path = resolveWorkspacePath(workspaceRoot, requested);
            String content = Files.readString(path, StandardCharsets.UTF_8);
            if (!content.contains(oldText)) {
                return ToolOutput.failure("old_string not found");
            }
            String updated = content.replace(oldText, newText);
            Files.writeString(path, updated, StandardCharsets.UTF_8);
            return ToolOutput.success(Map.of("file_path", path.toString(), "replacements", 1));
        }

        private static Object editSandboxFile(SysOperation target, String requested, String oldText, String newText) {
            var fs = SandboxFilesystemAccess.requireFs(target);
            String content = SandboxFilesystemAccess.readText(fs, requested);
            if (!content.contains(oldText)) {
                return ToolOutput.failure("old_string not found");
            }
            String updated = content.replace(oldText, newText);
            var writeResult = SandboxFilesystemAccess.writeText(fs, requested, updated);
            if (writeResult == null || writeResult.getCode() != 0) {
                return ToolOutput.failure(sandboxWriteFailure(
                        "Sandbox edit failed: " + requested,
                        writeResult == null ? null : writeResult.getMessage()));
            }
            return ToolOutput.success(Map.of("file_path", requested, "replacements", 1));
        }
    }

    /**
     * Mirrors Python's glob tool in {@code openjiuwen/harness/tools/filesystem.py}.
     */
    public static class GlobTool extends AbstractHarnessTool {
        private final String workspaceRoot;
        private final java.util.function.Supplier<SysOperation> sandbox;

        public GlobTool(String workspaceRoot) {
            this(workspaceRoot, () -> null);
        }

        /**
         * Searches through the active sandbox when the agent is in sandbox mode.
         *
         * @param workspaceRoot local workspace used when no sandbox is active
         * @param sandbox supplies the active sandbox operation when configured
         */
        public GlobTool(String workspaceRoot, java.util.function.Supplier<SysOperation> sandbox) {
            super(toolCard("glob", "GlobTool", "List files under the workspace matching a glob suffix."));
            this.workspaceRoot = workspaceRoot;
            this.sandbox = sandbox == null ? () -> null : sandbox;
        }

        @Override
        protected Object invokeInternal(Map<String, Object> inputs, Map<String, Object> kwargs) throws IOException {
            String pattern = requiredString(inputs, "pattern").replace("\\", "/");
            try {
                SysOperation target = sandbox.get();
                if (target != null) {
                    List<String> matches = SandboxFilesystemAccess.search(
                            SandboxFilesystemAccess.requireFs(target), ".", pattern);
                    return ToolOutput.success(Map.of("matches", matches));
                }
            } catch (IllegalStateException | IllegalArgumentException | CompletionException failure) {
                return ToolOutput.failure("Sandbox glob failed: " + pattern + " (" + failure + ")");
            }
            String suffix = pattern.startsWith("**/*") ? pattern.substring(4) : pattern.replace("*", "");
            Path root = resolveWorkspacePath(workspaceRoot, "");
            try (Stream<Path> stream = Files.walk(root)) {
                List<String> matches = stream.filter(Files::isRegularFile)
                        .map(root::relativize)
                        .map(Path::toString)
                        .map(value -> value.replace("\\", "/"))
                        .filter(value -> suffix.isBlank() || value.endsWith(suffix))
                        .sorted()
                        .toList();
                return ToolOutput.success(Map.of("matches", matches));
            }
        }
    }

    /**
     * Mirrors Python's list_dir tool in {@code openjiuwen/harness/tools/filesystem.py}.
     */
    public static class ListDirTool extends AbstractHarnessTool {
        private final String workspaceRoot;
        private final java.util.function.Supplier<SysOperation> sandbox;

        public ListDirTool(String workspaceRoot) {
            this(workspaceRoot, () -> null);
        }

        /**
         * Lists through the active sandbox when the agent is in sandbox mode.
         *
         * @param workspaceRoot local workspace used when no sandbox is active
         * @param sandbox supplies the active sandbox operation when configured
         */
        public ListDirTool(String workspaceRoot, java.util.function.Supplier<SysOperation> sandbox) {
            super(toolCard("list_files", "ListDirTool", "List a workspace directory."));
            this.workspaceRoot = workspaceRoot;
            this.sandbox = sandbox == null ? () -> null : sandbox;
        }

        @Override
        protected Object invokeInternal(Map<String, Object> inputs, Map<String, Object> kwargs) throws IOException {
            String requested = stringValue(inputs == null ? null : inputs.get("path"));
            try {
                SysOperation target = sandbox.get();
                if (target != null) {
                    List<Map<String, Object>> entries = SandboxFilesystemAccess.listEntries(
                            SandboxFilesystemAccess.requireFs(target),
                            SandboxFilesystemAccess.sandboxPath(requested));
                    return ToolOutput.success(Map.of("entries", entries));
                }
            } catch (IllegalStateException | IllegalArgumentException | CompletionException failure) {
                return ToolOutput.failure("Sandbox list failed: " + requested + " (" + failure + ")");
            }
            Path path = resolveWorkspacePath(workspaceRoot, requested);
            try (Stream<Path> stream = Files.list(path)) {
                List<Map<String, Object>> entries = stream.sorted(Comparator.comparing(Path::toString))
                        .map(entry -> {
                            Map<String, Object> item = new LinkedHashMap<>();
                            item.put("name", entry.getFileName().toString());
                            item.put("path", entry.toString());
                            item.put("is_dir", Files.isDirectory(entry));
                            return item;
                        })
                        .toList();
                return ToolOutput.success(Map.of("entries", entries));
            }
        }
    }

    /**
     * Mirrors Python's grep tool in {@code openjiuwen/harness/tools/filesystem.py}.
     */
    public static class GrepTool extends AbstractHarnessTool {
        private static final int MAX_COLUMNS = 500;
        private static final List<String> VCS_DIRECTORIES_TO_EXCLUDE =
                List.of(".git", ".svn", ".hg", ".bzr", ".jj", ".sl");

        private final String workspaceRoot;
        private final java.util.function.Supplier<SysOperation> sandbox;

        public GrepTool(String workspaceRoot) {
            this(workspaceRoot, () -> null);
        }

        /**
         * Searches through the active sandbox when the agent is in sandbox mode.
         *
         * @param workspaceRoot local workspace used when no sandbox is active
         * @param sandbox supplies the active sandbox operation when configured
         */
        public GrepTool(String workspaceRoot, java.util.function.Supplier<SysOperation> sandbox) {
            super(toolCard("grep", "GrepTool", "Search text files in the workspace."));
            this.workspaceRoot = workspaceRoot;
            this.sandbox = sandbox == null ? () -> null : sandbox;
        }

        @Override
        protected Object invokeInternal(Map<String, Object> inputs, Map<String, Object> kwargs) throws IOException {
            String requestedPattern = requiredString(inputs, "pattern");
            String requestedPath = stringValue(inputs == null ? null : inputs.get("path"));
            try {
                SysOperation target = sandbox.get();
                if (target != null) {
                    List<String> matches = SandboxFilesystemAccess.grep(
                            SandboxFilesystemAccess.requireFs(target),
                            SandboxFilesystemAccess.sandboxPath(requestedPath),
                            Pattern.compile(requestedPattern));
                    return ToolOutput.success(Map.of("matches", matches));
                }
            } catch (IllegalStateException | IllegalArgumentException | CompletionException failure) {
                return ToolOutput.failure("Sandbox grep failed: " + requestedPattern + " (" + failure + ")");
            }
            if (!hasRipgrep() && isWindows()) {
                if (inputs != null && inputs.get("type") != null) {
                    return ToolOutput.failure("type filter requires ripgrep (rg) to be installed");
                }
                if (boolValue(inputs == null ? null : inputs.get("multiline"), false)) {
                    return ToolOutput.failure("multiline search requires ripgrep (rg) to be installed");
                }
            }
            Pattern pattern = Pattern.compile(requiredString(inputs, "pattern"));
            Path root = resolveWorkspacePath(workspaceRoot, stringValue(inputs == null ? null : inputs.get("path")));
            try (Stream<Path> stream = Files.walk(root)) {
                List<String> matches = stream.filter(Files::isRegularFile)
                        .filter(path -> contains(path, pattern))
                        .map(Path::toString)
                        .sorted()
                        .toList();
                return ToolOutput.success(Map.of("matches", matches));
            }
        }

        public String buildSelectStringCommand(String pattern,
                                               Path path,
                                               String glob,
                                               String outputMode,
                                               Integer contextBefore,
                                               Integer contextAfter,
                                               Integer contextC,
                                               Integer context,
                                               boolean caseInsensitive) {
            List<String> expandedGlobs = new ArrayList<>();
            Pattern bracePattern = Pattern.compile("^(.*)\\{([^}]+)}(.*)$");
            for (String globPattern : splitGlobPatterns(glob)) {
                Matcher matcher = bracePattern.matcher(globPattern);
                if (matcher.matches()) {
                    for (String alternative : matcher.group(2).split(",")) {
                        expandedGlobs.add(matcher.group(1) + alternative + matcher.group(3));
                    }
                } else {
                    expandedGlobs.add(globPattern);
                }
            }

            Integer effectiveContext = context != null ? context : contextC;
            int before = effectiveContext != null ? effectiveContext : (contextBefore == null ? 0 : contextBefore);
            int after = effectiveContext != null ? effectiveContext : (contextAfter == null ? 0 : contextAfter);

            String vcsAlternatives = String.join("|", VCS_DIRECTORIES_TO_EXCLUDE.stream()
                    .map(directory -> directory.replace(".", "\\."))
                    .toList());
            String vcsPattern = quotePowerShell("(\\\\|/)(" + vcsAlternatives + ")(\\\\|/|$)");

            List<String> pipeline = new ArrayList<>();
            if (Files.isRegularFile(path)) {
                pipeline.add("Get-Item -LiteralPath " + quotePowerShell(path.toString()));
            } else {
                pipeline.add("Get-ChildItem -LiteralPath " + quotePowerShell(path.toString()) + " -Recurse -File");
                pipeline.add("Where-Object { $_.FullName -notmatch " + vcsPattern + " }");
            }

            if (!expandedGlobs.isEmpty() && !Files.isRegularFile(path)) {
                List<String> conditions = expandedGlobs.stream()
                        .map(globPattern -> "$_.Name -like " + quotePowerShell(globPattern))
                        .toList();
                pipeline.add("Where-Object { " + String.join(" -or ", conditions) + " }");
            }

            String caseFlag = caseInsensitive ? "" : " -CaseSensitive";
            String contextFlag = "content".equals(outputMode) && (before > 0 || after > 0)
                    ? " -Context " + before + "," + after
                    : "";
            pipeline.add("Select-String -Pattern " + quotePowerShell(pattern) + caseFlag + contextFlag);

            if ("files_with_matches".equals(outputMode)) {
                pipeline.add("Select-Object -ExpandProperty Path -Unique");
            } else if ("count".equals(outputMode)) {
                pipeline.add("Group-Object Path | ForEach-Object { \"$($_.Name):$($_.Count)\" }");
            } else if (before > 0 || after > 0) {
                pipeline.add(
                        "ForEach-Object {"
                                + " $m=$_; $p=$m.Context.PreContext.Length;"
                                + " for($i=0;$i-lt$p;$i++){ \"$($m.Path):$([int]$m.LineNumber-$p+$i):$($m.Context.PreContext[$i])\" };"
                                + " \"$($m.Path):$($m.LineNumber):$($m.Line)\";"
                                + " for($i=0;$i-lt$m.Context.PostContext.Length;$i++)"
                                + "{ \"$($m.Path):$([int]$m.LineNumber+1+$i):$($m.Context.PostContext[$i])\" }"
                                + " }");
            } else {
                pipeline.add("ForEach-Object { \"$($_.Path):$($_.LineNumber):$($_.Line)\" }");
            }

            return "$ErrorActionPreference='SilentlyContinue'; " + String.join(" | ", pipeline);
        }

        protected boolean hasRipgrep() {
            return commandOnPath("rg");
        }

        protected boolean isWindows() {
            return System.getProperty("os.name", "").toLowerCase().contains("win");
        }

        private static boolean contains(Path path, Pattern pattern) {
            try {
                return pattern.matcher(Files.readString(path, StandardCharsets.UTF_8)).find();
            } catch (IOException ignored) {
                return false;
            }
        }

        private static List<String> splitGlobPatterns(String globValue) {
            if (globValue == null || globValue.isBlank()) {
                return List.of();
            }
            List<String> patterns = new ArrayList<>();
            for (String rawPattern : globValue.split("\\s+")) {
                if (rawPattern.contains("{") && rawPattern.contains("}")) {
                    patterns.add(rawPattern);
                } else {
                    for (String part : rawPattern.split(",")) {
                        if (!part.isBlank()) {
                            patterns.add(part);
                        }
                    }
                }
            }
            return patterns;
        }

        private static String quotePowerShell(String value) {
            return "'" + String.valueOf(value).replace("'", "''") + "'";
        }

        private static boolean commandOnPath(String command) {
            String path = System.getenv("PATH");
            if (path == null || path.isBlank()) {
                return false;
            }
            String[] extensions = System.getProperty("os.name", "").toLowerCase().contains("win")
                    ? new String[]{"", ".exe", ".cmd", ".bat"}
                    : new String[]{""};
            for (String directory : path.split(Pattern.quote(System.getProperty("path.separator")))) {
                for (String extension : extensions) {
                    if (Files.isRegularFile(Path.of(directory, command + extension))) {
                        return true;
                    }
                }
            }
            return false;
        }
    }

    private static LinkedHashMap<String, List<LinkedHashMap<String, Object>>> readHistory(Path historyPath)
            throws IOException {
        if (!Files.exists(historyPath)) {
            return new LinkedHashMap<>();
        }
        return OBJECT_MAPPER.readValue(historyPath.toFile(), HISTORY_TYPE);
    }

    private static void writeHistory(Path historyPath,
                                     LinkedHashMap<String, List<LinkedHashMap<String, Object>>> history)
            throws IOException {
        Path parent = historyPath.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path tmp = Path.of(historyPath.toString() + ".tmp");
        OBJECT_MAPPER.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), history);
        Files.move(tmp, historyPath, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    }

    private static String sandboxWriteFailure(String fallback, String message) {
        if (message != null && !message.isBlank()) {
            return fallback + " (" + message + ")";
        }
        return fallback;
    }

    private static boolean exists(String path) {
        try {
            return Files.exists(Path.of(path));
        } catch (RuntimeException exception) {
            return true;
        }
    }

    private static boolean containsAny(String value, String... needles) {
        for (String needle : needles) {
            if (value.contains(needle)) {
                return true;
            }
        }
        return false;
    }

    private static String lastPathSegment(String commandName) {
        int slash = Math.max(commandName.lastIndexOf('/'), commandName.lastIndexOf('\\'));
        return slash >= 0 ? commandName.substring(slash + 1) : commandName;
    }

    private static List<String> splitCommand(String command) {
        List<String> tokens = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        char quote = 0;
        for (int i = 0; i < command.length(); i++) {
            char ch = command.charAt(i);
            if (quote != 0) {
                if (ch == quote) {
                    quote = 0;
                } else {
                    current.append(ch);
                }
                continue;
            }
            if (ch == '\'' || ch == '"') {
                quote = ch;
                continue;
            }
            if (Character.isWhitespace(ch)) {
                if (!current.isEmpty()) {
                    tokens.add(current.toString());
                    current.setLength(0);
                }
                continue;
            }
            current.append(ch);
        }
        if (quote != 0) {
            return List.of();
        }
        if (!current.isEmpty()) {
            tokens.add(current.toString());
        }
        return tokens;
    }
}
