package com.yusijia.houseclientservices.service.health;

/**
 * 单个依赖的探测结果。
 * <p>
 * {@code required} 决定它挂掉时整个实例的 {@link HealthReport.State}：
 * <ul>
 *   <li>required=true → 必需依赖，挂了就 DOWN（LB 摘流量）</li>
 *   <li>required=false → 旁路依赖，挂了只记 DEGRADED（业务已内置降级，摘流量反而少一个能干的节点）</li>
 * </ul>
 * 保留 {@code detail} 是为了排障：探针只说"连不上"没法定位，要能看出是超时、PONG 不对还是连接被拒。
 *
 * @param name      依赖名（mysql / redis / rag / chat-digest）
 * @param required  是否必需
 * @param state     UP / DOWN
 * @param detail    成功时是简短标识，失败时是失败原因
 * @param latencyMs 本次探测耗时
 */
public record HealthCheck(String name, boolean required, State state, String detail, long latencyMs) {

    public enum State {
        UP, DOWN
    }

    public static HealthCheck up(String name, boolean required, String detail, long latencyMs) {
        return new HealthCheck(name, required, State.UP, detail, latencyMs);
    }

    public static HealthCheck down(String name, boolean required, String detail, long latencyMs) {
        return new HealthCheck(name, required, State.DOWN, detail, latencyMs);
    }
}
