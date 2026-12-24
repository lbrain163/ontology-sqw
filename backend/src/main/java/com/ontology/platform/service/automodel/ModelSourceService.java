package com.ontology.platform.service.automodel;

import com.ontology.platform.common.BusinessException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.sql.DriverManager;
import java.util.*;

import static com.ontology.platform.service.automodel.ModelData.*;

/** Platform source IDs are stable. A label or a matching schema name never grants access. */
@Service
public class ModelSourceService {
    private final ModelAccess access;
    private final JdbcTemplate db;
    private final ScopedClient client;
    private final Map<String,Object> grants;

    public ModelSourceService(ModelAccess access, JdbcTemplate db, ScopedClient client,
                              @Value("${AUTO_MODEL_JDBC_GRANTS:}") String configured) {
        this.access = access;
        this.db = db;
        this.client = client;
        this.grants = access.managed() || configured.isBlank() ? Map.of() : parse(configured);
    }

    record Source(long id, String name, String database, String binding, boolean enabled, long generation,
                  String revision, String reason, List<Map<String,Object>> tables, Map<String,Object> models) {
        boolean available() { return reason.isEmpty() && !tables.isEmpty(); }
        Map<String,Object> summary(boolean managed) {
            var view = new LinkedHashMap<String,Object>();
            view.put("sourceId",id);
            view.put("name",name);
            view.put("database",database);
            view.put("bindingId",binding);
            view.put("revision",revision);
            view.put("enabled",enabled);
            view.put("available",available());
            view.put("reason",reason);
            view.put("tableCount",tables.size());
            view.put("fieldCount",ModelScopeService.count(tables));
            view.put("canReview",!managed && !binding.equals("jdbc"));
            view.put("canImport",!managed && binding.equals("pv"));
            return view;
        }
    }

    private List<Source> resolve(Long only) {
        access.require();
        String tenant = access.tenant();
        for (String key : grants.keySet()) {
            check(key.matches("[1-9][0-9]{0,17}"));
            db.update("""
                INSERT IGNORE INTO ont_auto_source(tenant_id,binding_id,datasource_id)
                SELECT ?, 'jdbc', id FROM ds_datasource WHERE id=? AND type='MySQL'
                """,tenant,Long.parseLong(key));
        }
        Map<String,Object> catalog;
        try { catalog = client.get("/catalog"); }
        catch (BusinessException e) { catalog = Map.of("sources",List.of(),"models",Map.of()); }
        var models = map(catalog.get("models"));
        var bindings = new HashMap<String,Map<String,Object>>();
        for (var info : rows(catalog.get("sources"))) {
            if (bindings.put(str(info,"bindingId"), info) != null) throw stale();
        }
        var sources = new ArrayList<Source>();
        for (var row : db.queryForList("SELECT * FROM ont_auto_source WHERE tenant_id=? ORDER BY id",tenant)) {
            long id = number(row,"id");
            if (only != null && only != id) continue;
            String key = str(row,"binding_id");
            boolean custom = "jdbc".equals(key), energy = "energy".equals(key);
            if (access.managed() && !energy) continue;
            String name = custom ? "平台 MySQL" : energy ? "能源管家" : "光伏模拟台账";
            String database = custom ? "" : energy ? "bca_energy_basics" : "pv_m1";
            String pin = String.valueOf(row.get("identity_pin"));
            boolean enabled = Boolean.TRUE.equals(row.get("enabled")) || "1".equals(String.valueOf(row.get("enabled")));
            String reason = "";
            List<Map<String,Object>> tables = List.of();
            try {
                if (!"DeepSeek-Flash".equals(models.get("chat")) || !"BAAI/bge-m3".equals(models.get("embed")))
                    throw unavailable();
                var info = custom ? jdbcCatalog(number(row,"datasource_id")) : bindings.get(key);
                if (info == null || !Boolean.TRUE.equals(info.get("available"))) throw unavailable();
                if (custom) {
                    name = str(info,"name");
                    database = str(info,"database");
                }
                if (!database.equals(info.get("database"))) throw stale();
                String identity = hash(List.of(key,database,str(info,"identity")));
                if (pin.isEmpty()) {
                    // First pin is anchored to the coordinator's independently verified local directory.
                    int changed = db.update("UPDATE ont_auto_source SET identity_pin=? WHERE id=? AND identity_pin=''",
                            identity,id);
                    if (changed == 0) pin = db.queryForObject("SELECT identity_pin FROM ont_auto_source WHERE id=?",String.class,id);
                    else pin = identity;
                }
                if (!identity.equals(pin)) throw stale();
                var allowed = rows(info.get("tables"));
                if (allowed.isEmpty()) throw unavailable();
                for (var t : allowed) {
                    check(str(t,"name").equals(str(t,"tableId")));
                    check(!rows(t.get("columns")).isEmpty());
                }
                tables = allowed;
            } catch (BusinessException ex) {
                reason = ex.getHttpStatus()==409 ? "连接已变化，请重新核对绑定和建模授权" : "无法核对连接或授权，请检查数据源和建模服务";
            }
            String revision = hash(List.of(id,pin,row.get("generation"),enabled,tables,models));
            sources.add(new Source(id,name,database,key,enabled,number(row,"generation"),revision,reason,tables,models));
        }
        return sources;
    }

    public List<Map<String,Object>> list() {
        return resolve(null).stream().map(s -> s.summary(access.managed())).toList();
    }

    Source source(long id, boolean requireEnabled) {
        var s = resolve(id).stream().findFirst().orElseThrow(ModelData::missing);
        if (requireEnabled && (!s.enabled() || !s.available())) throw stale();
        return s;
    }

    public Map<String,Object> tables(long id) {
        var s = source(id,false);
        if (!s.available()) throw stale();
        return Map.of("revision",s.revision(),"tables",s.tables());
    }

    public Map<String,Object> settings(long id, Map<String,Object> body) {
        keys(body,"enabled","bindingId","revision");
        check(body.get("enabled") instanceof Boolean);
        boolean enabled = (boolean) body.get("enabled");
        var s = source(id,false);
        if (!s.revision().equals(body.get("revision")) || !s.binding().equals(body.get("bindingId"))
                || (enabled && !s.available())) throw stale();
        if (enabled == s.enabled()) return s.summary(access.managed());
        if (db.update("UPDATE ont_auto_source SET enabled=?,generation=generation+1 WHERE id=? AND tenant_id=? AND generation=?",
                enabled,id,access.tenant(),s.generation()) != 1) throw stale();
        return source(id,false).summary(access.managed());
    }

    private static URI endpoint(String url) {
        try {
            check(url.startsWith("jdbc:mysql://"));
            URI u = URI.create(url.substring(5));
            check(u.getUserInfo() == null && u.getFragment() == null && u.getHost() != null
                    && Set.of("127.0.0.1","localhost").contains(u.getHost())
                    && (u.getPort()==-1 || u.getPort()>0 && u.getPort()<=65535)
                    && u.getRawPath().matches("/[A-Za-z0-9_]{1,64}"));
            return u;
        } catch (IllegalArgumentException ex) { throw invalid(); }
    }

    public static String database(String url) {
        String name = endpoint(url).getRawPath().substring(1);
        check(!Set.of("mysql","sys","performance_schema","information_schema","ontology","bca_energy_basics","pv_m1")
                .contains(name.toLowerCase(Locale.ROOT)));
        return name;
    }

    /** Administrator grants are keyed by an existing platform connection ID and pin its URL and user.
     * Ignore URL query options. Driver settings and the only SQL statement are owned here. */
    private Map<String,Object> jdbcCatalog(long id) {
        if (!grants.containsKey(Long.toString(id))) throw stale();
        var grant = map(grants.get(Long.toString(id)));
        var row = db.queryForList("SELECT name,connection_url,username,password FROM ds_datasource WHERE id=? AND type='MySQL' AND status='在线'",id)
                .stream().findFirst().orElseThrow(ModelData::stale);
        String url = str(row,"connection_url"), schema = database(url), username = str(row,"username");
        if (!url.equals(grant.get("url")) || !username.equals(grant.get("user"))) throw stale();
        URI target = endpoint(url);
        int port = target.getPort()==-1 ? 3306 : target.getPort();
        for (var entry : grants.entrySet()) {
            if (entry.getKey().equals(Long.toString(id))) continue;
            URI other = endpoint(str(map(entry.getValue()),"url"));
            if (port == (other.getPort()==-1 ? 3306 : other.getPort())
                    && target.getPath().equalsIgnoreCase(other.getPath())) throw stale();
        }
        var allowed = map(grant.get("tables"));
        var tables = new ArrayList<Map<String,Object>>();
        String instance = null;
        String local = "jdbc:mysql://127.0.0.1:"+port+"/"+schema
                +"?connectTimeout=3000&socketTimeout=5000&allowLoadLocalInfile=false";
        try (var c = DriverManager.getConnection(local,username,(String)row.get("password"));
             var stmt = c.prepareStatement("""
                 SELECT c.COLUMN_NAME,c.DATA_TYPE,@@server_uuid FROM information_schema.COLUMNS c
                 JOIN information_schema.TABLES t ON t.TABLE_SCHEMA=c.TABLE_SCHEMA AND t.TABLE_NAME=c.TABLE_NAME
                 WHERE c.TABLE_SCHEMA=? AND BINARY c.TABLE_NAME=? AND t.TABLE_TYPE='BASE TABLE'
                 AND FIND_IN_SET('select',c.PRIVILEGES)>0
                 ORDER BY c.ORDINAL_POSITION
                 """)) {
            c.setReadOnly(true);
            for (var entry : new TreeMap<>(allowed).entrySet()) {
                String name = entry.getKey();
                check(name.matches("[a-zA-Z_][a-zA-Z_0-9]{0,63}"));
                if (!(entry.getValue() instanceof List<?> fields) || fields.isEmpty()) throw invalid();
                var columns = new ArrayList<Map<String,String>>();
                stmt.setString(1,schema);
                stmt.setString(2,name);
                try (var result = stmt.executeQuery()) {
                    while (result.next()) {
                        instance = result.getString(3);
                        String field = result.getString(1);
                        if (fields.contains(field)) columns.add(Map.of("name",field,"data_type",result.getString(2),"description",""));
                    }
                }
                if (columns.size()!=fields.size()) throw stale();
                tables.add(Map.of("name",name,"tableId",name,"label",name,"description","","columns",columns));
            }
        } catch (java.sql.SQLException ex) { throw unavailable(); }
        check(instance != null && !instance.isBlank());
        return Map.of("name",str(row,"name"),"database",schema,"tables",tables,"available",true,
                "identity",hash(List.of(id,url,username,instance)));
    }
}
