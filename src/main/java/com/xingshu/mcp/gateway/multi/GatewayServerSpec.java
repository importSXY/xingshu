package com.xingshu.mcp.gateway.multi;

import java.util.List;
import java.util.Objects;

/**
 * 一个虚拟 MCP Server 的期望定义（来自管理端发布的网关清单）。
 *
 * <p>
 * 每个 spec 对应一个独立的 {@code McpSyncServer} 与 HTTP 端点，例如：
 * </p>
 *
 * <pre>
 * {"name":"finance","endpoint":"/mcp/finance","serverName":"xingshu-finance","serviceNames":["order-service"]}
 * </pre>
 */
public record GatewayServerSpec(String name, String endpoint, String serverName, String serverVersion,
		List<String> serviceNames) {

	public GatewayServerSpec {
		Objects.requireNonNull(name, "server name required");
		Objects.requireNonNull(endpoint, "endpoint required");
		if (name.isBlank()) {
			throw new IllegalArgumentException("server name must not be blank");
		}
		if (!endpoint.startsWith("/")) {
			throw new IllegalArgumentException("endpoint must start with '/': " + endpoint);
		}
		serviceNames = (serviceNames == null) ? List.of() : List.copyOf(serviceNames);
	}

	/** 端点 / 服务名 / 版本变化时必须重建 server，仅服务清单变化可原地更新。 */
	public boolean sameShape(GatewayServerSpec other) {
		return this.name.equals(other.name) && this.endpoint.equals(other.endpoint)
				&& this.serverName.equals(other.serverName) && this.serverVersion.equals(other.serverVersion);
	}

}
