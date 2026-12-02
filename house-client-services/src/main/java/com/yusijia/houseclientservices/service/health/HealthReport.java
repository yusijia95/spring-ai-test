package com.yusijia.houseclientservices.service.health;

import java.time.Instant;
import java.util.List;

/**
 * 一次就绪检查的汇总结果（多实例部署下给负载均衡 / K8s readiness 用）。
 * <p>
 * 三态而不是两态，是因为本项目的依赖分两类：
 * <ul>
 *   <li><b>UP</b>：必需依赖全好，旁路依赖也好；</li>
 *   <li><b>DEGRADED</b>：必需依赖好、旁路依赖挂（Redis 摘要 / PG 摘要这类，业务本身已降级）——
 *       仍然收流量，否则一个旁路库抖动就让整个集群没有可用节点；</li>
 *   <li><b>DOWN</b>：有必需依赖挂了（MySQL 业务库 / RAG 向量库 / Redis 会话）——
 *       回答会算错或用不了工具，把流量摘走比带病服务更好。</li>
 * </ul>
 * 聚合规则是纯函数（{@link #of}），不依赖 Spring，便于覆盖各种组合。
 *
 * @param state        汇总状态
 * @param instance     实例标识（host:port#pid），多实例排查时区分节点
 * @param uptimeSeconds 进程已运行秒数
 * @param checkedAt    本次检查时间
 * @param checks       各依赖明细
 */
public record HealthReport(State state, String instance, long uptimeSeconds,
                           Instant checkedAt, List<HealthCheck> checks) {

    public enum State {
        UP, DEGRADED, DOWN
    }

    /**
     * 聚合：任一必需依赖 DOWN → DOWN；否则任一旁路依赖 DOWN → DEGRADED；否则 UP。
     * 空列表视为 UP（还没配依赖）。
     */
    public static HealthReport of(String instance, long uptimeSeconds, Instant checkedAt,
                                  List<HealthCheck> checks) {
        boolean requiredDown = checks.stream()
                .anyMatch(c -> c.required() && c.state() == HealthCheck.State.DOWN);
        boolean optionalDown = checks.stream()
                .anyMatch(c -> !c.required() && c.state() == HealthCheck.State.DOWN);
        State state = requiredDown ? State.DOWN : (optionalDown ? State.DEGRADED : State.UP);
        return new HealthReport(state, instance, uptimeSeconds, checkedAt, List.copyOf(checks));
    }

    /** 是否应当继续接收流量（DEGRADED 仍然收）。 */
    public boolean acceptingTraffic() {
        return state != State.DOWN;
    }
}
