package com.yusijia.houseclientservices.service.health;

import com.yusijia.houseclientservices.service.health.HealthReport.State;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 就绪状态聚合：必需 / 旁路的划分直接决定 LB 会不会摘流量，
 * 所以四种组合都要钉住，避免以后"顺手"把旁路依赖改成必需（一次抖动摘掉全集群）。
 */
class HealthReportTest {

    private static final Instant NOW = Instant.parse("2026-12-02T10:00:00Z");

    private static HealthCheck up(String name, boolean required) {
        return HealthCheck.up(name, required, "ok", 1);
    }

    private static HealthCheck down(String name, boolean required) {
        return HealthCheck.down(name, required, "connection refused", 1);
    }

    @Test
    void 必需与旁路都正常时UP() {
        HealthReport report = HealthReport.of("host:8085#1", 10, NOW, List.of(
                up("mysql", true), up("redis", true), up("rag", true), up("chat-digest", false)));

        assertEquals(State.UP, report.state());
        assertTrue(report.acceptingTraffic());
    }

    @Test
    void 旁路依赖挂了只记DEGRADED_仍然收流量() {
        HealthReport report = HealthReport.of("host:8085#1", 10, NOW, List.of(
                up("mysql", true), up("redis", true), up("rag", true), down("chat-digest", false)));

        assertEquals(State.DEGRADED, report.state());
        assertTrue(report.acceptingTraffic(), "摘要库抖一下不该摘流量");
    }

    @Test
    void 必需依赖挂了DOWN_即使旁路都好() {
        HealthReport report = HealthReport.of("host:8085#1", 10, NOW, List.of(
                up("mysql", true), down("redis", true), up("rag", true), up("chat-digest", false)));

        assertEquals(State.DOWN, report.state());
        assertFalse(report.acceptingTraffic());
    }

    @Test
    void 必需与旁路都挂时DOWN_不能退化成DEGRADED() {
        HealthReport report = HealthReport.of("host:8085#1", 10, NOW, List.of(
                down("mysql", true), down("chat-digest", false)));

        assertEquals(State.DOWN, report.state());
    }

    @Test
    void 没有任何依赖时视为UP() {
        assertEquals(State.UP, HealthReport.of("host:8085#1", 0, NOW, List.of()).state());
    }

    @Test
    void 明细原样带出便于排障() {
        HealthReport report = HealthReport.of("host:8085#1", 10, NOW, List.of(
                new HealthCheck("mysql", true, HealthCheck.State.UP, "hikari", 3)));

        assertEquals("hikari", report.checks().get(0).detail());
        assertEquals(3, report.checks().get(0).latencyMs());
        assertEquals("host:8085#1", report.instance());
        assertEquals(10, report.uptimeSeconds());
    }
}
