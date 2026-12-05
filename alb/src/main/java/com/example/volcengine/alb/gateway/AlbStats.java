package com.example.volcengine.alb.gateway;

import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * ALB 维度的请求统计：按版本统计请求数、5xx 数和平均耗时。
 */
@Component
public class AlbStats {

    private final ConcurrentHashMap<String, VersionStats> byVersion = new ConcurrentHashMap<>();
    private final LongAdder total = new LongAdder();
    private final LongAdder errors = new LongAdder();
    private final LongAdder latencyTotalMs = new LongAdder();

    public void record(String version, int status, long latencyMs) {
        total.increment();
        latencyTotalMs.add(latencyMs);
        if (status >= 500) {
            errors.increment();
        }
        byVersion.computeIfAbsent(version, key -> new VersionStats()).record(status, latencyMs);
    }

    public Map<String, Object> snapshot() {
        Map<String, Object> result = new LinkedHashMap<>();
        long totalCount = total.sum();
        result.put("total", totalCount);
        result.put("errors", errors.sum());
        result.put("avgLatencyMs", totalCount == 0 ? 0 : latencyTotalMs.sum() / totalCount);
        Map<String, Object> versions = new LinkedHashMap<>();
        byVersion.forEach((version, stats) -> {
            Map<String, Object> item = new LinkedHashMap<>();
            long requests = stats.requests.sum();
            item.put("requests", requests);
            item.put("errors", stats.errors.sum());
            item.put("avgLatencyMs", requests == 0 ? 0 : stats.latencyTotalMs.sum() / requests);
            versions.put(version, item);
        });
        result.put("byVersion", versions);
        return result;
    }

    public void reset() {
        byVersion.clear();
        total.reset();
        errors.reset();
        latencyTotalMs.reset();
    }

    private static final class VersionStats {
        private final LongAdder requests = new LongAdder();
        private final LongAdder errors = new LongAdder();
        private final LongAdder latencyTotalMs = new LongAdder();

        private void record(int status, long latencyMs) {
            requests.increment();
            latencyTotalMs.add(latencyMs);
            if (status >= 500) {
                errors.increment();
            }
        }
    }
}
