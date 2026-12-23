package com.ontology.platform.controller;

import com.ontology.platform.common.ApiResponse;
import com.ontology.platform.service.automodel.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;
import java.util.Map;

import static com.ontology.platform.common.ApiResponse.ok;

/** Only authenticated platform users interact with this API. All source credentials stay server-side. */
@RestController
@RequestMapping("/api/ontology/auto")
public class AutoModelController {
    private final ModelAccess access;
    private final ModelSourceService sources;
    private final ModelScopeService scopes;
    private final ModelJobService jobs;
    private final ModelHistoryService history;
    private final ModelDraftService drafts;

    public AutoModelController(ModelAccess access, ModelSourceService sources, ModelScopeService scopes,
                               ModelJobService jobs, ModelHistoryService history, ModelDraftService drafts) {
        this.access = access;
        this.sources = sources;
        this.scopes = scopes;
        this.jobs = jobs;
        this.history = history;
        this.drafts = drafts;
    }

    @GetMapping("/sources")
    public ApiResponse<List<Map<String,Object>>> sources() {
        access.require();
        return ok(sources.list());
    }

    @PutMapping("/sources/{id}/settings")
    public ApiResponse<Map<String,Object>> settings(@PathVariable long id, @RequestBody Map<String,Object> body) {
        access.require();
        return ok(sources.settings(id,body));
    }

    @GetMapping("/sources/{id}/tables")
    public ApiResponse<Map<String,Object>> tables(@PathVariable long id) {
        access.require();
        return ok(sources.tables(id));
    }

    @PostMapping("/scopes")
    public ApiResponse<Map<String,Object>> confirm(@RequestBody Map<String,Object> body) {
        access.require();
        return ok(scopes.create(body));
    }

    @PostMapping("/jobs")
    public ApiResponse<Map<String,Object>> start(@RequestBody Map<String,Object> body) {
        access.require();
        return ok(jobs.start(body));
    }

    @GetMapping("/jobs/{jobId}")
    public ApiResponse<Map<String,Object>> job(@PathVariable String jobId) {
        access.require();
        return ok(jobs.get(jobId,false));
    }

    @PostMapping("/jobs/{jobId}/rematch")
    public ApiResponse<Map<String,Object>> rematch(@PathVariable String jobId) {
        access.require();
        return ok(jobs.get(jobId,true));
    }

    @PostMapping("/jobs/{jobId}/drafts")
    public ApiResponse<Map<String,Object>> create(@PathVariable String jobId, @RequestBody Map<String,Object> body) {
        access.require();
        return ok(drafts.create(jobs.forDraft(jobId),body));
    }

    @GetMapping("/versions/{id}/changes")
    public ApiResponse<Map<String,Object>> changes(@PathVariable long id) {
        access.requireAdmin();
        return ok(drafts.changes(id));
    }

    @GetMapping("/sources/{id}/existing")
    public ApiResponse<Map<String,Object>> existing(@PathVariable long id) {
        access.require();
        return ok(history.existing(id));
    }

    @PostMapping("/sources/{id}/reviews")
    public ApiResponse<Map<String,Object>> review(@PathVariable long id,
                                                  @RequestParam(value="file",required=false) MultipartFile file) {
        access.require();
        return ok(history.importFile(id,file));
    }

    @GetMapping("/reviews/{reviewId}")
    public ApiResponse<Map<String,Object>> result(@PathVariable String reviewId) {
        access.require();
        return ok(history.review(reviewId));
    }
}
