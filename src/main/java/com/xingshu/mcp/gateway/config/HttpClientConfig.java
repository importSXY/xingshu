package com.xingshu.mcp.gateway.config;

import io.modelcontextprotocol.client.transport.customizer.McpSyncHttpClientRequestCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * MCP 出站请求定制：请求头全部来自配置（xingshu.mcp.gateway.outbound-headers），
 * 默认不携带任何硬编码的身份标识，便于开源项目在不同环境下复用。
 *
 * @author yingzi
 * @since 2025/11/22
 */

@Configuration
public class HttpClientConfig {

    @Bean
    public McpSyncHttpClientRequestCustomizer mcpAsyncHttpClientRequestCustomizer(
            GatewayOutboundProperties properties) {
        Map<String, String> headers = new LinkedHashMap<>();
        properties.getOutboundHeaders().forEach((name, value) -> {
            if (name != null && !name.isBlank() && value != null && !value.isBlank()) {
                headers.put(name.trim(), value);
            }
        });
        return new HeaderSyncHttpRequestCustomizer(headers);
    }
}
