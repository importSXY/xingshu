package com.xingshu.mcp.gateway.config;

import com.alibaba.cloud.ai.mcp.gateway.core.security.McpGatewayOAuthConfigValidator;
import com.alibaba.cloud.ai.mcp.gateway.core.security.McpGatewayOAuthInterceptor;
import com.alibaba.cloud.ai.mcp.gateway.core.security.McpGatewayOAuthProperties;
import com.alibaba.cloud.ai.mcp.gateway.core.security.McpGatewayOAuthTokenManager;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.web.reactive.function.client.WebClient;

/**
 * 出站 OAuth2 鉴权装配。
 *
 * <p>
 * 2.1.0.1 的 {@code McpGatewayOAuthAutoConfiguration} 没有注册进
 * {@code AutoConfiguration.imports}，等于官方 OAuth 能力处于「有实现、无装配」状态；
 * 且其 tokenManager 上的 {@code @ConditionalOnBean(WebClient.Builder.class)} 会因自动配置排序
 * 在 WebClient 装配之前求值而落空。因此这里直接装配官方组件（TokenManager / Interceptor 均为上游类），
 * 以构造参数注入替代条件装配，并常驻注册（未启用时不会发起令牌请求）。
 * </p>
 *
 * <p>
 * 鉴权仅作用于上游用 {@code WebClient} 建连的出站通道（http/https 工具与 streamable 后端）。
 * </p>
 */
@AutoConfiguration
@ConditionalOnClass(WebClient.class)
@EnableConfigurationProperties(McpGatewayOAuthProperties.class)
public class GatewayOAuthConfiguration {

	@Bean
	@ConditionalOnMissingBean
	public McpGatewayOAuthTokenManager mcpGatewayOAuthTokenManager(WebClient.Builder webClientBuilder,
			McpGatewayOAuthProperties oauthProperties) {
		// 未启用时也创建该 Bean：上游 callback 在建连时会 getBean 本类与 TokenManager，
		// bean 缺失会抛异常走兜底路径；未启用状态下 getAccessToken 返回 empty，不会发起请求
		if (oauthProperties.isEnabled()) {
			McpGatewayOAuthConfigValidator.ValidationResult validation = McpGatewayOAuthConfigValidator
				.validateOAuthProperties(oauthProperties);
			if (!validation.isValid()) {
				validation.logResults();
				throw new IllegalStateException("OAuth configuration is invalid");
			}
			if (validation.hasWarnings()) {
				validation.logResults();
			}
		}
		return new McpGatewayOAuthTokenManager(webClientBuilder, oauthProperties);
	}

	@Bean
	@ConditionalOnMissingBean
	public McpGatewayOAuthInterceptor mcpGatewayOAuthInterceptor(McpGatewayOAuthTokenManager tokenManager,
			McpGatewayOAuthProperties oauthProperties) {
		return new McpGatewayOAuthInterceptor(tokenManager, oauthProperties);
	}

}
