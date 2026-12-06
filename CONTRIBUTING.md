# 贡献指南（xingshu-gateway）

星枢 MCP 网关：基于 Spring Boot 4.x / Spring AI Alibaba，对接 Nacos 配置中心，把多个上游 MCP 服务合成为单一端点。

## 本地开发

```bash
mvn test
mvn spring-boot:run        # 默认 dev profile，内置弱令牌，启动会打印安全告警
```

需要本地 Nacos 时：

```bash
docker compose up -d
cp .env.compose.example .env
```

> Compose 默认 `dev` profile。生产部署请替换全部 `dev-only` 值后设置 `SPRING_PROFILES_ACTIVE=prod`，
> 否则 `SecurityStartupGuard` 会拒绝启动（见 `SECURITY.md`）。

## 提交前自检

- [ ] `mvn -o test` 通过
- [ ] 新增/修改的公共类与方法有 Javadoc
- [ ] 未提交真实凭据、内网地址、`.env`
- [ ] 新增配置项同时更新 `application.yml`、`application-dev.yml`、`application-prod.yml`、`.env.example` 与 `SECURITY.md`
- [ ] 涉及清单/分组生命周期的改动附带测试（新增、删除、重建、原地更新四条路径）

## 代码约定

- 配置项统一使用环境变量占位符；**基础配置不提供密钥默认值**，dev 弱值只允许出现在 `application-dev.yml`。
- 工具注册名统一为 `{service}_tools_{tool}`，不要散落字符串字面量。
- 分组重建路径必须可重入：`DynamicMcpServerManager.reconcile` 是唯一收敛入口，新增/删除/更新都要能幂等应用。
- 关闭路径要幂等：重复关闭不得抛异常，队列必须有界并等待终止。
- 日志禁止打印令牌、密码、完整凭证。

## 分支与 PR

- 从 `main` 切出 `feat/xxx`、`fix/xxx`，一个 PR 只做一件事。
- PR 描述包含：变更动机、影响面、验证方式、回滚方案。
- 破坏性变更（配置键、接口契约、Nacos 清单格式）显式标注 `BREAKING CHANGE`。
- 提交信息建议使用 Conventional Commits（`feat:` / `fix:` / `docs:` / `refactor:` / `test:` / `chore:`）。

## 安全问题

请勿公开提交安全 Issue，流程见 `SECURITY.md`。
