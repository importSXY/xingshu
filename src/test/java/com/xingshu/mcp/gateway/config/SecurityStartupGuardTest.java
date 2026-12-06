package com.xingshu.mcp.gateway.config;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

/**
 * 守卫契约：dev 放行并告警，prod 对空白/弱值/通配 CORS 一律拒绝启动。
 */
class SecurityStartupGuardTest {

	private static MockEnvironment prodEnvironment() {
		MockEnvironment env = new MockEnvironment();
		env.setActiveProfiles("prod");
		env.setProperty("xingshu.mcp.gateway.internal-token", "a-strong-random-internal-token");
		env.setProperty("spring.ai.alibaba.mcp.gateway.nacos.password", "strong-nacos-password");
		env.setProperty("xingshu.mcp.gateway.cors.allowed-origins", "https://admin.example.com");
		return env;
	}

	@Test
	void devProfileAllowsDevDefaults() {
		MockEnvironment env = new MockEnvironment();
		env.setActiveProfiles("dev");
		env.setProperty("xingshu.mcp.gateway.internal-token", "dev-internal-token");
		env.setProperty("spring.ai.alibaba.mcp.gateway.nacos.password", "nacos");

		assertThatCode(() -> new SecurityStartupGuard(env).verify()).doesNotThrowAnyException();
	}

	@Test
	void prodProfileAcceptsStrongConfiguration() {
		assertThatCode(() -> new SecurityStartupGuard(prodEnvironment()).verify()).doesNotThrowAnyException();
	}

	@Test
	void prodProfileRejectsDevToken() {
		MockEnvironment env = prodEnvironment();
		env.setProperty("xingshu.mcp.gateway.internal-token", SecurityStartupGuard.DEV_INTERNAL_TOKEN);

		assertThatThrownBy(() -> new SecurityStartupGuard(env).verify())
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("internal-token");
	}

	@Test
	void prodProfileRejectsBlankToken() {
		MockEnvironment env = prodEnvironment();
		env.setProperty("xingshu.mcp.gateway.internal-token", "");

		assertThatThrownBy(() -> new SecurityStartupGuard(env).verify())
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("internal-token");
	}

	@Test
	void prodProfileRejectsWeakNacosPassword() {
		MockEnvironment env = prodEnvironment();
		env.setProperty("spring.ai.alibaba.mcp.gateway.nacos.password", "nacos");

		assertThatThrownBy(() -> new SecurityStartupGuard(env).verify())
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("nacos.password");
	}

	@Test
	void prodProfileRejectsWildcardCors() {
		MockEnvironment env = prodEnvironment();
		env.setProperty("xingshu.mcp.gateway.cors.allowed-origins", "https://admin.example.com,*");

		assertThatThrownBy(() -> new SecurityStartupGuard(env).verify())
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("allowed-origins");
	}
}
