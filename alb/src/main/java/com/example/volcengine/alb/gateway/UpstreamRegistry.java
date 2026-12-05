package com.example.volcengine.alb.gateway;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 后端实例注册表：对应 ALB 的服务器组（blue = v1，green = v2）。
 */
@Component
public class UpstreamRegistry {

    private static final Logger log = LoggerFactory.getLogger(UpstreamRegistry.class);

    private final AlbProperties properties;
    private final Map<String, Upstream> byId = new LinkedHashMap<>();
    private final Map<String, List<Upstream>> byGroup = new LinkedHashMap<>();

    public UpstreamRegistry(AlbProperties properties) {
        this.properties = properties;
        for (AlbProperties.UpstreamConfig config : properties.getUpstreams()) {
            Upstream upstream = new Upstream(config.getId(), config.getUrl(), config.getGroup(), config.getVersion());
            byId.put(upstream.getId(), upstream);
            byGroup.computeIfAbsent(upstream.getGroup(), key -> new ArrayList<>()).add(upstream);
        }
        if (byId.isEmpty()) {
            throw new IllegalStateException("alb.upstreams must not be empty");
        }
    }

    public Collection<Upstream> all() {
        return byId.values();
    }

    public List<Upstream> healthyOf(String group) {
        return byGroup.getOrDefault(group, List.of()).stream()
                .filter(Upstream::isHealthy)
                .toList();
    }

    public List<Upstream> allOf(String group) {
        return List.copyOf(byGroup.getOrDefault(group, List.of()));
    }

    public void markHealthy(Upstream upstream, long latencyMs) {
        boolean recovered = !upstream.isHealthy();
        upstream.markSuccess(latencyMs);
        if (recovered) {
            log.info("upstream {} recovered", upstream.getId());
        }
    }

    public void markUnhealthy(Upstream upstream, String error) {
        boolean becameUnhealthy = upstream.markFailure(properties.getUnhealthyThreshold(), error);
        if (becameUnhealthy) {
            log.warn("upstream {} marked DOWN: {}", upstream.getId(), error);
        }
    }

    public Map<String, Upstream> byId() {
        return byId;
    }

    public List<Map<String, Object>> snapshot() {
        List<Map<String, Object>> result = new ArrayList<>();
        byId.forEach((id, upstream) -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", upstream.getId());
            item.put("group", upstream.getGroup());
            item.put("version", upstream.getVersion());
            item.put("url", upstream.getBaseUrl());
            item.put("healthy", upstream.isHealthy());
            item.put("consecutiveFailures", upstream.getConsecutiveFailures());
            item.put("lastCheckAt", upstream.getLastCheckAt());
            item.put("lastCheckLatencyMs", upstream.getLastCheckLatencyMs());
            item.put("lastError", upstream.getLastError());
            result.add(item);
        });
        return result;
    }
}
