package com.xingshu.mcp.gateway.config;

import reactor.core.publisher.Mono;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;

/**
 * 给 SSE 长连接响应加上 X-Accel-Buffering: no，让前置 nginx/openresty 对该响应关闭缓冲，
 * 避免 tools/list 等较大的 JSON-RPC 响应被卡在代理缓冲区里。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class SseNoBufferingFilter implements WebFilter {

	private final String sseEndpoint;

	public SseNoBufferingFilter(@Value("${spring.ai.mcp.server.sse-endpoint:/sse}") String sseEndpoint) {
		this.sseEndpoint = sseEndpoint;
	}

	@Override
	public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
		if (!sseEndpoint.equals(exchange.getRequest().getPath().pathWithinApplication().value())) {
			return chain.filter(exchange);
		}
		ServerHttpResponse response = exchange.getResponse();
		response.beforeCommit(() -> {
			HttpHeaders headers = response.getHeaders();
			headers.set("X-Accel-Buffering", "no");
			headers.set(HttpHeaders.CACHE_CONTROL, "no-cache");
			return Mono.empty();
		});
		return chain.filter(exchange);
	}

}
