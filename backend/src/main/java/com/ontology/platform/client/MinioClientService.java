package com.ontology.platform.client;

import com.ontology.platform.common.BusinessException;
import com.ontology.platform.config.AppProperties;
import io.minio.BucketExistsArgs;
import io.minio.GetObjectArgs;
import io.minio.GetObjectResponse;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.RemoveObjectArgs;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.ByteArrayInputStream;
import java.io.InputStream;

/**
 * MinIO 对象存储服务客户端。
 *
 * <p>职责：封装对 MinIO 的对象读写与桶管理操作，供知识库文档存储、抽取结果存储等场景使用。</p>
 *
 * <p>主要依赖：{@link AppProperties#getMinio()} 提供的端点、访问密钥、密钥以及文档桶/抽取结果桶名称。</p>
 *
 * <p>初始化：通过 {@code @PostConstruct} 在 Bean 创建后构建 {@link MinioClient}；
 * 若初始化失败仅记录告警日志，后续调用时会因客户端为空抛出错误码 50030 的业务异常。</p>
 *
 * <p>说明：本类不提供 HTTP 接口，属于基础设施客户端组件。</p>
 */
@Component
public class MinioClientService {

    /** 日志记录器。 */
    private static final Logger log = LoggerFactory.getLogger(MinioClientService.class);
    /** 应用配置属性，提供 MinIO 连接与桶配置。 */
    private final AppProperties properties;
    /** MinIO 客户端实例，在 {@link #init()} 中初始化。 */
    private MinioClient client;

    /**
     * 构造器注入配置属性。
     *
     * @param properties 应用配置属性
     */
    public MinioClientService(AppProperties properties) {
        this.properties = properties;
    }

    /**
     * Bean 初始化方法：构建 MinIO 客户端。
     *
     * <p>使用配置的端点与访问凭证构建 {@link MinioClient}；初始化异常时仅记录 warn 日志，
     * 不阻断应用启动。</p>
     */
    @PostConstruct
    public void init() {
        try {
            client = MinioClient.builder()
                    .endpoint(properties.getMinio().getEndpoint())
                    .credentials(properties.getMinio().getAccessKey(), properties.getMinio().getSecretKey())
                    .build();
        } catch (Exception e) {
            log.warn("MinIO client init failed: {}", e.getMessage());
        }
    }

    /**
     * 获取已初始化的 MinIO 客户端。
     *
     * @return MinioClient 实例
     * @throws BusinessException 客户端未初始化时抛出，错误码 50030
     */
    private MinioClient client() {
        if (client == null) {
            throw new BusinessException(50030, "MinIO 客户端未初始化");
        }
        return client;
    }

    /**
     * 确保文档桶与抽取结果桶存在，不存在则自动创建。
     *
     * <p>遍历配置中的 {@code bucketDocs} 与 {@code bucketExtract} 两个桶名，
     * 分别检查是否存在，不存在则创建。</p>
     *
     * <p>容错：任何异常仅记录 warn 日志，不向上抛出。</p>
     */
    public void ensureBuckets() {
        try {
            for (String bucket : new String[]{properties.getMinio().getBucketDocs(), properties.getMinio().getBucketExtract()}) {
                boolean exists = client().bucketExists(BucketExistsArgs.builder().bucket(bucket).build());
                if (!exists) {
                    client().makeBucket(MakeBucketArgs.builder().bucket(bucket).build());
                }
            }
        } catch (Exception e) {
            log.warn("MinIO ensureBuckets failed: {}", e.getMessage());
        }
    }

    /**
     * 探测 MinIO 服务是否可用。
     *
     * <p>检查文档桶 {@code bucketDocs} 是否存在：不存在视为异常；连接失败抛出服务不可用异常。</p>
     *
     * @throws BusinessException 桶不存在（错误码 50030，HTTP 400）或服务不可用（错误码 50030，HTTP 502）时抛出
     */
    public void ping() {
        try {
            boolean exists = client().bucketExists(BucketExistsArgs.builder().bucket(properties.getMinio().getBucketDocs()).build());
            if (!exists) {
                throw new BusinessException(50030, "MinIO 存储桶不存在：" + properties.getMinio().getBucketDocs());
            }
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException(50030, "MinIO 服务不可用：" + e.getMessage(), 502);
        }
    }

    /**
     * 上传字节数组到指定桶与对象键。
     *
     * <p>以字节流方式写入对象，流长度使用字节数组长度；当 contentType 为空时默认使用
     * {@code application/octet-stream}。</p>
     *
     * @param bucket      目标存储桶
     * @param objectKey   对象键（对象路径）
     * @param bytes       文件字节内容
     * @param contentType 内容类型，可为空
     * @throws BusinessException 写入失败时抛出，错误码 50031，HTTP 状态 502
     */
    public void putObject(String bucket, String objectKey, byte[] bytes, String contentType) {
        try {
            try (InputStream is = new ByteArrayInputStream(bytes)) {
                client().putObject(PutObjectArgs.builder()
                        .bucket(bucket)
                        .object(objectKey)
                        // partSize 使用字节长度，partCount 为 -1 表示自动计算分片数量
                        .stream(is, bytes.length, -1)
                        .contentType(contentType == null || contentType.isBlank() ? "application/octet-stream" : contentType)
                        .build());
            }
        } catch (Exception e) {
            throw new BusinessException(50031, "文件写入 MinIO 失败：" + e.getMessage(), 502);
        }
    }

    /**
     * 读取指定桶与对象键的全部字节内容。
     *
     * @param bucket    存储桶
     * @param objectKey 对象键
     * @return 对象的完整字节数组
     * @throws BusinessException 读取失败时抛出，错误码 50032，HTTP 状态 502
     */
    public byte[] getObjectBytes(String bucket, String objectKey) {
        try (GetObjectResponse response = client().getObject(GetObjectArgs.builder().bucket(bucket).object(objectKey).build())) {
            return response.readAllBytes();
        } catch (Exception e) {
            throw new BusinessException(50032, "读取 MinIO 文件失败：" + e.getMessage(), 502);
        }
    }

    /**
     * 删除指定桶中的对象。
     *
     * <p>若桶名或对象键为空则直接返回；删除失败仅记录 warn 日志，不向上抛出异常。</p>
     *
     * @param bucket    存储桶
     * @param objectKey 对象键
     */
    public void removeObject(String bucket, String objectKey) {
        if (bucket == null || bucket.isBlank() || objectKey == null || objectKey.isBlank()) {
            return;
        }
        try {
            client().removeObject(RemoveObjectArgs.builder().bucket(bucket).object(objectKey).build());
        } catch (Exception e) {
            log.warn("MinIO removeObject failed bucket={} key={}: {}", bucket, objectKey, e.getMessage());
        }
    }
}
