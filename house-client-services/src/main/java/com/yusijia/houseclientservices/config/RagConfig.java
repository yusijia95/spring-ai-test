package com.yusijia.houseclientservices.config;

import com.alibaba.cloud.ai.dashscope.api.DashScopeApi;
import com.alibaba.cloud.ai.dashscope.embedding.DashScopeEmbeddingModel;
import com.alibaba.cloud.ai.dashscope.embedding.DashScopeEmbeddingOptions;
import com.yusijia.houseclientservices.agent.rag.RagDocumentAdminService;
import com.yusijia.houseclientservices.agent.rag.RagIngestionService;
import com.yusijia.houseclientservices.agent.rag.RagSearchService;
import com.yusijia.houseclientservices.agent.rag.parse.DashScopeImageTextExtractor;
import com.yusijia.houseclientservices.agent.rag.parse.DocumentParserRouter;
import com.yusijia.houseclientservices.agent.rag.parse.ImageTextExtractor;
import com.yusijia.houseclientservices.db.PostgresDataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.MetadataMode;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.ThreadPoolExecutor;

/**
 * RAG 知识库装配（#8）。
 * <p>
 * 独立 PostgreSQL 库 agent_rag（pgvector），复用 {@link PostgresDataSource}——
 * 和摘要库同款模式：池子不注册成 {@code DataSource} Bean（避免顶掉 MySQL 自动装配），
 * 连不上只禁用 RAG 检索，不影响对话。
 * <p>
 * embedding 用 DashScope text-embedding-v3（1024 维），与 {@code agent_rag.rag_chunk.embedding}
 * 的 vector(1024) 维度一致——改模型必须同步改 DDL 维度，否则插入报维度不匹配。
 */
@Configuration
public class RagConfig {

    private static final Logger log = LoggerFactory.getLogger(RagConfig.class);

    @Bean
    public EmbeddingModel ragEmbeddingModel(
            @Value("${spring.ai.dashscope.api-key:}") String apiKey,
            @Value("${agent.rag.embedding.model:text-embedding-v3}") String model,
            @Value("${agent.rag.embedding.dimensions:1024}") int dimensions) {
        DashScopeApi api = DashScopeApi.builder().apiKey(apiKey).build();
        DashScopeEmbeddingOptions options = DashScopeEmbeddingOptions.builder()
                .model(model)
                .dimensions(dimensions)
                .build();
        log.info("RAG embedding 模型: {} ({} 维)", model, dimensions);
        return new DashScopeEmbeddingModel(api, MetadataMode.ALL, options);
    }

    /**
     * 图片文字识别（OCR）。
     * <p>
     * 复用对话用的 DashScope Key（{@code ALI_BAILIAN_KEY}），模型默认 {@code qwen-vl-ocr}：
     * 它是专门的 OCR 模型，比通用 qwen-vl-max 便宜且不啰嗦（不会加"图片内容如下"）。
     * <p>
     * Key 缺失时返回的实现 {@code isAvailable()=false}，图片上传会以"识别未启用"失败，
     * 但文本/PDF/Office 上传完全不受影响——旁路能力不能因为少一个 Key 就起不来。
     */
    @Bean
    public ImageTextExtractor imageTextExtractor(
            @Value("${agent.rag.ocr.api-key:${spring.ai.dashscope.api-key:}}") String apiKey,
            @Value("${agent.rag.ocr.url:https://dashscope.aliyuncs.com/api/v1/services/aigc/multimodal-generation/generation}") String url,
            @Value("${agent.rag.ocr.model:qwen-vl-ocr}") String model,
            @Value("${agent.rag.ocr.timeout-seconds:90}") int timeoutSeconds) {
        log.info("RAG 图片 OCR: 模型={}, 启用={}", model, apiKey != null && !apiKey.isBlank());
        return new DashScopeImageTextExtractor(apiKey, url, model, timeoutSeconds);
    }

    /**
     * RAG 库连接池。不注册成 DataSource Bean，理由同 {@code chatDigestDataSource}。
     */
    @Bean(destroyMethod = "close")
    public PostgresDataSource ragPostgresDataSource(
            @Value("${agent.rag.pg.url:jdbc:postgresql://localhost:5432/agent_rag}") String url,
            @Value("${agent.rag.pg.username:postgres}") String username,
            @Value("${agent.rag.pg.password:PostgreSQL}") String password,
            @Value("${agent.rag.pg.pool-size:4}") int poolSize) {
        return new PostgresDataSource("rag-pg", url, username, password, poolSize);
    }

    @Bean
    public RagSearchService ragSearchService(
            PostgresDataSource ragPostgresDataSource,
            EmbeddingModel ragEmbeddingModel,
            @Value("${agent.rag.search.top-k:8}") int topK,
            @Value("${agent.rag.search.min-score:0.35}") double minScore) {
        return new RagSearchService(ragPostgresDataSource, ragEmbeddingModel, topK, minScore);
    }

    @Bean
    public RagIngestionService ragIngestionService(
            PostgresDataSource ragPostgresDataSource,
            EmbeddingModel ragEmbeddingModel,
            @Value("${agent.rag.chunk.max-chars:800}") int maxChars,
            @Value("${agent.rag.chunk.overlap-chars:100}") int overlapChars) {
        return new RagIngestionService(ragPostgresDataSource, ragEmbeddingModel, maxChars, overlapChars);
    }

    /**
     * 知识库异步入库线程池。
     * <p>
     * 与画像提取的池子刻意分开：上传是用户显式操作，队列满要<b>报错</b>而不是静默丢弃
     * （{@code AbortPolicy}），否则用户以为文档进去了，其实任务被扔了。
     * 线程数默认 2：embedding 调用是 IO 等待为主，并发再高只会撞 DashScope 限流。
     */
    @Bean
    public ThreadPoolTaskExecutor ragIngestExecutor(
            @Value("${agent.rag.upload.threads:2}") int threads,
            @Value("${agent.rag.upload.queue:32}") int queue) {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(Math.max(threads, 1));
        executor.setMaxPoolSize(Math.max(threads, 1));
        executor.setQueueCapacity(Math.max(queue, 1));
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        executor.setThreadNamePrefix("rag-ingest-");
        executor.setWaitForTasksToCompleteOnShutdown(false);
        executor.initialize();
        return executor;
    }

    /**
     * 知识库文档管理（上传/列表/归档/重建向量）。
     * <p>
     * 解析器从 {@link DocumentParserRouter} 拿（{@code List<DocumentParser>} 自动注入），
     * 新增格式只需加一个 {@code @Component}，这里不用改。
     */
    @Bean
    public RagDocumentAdminService ragDocumentAdminService(
            PostgresDataSource ragPostgresDataSource,
            RagIngestionService ragIngestionService,
            DocumentParserRouter documentParserRouter,
            @Qualifier("ragIngestExecutor") ThreadPoolTaskExecutor ragIngestExecutor,
            @Value("${agent.rag.upload.max-bytes:20971520}") long maxUploadBytes) {
        return new RagDocumentAdminService(ragPostgresDataSource, ragIngestionService,
                documentParserRouter, ragIngestExecutor, maxUploadBytes);
    }
}
