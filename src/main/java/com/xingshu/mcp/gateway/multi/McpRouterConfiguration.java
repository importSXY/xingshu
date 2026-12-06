package com.xingshu.mcp.gateway.multi;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerResponse;

/**
 * 把多 Server 管理器的动态路由注册为 WebFlux {@link RouterFunction}。
 *
 * <p>
 * 单一 RouterFunction 内部委托给各分组的传输层路由，因此新增 / 删除分组不需要改动 Spring 的路由表。
 * </p>
 */
@Configuration
@ConditionalOnProperty(prefix = "xingshu.mcp.gateway.multi-server", name = "enabled", havingValue = "true",
		matchIfMissing = true)
public class McpRouterConfiguration {

	@Bean
	public RouterFunction<ServerResponse> mcpMultiServerRouterFunction(DynamicMcpServerManager serverManager) {
		return serverManager::route;
	}

}
