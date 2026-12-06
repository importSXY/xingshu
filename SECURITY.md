# 安全策略（xingshu-gateway）

## 上报漏洞

请**不要**通过公开 Issue 上报安全问题。请使用仓库的 GitHub Security Advisory（或维护者私邮）提交，并在报告中包含：

- 受影响的版本与部署方式
- 复现步骤或 PoC
- 影响评估（信息泄露 / 越权 / RCE / DoS）

修复发布前请勿公开细节。

## 安全默认值（重要）

本项目采用 **dev 便捷、prod 强校验** 的双 profile 策略：

| 配置项 | dev（默认） | prod |
|---|---|---|
| `MCP_GATEWAY_INTERNAL_TOKEN` | `dev-internal-token` + 启动告警 | 必填，缺失/弱值拒绝启动 |
| `NACOS_SERVER_ADDR` | `127.0.0.1:8848` | 必填 |
| `NACOS_PASSWORD` | `nacos` | 必填，`nacos` 拒绝启动 |
| `CORS_ALLOWED_ORIGINS` | localhost | 含 `*` 拒绝启动 |

生产部署务必：

```bash
export SPRING_PROFILES_ACTIVE=prod
export MCP_GATEWAY_INTERNAL_TOKEN="$(openssl rand -hex 24)"
export NACOS_SERVER_ADDR="nacos.internal:8848"
export NACOS_PASSWORD='<强口令>'
export CORS_ALLOWED_ORIGINS='https://your-domain.example.com'
```

`SecurityStartupGuard` 会在 `prod` 下逐项校验，任一不满足即 **fail fast**，不会带着默认凭据启动。

> 管理平台需要把 `GATEWAY_INTERNAL_TOKEN` 配置成与本项目 `MCP_GATEWAY_INTERNAL_TOKEN` **相同的值**，否则 `/internal/**` 全部 401。

## 已知取舍（请按需加固）

1. **内部令牌是静态共享密钥**：仅在内网暴露 `/internal/**`，必要时前置 mTLS 或网关鉴权。
2. **CORS 仅覆盖 `/mcp`、`/mcp/**`**：`/internal/**` 不参与跨域，避免管理端以外的页面探测内部接口。
3. **网关不持有用户凭据**：鉴权依赖上游 OAuth 与管理端下发；被接管 MCP 服务自身的权限边界需单独治理。
4. **指标中的错误信息**：`InstrumentedToolCallback` 记录错误摘要用于排障，接入外部监控前请确认是否含敏感信息。

## 部署建议

- `/internal/**` 不对公网开放。
- 启用 HTTPS，由反向代理终结 TLS。
- 定期轮换内部令牌；轮换后需与管理平台同步滚动发布。
- 生产环境不要把 `SPRING_PROFILES_ACTIVE` 留空或设为 `dev`。
