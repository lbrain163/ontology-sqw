package com.ontology.platform.controller;

import com.ontology.platform.common.ApiResponse;
import com.ontology.platform.common.BusinessException;
import com.ontology.platform.service.OpenApiKeyService;
import com.ontology.platform.service.OpenKnowledgeService;
import com.ontology.platform.service.OpenKnowledgeService.FileInfo;
import com.ontology.platform.service.OpenKnowledgeService.SpaceInfo;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.ServletRequestBindingException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MultipartFile;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/** 能源门户仅可查看公开资料及当前客户端的暂存文件。 */
@RestController
@RequestMapping("/open/v1/knowledge")
public class OpenKnowledgeController {
    private final OpenApiKeyService keys;
    private final OpenKnowledgeService knowledge;

    public OpenKnowledgeController(OpenApiKeyService keys, OpenKnowledgeService knowledge) {
        this.keys = keys;
        this.knowledge = knowledge;
    }

    @GetMapping("/spaces")
    public ResponseEntity<ApiResponse<List<SpaceInfo>>> spaces(HttpServletRequest request) {
        return ok(knowledge.spaces(keys.requireEnergyClient(request)));
    }

    @GetMapping("/files")
    public ResponseEntity<ApiResponse<List<FileInfo>>> files(
            @RequestParam(required = false) Long spaceId,
            @RequestParam(defaultValue = "") String q, HttpServletRequest request) {
        return ok(knowledge.files(keys.requireEnergyClient(request), spaceId, q));
    }

    @PostMapping(value = "/files", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<ApiResponse<FileInfo>> upload(
            @RequestParam long spaceId, @RequestParam(required = false) MultipartFile file,
            HttpServletRequest request) {
        return ok(knowledge.upload(keys.requireEnergyClient(request), spaceId, file));
    }

    @GetMapping("/files/{id}/download")
    public ResponseEntity<byte[]> download(@PathVariable String id, HttpServletRequest request) {
        var file = knowledge.download(keys.requireEnergyClient(request), id);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .header("X-Content-Type-Options", "nosniff")
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename(file.name(), StandardCharsets.UTF_8).build().toString())
                .body(file.content());
    }

    @DeleteMapping("/files/{id}")
    public ResponseEntity<ApiResponse<Map<String, String>>> delete(
            @PathVariable String id, HttpServletRequest request) {
        knowledge.delete(keys.requireEnergyClient(request), id);
        return ok(Map.of("id", id));
    }

    private static <T> ResponseEntity<ApiResponse<T>> ok(T data) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(data));
    }

    // 下载请求的首选类型是二进制，但错误信息仍应使用统一的 JSON 信封。
    private static ResponseEntity<ApiResponse<Void>> error(int status, int code, String message) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore())
                .contentType(MediaType.APPLICATION_JSON).body(ApiResponse.error(code, message));
    }

    @ExceptionHandler(BusinessException.class)
    ResponseEntity<ApiResponse<Void>> business(BusinessException ex) {
        return error(ex.getHttpStatus(), ex.getCode(), ex.getMessage());
    }

    @ExceptionHandler({ServletRequestBindingException.class, MethodArgumentTypeMismatchException.class})
    ResponseEntity<ApiResponse<Void>> invalid() {
        return error(400, 40000, "请求参数无效");
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<ApiResponse<Void>> unavailable() {
        return error(500, 50000, "知识库暂时不可用");
    }
}
