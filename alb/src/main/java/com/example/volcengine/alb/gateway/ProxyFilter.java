package com.example.volcengine.alb.gateway;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 七层反向代理：模拟火山引擎 ALB 的监听器 + 转发规则 + 服务器组。
 *
 * 路由能力：
 *   - blue / green 两组按平滑权重轮询（灰度发布）
 *   - X-ALB-Force: blue|green 强制路由（内部验证）
 *   - Cookie: alb_canary=green 粘性灰度
 *   - 组内按实例轮询，连接失败时在同组内重试另一个实例（最多 3 次）
 */
@Component
@Order(Ordered.LOWEST_PRECEDENCE)
public class ProxyFilter extends OncePerRequestFilter {

    private static final Set<String> SKIP_REQUEST_HEADERS = Set.of(
            "host", "connection", "content-length", "expect", "upgrade",
            "transfer-encoding", "http2-settings", "te", "trailer",
            "proxy-authorization", "proxy-connection"
    );
    private static final Set<String> SKIP_RESPONSE_HEADERS = Set.of(
            "content-length", "transfer-encoding", "connection", "keep-alive"
    );

    private final UpstreamRegistry registry;
    private final GroupSelector groupSelector;
    private final AlbStats stats;
    private final AlbProperties properties;
    private final HttpClient httpClient;
    private final Map<String, AtomicInteger> roundRobin = new ConcurrentHashMap<>();

    public ProxyFilter(UpstreamRegistry registry,
                       GroupSelector groupSelector,
                       AlbStats stats,
                       AlbProperties properties) {
        this.registry = registry;
        this.groupSelector = groupSelector;
        this.stats = stats;
        this.properties = properties;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(800))
                .version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String uri = request.getRequestURI();
        return uri.startsWith("/__alb/") || uri.equals("/favicon.ico");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        long begin = System.nanoTime();
        List<Upstream> candidates = candidates(request);
        if (candidates.isEmpty()) {
            stats.record("none", 503, 0);
            writeJsonError(response, 503, "no healthy upstream in any server group");
            return;
        }

        IOException lastError = null;
        for (int attempt = 0; attempt < candidates.size(); attempt++) {
            Upstream upstream = candidates.get(attempt);
            try {
                HttpResponse<byte[]> upstreamResponse = forward(request, upstream);
                relay(upstreamResponse, upstream, attempt + 1, response);
                stats.record(upstream.getVersion(), upstreamResponse.statusCode(),
                        (System.nanoTime() - begin) / 1_000_000);
                return;
            } catch (IOException e) {
                lastError = e;
                registry.markUnhealthy(upstream, e.getClass().getSimpleName() + ": " + e.getMessage());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                lastError = new IOException("interrupted while proxying", e);
                break;
            }
        }

        stats.record("none", 502, (System.nanoTime() - begin) / 1_000_000);
        writeJsonError(response, 502,
                "upstream unavailable: " + (lastError == null ? "unknown" : lastError.getMessage()));
    }

    private List<Upstream> candidates(HttpServletRequest request) {
        String forced = forcedGroup(request);
        String group;

        if (forced != null && !registry.healthyOf(forced).isEmpty()) {
            group = forced;
        } else {
            group = groupSelector.nextGroup();
            if (group == null) {
                return List.of();
            }
            if (registry.healthyOf(group).isEmpty()) {
                group = "blue".equals(group) ? "green" : "blue";
            }
        }

        List<Upstream> healthy = registry.healthyOf(group);
        if (healthy.isEmpty()) {
            healthy = registry.healthyOf("blue");
            if (healthy.isEmpty()) {
                healthy = registry.healthyOf("green");
            }
        }
        if (healthy.isEmpty()) {
            return List.of();
        }

        AtomicInteger counter = roundRobin.computeIfAbsent(group, key -> new AtomicInteger());
        int start = Math.floorMod(counter.getAndIncrement(), healthy.size());
        List<Upstream> ordered = new ArrayList<>(healthy.size());
        for (int i = 0; i < healthy.size(); i++) {
            ordered.add(healthy.get((start + i) % healthy.size()));
        }
        // 同组内最多重试到 3 个实例，避免故障时请求被无限放大
        return ordered.size() > 3 ? ordered.subList(0, 3) : ordered;
    }

    private String forcedGroup(HttpServletRequest request) {
        String force = request.getHeader("X-ALB-Force");
        if (force != null) {
            String value = force.toLowerCase(Locale.ROOT);
            if ("blue".equals(value) || "green".equals(value)) {
                return value;
            }
        }
        Cookie[] cookies = request.getCookies();
        if (cookies != null) {
            for (Cookie cookie : cookies) {
                if ("alb_canary".equals(cookie.getName())) {
                    String value = cookie.getValue().toLowerCase(Locale.ROOT);
                    // 粘性灰度必须尊重当前权重：回滚到 0 后，老用户也不能继续被粘在 v2
                    if (("blue".equals(value) || "green".equals(value)) && groupSelector.weightOf(value) > 0) {
                        return value;
                    }
                }
            }
        }
        return null;
    }

    private HttpResponse<byte[]> forward(HttpServletRequest request, Upstream upstream)
            throws IOException, InterruptedException {
        String path = request.getRequestURI();
        String query = request.getQueryString();
        URI target = URI.create(upstream.getBaseUrl() + path + (query == null ? "" : "?" + query));

        byte[] body = request.getInputStream().readAllBytes();
        HttpRequest.Builder builder = HttpRequest.newBuilder(target)
                .timeout(Duration.ofMillis(properties.getRequestTimeoutMs()))
                .method(request.getMethod(), body.length == 0
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofByteArray(body));

        Enumeration<String> headerNames = request.getHeaderNames();
        while (headerNames.hasMoreElements()) {
            String name = headerNames.nextElement();
            String lower = name.toLowerCase(Locale.ROOT);
            if (SKIP_REQUEST_HEADERS.contains(lower) || lower.startsWith("x-alb-")) {
                continue;
            }
            Enumeration<String> values = request.getHeaders(name);
            while (values.hasMoreElements()) {
                try {
                    builder.header(name, values.nextElement());
                } catch (IllegalArgumentException ignored) {
                    // HttpClient 对部分受限请求头会直接拒绝，跳过即可
                }
            }
        }

        builder.header("X-Forwarded-For", request.getRemoteAddr());
        builder.header("X-Forwarded-Proto", request.getScheme());
        builder.header("X-ALB-Upstream-Id", upstream.getId());

        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private void relay(HttpResponse<byte[]> upstreamResponse,
                       Upstream upstream,
                       int attempt,
                       HttpServletResponse response) throws IOException {
        response.setStatus(upstreamResponse.statusCode());
        upstreamResponse.headers().map().forEach((name, values) -> {
            if (SKIP_RESPONSE_HEADERS.contains(name.toLowerCase(Locale.ROOT))) {
                return;
            }
            for (String value : values) {
                response.addHeader(name, value);
            }
        });
        response.setHeader("X-ALB-Upstream", upstream.getId());
        response.setHeader("X-ALB-Group", upstream.getGroup());
        response.setHeader("X-ALB-Version", upstream.getVersion());
        response.setHeader("X-ALB-Attempt", Integer.toString(attempt));
        response.getOutputStream().write(upstreamResponse.body());
        response.flushBuffer();
    }

    private void writeJsonError(HttpServletResponse response, int status, String message) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json;charset=UTF-8");
        String safe = message == null ? "" : message.replace("\\", "\\\\").replace("\"", "\\\"");
        response.getWriter().write("{\"error\":\"" + safe + "\"}");
    }
}
