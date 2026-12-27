package com.ontology.platform.service;

import com.ontology.platform.common.BusinessException;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** 门户暂存文件的格式检查。文本只提取本地预览，不把未审核原件交给 Tika 或模型。 */
record KnowledgeUpload(String name, byte[] content, String snippet) {
    static final int MAX_BYTES = 5 * 1024 * 1024;
    private static final Set<String> TYPES = Set.of("txt", "md", "csv", "pdf", "docx", "xlsx", "pptx");

    static boolean validName(String name) {
        if (name == null || name.isBlank() || name.length() > 180 || name.startsWith(".")
                || !name.equals(name.strip()) || name.matches("(?s).*[\\\\/:*?\"<>|\\p{Cc}\\p{Cf}].*")) {
            return false;
        }
        return name.lastIndexOf('.') > 0 && TYPES.contains(extension(name));
    }

    private static String extension(String name) {
        return name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
    }

    static KnowledgeUpload read(MultipartFile file) {
        if (file == null || file.isEmpty()) throw new BusinessException(44002, "请选择非空文件");
        if (file.getSize() > MAX_BYTES) throw new BusinessException(40001, "文件不能超过 5 MiB", 413);
        String name = file.getOriginalFilename();
        if (!validName(name)) {
            throw new BusinessException(44002, "文件名无效或格式不支持，仅支持 TXT、MD、CSV、PDF、DOCX、XLSX、PPTX");
        }
        try {
            byte[] bytes = file.getBytes();
            if (bytes.length != file.getSize()) throw invalidContent();
            String preview = switch (extension(name)) {
                case "pdf" -> {
                    if (bytes.length < 8 || !new String(bytes, 0, 5, StandardCharsets.US_ASCII).equals("%PDF-")
                            || !new String(bytes, Math.max(0, bytes.length - 1024), Math.min(1024, bytes.length),
                            StandardCharsets.US_ASCII).contains("%%EOF")) throw invalidContent();
                    yield "";
                }
                case "docx", "xlsx", "pptx" -> {
                    checkOffice(bytes, extension(name));
                    yield "";
                }
                default -> {
                    String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
                    if (text.indexOf('\0') >= 0 || text.isBlank()) throw invalidContent();
                    yield text.substring(0, text.offsetByCodePoints(0, Math.min(720, text.codePointCount(0, text.length()))));
                }
            };
            return new KnowledgeUpload(name, bytes, preview);
        } catch (IOException | IllegalArgumentException ex) {
            throw invalidContent();
        }
    }

    // 验证 OOXML 包结构，限制解压量和条目数，不解包到文件系统。
    private static void checkOffice(byte[] bytes, String extension) throws IOException {
        String expected = switch (extension) {
            case "docx" -> "word/document.xml";
            case "xlsx" -> "xl/workbook.xml";
            default -> "ppt/presentation.xml";
        };
        boolean main = false;
        boolean types = false;
        int entries = 0;
        int total = 0;
        try (var zip = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            byte[] buffer = new byte[8192];
            for (ZipEntry entry; (entry = zip.getNextEntry()) != null; ) {
                String name = entry.getName();
                if (++entries > 2048 || name.startsWith("/") || name.contains("../") || name.contains("\\")
                        || name.toLowerCase(Locale.ROOT).endsWith("vbaproject.bin")) throw invalidContent();
                main |= expected.equals(name);
                types |= "[Content_Types].xml".equals(name);
                for (int n; (n = zip.read(buffer)) > 0; ) {
                    total += n;
                    if (total > 32 * 1024 * 1024) throw invalidContent();
                }
            }
        }
        if (!main || !types) throw invalidContent();
    }

    private static BusinessException invalidContent() {
        return new BusinessException(44002, "文件内容与格式不匹配或无法读取，文本文件请使用 UTF-8");
    }
}
