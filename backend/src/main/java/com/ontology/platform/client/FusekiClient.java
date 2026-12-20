package com.ontology.platform.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ontology.platform.common.BusinessException;
import com.ontology.platform.common.JsonUtil;
import com.ontology.platform.config.AppProperties;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestTemplate;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Apache Jena Fuseki SPARQL 服务客户端。
 *
 * <p>职责：通过 Fuseki 的 HTTP API 执行 SPARQL 查询与更新，为图谱业务提供 RDF 数据读写能力。</p>
 *
 * <p>主要依赖：</p>
 * <ul>
 *   <li>{@link AppProperties}：提供 Fuseki 基础地址、数据集名与管理员密码。</li>
 *   <li>{@link RestTemplate}：全局共享的 HTTP 客户端（由 {@code WebConfig} 注册）。</li>
 * </ul>
 *
 * <p>认证方式：HTTP Basic 认证，用户名固定为 {@code admin}，密码取配置项 {@code app.fusekiAdminPassword}。</p>
 *
 * <p>说明：本类不提供 HTTP 接口，属于基础设施客户端组件。</p>
 */
@Component
public class FusekiClient {

    /** 复用的 JSON 解析器，用于解析 SPARQL 查询结果。 */
    private static final ObjectMapper MAPPER = JsonUtil.mapper();
    /** 共享的 RestTemplate 实例。 */
    private final RestTemplate restTemplate;
    /** 应用配置属性。 */
    private final AppProperties properties;

    /**
     * 构造器注入 RestTemplate 与配置属性。
     *
     * @param restTemplate 全局共享的 RestTemplate
     * @param properties   应用配置属性
     */
    public FusekiClient(RestTemplate restTemplate, AppProperties properties) {
        this.restTemplate = restTemplate;
        this.properties = properties;
    }

    /**
     * 拼接数据集访问地址。
     *
     * <p>格式：{@code {fusekiUrl}/{fusekiDataset}}，会自动去掉配置地址末尾的斜杠。</p>
     *
     * @return 数据集基础 URL
     */
    private String datasetUrl() {
        return properties.getFusekiUrl().replaceAll("/+$", "") + "/" + properties.getFusekiDataset();
    }

    /**
     * 构建带 Basic 认证信息的请求头。
     *
     * @param contentType 请求内容类型
     * @param accept      期望的响应类型
     * @return 包含 Content-Type、Accept 与 Authorization 的 HttpHeaders
     */
    private HttpHeaders headers(MediaType contentType, MediaType accept) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(contentType);
        headers.setAccept(List.of(accept));
        // 使用 admin + 配置密码构造 Basic 认证头
        String auth = "admin:" + properties.getFusekiAdminPassword();
        headers.set("Authorization", "Basic " + Base64.getEncoder().encodeToString(auth.getBytes(StandardCharsets.UTF_8)));
        return headers;
    }

    /**
     * 执行 SPARQL 查询并返回结果行列表。
     *
     * <p>请求方式：向 {@code {datasetUrl}/query} 发送表单 POST（{@code query=sparql}），
     * 期望返回 SPARQL JSON 结果。</p>
     *
     * <p>结果解析：</p>
     * <ul>
     *   <li>若返回包含 {@code boolean} 字段（ASK 查询），返回单行 {@code {"boolean": "true|false"}}。</li>
     *   <li>否则遍历 {@code results.bindings}，将每个绑定对象中各变量对应的 {@code value} 文本提取为一行 Map。</li>
     * </ul>
     *
     * <p>异常：</p>
     * <ul>
     *   <li>Fuseki 返回非 2xx 状态：错误码 50010，HTTP 502，消息包含响应体。</li>
     *   <li>其它调用异常：错误码 50010，HTTP 502，提示图谱服务不可用。</li>
     * </ul>
     *
     * @param sparql SPARQL 查询语句
     * @return 查询结果行列表；每行为“变量名 -> 变量值文本”的 Map
     * @throws BusinessException 查询失败时抛出
     */
    public List<Map<String, String>> query(String sparql) {
        try {
            HttpHeaders headers = headers(MediaType.APPLICATION_FORM_URLENCODED, MediaType.APPLICATION_JSON);
            MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
            form.add("query", sparql);
            HttpEntity<MultiValueMap<String, String>> entity = new HttpEntity<>(form, headers);
            ResponseEntity<String> response = restTemplate.postForEntity(datasetUrl() + "/query", entity, String.class);
            JsonNode root = MAPPER.readTree(response.getBody() == null ? "{}" : response.getBody());
            // ASK 查询返回 boolean 字段，包装为单行结果
            if (root.has("boolean")) {
                Map<String, String> row = new LinkedHashMap<>();
                row.put("boolean", String.valueOf(root.get("boolean").asBoolean()));
                return List.of(row);
            }
            // SELECT 查询：解析 results.bindings 中的每一行绑定
            List<Map<String, String>> rows = new ArrayList<>();
            JsonNode bindings = root.path("results").path("bindings");
            if (bindings.isArray()) {
                for (JsonNode binding : bindings) {
                    Map<String, String> row = new LinkedHashMap<>();
                    // 每个变量对应一个节点，取其 value 字段文本
                    binding.fields().forEachRemaining(entry -> row.put(entry.getKey(), entry.getValue().path("value").asText("")));
                    rows.add(row);
                }
            }
            return rows;
        } catch (HttpStatusCodeException e) {
            throw new BusinessException(50010, "图谱查询失败：" + e.getResponseBodyAsString(), 502);
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException(50010, "图谱服务不可用：" + e.getMessage(), 502);
        }
    }

    /**
     * 执行 SPARQL 更新语句（INSERT/DELETE 等）。
     *
     * <p>请求方式：向 {@code {datasetUrl}/update} 发送表单 POST（{@code update=sparql}）。</p>
     *
     * <p>异常：</p>
     * <ul>
     *   <li>Fuseki 返回非 2xx 状态：错误码 50011，HTTP 502，消息包含响应体。</li>
     *   <li>其它调用异常：错误码 50011，HTTP 502，提示图谱服务不可用。</li>
     * </ul>
     *
     * @param sparql SPARQL 更新语句
     * @throws BusinessException 更新失败时抛出
     */
    public void update(String sparql) {
        try {
            HttpHeaders headers = headers(MediaType.APPLICATION_FORM_URLENCODED, MediaType.ALL);
            MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
            form.add("update", sparql);
            HttpEntity<MultiValueMap<String, String>> entity = new HttpEntity<>(form, headers);
            restTemplate.postForEntity(datasetUrl() + "/update", entity, String.class);
        } catch (HttpStatusCodeException e) {
            throw new BusinessException(50011, "图谱写入失败：" + e.getResponseBodyAsString(), 502);
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException(50011, "图谱服务不可用：" + e.getMessage(), 502);
        }
    }

    /**
     * 探测 Fuseki 服务是否可用。
     *
     * <p>通过执行 {@code ASK { ?s ?p ?o }} 查询验证服务与数据集可用性；
     * 不可用时由 {@link #query} 抛出错误码 50010 的业务异常。</p>
     */
    public void ping() {
        query("ASK { ?s ?p ?o }");
    }

    /**
     * 获取当前配置对应的数据集访问地址。
     *
     * @return 数据集基础 URL
     */
    public String getDatasetUrl() {
        return datasetUrl();
    }
}
