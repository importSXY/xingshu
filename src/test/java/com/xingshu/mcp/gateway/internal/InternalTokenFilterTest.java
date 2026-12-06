package com.xingshu.mcp.gateway.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

/**
 * /internal/gateway/** 的令牌校验契约：未配置、错令牌、正确令牌、非内部路径。
 */
class InternalTokenFilterTest {

	private static final String INTERNAL_PATH = "/internal/gateway/services";

	private static GatewayInternalProperties properties(String token) {
		GatewayInternalProperties properties = new GatewayInternalProperties();
		properties.setInternalToken(token);
		return properties;
	}

	private static WebFilterChain passThrough() {
		WebFilterChain chain = mock(WebFilterChain.class);
		when(chain.filter(any())).thenReturn(Mono.empty());
		return chain;
	}

	@Test
	void rejectsWhenTokenNotConfigured() {
		InternalTokenFilter filter = new InternalTokenFilter(properties("  "));
		MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get(INTERNAL_PATH));
		WebFilterChain chain = passThrough();

		filter.filter(exchange, chain).block();

		assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
		verify(chain, never()).filter(any());
	}

	@Test
	void rejectsWrongToken() {
		InternalTokenFilter filter = new InternalTokenFilter(properties("expected-token"));
		MockServerWebExchange exchange = MockServerWebExchange
			.from(MockServerHttpRequest.get(INTERNAL_PATH).header("X-Internal-Token", "wrong-token"));
		WebFilterChain chain = passThrough();

		filter.filter(exchange, chain).block();

		assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
		verify(chain, never()).filter(any());
	}

	@Test
	void rejectsMissingToken() {
		InternalTokenFilter filter = new InternalTokenFilter(properties("expected-token"));
		MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get(INTERNAL_PATH));
		WebFilterChain chain = passThrough();

		filter.filter(exchange, chain).block();

		assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
		verify(chain, never()).filter(any());
	}

	@Test
	void passesWithCorrectToken() {
		InternalTokenFilter filter = new InternalTokenFilter(properties("expected-token"));
		MockServerWebExchange exchange = MockServerWebExchange
			.from(MockServerHttpRequest.get(INTERNAL_PATH).header("X-Internal-Token", "expected-token"));
		WebFilterChain chain = passThrough();

		filter.filter(exchange, chain).block();

		verify(chain).filter(exchange);
	}

	@Test
	void ignoresNonInternalPaths() {
		InternalTokenFilter filter = new InternalTokenFilter(properties(""));
		MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/mcp/orders"));
		WebFilterChain chain = passThrough();

		filter.filter(exchange, chain).block();

		verify(chain).filter(exchange);
	}
}
