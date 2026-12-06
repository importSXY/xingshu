package com.xingshu.mcp.gateway;

import java.time.Duration;

import com.alibaba.cloud.ai.mcp.nacos.service.NacosMcpOperationService;
import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.reactive.server.WebTestClient;

/**
 * 传输层验证：确认 MCP Server 已在 {@code /mcp} 提供 Streamable HTTP 端点（Spring AI 2.1 默认协议），
 * 并且与 {@code McpHealthController} 的 {@code /mcp/health} 路由不冲突。
 */
// 生产默认关闭 Spring AI 单 Server（多分组模式），本用例只做「Streamable HTTP 协议端点」的框架级冒烟，
// 因此显式打开单 Server；分组路由由 DynamicMcpServerManager 负责，另由清单相关测试覆盖。
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
		properties = { "spring.ai.alibaba.mcp.gateway.enabled=true",
				"spring.ai.alibaba.mcp.gateway.registry=nacos",
				"spring.ai.mcp.server.enabled=true",
				"spring.ai.alibaba.mcp.gateway.nacos.service-names=" })
@Import(McpGatewayTestConfiguration.class)
class McpStreamableEndpointTests {

	private static final String INITIALIZE_REQUEST = """
			{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18",\
			"capabilities":{},"clientInfo":{"name":"wiring-test","version":"1.0.0"}}}""";

	@MockitoBean
	NacosMcpOperationService nacosMcpOperationService;

	@Value("${local.server.port}")
	int port;

	private WebTestClient client() {
		return WebTestClient.bindToServer()
			.baseUrl("http://127.0.0.1:" + this.port)
			.responseTimeout(Duration.ofSeconds(15))
			.build();
	}

	@Test
	void streamableEndpointAcceptsInitialize() {
		client().post()
			.uri("/mcp")
			.header("Accept", "application/json, text/event-stream")
			.contentType(MediaType.APPLICATION_JSON)
			.bodyValue(INITIALIZE_REQUEST)
			.exchange()
			.expectStatus()
			.isOk();
	}

	@Test
	void healthEndpointStillReachable() {
		client().get()
			.uri("/mcp/health")
			.exchange()
			.expectStatus()
			.isOk()
			.expectBody()
			.jsonPath("$.status")
			.isEqualTo("UP")
			.jsonPath("$.mcp.serverName")
			.isEqualTo("gateway-mcp-server");
	}

}
