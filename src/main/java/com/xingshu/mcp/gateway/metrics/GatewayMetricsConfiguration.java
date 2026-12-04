package com.xingshu.mcp.gateway.metrics;

import java.util.List;
import java.util.stream.Collectors;

import com.alibaba.cloud.ai.mcp.gateway.core.McpGatewayToolManager;
import com.alibaba.cloud.ai.mcp.gateway.core.McpGatewayToolsInitializer;
import com.alibaba.cloud.ai.mcp.gateway.nacos.properties.NacosMcpGatewayProperties;
import com.alibaba.cloud.ai.mcp.gateway.nacos.tools.NacosMcpGatewayToolsInitializer;
import com.alibaba.cloud.ai.mcp.nacos.service.NacosMcpOperationService;
import com.xingshu.mcp.gateway.internal.GatewayToolRegistry;
import io.modelcontextprotocol.server.McpSyncServer;

import org.springframework.ai.tool.ToolCallback;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

/**
 * 指标装配（《02-网关扩展设计》§4.1）：让「启动注册（ToolCallbackProvider）」与 「动态增删（McpGatewayToolManager）」两条工具注册路径都经过指标探针，
 * 并统一写入 {@link GatewayToolRegistry}。
 */
@Configuration
@ConditionalOnProperty(prefix = "spring.ai.alibaba.mcp.gateway", name = "enabled", havingValue = "true")
public class GatewayMetricsConfiguration {

	/**
	 * 替换官方默认 ToolManager（官方 Bean 标注了 {@code @ConditionalOnMissingBean}，本 Bean 先注册，官方自动退位）。
	 */
	@Bean
	@ConditionalOnProperty(prefix = "spring.ai.mcp.server", name = "type", havingValue = "sync",
			matchIfMissing = true)
	public McpGatewayToolManager instrumentedSyncToolManager(McpSyncServer mcpSyncServer,
			GatewayMetricsRegistry metricsRegistry, GatewayToolRegistry toolRegistry) {
		return new InstrumentedSyncToolManager(mcpSyncServer, metricsRegistry, toolRegistry);
	}

	/**
	 * 启动期工具注册路径（{@code McpGatewayServerAutoConfiguration#callbackProvider}）也走探针。
	 * 官方 {@code NacosMcpGatewayToolsInitializer} Bean 没有 {@code @ConditionalOnMissingBean}，这里以 {@code @Primary}
	 * 接管注入点（上游 2.1.0.1 仍未修复）。
	 */
	@Bean
	@Primary
	@ConditionalOnProperty(prefix = "spring.ai.alibaba.mcp.gateway", name = "registry", havingValue = "nacos",
			matchIfMissing = true)
	public McpGatewayToolsInitializer instrumentedToolsInitializer(NacosMcpOperationService nacosMcpOperationService,
			NacosMcpGatewayProperties nacosMcpGatewayProperties, GatewayMetricsRegistry metricsRegistry,
			GatewayToolRegistry toolRegistry) {
		NacosMcpGatewayToolsInitializer delegate = new NacosMcpGatewayToolsInitializer(nacosMcpOperationService,
				nacosMcpGatewayProperties);
		return () -> {
			List<ToolCallback> callbacks = delegate.initializeTools();
			if (callbacks == null || callbacks.isEmpty()) {
				// 启动清单为空是合法状态（全部服务尚未上线），不能中断上下文启动
				return List.of();
			}
			return callbacks.stream().map(callback -> {
				String name = callback.getToolDefinition().name();
				toolRegistry.register(name, null, callback.getToolDefinition().description(), null);
				return (ToolCallback) new InstrumentedToolCallback(callback, metricsRegistry);
			}).collect(Collectors.toList());
		};
	}

}
