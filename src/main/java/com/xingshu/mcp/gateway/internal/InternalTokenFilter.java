package com.xingshu.mcp.gateway.internal;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;

/**
 * /internal/gateway/** 访问控制：校验 X-Internal-Token 请求头（《02-网关扩展设计》§6）。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class InternalTokenFilter implements WebFilter {

	private static final Logger log = LoggerFactory.getLogger(InternalTokenFilter.class);

	private static final String INTERNAL_PREFIX = "/internal/gateway";

	private static final String TOKEN_HEADER = "X-Internal-Token";

	private final GatewayInternalProperties properties;

	public InternalTokenFilter(GatewayInternalProperties properties) {
		this.properties = properties;
	}

	@Override
	public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
		String path = exchange.getRequest().getPath().value();
		if (!path.startsWith(INTERNAL_PREFIX)) {
			return chain.filter(exchange);
		}
		String expected = properties.getInternalToken();
		if (expected == null || expected.isBlank()) {
			log.warn("xingshu.mcp.gateway.internal-token 未配置，拒绝内部端点访问: {}", path);
			return unauthorized(exchange, "internal token not configured");
		}
		String actual = exchange.getRequest().getHeaders().getFirst(TOKEN_HEADER);
		// 常量时间比较，避免按字节短路带来的时序侧信道
		if (actual == null
				|| !MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), actual.getBytes(StandardCharsets.UTF_8))) {
			return unauthorized(exchange, "invalid internal token");
		}
		return chain.filter(exchange);
	}

	private Mono<Void> unauthorized(ServerWebExchange exchange, String message) {
		ServerHttpResponse response = exchange.getResponse();
		response.setStatusCode(HttpStatus.UNAUTHORIZED);
		response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
		String body = "{\"timestamp\":\"" + Instant.now() + "\",\"status\":401,\"error\":\"Unauthorized\",\"message\":\""
				+ message + "\",\"path\":\"" + exchange.getRequest().getPath().value() + "\"}";
		return response
			.writeWith(Mono.just(response.bufferFactory().wrap(body.getBytes(StandardCharsets.UTF_8))));
	}

}
