package com.example.volcengine.alb.gateway;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.List;

@ConfigurationProperties(prefix = "alb")
public class AlbProperties {

    private int blueWeight = 100;
    private int greenWeight = 0;
    private int healthTimeoutMs = 800;
    private int unhealthyThreshold = 2;
    private int requestTimeoutMs = 3000;
    private List<UpstreamConfig> upstreams = new ArrayList<>();

    public int getBlueWeight() {
        return blueWeight;
    }

    public void setBlueWeight(int blueWeight) {
        this.blueWeight = blueWeight;
    }

    public int getGreenWeight() {
        return greenWeight;
    }

    public void setGreenWeight(int greenWeight) {
        this.greenWeight = greenWeight;
    }

    public int getHealthTimeoutMs() {
        return healthTimeoutMs;
    }

    public void setHealthTimeoutMs(int healthTimeoutMs) {
        this.healthTimeoutMs = healthTimeoutMs;
    }

    public int getUnhealthyThreshold() {
        return unhealthyThreshold;
    }

    public void setUnhealthyThreshold(int unhealthyThreshold) {
        this.unhealthyThreshold = unhealthyThreshold;
    }

    public int getRequestTimeoutMs() {
        return requestTimeoutMs;
    }

    public void setRequestTimeoutMs(int requestTimeoutMs) {
        this.requestTimeoutMs = requestTimeoutMs;
    }

    public List<UpstreamConfig> getUpstreams() {
        return upstreams;
    }

    public void setUpstreams(List<UpstreamConfig> upstreams) {
        this.upstreams = upstreams;
    }

    public static class UpstreamConfig {
        private String id;
        private String url;
        private String group;
        private String version;

        public String getId() {
            return id;
        }

        public void setId(String id) {
            this.id = id;
        }

        public String getUrl() {
            return url;
        }

        public void setUrl(String url) {
            this.url = url;
        }

        public String getGroup() {
            return group;
        }

        public void setGroup(String group) {
            this.group = group;
        }

        public String getVersion() {
            return version;
        }

        public void setVersion(String version) {
            this.version = version;
        }
    }
}
