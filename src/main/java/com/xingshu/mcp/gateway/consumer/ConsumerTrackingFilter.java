package com.xingshu.mcp.gateway.consumer;

import java.net.InetSocketAddress;

import com.xingshu.mcp.gateway.authz.AuthzContext;
import com.xingshu.mcp.gateway.authz.AuthzSnapshot;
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
 *
 * <p>
 * 身份以鉴权结果为准：鉴权通过后按 {@code keyId} 聚合，展示管理端下发的密钥名（未命名密钥退回展示前缀），
 * 同一把密钥被多个客户端使用会合并为一条；{@code User-Agent} 与来源地址降为副信息。
 * 未通过鉴权的请求由 {@code ApiKeyAuthFilter} 短路，不会进入这里；
 * 管理端在线调试的内部通道请求同样跳过，避免把管理面行为算作调用方。
 * </p>
 *
 * <p>
 * 执行顺序必须排在 {@code ApiKeyAuthFilter}（+30）之后才能读到鉴权结果，
 * 同时排在 {@code RateLimitFilter}（+35）之前，限流拒绝的请求也能被统计。
 * </p>
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 32)
public class ConsumerTrackingFilter implements WebFilter {

	/** 客户端显式自报身份的请求头，优先级最高。 */
	public static final String CLIENT_HEADER = "X-MCP-Client";

	private static final String MCP_PREFIX = "/mcp";

	/** 与管理端 {@code gateway_consumer_stats.consumer_name} 列宽一致，避免密钥名被过早截断。 */
	private static final int MAX_NAME_LENGTH = 191;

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
		// 管理端在线调试走内部通道，属管理面行为而非调用方行为
		if (AuthzContext.isInternal(exchange)) {
			return chain.filter(exchange);
		}
		String userAgent = exchange.getRequest().getHeaders().getFirst("User-Agent");
		String address = remoteAddress(exchange);
		String client = exchange.getRequest().getHeaders().getFirst(CLIENT_HEADER);
		AuthzSnapshot.KeyRule rule = AuthzContext.key(exchange);
		String name = nameOf(rule, client, userAgent, address);
		String key = keyOf(rule, client, userAgent, address);
		this.registry.recordRequest(key, name, rule == null ? null : rule.prefix(),
				rule == null ? null : rule.tenantName(), userAgent, address, path);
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

	/** 身份键：鉴权通过的密钥优先（同一把密钥多客户端合并）；否则按客户端特征区分。 */
	private static String keyOf(AuthzSnapshot.KeyRule rule, String client, String userAgent, String address) {
		if (rule != null && rule.keyId() != null) {
			return "key:" + rule.keyId();
		}
		if (isNotBlank(client)) {
			return "client:" + client.trim();
		}
		String product = productOf(userAgent);
		if (product != null) {
			return address == null ? "ua:" + product : "ua:" + product + "@" + address;
		}
		return address == null ? "unknown" : "ip:" + address;
	}

	/** 展示名：密钥名优先；密钥不可用时退回自报名 → UA 产品名 → 来源地址。 */
	private static String nameOf(AuthzSnapshot.KeyRule rule, String client, String userAgent, String address) {
		if (rule != null) {
			return truncate(rule.displayName());
		}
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
