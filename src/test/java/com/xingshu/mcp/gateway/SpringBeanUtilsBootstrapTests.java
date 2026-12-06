package com.xingshu.mcp.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import java.util.Map;

import com.alibaba.cloud.ai.mcp.gateway.core.utils.SpringBeanUtils;
import com.alibaba.cloud.ai.mcp.gateway.nacos.callback.NacosMcpGatewayToolCallback;
import com.alibaba.cloud.ai.mcp.gateway.nacos.definition.NacosMcpGatewayToolDefinition;
import com.alibaba.cloud.ai.mcp.nacos.service.NacosMcpOperationService;
import com.alibaba.nacos.api.ai.model.mcp.McpServerRemoteServiceConfig;
import com.xingshu.mcp.gateway.config.SpringBeanUtilsConfiguration;
import org.junit.jupiter.api.Test;

import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.web.reactive.function.client.WebClient;

/**
 * 上游 {@link SpringBeanUtils} 静态上下文初始化验证。
 *
 * <p>
 * 生产配置关闭了官方单 Server 与官方多 Server 两个自动装配，二者是上游唯一会写入静态上下文的地方；
 * 缺失时 {@link NacosMcpGatewayToolCallback} 的构造函数直接抛
 * {@code ApplicationContext has not been initialized}，工具无法注册。
 * </p>
 */
class SpringBeanUtilsBootstrapTests {

	private final ApplicationContextRunner runner = new ApplicationContextRunner()
		.withUserConfiguration(SpringBeanUtilsConfiguration.class)
		.withBean(NacosMcpOperationService.class, () -> mock(NacosMcpOperationService.class))
		.withBean(WebClient.Builder.class, WebClient::builder);

	@Test
	void staticContextPointsToOwningApplicationContext() {
		this.runner.run((context) -> assertThat(SpringBeanUtils.getInstance().getApplicationContext())
			.isSameAs(context.getSourceApplicationContext()));
	}

	@Test
	void upstreamCallbackCanBeConstructed() {
		this.runner.run((context) -> {
			NacosMcpGatewayToolDefinition definition = NacosMcpGatewayToolDefinition.builder()
				.name("hello-server_tools_hello")
				.remoteToolName("hello")
				.description("probe")
				.protocol("mcp-streamable")
				.inputSchema(Map.of("type", "object"))
				.remoteServerConfig(new McpServerRemoteServiceConfig())
				.build();
			assertThat(new NacosMcpGatewayToolCallback(definition)).isNotNull();
		});
	}

}
