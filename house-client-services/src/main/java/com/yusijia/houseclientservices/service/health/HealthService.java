package com.yusijia.houseclientservices.service.health;

import com.yusijia.houseclientservices.agent.memory.redis.RedisOperations;
import com.yusijia.houseclientservices.db.PostgresDataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.net.InetAddress;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/**
 * 依赖健康检查：给多实例部署的负载均衡 / K8s 探针用。
 * <p>
 * 只探测"能不能连"，不探测"答案对不对"：LLM / OCR / 联网检索都是有成本的第三方调用，
 * 放进探针会让 LB 每 5 秒烧一次配额，还会因为第三方抖动把整批节点摘掉。
 * <p>
 * 必需 / 旁路的划分依据是"挂了会不会答错"（可用 {@code agent.health.required.*} 覆盖）：
 * <ul>
 *   <li><b>mysql</b>（必需）：房屋、认购、权限全在这，挂了只能报错；</li>
 *   <li><b>rag</b>（必需）：知识库前置检索是主链路，没有它很多问题会退化成"内部资料未涵盖"；</li>
 *   <li><b>redis</b>（必需）：会话令牌 + 工作记忆 + 会话状态都在这里。多实例下节点连不上 Redis
 *       会拿不到会话、工具上下文也会丢，用户看到的是"答非所问"，比 5xx 更难排查；</li>
 *   <li><b>chat-digest</b>（旁路）：只有摘要持久化用，挂了只影响长期记忆质量，
 *       业务本身已内置降级，摘流量反而浪费一个能干的节点。</li>
 * </ul>
 * 探测并发执行并带硬超时：单个依赖卡住不能把 /ready 拖成几十秒，否则 LB 会先超时再摘流量，
 * 表现和"节点死了"一样。
 */
@Service
public class HealthService {

    private static final Logger log = LoggerFactory.getLogger(HealthService.class);

    private final DataSource mysql;
    private final RedisOperations redis;
    private final PostgresDataSource ragPg;
    private final PostgresDataSource chatDigestPg;

    private final boolean mysqlRequired;
    private final boolean redisRequired;
    private final boolean ragRequired;
    private final boolean chatDigestRequired;
    private final long probeTimeoutMs;
    private final String instanceId;
    private final Instant startedAt = Instant.now();

    /**
     * 缓存线程池：正常情况下 4 个探测任务瞬间结束；超时的探测会继续占着线程等驱动的
     * socket 超时，用 cached 池避免它们把后续探测排死。线程都是 daemon，
     * 不会拖住 JVM 退出。
     */
    private final ExecutorService probePool = Executors.newCachedThreadPool(task -> {
        Thread thread = new Thread(task, "health-probe");
        thread.setDaemon(true);
        return thread;
    });

    /**
     * 超时调度器。
     * <p>
     * 不用 {@code orTimeout}：它复用 JDK 内部的 Delayer 线程，实测在依赖挂掉、
     * 连接池疯狂建连的那几秒里会被拖到 2.8s 才触发（预算 2s），
     * 就绪探针的"硬超时"就成了摆设。单独一条只做 sleep + 触发的小线程，
     * 误差只剩 GC 停顿那一档。
     */
    private final ScheduledExecutorService timeoutScheduler =
            Executors.newSingleThreadScheduledExecutor(task -> {
                Thread thread = new Thread(task, "health-timeout");
                thread.setDaemon(true);
                return thread;
            });

    public HealthService(DataSource mysql,
                         RedisOperations redis,
                         @Qualifier("ragPostgresDataSource") PostgresDataSource ragPg,
                         @Qualifier("chatDigestDataSource") PostgresDataSource chatDigestPg,
                         @Value("${agent.health.probe-timeout-ms:2000}") long probeTimeoutMs,
                         @Value("${agent.health.instance-id:}") String configuredInstanceId,
                         @Value("${agent.health.required.mysql:true}") boolean mysqlRequired,
                         @Value("${agent.health.required.redis:true}") boolean redisRequired,
                         @Value("${agent.health.required.rag:true}") boolean ragRequired,
                         @Value("${agent.health.required.chat-digest:false}") boolean chatDigestRequired,
                         @Value("${server.port:8085}") int port) {
        this.mysql = mysql;
        this.redis = redis;
        this.ragPg = ragPg;
        this.chatDigestPg = chatDigestPg;
        this.probeTimeoutMs = Math.max(probeTimeoutMs, 100);
        this.mysqlRequired = mysqlRequired;
        this.redisRequired = redisRequired;
        this.ragRequired = ragRequired;
        this.chatDigestRequired = chatDigestRequired;
        this.instanceId = (configuredInstanceId == null || configuredInstanceId.isBlank())
                ? defaultInstanceId(port)
                : configuredInstanceId.trim();
    }

    /** 就绪检查：四个依赖并发探测，任一必需依赖 DOWN → 汇总 DOWN。 */
    public HealthReport ready() {
        List<CompletableFuture<HealthCheck>> futures = List.of(
                probe("mysql", mysqlRequired, this::checkMysql),
                probe("redis", redisRequired, this::checkRedis),
                probe("rag", ragRequired, () -> checkPg(ragPg)),
                probe("chat-digest", chatDigestRequired, () -> checkPg(chatDigestPg)));
        List<HealthCheck> checks = futures.stream().map(CompletableFuture::join).toList();
        HealthReport report = HealthReport.of(instanceId, uptimeSeconds(), Instant.now(), checks);
        if (report.state() == HealthReport.State.DOWN) {
            log.warn("就绪检查失败: {} (instance={})", checks, instanceId);
        }
        return report;
    }

    public String instanceId() {
        return instanceId;
    }

    public long uptimeSeconds() {
        return Math.max((System.currentTimeMillis() - startedAt.toEpochMilli()) / 1000, 0);
    }

    private CompletableFuture<HealthCheck> probe(String name, boolean required, Supplier<String> supplier) {
        long startedNanos = System.nanoTime();
        CompletableFuture<String> result = CompletableFuture.supplyAsync(supplier, probePool);
        ScheduledFuture<?> timer = timeoutScheduler.schedule(
                () -> result.completeExceptionally(new TimeoutException()),
                probeTimeoutMs, TimeUnit.MILLISECONDS);
        return result
                .whenComplete((detail, error) -> timer.cancel(false))
                .handle((detail, error) -> toCheck(name, required, detail, error, startedNanos));
    }

    /**
     * 把"探测结果 / 异常"翻译成 {@link HealthCheck}。
     * 抽成包级静态方法是为了单测能直接覆盖成功、异常、超时三条路径，不必起 Spring。
     */
    static HealthCheck toCheck(String name, boolean required, String detail, Throwable error, long startedNanos) {
        long latencyMs = Math.max((System.nanoTime() - startedNanos) / 1_000_000, 0);
        if (error == null) {
            String text = (detail == null || detail.isBlank()) ? "ok" : detail;
            return HealthCheck.up(name, required, text, latencyMs);
        }
        Throwable cause = (error instanceof CompletionException && error.getCause() != null)
                ? error.getCause()
                : error;
        String reason = (cause instanceof TimeoutException)
                ? "timeout"
                : rootMessage(cause);
        return HealthCheck.down(name, required, reason, latencyMs);
    }

    private String checkMysql() {
        try (Connection connection = mysql.getConnection()) {
            if (!connection.isValid(1)) {
                throw new IllegalStateException("连接无效");
            }
            return "hikari";
        } catch (SQLException e) {
            throw new IllegalStateException("连接失败: " + e.getMessage(), e);
        }
    }

    private String checkRedis() {
        if (!redis.ping()) {
            throw new IllegalStateException("PING 未返回 PONG");
        }
        return "PONG";
    }

    private String checkPg(PostgresDataSource pg) {
        if (!pg.probe()) {
            throw new IllegalStateException(pg.poolName() + " 探活失败");
        }
        return pg.poolName();
    }

    private static String rootMessage(Throwable error) {
        Throwable current = error;
        while (current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        String message = current.getMessage();
        if (message == null || message.isBlank()) {
            return current.getClass().getSimpleName();
        }
        return message.length() > 200 ? message.substring(0, 200) + "…" : message;
    }

    private static String defaultInstanceId(int port) {
        String host;
        try {
            host = InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            host = "unknown";
        }
        return host + ":" + port + "#" + ProcessHandle.current().pid();
    }
}
