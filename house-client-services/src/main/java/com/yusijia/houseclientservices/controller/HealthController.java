package com.yusijia.houseclientservices.controller;

import com.yusijia.houseclientservices.service.health.HealthReport;
import com.yusijia.houseclientservices.service.health.HealthService;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 运维探针：<b>故意不校验登录</b>——LB / K8s 探针不会带 token。
 * <p>
 * 两个端点语义不同，别混用：
 * <ul>
 *   <li>{@code /api/health/live}：进程是否还能处理请求。<b>不碰任何依赖</b>，
 *       否则 Redis 抖一下 LB 就把健康进程杀了重启，重启解决不了依赖问题；</li>
 *   <li>{@code /api/health/ready}：现在能不能接业务流量。依赖不可用时返回 <b>503</b>，
 *       让 LB 摘流量而不是把请求打到"能力残缺"的节点上；DEGRADED 仍返回 200。</li>
 * </ul>
 * 探针结果不缓存（{@code Cache-Control: no-store}），任何 CDN / 代理缓存都会让探针失去意义。
 */
@RestController
@RequestMapping("/api/health")
public class HealthController {

    private final HealthService healthService;

    public HealthController(HealthService healthService) {
        this.healthService = healthService;
    }

    /** 存活探针：只要进程在跑就 200，不做任何 IO。 */
    @GetMapping("/live")
    public ResponseEntity<Map<String, Object>> live() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", "UP");
        body.put("instance", healthService.instanceId());
        body.put("uptimeSeconds", healthService.uptimeSeconds());
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(body);
    }

    /** 就绪探针：逐项探测依赖，必需依赖不可用返回 503。 */
    @GetMapping("/ready")
    public ResponseEntity<HealthReport> ready() {
        HealthReport report = healthService.ready();
        HttpStatus status = report.acceptingTraffic() ? HttpStatus.OK : HttpStatus.SERVICE_UNAVAILABLE;
        return ResponseEntity.status(status)
                .cacheControl(CacheControl.noStore())
                .body(report);
    }
}
