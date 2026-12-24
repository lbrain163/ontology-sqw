package com.ontology.platform.client;

import com.ontology.platform.common.BusinessException;
import com.ontology.platform.config.AppProperties;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.http.converter.StringHttpMessageConverter;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;

import java.nio.charset.StandardCharsets;

/**
 * Tika 文档解析服务客户端。
 *
 * <p>职责：调用 Apache Tika Server 的 HTTP 接口，将上传的文档字节流解析为纯文本，并提供服务健康探测。</p>
 *
 * <p>主要依赖：{@link AppProperties#getTikaUrl()} 提供 Tika 服务地址；
 * 内部自建 {@link RestTemplate}（连接超时 3 秒、读取超时 60 秒，解析大文档耗时较长）。</p>
 *
 * <p>说明：本类不提供 HTTP 接口，属于基础设施客户端组件。</p>
 */
@Component
public class TikaClient {

    /** 应用配置属性，提供 Tika 服务地址。 */
    private final AppProperties properties;
    /** 调用 Tika 服务的 RestTemplate，读取超时较长以适配文档解析耗时。 */
    private final RestTemplate restTemplate;

    /**
     * 构造器：注入配置并初始化带超时的 RestTemplate。
     *
     * @param properties 应用配置属性
     */
    public TikaClient(AppProperties properties) {
        this.properties = properties;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        // 连接超时 3 秒
        factory.setConnectTimeout(3000);
        // 读取超时 60 秒（文档解析可能较慢）
        factory.setReadTimeout(60000);
        this.restTemplate = new RestTemplate(factory);
        // Tika 返回 UTF-8 文本时可能只有 text/plain，避免按 ISO-8859-1 误读中文切片。
        restTemplate.getMessageConverters().forEach(converter -> {
            if (converter instanceof StringHttpMessageConverter strings) {
                strings.setDefaultCharset(StandardCharsets.UTF_8);
            }
        });
    }

    /**
     * 调用 Tika 将文档字节解析为纯文本。
     *
     * <p>请求方式：向 {@code {tikaUrl}/tika} 发送 PUT 请求，请求体为文档字节流，
     * Content-Type 为 {@code application/octet-stream}，Accept 为 {@code text/plain}；
     * 同时设置请求头 {@code X-Tika-PDFextractInlineImages: false} 关闭 PDF 内嵌图片提取。</p>
     *
     * <p>异常：</p>
     * <ul>
     *   <li>解析结果为空（可能为扫描件或不支持的格式）：错误码 50041，HTTP 400。</li>
     *   <li>调用失败或网络异常：错误码 50040，HTTP 502。</li>
     * </ul>
     *
     * @param bytes    文档原始字节内容
     * @param filename 文件名（当前方法签名保留，实际请求未使用）
     * @return 解析出的纯文本内容（非空白）
     * @throws BusinessException 解析失败或结果为空时抛出
     */
    public String parse(byte[] bytes, String filename) {
        try {
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_OCTET_STREAM);
            headers.setAccept(java.util.List.of(MediaType.TEXT_PLAIN));
            // 关闭 PDF 内嵌图片提取，避免解析结果混入图片占位信息
            headers.set("X-Tika-PDFextractInlineImages", "false");
            HttpEntity<byte[]> entity = new HttpEntity<>(bytes, headers);
            // 去掉配置 URL 末尾的斜杠后拼接 /tika 端点，以 PUT 提交文档流
            ResponseEntity<String> response = restTemplate.exchange(
                    properties.getTikaUrl().replaceAll("/+$", "") + "/tika",
                    HttpMethod.PUT, entity, String.class);
            String text = response.getBody();
            if (text == null || text.isBlank()) {
                throw new BusinessException(50041, "文档解析结果为空，可能为扫描件或不支持的格式");
            }
            return text;
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException(50040, "文档解析失败：" + e.getMessage(), 502);
        }
    }

    /**
     * 探测 Tika 服务是否可用。
     *
     * <p>向 {@code {tikaUrl}/version} 发送 GET 请求，要求响应状态为 2xx。</p>
     *
     * @throws BusinessException 服务不可用或状态异常时抛出，错误码 50042，HTTP 状态 502
     */
    public void ping() {
        try {
            ResponseEntity<String> response = restTemplate.getForEntity(
                    properties.getTikaUrl().replaceAll("/+$", "") + "/version", String.class);
            if (!response.getStatusCode().is2xxSuccessful()) {
                throw new BusinessException(50042, "Tika 服务状态异常");
            }
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException(50042, "Tika 服务不可用：" + e.getMessage(), 502);
        }
    }
}
