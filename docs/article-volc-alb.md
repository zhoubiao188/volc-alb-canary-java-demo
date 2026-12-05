# 5% 的 Bug，只让 0.4% 用户遇到：火山引擎 ALB + Java 灰度发布实战

## 一、全量发布，等于让所有用户一起试错

假设你写了一个新的报价服务 v2，本地测试、预发环境都通过了，但代码里漏了一个空值判断：

- 大约 **5%** 的请求会触发 `NullPointerException`，返回 500；
- 如果直接全量发布，这 5% 的请求会均匀落在所有用户头上；
- 按 800 QPS 算，一秒钟就有 40 个用户看到错误页。

问题不在于"有没有 Bug"——Bug 一定会有；问题在于**一次发布让多少用户替我们承担试错成本**。

灰度发布要解决的就是这件事：先把 10% 的流量切给新版本，让故障只影响 10% 的请求；
如果错误率异常，几秒钟内把权重调回 0。

本文用一个可运行的 Spring Boot 项目 + 七层负载均衡模拟器，实测三件事：

1. 10% 金丝雀能把 5% 的版本故障压到整体 **0.414%**；
2. 压测过程中回滚，错误率从第 5 秒开始归零；
3. 运行中直接 `halt` 一台实例，客户端仍然 **0 错误**。

项目地址：<https://github.com/zhoubiao188/volc-alb-canary-java-demo>

## 二、方案：ALB 七层 + 两个服务器组

火山引擎的负载均衡有两类：四层 CLB 和七层 ALB。做灰度发布更适合用 **ALB（应用型负载均衡）**，
因为它能按 HTTP 规则做转发，天然适合"按权重把流量分给两个服务器组"。

```text
                         ┌──────────────────────────────┐
                         │      火山引擎 ALB（七层）      │
  客户端 ── HTTP ───────▶ │  监听器 :80                   │
                         │  转发规则：blue 90% / green 10%│
                         │  健康检查：GET /health 每 1s   │
                         └───────────┬──────────────────┘
                                     │
                 ┌───────────────────┴───────────────────┐
                 │ blue 服务器组（v1）                    │ green 服务器组（v2）
                 ▼                                       ▼
        ┌─────────────────┐                     ┌─────────────────┐
        │ ECS blue-a :18181│                    │ ECS green-a:18183│
        │ ECS blue-b :18182│                    │ v2 + 5% NPE 注入 │
        │ v1               │                    │                 │
        └─────────────────┘                     └─────────────────┘
```

本地没有真实 ALB，所以项目里写了一个 `alb` 模块来复现关键语义：

- blue / green 两组按**平滑加权轮询**分配流量；
- 每 1 秒做一次 `/health` 健康检查，连续 2 次失败摘除实例；
- 转发连接失败时，在**同组内**换一台实例重试；
- 权重可以通过 HTTP 接口热更新，模拟控制台 / OpenAPI 调整。

`service` 是同一份 Spring Boot 代码，通过启动参数跑出 3 个实例（2 个 v1、1 个 v2），
不需要维护两个分支。

## 三、Java 实现：三个关键点

### 3.1 版本化部署，而不是复制代码

```java
@RestController
public class QuoteController {

    private final String version;
    private final String instance;
    private final AtomicReference<Double> errorRate;

    public QuoteController(@Value("${app.version:v1}") String version,
                           @Value("${app.instance:unknown}") String instance,
                           @Value("${app.error-rate:0.0}") double errorRate) {
        this.version = version;
        this.instance = instance;
        this.errorRate = new AtomicReference<>(errorRate);
    }

    @GetMapping("/api/v1/quote")
    public ResponseEntity<?> quote(@RequestParam String sku) {
        // 模拟 30ms 业务耗时
        sleep(30);
        if (ThreadLocalRandom.current().nextDouble() < errorRate.get()) {
            return ResponseEntity.status(500).body(Map.of(
                    "error", "NullPointerException: coupon is null",
                    "version", version, "instance", instance));
        }
        return ResponseEntity.ok(Map.of("version", version, "price", 166));
    }
}
```

启动三份：

```bash
java -jar service.jar --server.port=18181 --app.version=v1 --app.instance=blue-a
java -jar service.jar --server.port=18182 --app.version=v1 --app.instance=blue-b
java -jar service.jar --server.port=18183 --app.version=v2 --app.instance=green-a
```

### 3.2 平滑加权轮询，而不是随机 10%

很多灰度实现用"随机数 < 0.1 就走新版本"。这在压测里问题不大，但在线上观察窗口里会抖：
真实权重 10%，100 个请求里可能只命中 4 个 v2，错误率忽高忽低，很难判断是版本问题还是抽样噪声。

项目用平滑加权轮询（Smooth Weighted Round Robin）：

```java
public synchronized String nextGroup() {
    int blue = blueWeight.get();
    int green = greenWeight.get();
    int total = blue + green;

    blueCurrent += blue;
    greenCurrent += green;

    if (blueCurrent >= greenCurrent) {
        blueCurrent -= total;
        return "blue";
    }
    greenCurrent -= total;
    return "green";
}
```

90/10 的权重下，v2 不会连续出现 10 次，也不会长时间不出现，任意小窗口内的比例都比较稳定。
本次实测 S1 场景一共 10,148 个请求，其中 v2 正好 1,015 个，占比 **10.0%**。

### 3.3 健康检查 + 同组重试

健康检查的逻辑很直接：每 1 秒请求一次 `/health`，连续 2 次失败标记不健康。

```java
@Scheduled(fixedDelayString = "${alb.health-interval-ms:1000}")
public void checkAll() {
    for (Upstream upstream : registry.all()) {
        try {
            HttpResponse<Void> response = httpClient.send(
                    HttpRequest.newBuilder(
                            URI.create(upstream.getBaseUrl() + "/health"))
                            .timeout(Duration.ofMillis(800))
                            .GET().build(),
                    HttpResponse.BodyHandlers.discarding());

            if (response.statusCode() == 200) {
                registry.markHealthy(upstream, latency);
            } else {
                registry.markUnhealthy(upstream, "HTTP " + response.statusCode());
            }
        } catch (Exception e) {
            registry.markUnhealthy(upstream, e.getMessage());
        }
    }
}
```

转发时，如果连接失败，只在**同组**内换一台实例重试：

```java
for (int attempt = 0; attempt < candidates.size(); attempt++) {
    Upstream upstream = candidates.get(attempt);
    try {
        HttpResponse<byte[]> response = forward(request, upstream);
        relay(response, upstream, attempt + 1, servletResponse);
        return;
    } catch (IOException e) {
        registry.markUnhealthy(upstream, e.getMessage());
        // 继续尝试同组下一台
    }
}
```

这里有一个容易被忽略的细节：**5xx 是业务响应，不能重试**。
如果 v2 返回 500 就自动重试到 v1，金丝雀的真实错误率会被"洗掉"，你看到的错误率会永远接近 0。
只有连接失败（进程崩溃、端口不通、连接被重置）才重试。

### 3.4 权重热更新

```bash
# 10% 金丝雀
curl -X POST "http://127.0.0.1:18100/__alb/weights?blue=90&green=10"

# 发现问题，秒级回滚
curl -X POST "http://127.0.0.1:18100/__alb/weights?blue=100&green=0"

# 修复后全量
curl -X POST "http://127.0.0.1:18100/__alb/weights?blue=0&green=100"
```

## 四、实测：0.414% 与 5% 的差距

压测器用 32 个并发线程持续请求 `/api/v1/quote`，每个请求业务耗时 30 ms，
每个场景跑 8～18 秒。完整数据由 `benchmark` 模块自动写入 `benchmark/result.md`。

### 4.1 六个场景汇总

| 场景 | 总请求 | QPS | 5xx | 错误率 | P99 | 版本分布 |
|---|---:|---:|---:|---:|---:|---|
| S0 单版本基线（v1 100%） | 8,203 | 820 | 0 | 0.000% | 49 ms | v1=8,203 |
| S1 10% 金丝雀（v2 注入 5% NPE） | 10,148 | 846 | 42 | **0.414%** | 45 ms | v1=9,133, v2=1,015 |
| S2 压测中秒级回滚 | 9,798 | 817 | 15 | 0.153% | 57 ms | v1=9,470, v2=328 |
| S3 修复后的 10% 金丝雀 | 6,468 | 809 | 0 | 0.000% | 48 ms | v1=5,821, v2=647 |
| S4 全量切到 v2 | 6,734 | 842 | 0 | 0.000% | 46 ms | v2=6,734 |
| S5 运行中实例崩溃 | 14,778 | 821 | 0 | 0.000% | 49 ms | v1=14,778 |

S1 里 v2 自身收到 1,015 个请求，失败 42 个，**版本内错误率 4.14%**（注入的是 5%，属于正常抽样波动）；
但整体错误率只有 42 / 10,148 = **0.414%**。

如果没有灰度、直接全量，同样 10,148 个请求大约会有 500 个失败。
也就是说，10% 金丝雀把受影响请求数从约 500 压到了 42，**爆炸半径缩小约 12 倍**。

### 4.2 回滚时间线：第 5 秒归零

S2 场景在压测进行到第 4 秒时，把权重从 90/10 调回 100/0，按秒统计的错误率如下：

| 秒 | 请求 | 5xx | 错误率 |
|---:|---:|---:|---:|
| 1 | 834 | 4 | 0.480% |
| 2 | 805 | 1 | 0.124% |
| 3 | 789 | 5 | 0.634% |
| 4 | 834 | 5 | 0.600% |
| 5 | 840 | 0 | **0.000%** |
| 6 | 829 | 0 | 0.000% |
| 7 | 842 | 0 | 0.000% |
| 8 | 829 | 0 | 0.000% |
| 9 | 771 | 0 | 0.000% |
| 10 | 730 | 0 | 0.000% |

第 4 秒切换权重时，仍有少量在途请求落在 v2，所以第 4 秒还有 5 个错误；
从第 5 秒开始，新请求不再进入 v2，错误率直接归零。

这就是灰度发布和"发版后发现问题再回滚"的区别：
前者可以在**分钟级**止损，后者往往要等用户投诉、日志告警、重新打包发版。

### 4.3 实例崩溃：451 ms 摘除，0 客户端错误

S5 场景在压测第 4 秒直接对 `blue-b` 调用模拟崩溃接口，进程执行 `Runtime.halt()`，
不触发优雅停机、不处理在途请求：

```text
| 总请求 | 14,778 |
| 5xx    | 0      |
| 错误率 | 0.000% |
| 实例摘除耗时 | 451 ms |
```

451 ms 是从发出崩溃指令到 `/__alb/upstreams` 返回 `blue-b healthy:false` 的时间，
其中 300 ms 是模拟进程退出的人为延迟，实际摘除约在 151 ms 内完成。

为什么这么快？因为除了定时健康检查，**请求转发时的连接失败也会计入失败次数**：
崩溃瞬间打过来的请求收到 `ConnectException`，加上紧接着的一次健康检查失败，两次失败就触发了摘除。
客户端侧的那一次连接失败，则由同组内的 `blue-a` 重试兜住，所以最终 0 错误。

这个设计在真实 ALB 上同样成立：健康检查负责兜底，连接失败负责快速发现。

## 五、接入真实火山引擎 ALB

本地模拟器只是为了压测可复现。生产环境接入火山引擎 ALB 的步骤：

1. 在 VPC 内创建 ECS（或使用现有实例），部署同一个 `service` jar，监听 8080；
2. 创建 **应用型负载均衡 ALB** 实例，添加 HTTP / HTTPS 监听器；
3. 创建 `blue`、`green` 两个服务器组，后端分别填 v1 / v2 的 ECS 私网 IP + 端口；
4. 配置转发规则：默认转发到 blue；灰度期间按权重同时转发到 blue / green；
5. 健康检查路径填 `/health`，间隔 1～2 秒，不健康阈值 2 次；
6. 安全组只允许 ALB 访问 ECS 的业务端口，禁止客户端绕过 ALB 直连；
7. 通过控制台或 OpenAPI 调整服务器组权重，完成 1% → 10% → 50% → 100% 放量。

> ALB 的具体菜单名称、OpenAPI 参数以火山引擎控制台和官方文档为准。
> 本文的重点是把"权重灰度 + 健康检查 + 同组重试"的语义用 Java 跑通，并用真实压测数据验证收益。

## 六、灰度发布 SOP

可以直接抄的落地清单：

1. **部署 green，权重 0**：先确认新版本能启动、健康检查通过，但不接真实流量；
2. **内部验证**：用 `X-ALB-Force: green` 或测试账号强制路由，跑核心用例；
3. **1%～10% 金丝雀**：观察 5～10 分钟，重点看按版本拆分的错误率、P99、CPU、GC、日志；
4. **逐步放量**：30% → 50% → 100%，每一步都保留回滚窗口；
5. **异常回滚**：权重立即调回 0，保留 green 实例现场，不要急着删；
6. **全量稳定后**：再缩容 blue，清理旧版本资源。

## 七、五个容易踩的坑

1. **健康检查依赖下游**：`/health` 里不要串数据库、缓存、第三方接口。下游一抖，ALB 会把所有实例一起摘掉，故障反而放大。
2. **5xx 也重试**：把业务错误重试到另一个版本，会掩盖金丝雀的真实失败率。只重试连接失败。
3. **回滚不彻底**：只把权重调 0，却保留了粘性 Cookie / 长连接，部分用户仍会被粘在 v2。项目里的 `alb_canary` Cookie 会在权重为 0 时自动失效。
4. **双版本不兼容**：灰度期间 v1 / v2 同时读写同一份数据，数据库 schema、缓存结构必须向前兼容。
5. **没有按版本打标签**：监控只看整体错误率，10% 的金丝雀故障会被 90% 的正常流量淹没。必须按 `version` / `instance` 维度拆分。

## 八、总结

这次实测最值得记住的不是"0.414%"这个数字，而是三件事：

- 灰度比例要**稳定**：用平滑加权轮询，而不是随机数，才看得清真实错误率；
- 回滚要**够快**：权重热更新，第 5 秒错误率归零；
- 故障要**兜得住**：健康检查 + 同组重试，实例崩溃时客户端 0 错误。

代码已经开源，包含完整的 3 个服务实例、ALB 模拟器、6 场景压测器和一键脚本：

<https://github.com/zhoubiao188/volc-alb-canary-java-demo>

```bash
git clone https://github.com/zhoubiao188/volc-alb-canary-java-demo
cd volc-alb-canary-java-demo
./scripts/run-demo.sh
./scripts/benchmark.sh
```

如果你正在做 Spring Cloud / 微服务灰度，可以把文中的 `alb` 模块替换成火山引擎 ALB，
业务代码里的版本参数、健康检查接口和监控标签都可以直接复用。
