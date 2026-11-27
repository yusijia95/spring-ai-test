package com.yusijia.houseclientservices.config;

import com.alibaba.cloud.ai.dashscope.api.DashScopeApi;
import com.alibaba.cloud.ai.dashscope.embedding.DashScopeEmbeddingModel;
import com.alibaba.cloud.ai.dashscope.embedding.DashScopeEmbeddingOptions;
import com.yusijia.houseclientservices.agent.rag.RagIngestionService;
import com.yusijia.houseclientservices.agent.rag.RagSearchService;
import com.yusijia.houseclientservices.db.PostgresDataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.MetadataMode;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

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
}
