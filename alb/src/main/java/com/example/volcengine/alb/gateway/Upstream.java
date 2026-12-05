package com.example.volcengine.alb.gateway;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * 一台后端实例（对应火山引擎 ALB 服务器组里的一个后端服务器）。
 */
public class Upstream {

    private final String id;
    private final String baseUrl;
    private final String group;
    private final String version;

    private final AtomicInteger consecutiveFailures = new AtomicInteger();
    private volatile boolean healthy = true;
    private volatile long lastCheckAt = 0;
    private volatile long lastCheckLatencyMs = -1;
    private volatile String lastError = "";

    public Upstream(String id, String baseUrl, String group, String version) {
        this.id = id;
        this.baseUrl = baseUrl;
        this.group = group;
        this.version = version;
    }

    public String getId() {
        return id;
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    public String getGroup() {
        return group;
    }

    public String getVersion() {
        return version;
    }

    public boolean isHealthy() {
        return healthy;
    }

    public int getConsecutiveFailures() {
        return consecutiveFailures.get();
    }

    public long getLastCheckAt() {
        return lastCheckAt;
    }

    public long getLastCheckLatencyMs() {
        return lastCheckLatencyMs;
    }

    public String getLastError() {
        return lastError;
    }

    public void markSuccess(long latencyMs) {
        consecutiveFailures.set(0);
        healthy = true;
        lastCheckAt = System.currentTimeMillis();
        lastCheckLatencyMs = latencyMs;
        lastError = "";
    }

    /**
     * @return true 表示本次调用让实例从健康变为不健康（用于只打一次日志）
     */
    public boolean markFailure(int threshold, String error) {
        int failures = consecutiveFailures.incrementAndGet();
        lastCheckAt = System.currentTimeMillis();
        lastError = error == null ? "unknown" : error;
        if (healthy && failures >= threshold) {
            healthy = false;
            return true;
        }
        return false;
    }
}
