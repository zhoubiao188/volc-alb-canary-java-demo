package com.example.volcengine.alb.gateway;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 模拟 ALB 控制面：线上环境中这些动作对应 OpenAPI / 控制台的转发规则权重调整。
 */
@RestController
@RequestMapping("/__alb")
public class AlbAdminController {

    private final GroupSelector groupSelector;
    private final UpstreamRegistry registry;
    private final AlbStats stats;

    public AlbAdminController(GroupSelector groupSelector, UpstreamRegistry registry, AlbStats stats) {
        this.groupSelector = groupSelector;
        this.registry = registry;
        this.stats = stats;
    }

    @GetMapping("/weights")
    public Map<String, Object> weights() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("weights", groupSelector.weights());
        return result;
    }

    /**
     * 灰度核心操作：调整 blue / green 两组的流量权重。
     * 例如 90/10 表示 90% 流量走 v1，10% 走 v2。
     */
    @PostMapping("/weights")
    public Map<String, Object> setWeights(@RequestParam int blue, @RequestParam int green) {
        groupSelector.setWeights(blue, green);
        return weights();
    }

    @GetMapping("/upstreams")
    public Map<String, Object> upstreams() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("upstreams", registry.snapshot());
        return result;
    }

    @GetMapping("/stats")
    public Map<String, Object> stats() {
        Map<String, Object> result = new LinkedHashMap<>(stats.snapshot());
        result.put("weights", groupSelector.weights());
        result.put("upstreams", registry.snapshot());
        return result;
    }

    @PostMapping("/reset")
    public Map<String, Object> reset() {
        stats.reset();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", "ok");
        return result;
    }
}
