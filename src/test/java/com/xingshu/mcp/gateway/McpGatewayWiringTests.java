package com.xingshu.mcp.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.alibaba.cloud.ai.mcp.gateway.core.McpGatewayToolManager;
import com.alibaba.cloud.ai.mcp.gateway.core.security.McpGatewayOAuthProperties;
import com.alibaba.cloud.ai.mcp.gateway.core.security.McpGatewayOAuthTokenManager;
import com.alibaba.cloud.ai.mcp.gateway.nacos.watcher.NacosMcpGatewayToolsWatcher;
import com.alibaba.cloud.ai.mcp.nacos.service.NacosMcpOperationService;
import com.xingshu.mcp.gateway.internal.GatewayToolRegistry;
import com.xingshu.mcp.gateway.metrics.InstrumentedSyncToolManager;
import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.reactive.function.client.WebClient;

/**
 * 上下文装配冒烟测试。
 *
 * <p>
 * 迁移到 2.1.0.1 时移除了「替换上游 Bean 定义」的 BeanDefinitionRegistryPostProcessor hack，改为直接依赖
 * 上游 {@code nacosInstanceWatcher}，因此必须保证：
 * </p>
 * <ol>
 * <li>{@link NacosMcpGatewayToolsWatcher} 只有唯一实例（否则按类型注入失败）；</li>
 * <li>{@link McpGatewayToolManager} 解析为带探针的实现（官方 provider 因
 * {@code @ConditionalOnMissingBean} 退位）；</li>
 * <li>清理类 Bean（清单守护、自愈对账、注册表）能正常创建。</li>
 * </ol>
 * <p>
 * Nacos 以 Mock 替代，测试不依赖外部环境。
 * </p>
 */
@SpringBootTest(properties = { "spring.ai.alibaba.mcp.gateway.enabled=true",
		"spring.ai.alibaba.mcp.gateway.registry=nacos", "spring.ai.alibaba.mcp.gateway.nacos.service-names=" })
@Import(McpGatewayTestConfiguration.class)
class McpGatewayWiringTests {

	@MockitoBean
	NacosMcpOperationService nacosMcpOperationService;

	@Autowired
	ApplicationContext context;

	@Test
	void contextLoadsWithSingleUpstreamWatcher() {
		assertThat(this.context.getBeansOfType(NacosMcpGatewayToolsWatcher.class)).hasSize(1);
	}

	@Test
	void toolManagerIsInstrumented() {
		assertThat(this.context.getBean(McpGatewayToolManager.class)).isInstanceOf(InstrumentedSyncToolManager.class);
	}

	@Test
	void registryIsAvailable() {
		assertThat(this.context.getBean(GatewayToolRegistry.class)).isNotNull();
	}

	@Test
	void webClientBuilderIsAvailableForOutboundCalls() {
		// Boot 4 起 WebClient 自动配置拆到 spring-boot-webclient，webflux starter 不再传递；
		// 缺失时上游 NacosMcpGatewayToolCallback 每次建连都会抛 NoSuchBeanDefinitionException
		assertThat(this.context.getBean(WebClient.Builder.class)).isNotNull();
	}

	@Test
	void oauthComponentsExistEvenWhenDisabled() {
		// 上游 NacosMcpGatewayToolCallback 建连时无条件 getBean 这两个组件，缺失即工具注册失败
		assertThat(this.context.getBean(McpGatewayOAuthProperties.class).isEnabled()).isFalse();
		assertThat(this.context.getBean(McpGatewayOAuthTokenManager.class)).isNotNull();
	}

}
