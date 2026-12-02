package com.yusijia.houseclientservices.service.health;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 探针结果翻译：成功 / 异常 / 超时三条路径。
 * 重点不是状态本身，而是 detail——探针只说"连不上"没法排障，
 * 必须能看出是超时、拒绝连接还是 PING 没回 PONG。
 */
class HealthServiceTest {

    private static final long STARTED = System.nanoTime();

    @Test
    void 探测成功记UP并带上依赖自己的标识() {
        HealthCheck check = HealthService.toCheck("redis", true, "PONG", null, STARTED);

        assertEquals(HealthCheck.State.UP, check.state());
        assertEquals("PONG", check.detail());
        assertTrue(check.required());
    }

    @Test
    void 探测成功但没返回标识时补ok() {
        assertEquals("ok", HealthService.toCheck("rag", true, "  ", null, STARTED).detail());
    }

    @Test
    void 探测抛异常记DOWN并展开根因() {
        RuntimeException boom = new IllegalStateException("外层", new java.net.ConnectException("Connection refused"));
        HealthCheck check = HealthService.toCheck("mysql", true, null, new CompletionException(boom), STARTED);

        assertEquals(HealthCheck.State.DOWN, check.state());
        assertTrue(check.detail().contains("Connection refused"),
                "要展示最内层原因，外层包装没有排障价值: " + check.detail());
    }

    @Test
    void 超时记DOWN且原因是timeout() {
        HealthCheck check = HealthService.toCheck("rag", true, null,
                new CompletionException(new TimeoutException()), STARTED);

        assertEquals(HealthCheck.State.DOWN, check.state());
        assertEquals("timeout", check.detail());
    }

    @Test
    void 旁路依赖失败也记DOWN_由聚合决定是否摘流量() {
        HealthCheck check = HealthService.toCheck("chat-digest", false, null,
                new CompletionException(new IllegalStateException("boom")), STARTED);

        assertEquals(HealthCheck.State.DOWN, check.state());
        assertFalse(check.required(), "必需与否由配置决定，探针不参与判断");
    }

    @Test
    void 根因消息过长时截断_避免探针响应被异常栈撑爆() {
        String longMessage = "x".repeat(500);
        HealthCheck check = HealthService.toCheck("mysql", true, null,
                new CompletionException(new IllegalStateException(longMessage)), STARTED);

        assertTrue(check.detail().length() <= 201, check.detail().length() + " 字");
    }
}
