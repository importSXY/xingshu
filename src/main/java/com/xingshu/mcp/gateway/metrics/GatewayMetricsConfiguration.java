package com.xingshu.mcp.gateway.metrics;

import java.util.List;
import java.util.stream.Collectors;

import com.alibaba.cloud.ai.mcp.gateway.core.McpGatewayToolManager;
import com.alibaba.cloud.ai.mcp.gateway.core.McpGatewayToolsInitializer;
import com.alibaba.cloud.ai.mcp.gateway.nacos.properties.NacosMcpGatewayProperties;
import com.alibaba.cloud.ai.mcp.gateway.nacos.tools.NacosMcpGatewayToolsInitializer;
import com.alibaba.cloud.ai.mcp.nacos.service.NacosMcpOperationService;
import io.modelcontextprotocol.server.McpSyncServer;

import org.springframework.ai.tool.ToolCallback;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

/**
 * 指标装配（《02-网关扩展设计》§4.1）：让「启动注册（ToolCallbackProvider）」与 「动态增删（McpGatewayToolManager）」两条工具注册路径都经过指标探针。
 */
@Configuration
@ConditionalOnProperty(prefix = "spring.ai.alibaba.mcp.gateway", name = "enabled", havingValue = "true")
public class GatewayMetricsConfiguration {

	/**
	 * 替换官方默认 ToolManager（官方 Bean 标注了 @ConditionalOnMissingBean，本 Bean 先注册，官方自动退位）。
	 */
	@Bean
	@ConditionalOnProperty(prefix = "spring.ai.mcp.server", name = "type", havingValue = "sync",
			matchIfMissing = true)
	public McpGatewayToolManager instrumentedSyncToolManager(McpSyncServer mcpSyncServer,
			GatewayMetricsRegistry metricsRegistry) {
		return new InstrumentedSyncToolManager(mcpSyncServer, metricsRegistry);
	}

	/**
	 * 启动期工具注册路径（McpGatewayServerAutoConfiguration#callbackProvider）也走探针。 官方
	 * NacosMcpGatewayToolsInitializer Bean 没有 @ConditionalOnMissingBean，这里以 @Primary 接管注入点。
	 */
	@Bean
	@Primary
	@ConditionalOnProperty(prefix = "spring.ai.alibaba.mcp.gateway", name = "registry", havingValue = "nacos",
			matchIfMissing = true)
	public McpGatewayToolsInitializer instrumentedToolsInitializer(NacosMcpOperationService nacosMcpOperationService,
			NacosMcpGatewayProperties nacosMcpGatewayProperties, GatewayMetricsRegistry metricsRegistry) {
		NacosMcpGatewayToolsInitializer delegate = new NacosMcpGatewayToolsInitializer(nacosMcpOperationService,
				nacosMcpGatewayProperties);
		return () -> {
			List<ToolCallback> callbacks = delegate.initializeTools();
			return callbacks.stream()
				.map(callback -> (ToolCallback) new InstrumentedToolCallback(callback, metricsRegistry))
				.collect(Collectors.toList());
		};
	}

}
