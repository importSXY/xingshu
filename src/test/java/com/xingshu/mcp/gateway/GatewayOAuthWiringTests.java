package com.xingshu.mcp.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.alibaba.cloud.ai.mcp.gateway.core.security.McpGatewayOAuthInterceptor;
import com.alibaba.cloud.ai.mcp.gateway.core.security.McpGatewayOAuthProperties;
import com.alibaba.cloud.ai.mcp.gateway.core.security.McpGatewayOAuthTokenManager;
import com.alibaba.cloud.ai.mcp.nacos.service.NacosMcpOperationService;
import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/**
 * 官方 OAuth 出站鉴权装配测试。
 *
 * <p>
 * 网关调用后端 MCP 服务时的身份传递完全依赖上游 {@code McpGatewayOAuthTokenManager}：
 * 该 Bean 由 {@code McpGatewayOAuthAutoConfiguration} 在 {@code oauth.enabled=true} 且存在
 * {@code WebClient.Builder} 时创建。这里验证配置齐全后能真正装配出来，避免出现「配了但不生效」。
 * </p>
 */
@SpringBootTest(properties = { "spring.ai.alibaba.mcp.gateway.enabled=true",
		"spring.ai.alibaba.mcp.gateway.registry=nacos", "spring.ai.alibaba.mcp.gateway.nacos.service-names=",
		"spring.ai.alibaba.mcp.gateway.oauth.enabled=true",
		"spring.ai.alibaba.mcp.gateway.oauth.provider.client-id=test-client",
		"spring.ai.alibaba.mcp.gateway.oauth.provider.client-secret=test-secret",
		"spring.ai.alibaba.mcp.gateway.oauth.provider.token-uri=https://auth.example.com/oauth/token" })
@Import(McpGatewayTestConfiguration.class)
class GatewayOAuthWiringTests {

	@MockitoBean
	NacosMcpOperationService nacosMcpOperationService;

	@Autowired
	ApplicationContext context;

	@Test
	void oauthPropertiesAreBound() {
		McpGatewayOAuthProperties properties = this.context.getBean(McpGatewayOAuthProperties.class);
		assertThat(properties.isEnabled()).isTrue();
		assertThat(properties.getProvider().getTokenUri()).isEqualTo("https://auth.example.com/oauth/token");
		assertThat(properties.getProvider().getGrantType()).isEqualTo("client_credentials");
	}

	@Test
	void tokenManagerAndInterceptorAreCreated() {
		assertThat(this.context.getBean(McpGatewayOAuthTokenManager.class)).isNotNull();
		assertThat(this.context.getBean(McpGatewayOAuthInterceptor.class)).isNotNull();
	}

}
