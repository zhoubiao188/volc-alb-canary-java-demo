package com.example.volcengine.alb.bench;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 不依赖任何第三方库的压测器。
 *
 * 六个场景依次验证：
 *   S0 单版本基线
 *   S1 10% 金丝雀（v2 注入 5% 错误）
 *   S2 压测过程中秒级回滚
 *   S3 修复后的 10% 金丝雀
 *   S4 全量切到 v2
 *   S5 运行中实例崩溃，ALB 健康检查摘除
 */
public class Benchmark {

    private static final String ALB = "http://127.0.0.1:18100";
    private static final String BLUE_A = "http://127.0.0.1:18181";
    private static final String BLUE_B = "http://127.0.0.1:18182";
    private static final String GREEN = "http://127.0.0.1:18183";
    private static final String QUOTE_PATH = "/api/v1/quote?sku=S1001";
    private static final Pattern VERSION_PATTERN =
            Pattern.compile("\"version\"\\s*:\\s*\"([^\"]+)\"");

    private final HttpClient client;
    private final int concurrency;
    private final List<ScenarioResult> results = new ArrayList<>();

    public Benchmark(int concurrency) {
        this.concurrency = concurrency;
        this.client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(1000))
                .version(HttpClient.Version.HTTP_1_1)
                .build();
    }

    public static void main(String[] args) throws Exception {
        int concurrency = 32;
        String resultPath = "benchmark/result.md";
        for (String arg : args) {
            if (arg.startsWith("--concurrency=")) {
                concurrency = Integer.parseInt(arg.substring("--concurrency=".length()));
            } else if (arg.startsWith("--result=")) {
                resultPath = arg.substring("--result=".length());
            }
        }
        System.out.println("== 火山引擎 ALB 灰度发布压测 ==");
        System.out.println("ALB: " + ALB + " | concurrency=" + concurrency);
        Benchmark benchmark = new Benchmark(concurrency);
        benchmark.runAll(resultPath);
    }

    private void runAll(String resultPath) throws Exception {
        resetAll();
        results.add(scenarioS0());
        results.add(scenarioS1());
        results.add(scenarioS2());
        results.add(scenarioS3());
        results.add(scenarioS4());
        results.add(scenarioS5());
        writeReport(resultPath);
    }

    private ScenarioResult scenarioS0() throws Exception {
        setWeights(100, 0);
        sleep(300);
        post(ALB + "/__alb/reset");
        LoadRun run = startLoad(10);
        run.await();
        return summarize("S0", "单版本基线（blue / v1 100%）",
                "改造前：所有流量打到 v1，用于建立 QPS 与延迟基线。", run, -1);
    }

    private ScenarioResult scenarioS1() throws Exception {
        setWeights(90, 10);
        setErrorRate(GREEN, 0.05);
        sleep(300);
        post(ALB + "/__alb/reset");
        LoadRun run = startLoad(12);
        run.await();
        return summarize("S1", "10% 金丝雀（v2 注入 5% NPE）",
                "green 组权重 10%，v2 有 5% 概率返回 500。整体错误率应接近 0.5%，而不是全量发布的 5%。", run, -1);
    }

    private ScenarioResult scenarioS2() throws Exception {
        setWeights(90, 10);
        setErrorRate(GREEN, 0.05);
        sleep(300);
        post(ALB + "/__alb/reset");
        LoadRun run = startLoad(12);
        Thread.sleep(4000);
        setWeights(100, 0);
        run.await();
        return summarize("S2", "压测中秒级回滚",
                "第 4 秒把 green 权重从 10 调回 0；回滚后的新请求不再进入 v2。", run, -1);
    }

    private ScenarioResult scenarioS3() throws Exception {
        setWeights(90, 10);
        setErrorRate(GREEN, 0.0);
        sleep(300);
        post(ALB + "/__alb/reset");
        LoadRun run = startLoad(8);
        run.await();
        return summarize("S3", "修复后的 10% 金丝雀",
                "v2 修复 NPE 后重新以 10% 流量验证，错误率为 0 才继续放量。", run, -1);
    }

    private ScenarioResult scenarioS4() throws Exception {
        setWeights(0, 100);
        setErrorRate(GREEN, 0.0);
        sleep(300);
        post(ALB + "/__alb/reset");
        LoadRun run = startLoad(8);
        run.await();
        return summarize("S4", "全量切到 v2",
                "权重 0/100，全部流量走 green，验证新版本承接全部流量。", run, -1);
    }

    private ScenarioResult scenarioS5() throws Exception {
        setWeights(100, 0);
        setErrorRate(BLUE_A, 0.0);
        setErrorRate(BLUE_B, 0.0);
        sleep(300);
        post(ALB + "/__alb/reset");

        if (!isHealthy("blue-b")) {
            return new ScenarioResult("S5", "运行中实例崩溃",
                    "blue-b 当前不健康（可能上一轮已崩溃），跳过。重新执行 scripts/run-demo.sh 后可复现。",
                    0, 0, 0, 0, 0, 0, 0,
                    new TreeMap<>(), new TreeMap<>(), new TreeMap<>(), -1);
        }

        LoadRun run = startLoad(18);
        Thread.sleep(4000);
        post(BLUE_B + "/admin/crash");
        long downDetectMs = waitForDown("blue-b", 8000);
        run.await();
        return summarize("S5", "运行中实例崩溃（blue-b）",
                "压测第 4 秒直接 halt blue-b 进程；ALB 健康检查摘除后流量由 blue-a 承接，客户端由同组重试兜底。",
                run, downDetectMs);
    }

    private ScenarioResult summarize(String id, String title, String note, LoadRun run, long downDetectMs) {
        List<Sample> samples = new ArrayList<>(run.samples);
        int total = samples.size();
        List<Long> latencies = new ArrayList<>(total);
        long errors = 0;
        Map<String, Long> versionCounts = new TreeMap<>();
        Map<String, Long> versionErrors = new TreeMap<>();
        Map<Long, long[]> timeline = new TreeMap<>();

        for (Sample sample : samples) {
            latencies.add(sample.latencyMs());
            if (sample.error()) {
                errors++;
            }
            versionCounts.merge(sample.version(), 1L, Long::sum);
            if (sample.error()) {
                versionErrors.merge(sample.version(), 1L, Long::sum);
            }
            long second = Math.max(1, (sample.epochMs() - run.startedAtEpochMs) / 1000 + 1);
            long[] bucket = timeline.computeIfAbsent(second, key -> new long[2]);
            bucket[0]++;
            if (sample.error()) {
                bucket[1]++;
            }
        }
        latencies.sort(Long::compareTo);

        long qps = Math.round(total / (double) Math.max(1, run.seconds));
        return new ScenarioResult(id, title, note, run.seconds, total, errors,
                percentile(latencies, 0.50), percentile(latencies, 0.95), percentile(latencies, 0.99), qps,
                versionCounts, versionErrors, timeline, downDetectMs);
    }

    private void writeReport(String path) throws Exception {
        String os = System.getProperty("os.name") + " " + System.getProperty("os.version")
                + " / " + System.getProperty("os.arch");
        StringBuilder md = new StringBuilder();
        md.append("# 火山引擎 ALB 灰度发布压测结果\n\n");
        md.append("> 由 `benchmark` 模块自动生成，生成时间：")
                .append(LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")))
                .append("\n\n");
        md.append("## 实验条件\n\n");
        md.append("| 项目 | 值 |\n|---|---|\n");
        md.append("| 运行环境 | ").append(os).append(" |\n");
        md.append("| JDK | ").append(System.getProperty("java.version")).append(" |\n");
        md.append("| CPU | ").append(Runtime.getRuntime().availableProcessors()).append(" cores |\n");
        md.append("| 压测并发 | ").append(concurrency).append(" |\n");
        md.append("| 业务耗时 | 每次请求固定 30 ms |\n");
        md.append("| ALB 健康检查 | 1 s 间隔，连续 2 次失败摘除 |\n\n");

        md.append("## 汇总\n\n");
        md.append("| 场景 | 总请求 | QPS | 5xx | 错误率 | P50 | P95 | P99 | 版本分布 |\n");
        md.append("|---|---:|---:|---:|---:|---:|---:|---:|---|\n");
        for (ScenarioResult r : results) {
            md.append("| ").append(r.id()).append(" ").append(r.title())
                    .append(" | ").append(r.total())
                    .append(" | ").append(r.qps())
                    .append(" | ").append(r.errors())
                    .append(" | ").append(formatPercent(r.errors(), r.total()))
                    .append(" | ").append(r.p50()).append(" ms")
                    .append(" | ").append(r.p95()).append(" ms")
                    .append(" | ").append(r.p99()).append(" ms")
                    .append(" | ").append(formatMap(r.versionCounts()))
                    .append(" |\n");
        }
        md.append('\n');

        for (ScenarioResult r : results) {
            md.append("## ").append(r.id()).append(' ').append(r.title()).append("\n\n");
            md.append("> ").append(r.note()).append("\n\n");
            md.append("| 指标 | 实测 |\n|---|---:|\n");
            md.append("| 总请求 | ").append(r.total()).append(" |\n");
            md.append("| QPS | ").append(r.qps()).append(" |\n");
            md.append("| 5xx | ").append(r.errors()).append(" |\n");
            md.append("| 错误率 | ").append(formatPercent(r.errors(), r.total())).append(" |\n");
            md.append("| P50 | ").append(r.p50()).append(" ms |\n");
            md.append("| P95 | ").append(r.p95()).append(" ms |\n");
            md.append("| P99 | ").append(r.p99()).append(" ms |\n");
            md.append("| 版本分布 | ").append(formatMap(r.versionCounts())).append(" |\n");
            md.append("| 各版本 5xx | ").append(formatMap(r.versionErrors())).append(" |\n");
            if (r.downDetectMs() >= 0) {
                md.append("| 实例摘除耗时 | ").append(r.downDetectMs()).append(" ms |\n");
            }
            md.append('\n');

            if (r.id().startsWith("S1") || r.id().startsWith("S2")) {
                md.append("### 按秒错误时间线\n\n");
                md.append("| 秒 | 请求 | 5xx | 错误率 |\n");
                md.append("|---:|---:|---:|---:|\n");
                for (Map.Entry<Long, long[]> entry : r.timeline().entrySet()) {
                    long requests = entry.getValue()[0];
                    long errs = entry.getValue()[1];
                    md.append("| ").append(entry.getKey())
                            .append(" | ").append(requests)
                            .append(" | ").append(errs)
                            .append(" | ").append(formatPercent(errs, requests))
                            .append(" |\n");
                }
                md.append('\n');
            }
        }

        md.append("## 口径说明\n\n");
        md.append("1. 所有请求与响应都由本机 Java 进程真实完成，延迟为客户端测得的端到端耗时（含 ALB 转发与业务 30 ms）。\n");
        md.append("2. 本地环境没有公网带宽与真实 ALB 节点的排队延迟，QPS 只用于横向对比，不代表线上容量。\n");
        md.append("3. 灰度比例由 ALB 模拟器的平滑加权轮询实现；生产环境对应火山引擎 ALB 转发规则中的服务器组权重。\n");
        md.append("4. S5 的实例摘除耗时，是发出崩溃指令后轮询 `/__alb/upstreams` 直到 `blue-b` 变为 `healthy:false` 的时间；其中 300 ms 是 `/admin/crash` 模拟进程退出的人为延迟。\n");

        Path output = Path.of(path).toAbsolutePath();
        if (output.getParent() != null) {
            Files.createDirectories(output.getParent());
        }
        Files.writeString(output, md.toString(), StandardCharsets.UTF_8);
        System.out.println(md);
        System.out.println("报告已写入: " + output);
    }

    private static String formatPercent(long errors, long total) {
        if (total <= 0) {
            return "0.000%";
        }
        return String.format(Locale.ROOT, "%.3f%%", errors * 100.0 / total);
    }

    private static String formatMap(Map<String, Long> map) {
        if (map.isEmpty()) {
            return "-";
        }
        StringBuilder result = new StringBuilder();
        map.forEach((key, value) -> {
            if (result.length() > 0) {
                result.append(", ");
            }
            result.append(key).append('=').append(value);
        });
        return result.toString();
    }

    private static long percentile(List<Long> sorted, double percent) {
        if (sorted.isEmpty()) {
            return 0;
        }
        int index = (int) Math.ceil(percent * sorted.size()) - 1;
        index = Math.max(0, Math.min(sorted.size() - 1, index));
        return sorted.get(index);
    }

    private LoadRun startLoad(int seconds) {
        LoadRun run = new LoadRun(seconds);
        run.start();
        return run;
    }

    private void resetAll() {
        setWeights(100, 0);
        setErrorRate(BLUE_A, 0.0);
        setErrorRate(BLUE_B, 0.0);
        setErrorRate(GREEN, 0.0);
        post(ALB + "/__alb/reset");
    }

    private void setWeights(int blue, int green) {
        post(ALB + "/__alb/weights?blue=" + blue + "&green=" + green);
    }

    private void setErrorRate(String baseUrl, double rate) {
        post(baseUrl + "/admin/error-rate?rate=" + rate);
    }

    private boolean isHealthy(String id) {
        String json = get(ALB + "/__alb/upstreams");
        int index = json.indexOf("\"id\":\"" + id + "\"");
        if (index < 0) {
            return false;
        }
        int end = json.indexOf('}', index);
        if (end < 0) {
            end = json.length();
        }
        return json.substring(index, end).contains("\"healthy\":true");
    }

    private long waitForDown(String id, long timeoutMs) throws InterruptedException {
        long begin = System.currentTimeMillis();
        while (System.currentTimeMillis() - begin < timeoutMs) {
            String json = get(ALB + "/__alb/upstreams");
            int index = json.indexOf("\"id\":\"" + id + "\"");
            if (index >= 0) {
                int end = json.indexOf('}', index);
                if (end < 0) {
                    end = json.length();
                }
                if (json.substring(index, end).contains("\"healthy\":false")) {
                    return System.currentTimeMillis() - begin;
                }
            }
            Thread.sleep(100);
        }
        return -1;
    }

    private String get(String url) {
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofMillis(2000))
                    .GET()
                    .build();
            return client.send(request, HttpResponse.BodyHandlers.ofString()).body();
        } catch (Exception e) {
            return "";
        }
    }

    private String post(String url) {
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofMillis(2000))
                    .POST(HttpRequest.BodyPublishers.noBody())
                    .build();
            return client.send(request, HttpResponse.BodyHandlers.ofString()).body();
        } catch (Exception e) {
            return "";
        }
    }

    private static String extractVersion(String body) {
        Matcher matcher = VERSION_PATTERN.matcher(body == null ? "" : body);
        return matcher.find() ? matcher.group(1) : "none";
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private final class LoadRun {
        private final int seconds;
        private final long startedAtEpochMs;
        private final long deadlineNanos;
        private final ConcurrentLinkedQueue<Sample> samples = new ConcurrentLinkedQueue<>();
        private final List<Future<?>> futures = new ArrayList<>();
        private ExecutorService pool;

        private LoadRun(int seconds) {
            this.seconds = seconds;
            this.startedAtEpochMs = System.currentTimeMillis();
            this.deadlineNanos = System.nanoTime() + seconds * 1_000_000_000L;
        }

        private void start() {
            pool = Executors.newFixedThreadPool(concurrency);
            for (int i = 0; i < concurrency; i++) {
                futures.add(pool.submit(this::worker));
            }
        }

        private void worker() {
            while (System.nanoTime() < deadlineNanos) {
                long beginNanos = System.nanoTime();
                long epochMs = System.currentTimeMillis();
                try {
                    HttpRequest request = HttpRequest.newBuilder(URI.create(ALB + QUOTE_PATH))
                            .timeout(Duration.ofMillis(3000))
                            .GET()
                            .build();
                    HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
                    long latencyMs = (System.nanoTime() - beginNanos) / 1_000_000;
                    samples.add(new Sample(latencyMs, response.statusCode() >= 500,
                            extractVersion(response.body()), epochMs, response.statusCode()));
                } catch (Exception e) {
                    long latencyMs = (System.nanoTime() - beginNanos) / 1_000_000;
                    samples.add(new Sample(latencyMs, true, "none", epochMs, 0));
                }
            }
        }

        private void await() throws InterruptedException {
            pool.shutdown();
            pool.awaitTermination(seconds + 30L, TimeUnit.SECONDS);
            for (Future<?> future : futures) {
                if (future.isDone()) {
                    try {
                        future.get();
                    } catch (Exception ignored) {
                        // 压测线程内部的异常已经记录为失败样本
                    }
                }
            }
        }
    }

    private record Sample(long latencyMs, boolean error, String version, long epochMs, int status) {
    }

    private record ScenarioResult(String id, String title, String note, int durationSec,
                                  long total, long errors, long p50, long p95, long p99, long qps,
                                  Map<String, Long> versionCounts,
                                  Map<String, Long> versionErrors,
                                  Map<Long, long[]> timeline,
                                  long downDetectMs) {
    }
}
