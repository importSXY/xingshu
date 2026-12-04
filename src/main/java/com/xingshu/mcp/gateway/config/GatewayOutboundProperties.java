package com.xingshu.mcp.gateway.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 网关出站调用配置：网关作为 MCP Client 调用后端 MCP 服务时附加的请求头。
 *
 * <p>默认为空，不携带任何身份/租户信息；内网身份透传、链路追踪等场景按需配置：
 *
 * <pre>
 * xingshu:
 *   mcp:
 *     gateway:
 *       outbound-headers:
 *         X-Request-Source: mcp-gateway
 * </pre>
 */
@Component
@ConfigurationProperties(prefix = "xingshu.mcp.gateway")
public class GatewayOutboundProperties {

	/** 出站请求头，key/value 均按配置原样透传。 */
	private Map<String, String> outboundHeaders = new LinkedHashMap<>();

	public Map<String, String> getOutboundHeaders() {
		return outboundHeaders;
	}

	public void setOutboundHeaders(Map<String, String> outboundHeaders) {
		this.outboundHeaders = outboundHeaders;
	}

}
