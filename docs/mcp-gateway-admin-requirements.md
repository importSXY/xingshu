# 业务 MCP 网关管理系统 —— 可行性分析与需求文档

| 项目 | 内容 |
|---|---|
| 文档版本 | v1.1（草案，R1/R3 已闭环） |
| 日期 | 2026-09-20 |
| 状态 | 待评审 |
| 关联项目 | mcp-gateway（Spring AI Alibaba MCP Gateway） |

---

## 1. 背景与现状

### 1.1 现状

现有 `mcp-gateway` 基于 **Spring AI Alibaba MCP Gateway**（`spring-ai-alibaba-mcp-gateway` 1.1.2.3）搭建，以 SSE 协议对外暴露 MCP Server（`:8080/sse`），将注册在 Nacos 中的存量业务 HTTP 接口动态转化为 MCP 工具，供 Agent 调用。当前链路已跑通：

```
Agent Client --(SSE/MCP)--> mcp-gateway --(HTTP)--> 存量业务服务（Nacos 服务发现）
```

> ✅ **2026-09-20 更新**：Nacos 3.x 环境已搭建完成，网关与 Nacos 3 MCP Registry 的交互链路已调通（配置项 `use-high-version-api: false` 实际不生效，网关已在 Nacos 3 原生路径上运行）。

### 1.2 痛点

1. **MCP 元数据配置依赖 Nacos 控制台手工操作**：MCP 服务声明、Tool 定义、协议转化配置均需在 Nacos 控制台逐个维护，效率低、易出错。
2. **网关服务清单硬编码**：`spring.ai.alibaba.mcp.gateway.nacos.service-names` 散落在 `application.yml` / `application-test.yml` / `application-prod.yml` 中，新增/下线服务需改配置并重启网关，无统一视图。
3. **无自助验证手段**：接口接入后无法在平台内直接调试工具调用，需借助外部 MCP Client。
4. **无运行态可见性**：服务/工具在线状态、实时调用情况不可见。

### 1.3 目标

建设一个**界面化的业务 MCP 网关管理系统**，封装 Nacos 3 MCP Registry 配置与 MCP Gateway 配置，实现 MCP 服务与接口的可视化管理、动态生效、在线调试与实时监控。网关本体保持纯净。

---

## 2. 已确认的关键决策

| # | 决策项 | 结论 |
|---|---|---|
| D1 | Nacos 版本 | **Nacos 3.x**，使用 AI Registry / MCP Registry 原生能力 |
| D2 | 功能范围 | **全功能平台**：配置管理 + 动态生效（免重启）+ 在线调试 + 实时监控 |
| D3 | 接口录入 | **YApi API 直连为主**（拉取接口列表后勾选部分导入）+ 手动录入为辅 |
| D4 | 部署形态 | **独立管理服务**：前后端分离（Vue/React + Spring Boot），网关保持纯净 |
| D5 | 多环境 | **每环境独立部署**一套管理平台，环境间互不影响 |
| D6 | 权限 | **登录认证 + 角色**（管理员 / 开发者 / 只读），操作留痕审计 |
| D7 | 监控深度 | **实时监控**：服务/工具在线状态、实时调用情况，不做长期存储 |

---

## 3. 可行性分析

### 3.1 总体架构可行性

系统分为四个部分，各部分均有成熟技术支撑，**整体可行**：

```
┌──────────────┐   ┌─────────────────────────────┐
│  Admin 前端  │   │      MCP Gateway（纯净）      │
│  (Vue/React) │   │  spring-ai-alibaba-mcp-gateway │
└──────┬───────┘   │  + 自研扩展：动态服务清单监听   │
       │ HTTP      │  + 自研扩展：实时调用埋点      │
       ▼           └───────┬───────────┬──────────┘
┌──────────────┐           │ MCP(SSE)  │ HTTP 调用
│  Admin 后端  │           ▼           ▼
│ (Spring Boot)│      Agent Client   存量业务服务
└──┬───┬───┬───┘
   │   │   │
   ▼   ▼   ▼
 Nacos  YApi  MySQL
 OpenAPI API  (元数据/用户/审计)
 (MCP注册中心)
```

### 3.2 分项可行性

| 能力 | 技术路径 | 可行性 |
|---|---|---|
| MCP 服务/工具配置的界面化管理 | Nacos 3 官方《控制台 API》已明确提供 MCP 管理端点（`/v3/console/ai/mcp` 增删改查/列表/批量导入），Admin 后端封装该 API 完成服务声明、Tool 定义、版本与发布的 CRUD，替代人工控制台操作（API 清单见附录 8.4.1） | ✅ 可行（官方 API 已确认） |
| 工具配置变更动态生效 | `spring-ai-alibaba-mcp-gateway` 已内置对 Nacos 配置的监听，工具定义变更可热更新到运行中的网关 | ✅ 可行（现有能力） |
| 服务清单（service-names）动态生效 | OSS 组件在**启动时**读取静态 `service-names` 列表。需在网关侧自研扩展：将服务清单迁移到 Nacos 配置，网关监听该配置并动态增删订阅 | ⚠️ 可行但需自研（见 R2） |
| Nacos 3 原生能力接入 | Nacos 3.x 环境已就绪，网关与 Nacos 3 MCP Registry 链路已调通（`use-high-version-api: false` 实际不生效） | ✅ 已验证（R1 闭环） |
| YApi 直连导入 | YApi 开放 API（项目 token 鉴权）支持拉取接口菜单与接口详情，可映射为 Tool 入参 Schema 与协议转化配置 | ✅ 可行 |
| 在线调试 | Admin 后端内嵌 MCP Client（MCP Java SDK / Spring AI MCP Client），连接网关 SSE 端点，执行 tools/list 与 tools/call | ✅ 可行 |
| 实时监控（不持久化） | 网关侧自研轻量埋点（内存环形缓冲 + Actuator），Admin 后端定时拉取聚合；在线状态结合 Nacos 服务健康与 MCP tools/list 探测 | ✅ 可行 |
| 认证与审计 | Admin 后端标准 Spring Security + RBAC + 操作审计表 | ✅ 可行 |

### 3.3 风险与对策

| # | 风险 | 影响 | 对策 |
|---|---|---|---|
| ~~R1~~ | ~~Nacos 3.x 兼容性风险~~ —— **已闭环（2026-09-20）** | - | Nacos 3 环境已搭建，网关与 Nacos 3 MCP Registry 链路已调通，无需再 POC |
| R2 | `service-names` 动态加载无现成能力，需网关侧自研监听扩展 | 中 | 设计为独立 `GatewayServiceListWatcher` 组件，监听 Nacos 上"网关服务清单"配置并动态增删工具订阅；**降级方案**：清单变更后滚动重启网关（每环境独立部署，影响可控） |
| ~~R3~~ | ~~Nacos 3 存储约定未公开~~ —— **已闭环（2026-09-20）** | - | 官方《控制台 API》已提供完整 MCP 管理端点（附录 8.4.1），《MCP 模版配置手册》已明确协议转化配置格式（附录 8.4.2），Admin 后端据此封装 `NacosMcpAdminClient` 即可，无需触碰底层存储细节 |
| R4 | 网关多实例部署时，动态生效与实时监控的一致性 | 低 | 动态生效走 Nacos 配置广播（天然一致）；监控数据按实例聚合展示 |
| R5 | YApi 服务网络可达性与 token 权限 | 低 | POC 阶段验证连通性；token 纳入平台加密配置管理 |

### 3.4 结论

**可行，建议立项。** 原两大高风险项 R1（Nacos 3 兼容性）、R3（存储约定/API 可得性）已于 2026-09-20 闭环；剩余核心风险为 R2（服务清单动态化），安排在 M1 验证，其余均为常规工程实现。

---

## 4. 系统架构

### 4.1 组件划分

| 组件 | 技术栈 | 职责 | 改动量 |
|---|---|---|---|
| Admin 前端 | Vue 3 / React + TypeScript | 管理界面：服务管理、接口管理、网关配置、在线调试、监控看板、用户权限 | 新建 |
| Admin 后端 | Spring Boot 3.x + Spring Security + MySQL | 配置编排（封装 Nacos OpenAPI）、YApi 集成、MCP 调试代理、监控聚合、认证审计 | 新建 |
| MCP Gateway | 现有 mcp-gateway（保持纯净） | 仅新增两个自研扩展：① 动态服务清单监听 ② 实时调用埋点端点 | 少量扩展 |
| Nacos 3.x | 现有中间件 | MCP Registry（服务/工具声明存储与下发）+ 服务发现 | 无改动 |
| YApi | 现有系统 | 存量接口定义来源 | 无改动 |

### 4.2 部署形态

每个环境（test / prod）独立部署一套：`Admin 前端 + Admin 后端 + MySQL + MCP Gateway + Nacos`，环境间互不影响。Admin 后端通过环境自身的配置文件指向本环境的 Nacos 与 YApi。

### 4.3 关键链路

1. **配置下发链路**：Admin 前端 → Admin 后端 → Nacos OpenAPI（MCP 服务/工具声明、发布）→ Nacos 配置变更广播 → MCP Gateway 热更新工具集。
2. **服务清单链路**：Admin 后端维护"网关服务清单"配置于 Nacos → Gateway 自研 Watcher 监听 → 动态增删服务订阅（免重启）。
3. **调试链路**：Admin 前端 → Admin 后端（MCP Client）→ Gateway SSE → 业务服务，调用结果回显。
4. **监控链路**：Gateway 埋点（内存缓冲）→ Admin 后端定时聚合 → 前端看板实时刷新。

---

## 5. 功能需求

### 5.1 认证与权限

| 编号 | 需求 | 优先级 |
|---|---|---|
| F-1.1 | 用户登录认证（账号密码；会话/JWT） | P0 |
| F-1.2 | 角色模型：**管理员**（全部权限+用户管理）、**开发者**（服务/接口配置、调试）、**只读**（查看与监控） | P0 |
| F-1.3 | 操作审计：所有配置变更（新建/修改/发布/删除/导入）记录操作人、时间、前后内容摘要，支持查询 | P0 |
| F-1.4 | 用户管理（管理员维护用户与角色分配） | P1 |

### 5.2 MCP 服务管理（封装 Nacos MCP Registry）

| 编号 | 需求 | 优先级 |
|---|---|---|
| F-2.1 | MCP 服务列表：名称、协议（sse/streamable）、后端服务、版本、发布状态、工具数、来源网关 | P0 |
| F-2.2 | 创建 MCP 服务：服务名、描述、协议类型、HTTP/HTTPS 转换类型、绑定后端服务（从 Nacos 服务发现列表选择存量服务） | P0 |
| F-2.3 | 编辑与版本管理：遵循 Nacos 版本约束（已发布版本仅可改描述/开关；增删工具或改参数须新建版本） | P0 |
| F-2.4 | 发布/下线：保存草稿 vs 发布生效的明确区分，发布前差异预览 | P0 |
| F-2.5 | 服务启停开关 | P1 |

### 5.3 接口（Tool）管理

| 编号 | 需求 | 优先级 |
|---|---|---|
| F-3.1 | **YApi 直连**：配置 YApi 地址与项目 token，浏览项目/分组接口列表 | P0 |
| F-3.2 | **勾选部分导入**：从接口列表勾选目标接口批量导入，自动生成 Tool 名称、描述、入参 Schema 与协议转化配置草稿 | P0 |
| F-3.3 | **手动录入/编辑**：接口路径、方法、Header/Query/Body 参数、参数类型（string/number/integer/boolean/array/object）、协议转化映射（后端 URL、参数映射） | P0 |
| F-3.4 | 入参 Schema 与协议转化配置的 JSON 校验与预览 | P0 |
| F-3.5 | 导入冲突处理：同名 Tool 检测、覆盖/跳过策略 | P1 |
| F-3.6 | Tool 启用/停用开关 | P0 |

### 5.4 网关配置管理（动态生效）

| 编号 | 需求 | 优先级 |
|---|---|---|
| F-4.1 | 网关服务清单统一维护：平台内增删 MCP 服务与网关的挂载关系，替代 yml 中的 `service-names` | P0 |
| F-4.2 | 清单变更下发 Nacos，网关自研 Watcher 动态增删订阅，**免重启生效**；界面展示各网关实例生效状态 | P0 |
| F-4.3 | 降级策略：Watcher 异常时支持手动触发网关滚动重启并展示进度 | P2 |
| F-4.4 | 网关实例列表与版本、协议、端点信息展示 | P1 |

### 5.5 在线调试

| 编号 | 需求 | 优先级 |
|---|---|---|
| F-5.1 | 工具浏览器：实时 tools/list 展示网关当前生效工具及入参 Schema | P0 |
| F-5.2 | 调试面板：按 Schema 生成入参表单，执行 tools/call 并展示请求/响应（含耗时） | P0 |
| F-5.3 | 调用历史（会话级，不持久化） | P2 |

### 5.6 实时监控（不持久化）

| 编号 | 需求 | 优先级 |
|---|---|---|
| F-6.1 | 服务/工具在线状态：MCP 探测 + Nacos 后端服务健康状态聚合 | P0 |
| F-6.2 | 实时调用情况：最近 N 分钟调用量、成功率、平均耗时、最近调用明细（内存窗口） | P0 |
| F-6.3 | 网关实例状态（UP/DOWN、已挂载服务数） | P1 |

### 5.7 配置与环境

| 编号 | 需求 | 优先级 |
|---|---|---|
| F-7.1 | 平台自身配置：Nacos 连接、YApi 连接、网关实例地址，部署时注入（每环境独立部署） | P0 |
| F-7.2 | 敏感信息（Nacos 凭据、YApi token）加密存储 | P0 |

---

## 6. 非功能需求

| 类别 | 要求 |
|---|---|
| 兼容性 | Nacos 3.x（需 ≥ 3.1.0 以支持批量导入 API）；JDK 17+；Spring Boot 3.4.x；Spring AI 1.1.2；spring-ai-alibaba-mcp-gateway 1.1.2.3 |
| 性能 | 配置类操作秒级响应；动态生效率 < 10s；监控刷新周期 ≤ 5s |
| 安全 | 登录认证、接口级鉴权、凭据加密、审计留痕；管理平台仅内网访问 |
| 可用性 | 管理平台故障不影响已生效的 MCP 调用链路（控制面与数据面解耦） |
| 可维护性 | Nacos 交互封装为独立 Client 模块；网关扩展点独立于 OSS 组件，便于升级 |

---

## 7. 里程碑建议

| 里程碑 | 内容 | 出口标准 |
|---|---|---|
| M1：POC（风险验证） | ~~Nacos 3 环境与链路~~（已完成）；基于官方控制台 API 完成 MCP 服务/工具 CRUD 与版本发布的端到端调用验证；动态服务清单 Watcher 原型（R2）；YApi 连通性验证（R5） | 端到端链路验证通过，风险闭环 |
| M2：配置管理核心 | 认证权限、MCP 服务管理、接口手动录入、发布流程、审计 | 替代 Nacos 控制台手工操作 |
| M3：导入与调试 | YApi 直连勾选导入、在线调试面板 | 接口接入全流程界面化 |
| M4：动态生效与监控 | 服务清单免重启、实时监控看板、网关实例视图 | 全功能上线 |

---

## 8. 附录

### 8.1 术语

| 术语 | 说明 |
|---|---|
| MCP | Model Context Protocol，Agent 与工具/数据源的交互协议 |
| MCP Registry | Nacos 3 AI Registry 中的 MCP 服务注册与管理能力 |
| 协议转化配置 | HTTP API → MCP Tool 的映射声明（后端 URL、参数映射等），格式以 Nacos《MCP 模版配置手册》为准 |
| 服务清单 | 网关挂载的 MCP 服务名集合（现 yml 中的 `service-names`） |

### 8.2 参考资料

- Nacos 官方文档《存量 API 转换 MCP 手册》：https://nacos.io/docs/latest/manual/user/ai/api-to-mcp/
- Nacos 官方文档《MCP 模版配置手册》：https://nacos.io/docs/latest/manual/user/ai/mcp-template/
- Nacos 官方文档《控制台 API》（第 4 章 MCP 管理）：https://nacos.io/docs/latest/manual/admin/console-api/
- 现有项目配置：`src/main/resources/application*.yml`

### 8.3 待设计阶段确认事项

1. ~~Nacos 3 MCP 管理 API 端点与存储约定~~（已明确，见附录 8.4.1；`serverSpecification` / `toolSpecification` / `endpointSpecification` 的完整 JSON 模型需在设计阶段细化字段级映射）。
2. ~~协议转化配置字段规范~~（已明确，见附录 8.4.2）。
3. YApi 开放 API 的接口详情数据结构 → Tool 定义 + 协议转化模版的字段映射规则。
4. 前端框架最终选型（Vue 3 或 React）。
5. 管理平台调用 Nacos 控制台 API 所用账号与命名空间权限规划（读/写权限分离）。
6. 网关侧「动态服务清单」配置的 dataId/group 命名约定与 Watcher 扩展点设计。

### 8.4 Nacos 3 MCP 管理 API 与协议转化模版摘要（设计输入）

#### 8.4.1 MCP 管理控制台 API（Nacos 3 官方）

路径前缀：`/{nacos.console.contextPath}/v3/console/ai/mcp`。Nacos 3.x 默认启用鉴权：读操作需「命名空间读取」权限，写操作需「命名空间写入」权限。

| 接口 | 方法 / 路径 | 起始版本 | 要点 |
|---|---|---|---|
| 查询服务详情 | GET `/v3/console/ai/mcp` | 3.0.0 | `mcpId`/`mcpName` 二选一；返回 `protocol`、`frontProtocol`、`versionDetail`、`toolSpec`、`allVersions` 等 |
| 创建服务 | POST `/v3/console/ai/mcp` | 3.0.0 | `serverSpecification` 必填（`id` 由系统生成 UUID）；可选 `toolSpecification`、`endpointSpecification` |
| 更新服务 | PUT `/v3/console/ai/mcp` | 3.0.0 | `serverSpecification` 须含 `id`；`latest` 参数控制是否按最新版本更新 |
| 删除服务 | DELETE `/v3/console/ai/mcp` | 3.0.0 | 按 `mcpId`/`mcpName` + `version` |
| 服务列表 | GET `/v3/console/ai/mcp/list` | 3.0.0 | 分页（`pageNo`/`pageSize`，上限 500），支持 `blur`/`accurate` 搜索 |
| 从 MCP 端点导入工具 | GET `/v3/console/ai/mcp/importToolsFromMcp` | 3.0.3 | 连接 SSE/Streamable 端点拉取工具元数据（可用于导入结果交叉校验） |
| 批量导入校验 | POST `/v3/console/ai/mcp/import/validate` | 3.1.0 | `importType`: file/json/url；返回有效/无效/重复统计 |
| 批量导入执行 | POST `/v3/console/ai/mcp/import/execute` | 3.1.0 | 支持 `overrideExisting`、`skipInvalid`、`selectedServers` 部分导入 |

> **发布机制**：无独立"发布"端点，版本与发布通过创建/更新接口中的 `versionDetail`（`version`、`release_date`、`is_latest`）与更新参数 `latest` 实现。
> **端点类型**：`endpointSpecification.type` 为 `REF`（引用 Nacos 已有服务，对应本平台「绑定后端服务」）或 `DIRECT`（直连地址）。
> 版本注意：`import/validate`、`import/execute` 需 Nacos ≥ 3.1.0，落地前需确认部署版本。

#### 8.4.2 协议转化模版（HTTP API → MCP Tool，Nacos 3 官方）

YApi 导入与手动录入最终生成的编辑对象，顶层 4 个字段：

| 字段 | 说明 |
|---|---|
| `requestTemplate` | 请求构造：`url`（支持插值）、`method`、`headers[]`、`body`；批量透传三选一 `argsToJsonBody` / `argsToUrlParam` / `argsToFormBody`（与 `body` 互斥）；`security.id`/`credential` 引用认证方案 |
| `argsPosition` | 参数位置映射：`query` / `path` / `header` / `cookie` / `body`；已显式声明位置的参数不参与批量透传 |
| `responseTemplate` | 响应改写：`body`（整体替换，与 prepend/append 互斥）/ `prependBody` / `appendBody` |
| `errorResponseTemplate` | 错误改写：上游状态码 ∉ [200,300) 时生效，优先级高于 `responseTemplate` |

模版语法：GJSON Template（Go Template + GJSON），内置 Sprig 函数集；工具参数插值 `{{ .args.xxx }}`；可引用 Nacos 配置 `{{ ${nacos.dataId/group}.path }}`（适用于 appKey 等敏感参数不落平台配置的场景）。
