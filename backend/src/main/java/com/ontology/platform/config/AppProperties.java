package com.ontology.platform.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 平台应用配置属性类。
 *
 * <p>职责：绑定配置文件（如 {@code application.yml}）中前缀为 {@code app} 的配置项，
 * 为 JWT、Fuseki 图数据库、AI 服务、Tika 文档解析、MinIO 对象存储、pgvector 向量库以及
 * 文本分块/模型参数提供集中式配置。</p>
 *
 * <p>说明：密钥和口令由部署环境提供，其他字段可使用下方默认值。
 * 该类通过启动类上的 {@code @EnableConfigurationProperties(AppProperties.class)} 注册为 Bean。</p>
 */
@ConfigurationProperties(prefix = "app")
public class AppProperties {

    /** JWT 签名密钥（HMAC-SHA256），用于生成与校验访问令牌。 */
    private String jwtSecret;
    /** JWT 令牌有效期，单位：小时，默认 24 小时。 */
    private int jwtExpireHours = 24;
    /** Fuseki 图数据库服务地址。 */
    private String fusekiUrl = "http://localhost:3030";
    /** Fuseki 数据集名称。 */
    private String fusekiDataset = "ontology";
    /** Fuseki 管理员密码（用户名固定为 admin）。 */
    private String fusekiAdminPassword;
    /** AI 服务（ai-service）基础地址。 */
    private String aiServiceUrl = "http://localhost:8000";
    /** Tika 文档解析服务地址。 */
    private String tikaUrl = "http://localhost:9998";
    /** MinIO 对象存储配置。 */
    private Minio minio = new Minio();
    /** pgvector 向量数据库（PostgreSQL）配置。 */
    private Pgvector pgvector = new Pgvector();
    /** 大语言模型名称，默认 deepseek-chat。 */
    private String llmModel = "deepseek-chat";
    /** 文本向量化模型名称，默认 text-embedding-3-small。 */
    private String embeddingModel = "text-embedding-3-small";
    /** 向量维度，默认 1536。 */
    private int embeddingDim = 1536;
    /** 文档分块大小（字符数），默认 600。 */
    private int chunkSize = 600;
    /** 文档分块重叠大小（字符数），默认 60。 */
    private int chunkOverlap = 60;

    /**
     * MinIO 对象存储配置项。
     *
     * <p>对应配置前缀 {@code app.minio}，包含服务地址、访问凭证以及文档桶、抽取结果桶的名称。</p>
     */
    public static class Minio {
        /** MinIO 服务端点地址。 */
        private String endpoint = "http://localhost:9000";
        /** MinIO 访问密钥（Access Key）。 */
        private String accessKey;
        /** MinIO 密钥（Secret Key）。 */
        private String secretKey;
        /** 文档存储桶名称。 */
        private String bucketDocs = "ontology-docs";
        /** 抽取结果存储桶名称。 */
        private String bucketExtract = "ontology-extract";

        /**
         * 获取 MinIO 服务端点地址。
         *
         * @return MinIO 端点 URL
         */
        public String getEndpoint() {
            return endpoint;
        }

        /**
         * 设置 MinIO 服务端点地址。
         *
         * @param endpoint MinIO 端点 URL
         */
        public void setEndpoint(String endpoint) {
            this.endpoint = endpoint;
        }

        /**
         * 获取 MinIO 访问密钥。
         *
         * @return Access Key
         */
        public String getAccessKey() {
            return accessKey;
        }

        /**
         * 设置 MinIO 访问密钥。
         *
         * @param accessKey Access Key
         */
        public void setAccessKey(String accessKey) {
            this.accessKey = accessKey;
        }

        /**
         * 获取 MinIO 密钥。
         *
         * @return Secret Key
         */
        public String getSecretKey() {
            return secretKey;
        }

        /**
         * 设置 MinIO 密钥。
         *
         * @param secretKey Secret Key
         */
        public void setSecretKey(String secretKey) {
            this.secretKey = secretKey;
        }

        /**
         * 获取文档存储桶名称。
         *
         * @return 文档桶名称
         */
        public String getBucketDocs() {
            return bucketDocs;
        }

        /**
         * 设置文档存储桶名称。
         *
         * @param bucketDocs 文档桶名称
         */
        public void setBucketDocs(String bucketDocs) {
            this.bucketDocs = bucketDocs;
        }

        /**
         * 获取抽取结果存储桶名称。
         *
         * @return 抽取结果桶名称
         */
        public String getBucketExtract() {
            return bucketExtract;
        }

        /**
         * 设置抽取结果存储桶名称。
         *
         * @param bucketExtract 抽取结果桶名称
         */
        public void setBucketExtract(String bucketExtract) {
            this.bucketExtract = bucketExtract;
        }
    }

    /**
     * pgvector 向量数据库配置项。
     *
     * <p>对应配置前缀 {@code app.pgvector}，包含 PostgreSQL 主机、端口、数据库名及登录凭证。</p>
     */
    public static class Pgvector {
        /** 数据库主机地址。 */
        private String host = "localhost";
        /** 数据库端口，默认 5432。 */
        private int port = 5432;
        /** 数据库名称。 */
        private String db = "ontology_vector";
        /** 数据库用户名。 */
        private String user = "ontology";
        /** 数据库密码。 */
        private String password;

        /**
         * 获取数据库主机地址。
         *
         * @return 主机名或 IP
         */
        public String getHost() {
            return host;
        }

        /**
         * 设置数据库主机地址。
         *
         * @param host 主机名或 IP
         */
        public void setHost(String host) {
            this.host = host;
        }

        /**
         * 获取数据库端口。
         *
         * @return 端口号
         */
        public int getPort() {
            return port;
        }

        /**
         * 设置数据库端口。
         *
         * @param port 端口号
         */
        public void setPort(int port) {
            this.port = port;
        }

        /**
         * 获取数据库名称。
         *
         * @return 数据库名
         */
        public String getDb() {
            return db;
        }

        /**
         * 设置数据库名称。
         *
         * @param db 数据库名
         */
        public void setDb(String db) {
            this.db = db;
        }

        /**
         * 获取数据库用户名。
         *
         * @return 用户名
         */
        public String getUser() {
            return user;
        }

        /**
         * 设置数据库用户名。
         *
         * @param user 用户名
         */
        public void setUser(String user) {
            this.user = user;
        }

        /**
         * 获取数据库密码。
         *
         * @return 密码
         */
        public String getPassword() {
            return password;
        }

        /**
         * 设置数据库密码。
         *
         * @param password 密码
         */
        public void setPassword(String password) {
            this.password = password;
        }
    }

    /**
     * 获取 JWT 签名密钥。
     *
     * @return JWT 密钥字符串
     */
    public String getJwtSecret() {
        return jwtSecret;
    }

    /**
     * 设置 JWT 签名密钥。
     *
     * @param jwtSecret JWT 密钥字符串
     */
    public void setJwtSecret(String jwtSecret) {
        this.jwtSecret = jwtSecret;
    }

    /**
     * 获取 JWT 令牌有效期（小时）。
     *
     * @return 有效期小时数
     */
    public int getJwtExpireHours() {
        return jwtExpireHours;
    }

    /**
     * 设置 JWT 令牌有效期（小时）。
     *
     * @param jwtExpireHours 有效期小时数
     */
    public void setJwtExpireHours(int jwtExpireHours) {
        this.jwtExpireHours = jwtExpireHours;
    }

    /**
     * 获取 Fuseki 服务地址。
     *
     * @return Fuseki 基础 URL
     */
    public String getFusekiUrl() {
        return fusekiUrl;
    }

    /**
     * 设置 Fuseki 服务地址。
     *
     * @param fusekiUrl Fuseki 基础 URL
     */
    public void setFusekiUrl(String fusekiUrl) {
        this.fusekiUrl = fusekiUrl;
    }

    /**
     * 获取 Fuseki 数据集名称。
     *
     * @return 数据集名称
     */
    public String getFusekiDataset() {
        return fusekiDataset;
    }

    /**
     * 设置 Fuseki 数据集名称。
     *
     * @param fusekiDataset 数据集名称
     */
    public void setFusekiDataset(String fusekiDataset) {
        this.fusekiDataset = fusekiDataset;
    }

    /**
     * 获取 Fuseki 管理员密码。
     *
     * @return 管理员密码
     */
    public String getFusekiAdminPassword() {
        return fusekiAdminPassword;
    }

    /**
     * 设置 Fuseki 管理员密码。
     *
     * @param fusekiAdminPassword 管理员密码
     */
    public void setFusekiAdminPassword(String fusekiAdminPassword) {
        this.fusekiAdminPassword = fusekiAdminPassword;
    }

    /**
     * 获取 AI 服务地址。
     *
     * @return ai-service 基础 URL
     */
    public String getAiServiceUrl() {
        return aiServiceUrl;
    }

    /**
     * 设置 AI 服务地址。
     *
     * @param aiServiceUrl ai-service 基础 URL
     */
    public void setAiServiceUrl(String aiServiceUrl) {
        this.aiServiceUrl = aiServiceUrl;
    }

    /**
     * 获取 Tika 服务地址。
     *
     * @return Tika 基础 URL
     */
    public String getTikaUrl() {
        return tikaUrl;
    }

    /**
     * 设置 Tika 服务地址。
     *
     * @param tikaUrl Tika 基础 URL
     */
    public void setTikaUrl(String tikaUrl) {
        this.tikaUrl = tikaUrl;
    }

    /**
     * 获取 MinIO 配置对象。
     *
     * @return MinIO 配置
     */
    public Minio getMinio() {
        return minio;
    }

    /**
     * 设置 MinIO 配置对象。
     *
     * @param minio MinIO 配置
     */
    public void setMinio(Minio minio) {
        this.minio = minio;
    }

    /**
     * 获取 pgvector 配置对象。
     *
     * @return pgvector 配置
     */
    public Pgvector getPgvector() {
        return pgvector;
    }

    /**
     * 设置 pgvector 配置对象。
     *
     * @param pgvector pgvector 配置
     */
    public void setPgvector(Pgvector pgvector) {
        this.pgvector = pgvector;
    }

    /**
     * 获取大语言模型名称。
     *
     * @return 模型名称
     */
    public String getLlmModel() {
        return llmModel;
    }

    /**
     * 设置大语言模型名称。
     *
     * @param llmModel 模型名称
     */
    public void setLlmModel(String llmModel) {
        this.llmModel = llmModel;
    }

    /**
     * 获取向量化模型名称。
     *
     * @return 向量模型名称
     */
    public String getEmbeddingModel() {
        return embeddingModel;
    }

    /**
     * 设置向量化模型名称。
     *
     * @param embeddingModel 向量模型名称
     */
    public void setEmbeddingModel(String embeddingModel) {
        this.embeddingModel = embeddingModel;
    }

    /**
     * 获取向量维度。
     *
     * @return 向量维度
     */
    public int getEmbeddingDim() {
        return embeddingDim;
    }

    /**
     * 设置向量维度。
     *
     * @param embeddingDim 向量维度
     */
    public void setEmbeddingDim(int embeddingDim) {
        this.embeddingDim = embeddingDim;
    }

    /**
     * 获取文档分块大小（字符数）。
     *
     * @return 分块大小
     */
    public int getChunkSize() {
        return chunkSize;
    }

    /**
     * 设置文档分块大小（字符数）。
     *
     * @param chunkSize 分块大小
     */
    public void setChunkSize(int chunkSize) {
        this.chunkSize = chunkSize;
    }

    /**
     * 获取文档分块重叠大小（字符数）。
     *
     * @return 分块重叠大小
     */
    public int getChunkOverlap() {
        return chunkOverlap;
    }

    /**
     * 设置文档分块重叠大小（字符数）。
     *
     * @param chunkOverlap 分块重叠大小
     */
    public void setChunkOverlap(int chunkOverlap) {
        this.chunkOverlap = chunkOverlap;
    }
}
