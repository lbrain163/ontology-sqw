package com.ontology.platform.service.automodel;

import com.ontology.platform.common.BusinessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import java.util.*;

import static com.ontology.platform.service.automodel.ModelData.*;

@Service
public class ModelHistoryService {
    private final ModelAccess access;
    private final ModelSourceService sources;
    private final ScopedClient client;
    private final JdbcTemplate db;

    public ModelHistoryService(ModelAccess access, ModelSourceService sources, ScopedClient client, JdbcTemplate db) {
        this.access = access;
        this.sources = sources;
        this.client = client;
        this.db = db;
    }

    public Map<String,Object> existing(long id) {
        access.requireHistory();
        var s = sources.source(id,true);
        check(Set.of("pv","energy").contains(s.binding()));
        return client.get("/existing/"+s.binding());
    }

    public Map<String,Object> importFile(long id, MultipartFile file) {
        access.requireHistory();
        if (file == null || file.isEmpty() || file.getSize()>2*1024*1024 || file.getOriginalFilename()==null
                || !file.getOriginalFilename().toLowerCase(Locale.ROOT).matches(".+[.]ya?ml"))
            throw new BusinessException(42903,"请选择非空的 .yaml 或 .yml 文件，最大 2 MiB");
        check("pv".equals(sources.source(id,true).binding()));
        try {
            var response = client.review(file.getBytes());
            String reviewId = validId(str(response,"reviewId"));
            db.update("INSERT INTO ont_auto_review(review_id,tenant_id,user_id,source_id) VALUES(?,?,?,?)",
                    reviewId,access.tenant(),access.user(),id);
            return response;
        } catch (java.io.IOException e) { throw invalid(); }
    }

    public Map<String,Object> review(String reviewId) {
        access.requireHistory();
        var row = db.queryForList("SELECT source_id FROM ont_auto_review WHERE review_id=? AND tenant_id=? AND user_id=?",
                validId(reviewId),access.tenant(),access.user()).stream().findFirst().orElseThrow(ModelData::missing);
        check("pv".equals(sources.source(number(row,"source_id"),true).binding()));
        var result = client.get("/reviews/"+reviewId);
        check(reviewId.equals(result.get("reviewId")));
        return result;
    }
}
