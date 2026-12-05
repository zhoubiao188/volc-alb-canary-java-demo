# 火山引擎 ALB + Java 双版本服务灰度发布实战

一个 v2 版本带着 5% 的 NPE 上线，全量发布会把 5% 的请求打成 500。
如果先切 10% 流量做金丝雀，整体错误率只有 **0.414%**，爆炸半径缩小约 **12 倍**；
发现问题后把权重调回 0，错误率在第 5 秒归零。

这个仓库用一个可运行的 Spring Boot 项目复现了整个过程：

- `service`：同一份 Java 服务，通过启动参数跑出 v1 / v2 多个实例；
- `alb`：七层反向代理，模拟火山引擎 ALB 的监听器、服务器组、权重转发、健康检查与同组重试；
- `benchmark`：零依赖 Java 压测器，自动跑完 6 个场景并生成 [`benchmark/result.md`](benchmark/result.md)。

## 本机实测

环境：macOS Apple Silicon / JDK 19 / 8 核，压测并发 32，业务接口固定 30 ms。

| 场景 | 总请求 | QPS | 5xx | 错误率 | P99 | 版本分布 |
|---|---:|---:|---:|---:|---:|---|
| S0 单版本基线（v1 100%） | 8,203 | 820 | 0 | 0.000% | 49 ms | v1=8,203 |
| S1 10% 金丝雀（v2 注入 5% NPE） | 10,148 | 846 | 42 | **0.414%** | 45 ms | v1=9,133, v2=1,015 |
| S2 压测中秒级回滚 | 9,798 | 817 | 15 | 0.153% | 57 ms | v1=9,470, v2=328 |
| S3 修复后的 10% 金丝雀 | 6,468 | 809 | 0 | 0.000% | 48 ms | v1=5,821, v2=647 |
| S4 全量切到 v2 | 6,734 | 842 | 0 | 0.000% | 46 ms | v2=6,734 |
| S5 运行中实例崩溃 | 14,778 | 821 | 0 | 0.000% | 49 ms | v1=14,778 |

关键结论：

- 金丝雀组自身错误率约 **4.14%**（注入 5%，抽样波动），但整体只有 **0.414%**，约为全量发布的 1/12；
- S2 第 4 秒回滚，从第 5 秒开始错误率持续为 **0**；
- S5 直接 `halt` 掉一台 v1 实例，ALB 在 **451 ms** 内把它标记为不健康（其中 300 ms 是模拟崩溃的延迟），客户端 **0 错误**；
- 整个灰度 / 回滚 / 崩溃过程中，P99 没有明显劣化（45～57 ms）。

> 说明：`alb` 是本地 Java 模拟器，用于让压测可复现；生产环境换成火山引擎 ALB，服务代码与路由语义不变。
> 本地 QPS 不代表线上容量。

## 架构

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

本地模拟时，ALB 监听在 `18100`，blue-a / blue-b / green-a 分别监听 `18181` / `18182` / `18183`。

## 模块

| 模块 | 端口 | 说明 |
| --- | --- | --- |
| `service` | 18181/18182/18183 | Spring Boot 业务服务，`--app.version`、`--app.instance`、`--app.error-rate` 可配置 |
| `alb` | 18100 | 七层代理：平滑加权轮询、健康检查、同组重试、权重热更新、统计接口 |
| `benchmark` | - | 6 场景压测器，输出 Markdown 报告 |

## 快速开始

环境要求：JDK 17+、Maven 3.8+。

```bash
# 1. 编译并启动 3 个服务实例 + ALB
./scripts/run-demo.sh

# 2. 跑完 6 个场景（约 70 秒），生成 benchmark/result.md
./scripts/benchmark.sh

# 3. 停止
./scripts/stop-demo.sh
```

也可以手动启动：

```bash
mvn -DskipTests package

java -jar service/target/service-1.0.0.jar \
  --server.port=18181 --app.version=v1 --app.instance=blue-a

java -jar service/target/service-1.0.0.jar \
  --server.port=18182 --app.version=v1 --app.instance=blue-b

java -jar service/target/service-1.0.0.jar \
  --server.port=18183 --app.version=v2 --app.instance=green-a --app.error-rate=0.05

java -jar alb/target/alb-1.0.0.jar
```

## 接口

| 接口 | 说明 |
| --- | --- |
| `GET http://127.0.0.1:18100/api/v1/quote?sku=S1001` | 经 ALB 访问业务接口 |
| `GET http://127.0.0.1:18100/__alb/weights` | 查看 blue / green 权重 |
| `POST http://127.0.0.1:18100/__alb/weights?blue=90&green=10` | 调整灰度权重 |
| `GET http://127.0.0.1:18100/__alb/upstreams` | 查看实例健康状态 |
| `GET http://127.0.0.1:18100/__alb/stats` | 按版本统计请求 / 5xx / 平均耗时 |
| `POST http://127.0.0.1:18183/admin/error-rate?rate=0.05` | 给 v2 注入 5% 的 NPE（仅演示） |
| `POST http://127.0.0.1:18182/admin/crash` | 模拟实例进程崩溃（仅演示） |

响应头会带上路由结果，便于排查：

```text
HTTP/1.1 200
X-ALB-Upstream: green-a
X-ALB-Group: green
X-ALB-Version: v2
X-ALB-Attempt: 1
```

强制路由到新版本（内部验证，不走权重）：

```bash
curl -H "X-ALB-Force: green" "http://127.0.0.1:18100/api/v1/quote?sku=S1001"
```

## 关键实现

### 1. 同一份代码，部署出两个版本

版本号、实例名都从启动参数注入，避免为了灰度维护两个分支：

```java
public QuoteController(@Value("${app.version:v1}") String version,
                       @Value("${app.instance:unknown}") String instance,
                       @Value("${app.error-rate:0.0}") double errorRate) { ... }
```

### 2. 平滑加权轮询，而不是随机 10%

随机权重在单个观察窗口里会抖动。例如真实权重 10%，100 个请求里可能只命中 4 个 v2，
你很难判断错误率是版本问题还是抽样噪声。`GroupSelector` 用 SWRR 保证比例稳定：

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

### 3. 健康检查 + 同组重试

健康检查每 1 秒请求一次 `/health`，连续 2 次失败摘除：

```java
@Scheduled(fixedDelayString = "${alb.health-interval-ms:1000}")
public void checkAll() {
    for (Upstream upstream : registry.all()) {
        // GET {baseUrl}/health，200 则 markHealthy，否则 markUnhealthy
    }
}
```

请求转发时，如果连接失败，只在**同组**内换一台实例重试，不跨版本重试：

```java
for (int attempt = 0; attempt < candidates.size(); attempt++) {
    Upstream upstream = candidates.get(attempt);
    try {
        HttpResponse<byte[]> response = forward(request, upstream);
        relay(response, upstream, attempt + 1, response);
        return;
    } catch (IOException e) {
        registry.markUnhealthy(upstream, e.getMessage());
        // 继续尝试同组下一台
    }
}
```

这一点很重要：5xx 是业务响应，必须原样透传给客户端并计入该版本的错误率；
只有连接失败才重试。否则金丝雀的真实错误率会被重试"洗掉"。

### 4. 权重热更新

```bash
# 10% 金丝雀
curl -X POST "http://127.0.0.1:18100/__alb/weights?blue=90&green=10"

# 发现问题，秒级回滚
curl -X POST "http://127.0.0.1:18100/__alb/weights?blue=100&green=0"

# 修复后全量
curl -X POST "http://127.0.0.1:18100/__alb/weights?blue=0&green=100"
```

生产环境对应火山引擎 ALB 控制台 / OpenAPI 修改转发规则中的服务器组权重。

## 接入真实火山引擎 ALB

本地 `alb` 模块只负责复现语义，生产接入步骤：

1. 在 VPC 内创建 3 台 ECS，部署同一个 `service` jar，分别监听 8080；
2. 创建**应用型负载均衡 ALB** 实例，添加 HTTP 监听器（80 / 443）；
3. 创建 `blue`、`green` 两个服务器组，后端分别填 v1 / v2 的 ECS 私网 IP + 端口；
4. 配置转发规则：默认转发到 blue；灰度期间按权重同时转发到 blue / green；
5. 健康检查路径填 `/health`，间隔 1～2 秒，不健康阈值 2 次；
6. 安全组只允许 ALB 访问 ECS 的业务端口，不要让客户端绕过 ALB 直连；
7. 通过控制台或 OpenAPI 调整两个服务器组的权重，完成 1% → 10% → 50% → 100% 放量。

> ALB 的具体菜单名称与 OpenAPI 参数以火山引擎控制台和官方文档为准；
> 本仓库的重点是把"权重灰度 + 健康检查 + 同组重试"的语义用 Java 跑通、压出数据。

## 灰度发布 SOP

1. **部署 green，权重 0**：先确认新版本能启动、健康检查通过，但不接真实流量；
2. **内部验证**：用 `X-ALB-Force: green` 或测试账号强制路由，跑核心用例；
3. **1%～10% 金丝雀**：观察 5～10 分钟，重点看按版本拆分的错误率、P99、CPU、GC、日志；
4. **逐步放量**：30% → 50% → 100%，每一步都保留回滚窗口；
5. **异常回滚**：权重立即调回 0，保留 green 实例现场，不要急着删；
6. **全量稳定后**：再缩容 blue，清理旧版本资源。

## 五个容易踩的坑

1. **健康检查依赖下游**：`/health` 里不要串数据库、缓存、第三方接口，否则下游一抖，ALB 会把所有实例一起摘掉；
2. **5xx 也重试**：把业务错误重试到另一个版本，会掩盖金丝雀的真实失败率；
3. **回滚不彻底**：只把权重调 0，却保留了粘性 Cookie / 长连接，部分用户仍会被粘在 v2；
4. **双版本不兼容**：灰度期间 v1 / v2 同时读写同一份数据，数据库 schema、缓存结构必须向前兼容；
5. **没有按版本打标签**：监控只看整体错误率，10% 的金丝雀故障会被 90% 的正常流量淹没，必须按 `version` / `instance` 维度拆分。

## License

[MIT](LICENSE)
