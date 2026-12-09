# 星枢 MCP Gateway · Xingshu MCP Gateway

> [!WARNING]
> **生产部署必读**：未显式指定 profile 时默认以 `dev` 启动，`dev` 内置仅供本地体验的默认值（网关内部令牌 `MCP_GATEWAY_INTERNAL_TOKEN` 等）。
> 上线前必须设置 `SPRING_PROFILES_ACTIVE=prod` 并通过环境变量注入 `MCP_GATEWAY_INTERNAL_TOKEN`——缺失时 `SecurityStartupGuard` 会直接拒绝启动。详见 [快速开始](#快速开始)。

<p align="center">
  <b>把存量 HTTP 接口变成 Agent 可调用的 MCP 工具，运行期免重启生效，内置调用指标与自愈对账。</b>
</p>

<p align="center">
  <img alt="Java" src="https://img.shields.io/badge/Java-17-orange?logo=openjdk&logoColor=white">
  <img alt="Spring Boot" src="https://img.shields.io/badge/Spring%20Boot-4.2-6DB33F?logo=springboot&logoColor=white">
  <img alt="Spring AI" src="https://img.shields.io/badge/Spring%20AI-2.1-6DB33F">
  <img alt="Nacos" src="https://img.shields.io/badge/Nacos-3.x-2D7FF9">
  <img alt="MCP" src="https://img.shields.io/badge/MCP-2025--06--18-7C3AED">
  <img alt="License" src="https://img.shields.io/badge/License-Apache%202.0-blue">
  <img alt="CI" src="https://github.com/importSXY/xingshu-gateway/actions/workflows/ci.yml/badge.svg">
</p>

<p align="center">
  <b>仓库</b>：<a href="https://github.com/importSXY/xingshu-gateway">xingshu-gateway</a>（本仓库）·
  <a href="https://github.com/importSXY/xingshu-admin">xingshu-admin</a>（配套管理平台）
</p>

---

## 目录

- [这是什么](#这是什么)
- [核心能力](#核心能力)
- [架构总览](#架构总览)
- [一个工具被调用的完整链路](#一个工具被调用的完整链路)
- [多虚拟 MCP Server](#多虚拟-mcp-server)
- [服务清单热更新](#服务清单热更新)
- [工具自愈对账](#工具自愈对账)
- [内置指标](#内置指标)
- [快速开始](#快速开始)
- [配置参考](#配置参考)
- [HTTP 端点](#http-端点)
- [工程约定](#工程约定)
- [与上游库的差异](#与上游库的差异)
- [常见问题](#常见问题)

---

## 这是什么

**星枢 MCP Gateway** 是一个面向企业存量系统的 MCP 网关。

在 AI Agent 生态里，MCP（Model Context Protocol，模型上下文协议）是 Agent 与外部工具通信的标准协议。但绝大多数企业已有资产是 **HTTP REST 接口**，不可能为了接入 Agent 全部重写一遍。

这个网关解决的就是这段落差：

```mermaid
flowchart LR
    A["AI Agent<br/>Claude / IDE / 自研客户端"] -->|"MCP over HTTP<br/>streamable"| G["星枢 MCP Gateway"]
    G -->|"Nacos 服务发现"| N["Nacos 3<br/>MCP Registry"]
    G -->|"HTTP / HTTPS / MCP<br/>实际业务调用"| B["存量业务服务<br/>订单 / 用户 / 风控 ..."]

    style G fill:#7C3AED,color:#fff
    style N fill:#2D7FF9,color:#fff
```

- 业务接口的**元数据**（服务声明、工具定义、参数 Schema、协议转化模版）登记在 **Nacos 3 MCP Registry**；
- 网关从 Nacos 拉取这些声明，把每个 HTTP 接口映射成 MCP 工具，通过 **Streamable HTTP** 暴露给 Agent；
- Agent 调用工具时，网关按协议转化模版构造真实 HTTP 请求，回填响应。

网关本身**不存储业务配置**，也不做长期数据落地：它是一层无状态的协议转换与执行面。配置面由配套的 [星枢 MCP 管理平台](https://github.com/importSXY/xingshu-admin) 提供。

> **控制面与数据面解耦**：管理平台故障不影响已生效的 MCP 调用链路。

---

## 核心能力

| 能力 | 说明 |
|---|---|
| 🔌 **多协议出站** | 上游支持 `http` / `https` / `mcp-sse` / `mcp-streamable`，同一网关聚合异构工具 |
| 🧩 **多虚拟 MCP Server** | 一个进程内按分组暴露多个独立端点（`/mcp`、`/mcp/finance`…），互不干扰 |
| ♻️ **服务清单热更新** | 监听 Nacos 配置，增删服务与工具**免重启**生效 |
| 🩺 **工具自愈对账** | 以 Nacos 期望状态为准周期性校正运行时，兜住上游 watcher 的缓存缺陷 |
| 📊 **内置调用指标** | 每工具调用量 / 成功率 / 平均与最大耗时 / 最近 200 条调用样本，纯内存不落库 |
| 🔐 **双鉴权面** | 出站支持 OAuth2 客户端凭证；内部端点用共享令牌隔离 |
| 🌐 **可插拔传输** | 基于 Spring AI MCP Server，Streamable HTTP（MCP 2025-06-18） |

---

## 架构总览

```mermaid
flowchart TB
    subgraph control["控制面（可选，独立部署）"]
        WEB["管理前端<br/>Vue 3"]
        ADMIN["管理后端<br/>Spring Boot"]
        WEB --> ADMIN
    end

    subgraph registry["注册中心"]
        NACOS[("Nacos 3<br/>MCP Registry + Config")]
    end

    subgraph gw["数据面 · 星枢 MCP Gateway"]
        direction TB
        LISTEN["DynamicServiceListRefresher<br/>清单监听"]
        MGR["DynamicMcpServerManager<br/>分组编排 / 路由"]
        subgraph groups["虚拟 MCP Server 分组"]
            G1["GroupServer default<br/>/mcp"]
            G2["GroupServer finance<br/>/mcp/finance"]
        end
        TM["InstrumentedSyncToolManager<br/>指标探针"]
        REC["GatewayToolReconciler<br/>自愈对账"]
        MET["GatewayMetricsRegistry<br/>内存指标"]
        API["GatewayInternalController<br/>/internal/gateway/**"]
    end

    AGENT["AI Agent"]
    BIZ["存量业务服务"]

    ADMIN -->|"1. 写服务/工具声明"| NACOS
    ADMIN -->|"2. 发布服务清单"| NACOS
    NACOS -->|"3. 配置变更推送"| LISTEN
    LISTEN --> MGR
    MGR --> G1 & G2
    G1 & G2 --> TM
    TM --> MET
    REC --> TM
    NACOS -.->|"拉取工具声明"| TM

    AGENT -->|"MCP 调用"| G1
    AGENT -->|"MCP 调用"| G2
    G1 & G2 -->|"HTTP 调用"| BIZ

    ADMIN -->|"轮询指标 / 状态"| API
    API --> MET

    style gw fill:#f5f3ff,stroke:#7C3AED
    style control fill:#eff6ff,stroke:#2D7FF9
```

**模块职责**

| 包 | 关键类 | 职责 |
|---|---|---|
| `multi` | `DynamicMcpServerManager` | 按清单增删分组、维护端点索引、请求路由 |
| `multi` | `GroupServer` | 单个虚拟 Server 的生命周期：传输层 + `McpSyncServer` + watcher |
| `multi` | `GatewayServerSpec` | 分组的期望定义（record，`sameShape` 判定是否需重建） |
| `metrics` | `InstrumentedSyncToolManager` | 替换上游工具管理器，包装回调以采集指标 |
| `metrics` | `GatewayMetricsRegistry` | 内存环形样本 + 聚合计算 |
| `internal` | `DynamicServiceListRefresher` | 监听 Nacos 服务清单并驱动收敛 |
| `internal` | `GatewayToolReconciler` | 周期性以期望状态对账 |
| `internal` | `GatewayInternalController` | 只读内省端点，供管理端轮询 |
| `config` | `SpringBeanUtilsConfiguration` | 早期初始化上游静态上下文（见[差异说明](#与上游库的差异)） |

---

## 一个工具被调用的完整链路

Agent 看不到 HTTP 接口，它只看到工具。下面是一次 `tools/call` 的完整时序：

```mermaid
sequenceDiagram
    autonumber
    participant A as AI Agent
    participant T as Streamable 传输层
    participant G as GroupServer
    participant C as InstrumentedToolCallback
    participant U as NacosMcpGatewayToolCallback
    participant B as 业务服务

    A->>T: POST /mcp  tools/call {name, arguments}
    T->>G: 反序列化为 CallToolRequest
    G->>C: 分派到已注册的工具回调
    C->>C: 记录开始时间
    C->>U: 透传原始调用语义
    U->>U: 按 requestTemplate 渲染 URL / Header / Body
    U->>B: HTTP 请求（Nacos 服务发现选实例）
    B-->>U: 业务响应
    U->>U: 按 responseTemplate 改写响应
    U-->>C: 文本结果
    C->>C: 计算耗时、成功/失败
    C-->>T: CallToolResult
    T-->>A: 结果（SSE / JSON）
    C->>C: 写入 GatewayMetricsRegistry
```

**关键设计**：指标采集通过**装饰器**（`InstrumentedToolCallback`）横切，不侵入上游协议转换逻辑，因此上游升级时无需改动指标代码。

---

## 多虚拟 MCP Server

一个网关进程可以对外提供**多个逻辑 MCP Server**，每个分组拥有独立端点、独立 `serverInfo`、独立工具集合。

这么做解决三个现实问题：

1. **按域隔离**：财务 Agent 不应该看到风控工具，避免上下文污染与越权调用；
2. **客户端兼容**：不同团队各自配置自己的 `serverName`，不互相影响；
3. **灰度与迁移**：新老工具集可以并行存在不同分组。

```mermaid
flowchart LR
    subgraph gw["单进程 · 18080"]
        direction TB
        R["DynamicMcpServerManager<br/>端点索引 O(1)"]
        D["default<br/>/mcp"]
        F["finance<br/>/mcp/finance"]
        H["hello<br/>/mcp/hello"]
        R --> D & F & H
    end
    A1["通用 Agent"] -->|/mcp| D
    A2["财务 Agent"] -->|/mcp/finance| F
    A3["联调 Agent"] -->|/mcp/hello| H
```

**收敛策略**（`DynamicMcpServerManager#reconcile`）：

| 变更类型 | 处理方式 |
|---|---|
| 端点 / `serverName` / `serverVersion` 变化 | **重建**分组（`sameShape` 为 false） |
| 仅服务清单变化 | **原地更新**，watcher 增量增删工具，随后自愈对账补齐 |
| 分组从清单移除 | 异步关闭，避免阻塞清单监听线程 |
| 端点重复 | 前置校验拦截，跳过冲突分组并记 ERROR |

路由不靠遍历：`endpointIndex` 是「路径 → 分组」的 `ConcurrentHashMap`，一次哈希命中；未命中才退回线性扫描兜底（用于端点更新的瞬时窗口与未来通配场景）。

---

## 服务清单热更新

网关**不读配置文件里的服务列表**，而是监听 Nacos 配置。管理端全量发布，网关收到推送后收敛。

配置坐标默认 `mcp-gateway-service-list.json` / group `mcp-gateway`。

**清单契约**（两种形态都兼容）：

```jsonc
// 多 Server（新）
{
  "serviceNames": ["order-service", "user-service"],
  "servers": [
    { "name": "finance", "endpoint": "/mcp/finance", "serverName": "xingshu-finance",
      "serverVersion": "1.0.0", "serviceNames": ["order-service"] }
  ]
}

// 单 Server（旧格式，自动映射为 default 组，端点 /mcp）
{ "serviceNames": ["order-service"] }
```

```mermaid
stateDiagram-v2
    [*] --> 监听注册
    监听注册 --> 回读配置: addListener 成功
    监听注册 --> 重试等待: 注册失败
    重试等待 --> 监听注册: 10s 后重试
    回读配置 --> 解析校验
    解析校验 --> 应用清单: 合法
    解析校验 --> 保留原状: 非法 + 记日志
    应用清单 --> 收敛分组
    收敛分组 --> 监听注册: 等待下一次推送
```

工程细节：

- **先注册监听、后回读**：即使首次 `getConfig` 超时，后续变更仍能收到推送；
- **30s 周期回读**兜底，防止推送丢失导致长期不一致；
- 清单非法时**保留原状态**而非清空，避免一次错误发布打挂全部工具。

---

## 工具自愈对账

上游 `NacosMcpGatewayToolsWatcher` 有两个会导致「工具永久丢失」的缺陷：

1. **先写缓存、后应用变更** —— 应用阶段抛异常后，下一轮轮询因缓存命中而跳过该服务，直到进程重启；
2. **`serviceNames` 为空时直接 return** —— 不做下线清理，残留工具会一直存在。

`GatewayToolReconciler` 以「Nacos 中的期望状态」为准，周期性对账运行时状态：

```mermaid
flowchart TD
    A["每 300s 触发"] --> B["遍历活跃分组"]
    B --> C{"本组已下线服务的工具?"}
    C -->|有| D["摘除"]
    C -->|无| E["逐个在线服务对账"]
    E --> F["拉取 Nacos 服务详情"]
    F --> G["计算期望工具集合"]
    G --> H{"已注册?"}
    H -->|否| I["补齐缺失工具"]
    H -->|是| J["保留"]
    G --> K{"注册表有多余工具?"}
    K -->|是| D
    K -->|否| L["收敛完成"]
```

对账是**幂等**的，与上游增量更新可共存；只处理归属本分组的工具，避免跨组误删。间隔由 `reconcile-interval-seconds` 配置，`≤0` 关闭。

---

## 内置指标

工具调用指标在网关内存中聚合，管理平台定时拉取，**不落库、不留存历史**——这是刻意的取舍：网关保持无状态，横向扩容无需考虑指标一致性。

每个工具的指标包含：

| 字段 | 含义 |
|---|---|
| `total` | 累计调用次数 |
| `success` / `fail` | 成功 / 失败次数 |
| `avgLatencyMs` | 平均耗时 |
| `maxLatencyMs` | 最大耗时 |
| `lastCallTime` | 最近一次调用时间（ISO-8601） |
| `lastError` | 最近一次错误摘要（截断 500 字符） |
| `samples` | 最近 200 条调用样本（时间、耗时、成败、错误） |

指标命名遵循 `{service}_tools_{tool}`，服务维度由前缀规则在管理端推导，网关不额外维护服务级聚合。

---

## 快速开始

### 前置条件

| 组件 | 版本 | 说明 |
|---|---|---|
| JDK | 17+ | 编译目标 17 |
| Maven | 3.6+ | |
| Nacos | 3.x（建议 ≥ 3.1.0） | MCP Registry + 配置中心 |

### 1. 准备 Nacos 数据

在 Nacos 中登记至少一个 MCP 服务（服务声明 + 工具定义 + 协议转化模版），并确保其绑定的后端服务已注册到 Nacos 服务发现。

> 手工维护 Nacos 控制台繁琐且易错，生产环境建议使用配套的 [星枢 MCP 管理平台](https://github.com/importSXY/xingshu-admin) 通过界面完成。

### 2. 配置并启动

```bash
cd xingshu-gateway

export NACOS_SERVER_ADDR=127.0.0.1:8848
export NACOS_USERNAME=nacos
export NACOS_PASSWORD=nacos
export MCP_GATEWAY_INTERNAL_TOKEN=dev-internal-token

mvn spring-boot:run
```

Windows PowerShell：

```powershell
$env:NACOS_SERVER_ADDR="127.0.0.1:8848"
$env:NACOS_USERNAME="nacos"
$env:NACOS_PASSWORD="nacos"
$env:MCP_GATEWAY_INTERNAL_TOKEN="dev-internal-token"
mvn spring-boot:run
```

### 3. 验证

```bash
# 健康检查
curl http://localhost:18080/mcp/health

# 当前生效的分组
curl -H "X-Internal-Token: dev-internal-token" \
     http://localhost:18080/internal/gateway/servers

# 当前已注册工具（运行时真实状态）
curl -H "X-Internal-Token: dev-internal-token" \
     http://localhost:18080/internal/gateway/tools
```

MCP 客户端连接地址：

```
http://<host>:18080/mcp            # default 分组
http://<host>:18080/mcp/{group}    # 其他分组
```

### 4. 打包

```bash
mvn clean package -DskipTests
java -jar target/xingshu-gateway-1.0.0.jar --spring.profiles.active=prod
```

### 5. Docker

仓库内置多阶段构建的 `Dockerfile`（Maven 构建 → JRE 运行，非 root 用户，含健康检查）。

```bash
# 构建
docker build -t xingshu/mcp-gateway:1.0.0 .

# 运行
docker run -d --name mcp-gateway \
  -p 18080:18080 \
  -e NACOS_SERVER_ADDR=192.168.1.10:8848 \
  -e NACOS_USERNAME=nacos \
  -e NACOS_PASSWORD=nacos \
  -e MCP_GATEWAY_INTERNAL_TOKEN=change-me \
  xingshu/mcp-gateway:1.0.0
```

镜像约定：

| 项 | 值 |
|---|---|
| 基础镜像 | `maven:3.9-eclipse-temurin-17`（构建）/ `eclipse-temurin:17-jre-jammy`（运行） |
| 端口 | `18080`，可用 `-e SERVER_PORT=xxxx` 覆盖 |
| 用户 | `app`（UID 10001，非 root） |
| 时区 | `Asia/Shanghai` |
| 健康检查 | `GET /mcp/health` |
| JVM 调优 | `-e JAVA_OPTS="-Xmx1g"`，默认 `-XX:MaxRAMPercentage=75.0` |

容器内改端口时记得同步 `-p` 映射：

```bash
docker run -d -p 18081:18081 -e SERVER_PORT=18081 ...
```

### 6. Docker Compose 一键栈

`docker-compose.yml` 会同时拉起 **Nacos 3 + Redis + 网关**，无需手工准备中间件：

```bash
cp .env.compose.example .env     # 按需改端口与密码
docker compose up -d --build
```

启动后：

| 入口 | 地址 |
|---|---|
| Nacos 控制台 | http://localhost:8080 |
| Nacos 服务端 | http://localhost:8848/nacos |
| 网关 MCP 端点 | http://localhost:18080/mcp |
| 网关健康检查 | http://localhost:18080/mcp/health |
| Redis | redis://localhost:6379（仅本地调试用） |

Redis 只服务 **rpm 限流**（密钥级 + 分组级固定窗口）：连不上时按 fail-open 放行，MCP 调用照常，但限流会静默失效并周期性打印 `[ratelimit]` 告警。相关环境变量：`REDIS_HOST`（compose 内为 `redis`）、`REDIS_PORT`、`MCP_GATEWAY_RATE_LIMIT_ENABLED`。

网络名为 `xingshu-net`，管理平台仓库的 compose 会加入同一张网络，直接以服务名 `nacos:8848` 访问。

#### Nacos 3 官方镜像的强制参数

镜像 `nacos/nacos-server` 的启动脚本会在参数缺失时直接 `exit 255`，这三项**必须**提供：

| 变量 | 约束 | 说明 |
|---|---|---|
| `NACOS_AUTH_TOKEN` | 合法 Base64，解码后 **≥ 32 字节** | JWT 签发密钥。不是登录返回的 accessToken，而是部署级独立密钥 |
| `NACOS_AUTH_IDENTITY_KEY` | 非空 | 服务端之间 Inner API 的身份标识 Key |
| `NACOS_AUTH_IDENTITY_VALUE` | 非空 | 服务端之间 Inner API 的身份标识 Value |

生成 token：

```bash
# Linux / macOS
head -c 32 /dev/urandom | base64
```

```powershell
# PowerShell
[Convert]::ToBase64String((1..32 | ForEach-Object { Get-Random -Max 256 }))
```

#### Nacos 3 的端口分工

Nacos 3 把控制台从主端口拆了出来，这是升级时最容易踩的坑：

| 端口 | 用途 | 说明 |
|---|---|---|
| `8848` | 主 HTTP API | contextPath `/nacos`；也是 gRPC 的基准端口 |
| `9848` | gRPC 客户端 | 固定为 `8848 + 1000`，`nacos-client` 走这里 |
| `8080` | 控制台 | 前端页面 + `/v3/console/**` API |
| `9080` | AI Registry 适配器 | 仅在 `NACOS_AI_REGISTRY_ENABLED=true` 时监听 |

**本项目不需要开启 9080。** 网关读写 MCP 元数据走的是控制台的 `/v3/console/ai/mcp` 接口（核心能力），而 `NACOS_AI_REGISTRY_ENABLED` 开启的是面向社区的 MCP Registry 协议适配器，会额外占用端口、暴露另一套协议形态。两者不要混淆。

#### 首次启动需要初始化 Nacos 管理员密码

Nacos 3 默认开启鉴权（`nacos.core.auth.enabled=true`）。首次访问控制台会要求为 `nacos` 用户设置密码：

1. 打开 http://localhost:8080，按提示初始化 `nacos` 用户密码；
2. 若设置的不是默认 `nacos`，同步修改 `.env` 里的 `NACOS_PASSWORD`；
3. 重启网关让新密码生效。

本地纯体验可以关闭鉴权，跳过这一步：

```bash
# .env：Nacos 与网关都要放开
NACOS_AUTH_ENABLE=false
```

> 关闭鉴权仅限本机开发，任何对外暴露环境的都必须开启。Nacos 官方也明确建议生产部署集群模式并开启鉴权。

#### Nacos 使用 MySQL 存储

单机模式默认用内置 Derby，数据落在 `nacos-data` 卷，零配置。生产建议外置 MySQL，配置片段见 `docker-compose.yml` 文件末尾的注释块。

注意 **3.x 的 schema 与 2.x 不兼容**，必须导入与镜像版本严格对应的 `mysql-schema.sql`。

---

## 配置参考

全部配置项位于 `application.yml`，敏感值通过环境变量注入。

### 服务端口

| 环境变量 | 默认 | 说明 |
|---|---|---|
| `SERVER_PORT` | `18080` | 监听端口。默认 18080 是为避开 Nacos 控制台的 8080；同一台机器上两者端口不可冲突 |

### 服务清单与分组

| 配置项 | 默认 | 说明 |
|---|---|---|
| `xingshu.mcp.gateway.service-list.data-id` | `mcp-gateway-service-list.json` | 清单配置 dataId |
| `xingshu.mcp.gateway.service-list.group` | `mcp-gateway` | 清单配置 group |
| `xingshu.mcp.gateway.service-list.trigger-immediate` | `true` | false 时仅更新清单、等轮询生效 |
| `xingshu.mcp.gateway.service-list.reconcile-interval-seconds` | `300` | 自愈对账间隔，`≤0` 关闭 |
| `xingshu.mcp.gateway.multi-server.default-endpoint` | `/mcp` | 旧格式清单的默认端点 |
| `xingshu.mcp.gateway.multi-server.default-server-name` | `xingshu-mcp-gateway` | 默认组 `serverInfo.name` |
| `xingshu.mcp.gateway.multi-server.default-server-version` | `1.0.0` | 默认组 `serverInfo.version` |

### 鉴权与安全

| 环境变量 | 说明 |
|---|---|
| `MCP_GATEWAY_INTERNAL_TOKEN` | `/internal/gateway/**` 共享令牌，**必须与管理端一致**；未配置则内部端点全部 401 |
| `MCP_GATEWAY_OAUTH_ENABLED` | 出站 OAuth2 开关，默认 `false` |
| `MCP_GATEWAY_OAUTH_CLIENT_ID` / `_SECRET` / `_TOKEN_URI` / `_SCOPE` | 客户端凭证模式参数；`enabled=true` 时必填，否则启动即校验失败 |
| `CORS_ALLOWED_ORIGINS` | 允许的前端来源，逗号分隔 |

出站 OAuth 的作用范围是 **WebClient 建连的通道**（`http`/`https` 工具与 streamable 后端），`mcp-sse` 后端不生效。

**内部令牌直通（管理面调试通道）**：`/mcp/**` 在**未携带 API Key** 时，若 `X-Internal-Token`
与 `xingshu.mcp.gateway.internal-token` 一致，则直接放行。这类请求按管理面行为处理：

- 不校验租户密钥与分组授权（分组维度传什么都放行）；
- 不占用 Key 的 RPM 与分组限流额度；
- 不写 `gateway_call_logs` 调用明细，不计入消费端统计。

用于管理端「在线调试」按分组端点逐个 `tools/list` / `tools/call`，避免为每个分组单独签发
API Key。若请求同时带了 API Key，则仍按 API Key 正常校验（错误的 Key 不会被内部令牌救回）。

### 关键说明

```yaml
spring:
  ai:
    mcp:
      server:
        enabled: false        # 关闭 Spring AI 单 Server 自动装配
    alibaba:
      mcp:
        gateway:
          enabled: false      # 关闭官方单 Server 网关装配
```

两个 `false` 是**刻意**的：本项目用 `DynamicMcpServerManager` 自建多 Server 运行时，若开启会额外暴露一个不受清单控制的固定 `/mcp` 单例 Server。详见[与上游库的差异](#与上游库的差异)。

---

## HTTP 端点

### 对外（MCP 数据面）

| 方法与路径 | 说明 |
|---|---|
| `POST /mcp` | default 分组的 Streamable HTTP 端点 |
| `POST /mcp/{group}` | 其他分组的端点 |
| `GET /mcp/health` | 健康检查（`status` / `mcp.serverName` / `version`） |
| `GET /mcp/info` | 网关基本信息 |

MCP 端点要求请求头 `Accept: application/json, text/event-stream`。

鉴权（`xingshu.mcp.gateway.authz.enabled=true`）下，客户端需带 `Authorization: Bearer xs_live_xxx`；
管理端调试通道则带 `X-Internal-Token` 直通，详见上一节。

### 内部（只读内省）

全部需要 `X-Internal-Token` 请求头，供管理平台轮询。

| 方法与路径 | 返回 |
|---|---|
| `GET /internal/gateway/service-list` | 服务清单生效状态（来源、时间、分组数） |
| `GET /internal/gateway/servers` | 当前分组快照（端点、`serverInfo`、服务列表、工具数） |
| `GET /internal/gateway/tools` | 已注册工具清单（运行时真实状态） |
| `GET /internal/gateway/metrics` | 工具级全量聚合指标 |
| `GET /internal/gateway/metrics/{toolName}` | 单工具聚合 + 最近 200 条样本 |

> `/tools` 取数来自 `GatewayToolRegistry` 而非 `McpSyncServer#listTools()`：后者内部是 `Mono.block()`，在 reactor 事件循环线程上调用会抛 `IllegalStateException`。

---

## 工程约定

| 约定 | 说明 |
|---|---|
| **响应式栈** | WebFlux + Netty，禁止在事件循环线程上阻塞调用 |
| **工具命名** | `{service}_tools_{tool}`，指标与管理端按此规则反解服务名 |
| **配置外置** | 仓库内不保存真实凭据、内网地址、内部服务名 |
| **优雅关闭** | 分组关闭异步执行，`@PreDestroy` 统一回收 |
| **测试隔离** | 单元测试不依赖外部 Nacos，用 Mock 替代 |

---

## 与上游库的差异

本项目基于 [Spring AI Alibaba MCP Gateway](https://github.com/alibaba/spring-ai-alibaba) 2.1.0.1 构建，但为实现「多 Server + 热更新 + 可观测」做了几处必要的差异化处理。记录在此，便于后续升级时对照。

| # | 上游行为 | 本项目处理 | 原因 |
|---|---|---|---|
| 1 | 单 Server 自动装配，端点固定 | 关闭官方装配，`DynamicMcpServerManager` 自建多 Server | 需要多分组隔离与动态端点 |
| 2 | `service-names` 只在启动时读取 | 监听 Nacos 服务清单配置，热更新 | 免重启增删服务 |
| 3 | `serviceDetailInfoCache` 先写后应用，失败后长期跳过 | `GatewayToolReconciler` 周期性对账补齐 | 避免工具永久丢失 |
| 4 | `removeTool` 被调用两次，第二次必抛异常并打断清理 | 收敛为幂等成功 | 上游缺陷不产生副作用 |
| 5 | `SpringBeanUtils` 静态上下文仅由官方自动装配写入 | `SpringBeanUtilsConfiguration` 以 `BeanFactoryPostProcessor` 提前注入 | 官方装配全部关闭后，静态上下文为空会导致回调构造失败 |
| 6 | 指标需自行埋点 | `InstrumentedToolCallback` 装饰器横切采集 | 不侵入协议转换逻辑 |

第 5 条值得单独说明：上游 `NacosMcpGatewayToolCallback` 的构造函数强依赖 `SpringBeanUtils.getBean(...)`，而该静态上下文只由两个官方自动装配写入。本项目把两个开关都设为 `false` 后，静态上下文恒为 `null`，表现为**启动时工具静默加载失败、运行期更新时报 `ApplicationContext has not been initialized`**。`SpringBeanUtilsConfiguration` 用 `BeanFactoryPostProcessor` 的早期实例化时机解决，且不依赖任何开关。

---

## 常见问题

<details>
<summary><b>启动后 <code>/internal/gateway/**</code> 返回 401</b></summary>

`MCP_GATEWAY_INTERNAL_TOKEN` 未配置或与管理端不一致。该令牌为空时网关**拒绝所有内部端点访问**（fail-closed），并在日志中告警。
</details>

<details>
<summary><b>清单已发布，但工具没变化</b></summary>

按顺序排查：

1. `GET /internal/gateway/service-list` 看清单是否已生效（来源、时间）；
2. `GET /internal/gateway/tools` 看工具是否已注册；
3. 若清单生效但工具缺失，等待一个对账周期（默认 300s），或调小 `reconcile-interval-seconds`；
4. 检查 Nacos 中该服务的 `toolsMeta` 是否将工具标记为 `enabled=false`。
</details>

<details>
<summary><b>更新服务时报 <code>ApplicationContext has not been initialized</code></b></summary>

见[与上游库的差异](#与上游库的差异)第 5 条。确认 `SpringBeanUtilsConfiguration` 存在且未被排除。
</details>

<details>
<summary><b>能否不用 Nacos？</b></summary>

可以。工具注册表抽象为 `McpGatewayToolManager`，服务发现通过 `NacosMcpOperationService` 注入。替换为其他注册中心需要实现对应的服务详情查询能力——本仓库目前只提供 Nacos 实现。
</details>

<details>
<summary><b>指标为什么不做持久化？</b></summary>

网关定位为无状态数据面，横向扩容时无需处理指标合并与一致性问题。需要历史数据时，由管理平台在拉取侧落地。
</details>

---

## 安全默认值

本项目采用 dev / prod 双 profile：

- **dev（默认）**：内置弱令牌以便一键体验，启动时打印醒目安全告警；
- **prod**：`MCP_GATEWAY_INTERNAL_TOKEN`、`NACOS_USERNAME`、`NACOS_PASSWORD` 缺失或仍为默认值时**拒绝启动**，`CORS_ALLOWED_ORIGINS` 含 `*` 同样拒绝。

生产部署请先阅读 [SECURITY.md](SECURITY.md)，设置 `SPRING_PROFILES_ACTIVE=prod` 并注入真实密钥。

## 许可证

[Apache License 2.0](LICENSE)

第三方组件声明见 [NOTICE](NOTICE)。
