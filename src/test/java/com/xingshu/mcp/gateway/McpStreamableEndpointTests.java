package com.xingshu.mcp.gateway;

import java.time.Duration;

import com.alibaba.cloud.ai.mcp.nacos.service.NacosMcpOperationService;
import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.reactive.server.WebTestClient;

/**
 * 传输层验证：确认 MCP Server 已在 {@code /mcp} 提供 Streamable HTTP 端点（Spring AI 2.1 默认协议），
 * 并且与 {@code McpHealthController} 的 {@code /mcp/health} 路由不冲突。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
		properties = { "spring.ai.alibaba.mcp.gateway.enabled=true",
				"spring.ai.alibaba.mcp.gateway.registry=nacos",
				"spring.ai.alibaba.mcp.gateway.nacos.service-names=" })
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
