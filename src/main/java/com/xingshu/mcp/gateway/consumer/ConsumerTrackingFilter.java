package com.xingshu.mcp.gateway.consumer;

import java.net.InetSocketAddress;

import reactor.core.publisher.Mono;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatusCode;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;

/**
 * MCP 端点消费端识别过滤器（《02-网关扩展设计》客流可视化）。
 *
 * <p>
 * 只统计 {@code /mcp} 路径族（含多 Server 的 /mcp/{group}），不碰内部端点；为不影响流式响应，
 * 过滤器只读请求头与来源地址，不缓存请求体，进入时计数、响应提交时补记失败状态。
 * </p>
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
public class ConsumerTrackingFilter implements WebFilter {

	/** 客户端显式自报身份的请求头，优先级最高。 */
	public static final String CLIENT_HEADER = "X-MCP-Client";

	private static final String MCP_PREFIX = "/mcp";

	private static final int MAX_NAME_LENGTH = 64;

	private final ConsumerRegistry registry;

	public ConsumerTrackingFilter(ConsumerRegistry registry) {
		this.registry = registry;
	}

	@Override
	public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
		String path = exchange.getRequest().getPath().value();
		if (!isMcpPath(path) || HttpMethod.OPTIONS.equals(exchange.getRequest().getMethod())) {
			return chain.filter(exchange);
		}
		String userAgent = exchange.getRequest().getHeaders().getFirst("User-Agent");
		String address = remoteAddress(exchange);
		String client = exchange.getRequest().getHeaders().getFirst(CLIENT_HEADER);
		String name = nameOf(client, userAgent, address);
		String key = keyOf(client, userAgent, address);
		this.registry.recordRequest(key, name, userAgent, address, path);
		// 状态码在响应提交时才最终确定（尤其是 SSE 流式响应），这里做一次补记
		exchange.getResponse().beforeCommit(() -> {
			HttpStatusCode status = exchange.getResponse().getStatusCode();
			if (status != null) {
				this.registry.recordStatus(key, status.value());
			}
			return Mono.empty();
		});
		return chain.filter(exchange);
	}

	private static boolean isMcpPath(String path) {
		return path.equals(MCP_PREFIX) || path.startsWith(MCP_PREFIX + "/");
	}

	private static String remoteAddress(ServerWebExchange exchange) {
		InetSocketAddress remote = exchange.getRequest().getRemoteAddress();
		if (remote == null || remote.getAddress() == null) {
			return null;
		}
		return remote.getAddress().getHostAddress();
	}

	/** 身份键：自报名优先；否则按产品名 + 来源地址区分同一类客户端的多台机器。 */
	private static String keyOf(String client, String userAgent, String address) {
		if (isNotBlank(client)) {
			return "client:" + client.trim();
		}
		String product = productOf(userAgent);
		if (product != null) {
			return address == null ? "ua:" + product : "ua:" + product + "@" + address;
		}
		return address == null ? "unknown" : "ip:" + address;
	}

	private static String nameOf(String client, String userAgent, String address) {
		if (isNotBlank(client)) {
			return truncate(client.trim());
		}
		String product = productOf(userAgent);
		if (product != null) {
			return product;
		}
		return address == null ? "unknown" : address;
	}

	/** 从 User-Agent 取产品名：`Apifox/1.2 (Windows)` → `Apifox`，`Mozilla/5.0 (...)` → `Mozilla`。 */
	private static String productOf(String userAgent) {
		if (!isNotBlank(userAgent)) {
			return null;
		}
		String first = userAgent.trim().split("\\s+", 2)[0];
		int slash = first.indexOf('/');
		String product = slash > 0 ? first.substring(0, slash) : first;
		return product.isBlank() ? null : truncate(product);
	}

	private static String truncate(String value) {
		return value.length() > MAX_NAME_LENGTH ? value.substring(0, MAX_NAME_LENGTH) : value;
	}

	private static boolean isNotBlank(String value) {
		return value != null && !value.isBlank();
	}

}
