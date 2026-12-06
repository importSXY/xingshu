package com.xingshu.mcp.gateway.config;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * 启动期安全守卫：识别仍在使用的 dev 默认配置。
 *
 * <p>策略（方案 B+）：
 * <ul>
 *   <li>{@code prod} profile：内部令牌 / Nacos 口令为空或仍为 dev 弱值，或 CORS 配置含
 *       {@code *} → <b>拒绝启动</b>；</li>
 *   <li>非 prod（默认 dev）：打印醒目告警横幅，保留本地一键体验。</li>
 * </ul>
 */
@Component
public class SecurityStartupGuard {

	private static final Logger log = LoggerFactory.getLogger(SecurityStartupGuard.class);

	/** 与 application-dev.yml 保持一致的 dev 弱值，用于识别「尚未替换」。 */
	static final String DEV_INTERNAL_TOKEN = "dev-internal-token";

	static final String DEV_NACOS_PASSWORD = "nacos";

	private final Environment environment;

	public SecurityStartupGuard(Environment environment) {
		this.environment = environment;
	}

	@PostConstruct
	void verify() {
		boolean prod = environment.acceptsProfiles(Profiles.of("prod"));
		List<String> problems = new ArrayList<>();

		String token = environment.getProperty("xingshu.mcp.gateway.internal-token", "");
		if (!StringUtils.hasText(token)) {
			problems.add("xingshu.mcp.gateway.internal-token（MCP_GATEWAY_INTERNAL_TOKEN）为空");
		}
		else if (DEV_INTERNAL_TOKEN.equals(token)) {
			problems.add("xingshu.mcp.gateway.internal-token（MCP_GATEWAY_INTERNAL_TOKEN）仍是 dev 弱令牌");
		}

		String nacosPassword = environment.getProperty("spring.ai.alibaba.mcp.gateway.nacos.password", "");
		if (!StringUtils.hasText(nacosPassword)) {
			problems.add("spring.ai.alibaba.mcp.gateway.nacos.password（NACOS_PASSWORD）为空");
		}
		else if (DEV_NACOS_PASSWORD.equals(nacosPassword)) {
			problems.add("spring.ai.alibaba.mcp.gateway.nacos.password（NACOS_PASSWORD）仍是 nacos");
		}

		String corsOrigins = environment.getProperty("xingshu.mcp.gateway.cors.allowed-origins", "");
		if (Arrays.stream(corsOrigins.split(",")).map(String::trim).anyMatch("*"::equals)) {
			problems.add("xingshu.mcp.gateway.cors.allowed-origins（CORS_ALLOWED_ORIGINS）含通配符 *");
		}

		if (problems.isEmpty()) {
			return;
		}
		String details = String.join("\n  - ", problems);

		if (prod) {
			throw new IllegalStateException("""
					生产环境启动被拒绝：检测到不安全的默认配置。
					  - %s
					处理方式：通过环境变量注入强随机值后重启，例如
					  MCP_GATEWAY_INTERNAL_TOKEN=$(openssl rand -hex 24)
					  NACOS_PASSWORD=<Nacos 控制台口令>
					  CORS_ALLOWED_ORIGINS=https://your-domain.example.com
					本地体验请使用 dev profile（默认）。""".formatted(details));
		}

		log.warn("""

				============================================================
				  安全提示：检测到 dev 默认配置，仅可用于本地开发
				------------------------------------------------------------
				  {}
				------------------------------------------------------------
				  /internal/gateway/** 由公开的 dev 令牌保护，任何能访问该端口
				  的人都可以调用内部运维接口。公网部署前请使用 prod profile
				  并通过环境变量注入真实令牌与口令。
				============================================================""",
				details);
	}
}
