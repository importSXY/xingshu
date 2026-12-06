package com.xingshu.mcp.gateway;

import static org.mockito.Mockito.mock;

import com.alibaba.cloud.ai.mcp.gateway.core.McpGatewayToolManager;
import com.xingshu.mcp.gateway.internal.GatewayToolRegistry;
import com.xingshu.mcp.gateway.metrics.GatewayMetricsRegistry;
import com.xingshu.mcp.gateway.metrics.InstrumentedSyncToolManager;
import io.modelcontextprotocol.server.McpSyncServer;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

/**
 * 测试装配补充：上游 {@code NacosMcpGatewayAutoConfiguration#nacosInstanceWatcher} 强制依赖
 * {@link McpGatewayToolManager}，而它的官方 provider 以 {@code McpSyncServer} 存在为前提；
 * 本项目走「多虚拟分组」模式时并不创建单个全局 {@code McpSyncServer}，因此测试上下文里缺这个 Bean。
 *
 * <p>
 * 这里显式提供一个带指标探针的实现（{@link InstrumentedSyncToolManager}），
 * 既满足上游注入，也保留「工具管理器确实是本项目实现」的断言价值。
 * 生产环境不注册该 Bean：分组各自持有私有实例，避免串组。
 * </p>
 */
@TestConfiguration(proxyBeanMethods = false)
public class McpGatewayTestConfiguration {

	@Bean
	McpGatewayToolManager mcpGatewayToolManager(GatewayMetricsRegistry metricsRegistry,
			GatewayToolRegistry toolRegistry) {
		return new InstrumentedSyncToolManager(mock(McpSyncServer.class), metricsRegistry, toolRegistry);
	}
}
