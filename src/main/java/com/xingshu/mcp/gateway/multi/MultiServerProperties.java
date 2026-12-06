package com.xingshu.mcp.gateway.multi;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 多虚拟 MCP Server 的兜底配置（{@code xingshu.mcp.gateway.multi-server}）。
 *
 * <p>
 * 清单里未显式给出 {@code endpoint} / {@code serverName} / {@code serverVersion} 时使用这里的默认值，
 * 从而旧格式清单 {@code {"serviceNames":[...]}} 可以无感映射为默认组。
 * </p>
 */
@Component
@ConfigurationProperties(prefix = "xingshu.mcp.gateway.multi-server")
public class MultiServerProperties {

	/** 默认组（旧格式清单）的 MCP 端点，保持与历史单 Server 一致。 */
	private String defaultEndpoint = "/mcp";

	/** 默认组的 serverInfo.name。 */
	private String defaultServerName = "xingshu-mcp-gateway";

	/** 默认组的 serverInfo.version。 */
	private String defaultServerVersion = "1.0.0";

	public String getDefaultEndpoint() {
		return defaultEndpoint;
	}

	public void setDefaultEndpoint(String defaultEndpoint) {
		this.defaultEndpoint = defaultEndpoint;
	}

	public String getDefaultServerName() {
		return defaultServerName;
	}

	public void setDefaultServerName(String defaultServerName) {
		this.defaultServerName = defaultServerName;
	}

	public String getDefaultServerVersion() {
		return defaultServerVersion;
	}

	public void setDefaultServerVersion(String defaultServerVersion) {
		this.defaultServerVersion = defaultServerVersion;
	}

}
