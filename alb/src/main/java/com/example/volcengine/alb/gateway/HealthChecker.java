package com.example.volcengine.alb.gateway;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * ALB 健康检查：默认每 1 秒探测一次 /health，连续 2 次失败摘除实例。
 * 对应火山引擎 ALB 控制台里的"健康检查间隔 / 不健康阈值"。
 */
@Component
public class HealthChecker {

    private final UpstreamRegistry registry;
    private final AlbProperties properties;
    private final HttpClient httpClient;

    public HealthChecker(UpstreamRegistry registry, AlbProperties properties) {
        this.registry = registry;
        this.properties = properties;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(500))
                .version(HttpClient.Version.HTTP_1_1)
                .build();
    }

    @Scheduled(fixedDelayString = "${alb.health-interval-ms:1000}")
    public void checkAll() {
        for (Upstream upstream : registry.all()) {
            long begin = System.nanoTime();
            try {
                HttpRequest request = HttpRequest.newBuilder(URI.create(upstream.getBaseUrl() + "/health"))
                        .timeout(Duration.ofMillis(properties.getHealthTimeoutMs()))
                        .GET()
                        .build();
                HttpResponse<Void> response = httpClient.send(request, HttpResponse.BodyHandlers.discarding());
                long latency = (System.nanoTime() - begin) / 1_000_000;
                if (response.statusCode() == 200) {
                    registry.markHealthy(upstream, latency);
                } else {
                    registry.markUnhealthy(upstream, "health check returned HTTP " + response.statusCode());
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception e) {
                registry.markUnhealthy(upstream, e.getClass().getSimpleName() + ": " + e.getMessage());
            }
        }
    }
}
