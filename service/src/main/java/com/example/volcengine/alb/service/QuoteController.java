package com.example.volcengine.alb.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 模拟一台部署在 ECS 上的 Java 业务服务。
 *
 * 通过启动参数区分实例与版本：
 *   --server.port=18181 --app.version=v1 --app.instance=blue-a
 *   --server.port=18183 --app.version=v2 --app.instance=green-a --app.error-rate=0.05
 */
@RestController
public class QuoteController {

    private final String version;
    private final String instance;
    private final long latencyMs;
    private final long startedAt = System.currentTimeMillis();

    private final AtomicReference<Double> errorRate;
    private final AtomicLong total = new AtomicLong();
    private final AtomicLong failed = new AtomicLong();

    public QuoteController(@Value("${app.version:v1}") String version,
                           @Value("${app.instance:unknown}") String instance,
                           @Value("${app.latency-ms:30}") long latencyMs,
                           @Value("${app.error-rate:0.0}") double errorRate) {
        this.version = version;
        this.instance = instance;
        this.latencyMs = latencyMs;
        this.errorRate = new AtomicReference<>(errorRate);
    }

    @GetMapping("/health")
    public Map<String, Object> health() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", "UP");
        body.put("version", version);
        body.put("instance", instance);
        body.put("uptimeMs", System.currentTimeMillis() - startedAt);
        return body;
    }

    /**
     * 模拟真实业务：每次请求有固定 30ms 的计算 / 查询成本。
     * 新版本 v2 可以通过 /admin/error-rate 注入 5% 的 NPE，用来演示金丝雀发布如何限制故障爆炸半径。
     */
    @GetMapping("/api/v1/quote")
    public ResponseEntity<Map<String, Object>> quote(@RequestParam(defaultValue = "S1001") String sku) {
        long begin = System.nanoTime();
        sleep(latencyMs);

        total.incrementAndGet();
        double rate = errorRate.get();
        boolean fail = rate > 0 && ThreadLocalRandom.current().nextDouble() < rate;

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("sku", sku);
        body.put("version", version);
        body.put("instance", instance);
        body.put("latencyMs", latencyMs);
        body.put("costMs", (System.nanoTime() - begin) / 1_000_000);

        if (fail) {
            failed.incrementAndGet();
            body.put("error", "NullPointerException: coupon is null");
            return ResponseEntity.status(500).body(body);
        }

        body.put("price", 99 + Math.abs(sku.hashCode() % 900));
        body.put("currency", "CNY");
        return ResponseEntity.ok(body);
    }

    @PostMapping("/admin/error-rate")
    public Map<String, Object> setErrorRate(@RequestParam double rate) {
        if (rate < 0 || rate > 1) {
            throw new IllegalArgumentException("rate must be between 0 and 1");
        }
        errorRate.set(rate);
        return info();
    }

    @GetMapping("/admin/info")
    public Map<String, Object> info() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("version", version);
        body.put("instance", instance);
        body.put("errorRate", errorRate.get());
        body.put("total", total.get());
        body.put("failed", failed.get());
        body.put("uptimeMs", System.currentTimeMillis() - startedAt);
        return body;
    }

    /**
     * 模拟 ECS 实例进程崩溃：直接 halt，不执行优雅停机，复现 CLB/ALB 摘除前的极端情况。
     */
    @PostMapping("/admin/crash")
    public Map<String, Object> crash() {
        Thread t = new Thread(() -> {
            sleep(300);
            Runtime.getRuntime().halt(1);
        }, "simulated-crash");
        t.setDaemon(false);
        t.start();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", "crashing");
        body.put("instance", instance);
        return body;
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
