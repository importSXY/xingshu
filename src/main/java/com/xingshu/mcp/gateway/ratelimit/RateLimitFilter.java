package com.xingshu.mcp.gateway.ratelimit;

import com.xingshu.mcp.gateway.authz.AuthzContext;
import com.xingshu.mcp.gateway.authz.AuthzErrors;
import com.xingshu.mcp.gateway.authz.AuthzSnapshot;
import com.xingshu.mcp.gateway.authz.AuthzStore;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

import static com.xingshu.mcp.gateway.authz.ApiKeyAuthFilter.isMcpPath;

/**
 * rpm 限流过滤器（PRD §6.5）：先密钥级额度，再分组级总阀，均通过后才进入 MCP 处理链。
 *
 * <p>分组总阀对同分组下所有租户共享，阈值由管理端算好下发（显式覆盖 或 Σ 密钥 rpm），
 * 网关不再二次计算。超限返回 429 + {@code Retry-After}，拒绝原因写
 * {@code RATE_LIMIT_KEY} / {@code RATE_LIMIT_GROUP} 供调用明细落库。</p>
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 35)
public class RateLimitFilter implements WebFilter {

	private static final String HEADER_LIMIT = "X-RateLimit-Limit";

	private static final String HEADER_REMAINING = "X-RateLimit-Remaining";

	private static final String REJECT_KEY = "RATE_LIMIT_KEY";

	private static final String REJECT_GROUP = "RATE_LIMIT_GROUP";

	private final RateLimitProperties properties;

	private final RpmRateLimiter limiter;

	private final AuthzStore authzStore;

	public RateLimitFilter(RateLimitProperties properties, RpmRateLimiter limiter, AuthzStore authzStore) {
		this.properties = properties;
		this.limiter = limiter;
		this.authzStore = authzStore;
	}

	@Override
	public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
		String path = exchange.getRequest().getPath().value();
		AuthzSnapshot.KeyRule key = AuthzContext.key(exchange);
		HttpMethod method = exchange.getRequest().getMethod();
		// PRD R-4：只统计 JSON-RPC 请求，排除 OPTIONS 预检与 GET SSE 建连
		if (!this.properties.isEnabled() || key == null || !isMcpPath(path)
				|| method == HttpMethod.OPTIONS || method == HttpMethod.GET) {
			return chain.filter(exchange);
		}
		String requestId = AuthzContext.requestId(exchange);

		return this.limiter.acquire("key:" + key.keyId(), key.rpm()).flatMap(keyDecision -> {
			if (!keyDecision.allowed()) {
				return reject(exchange, REJECT_KEY,
						"请求超出该 API Key 的每分钟额度（" + keyDecision.limit() + " rpm）", requestId,
						keyDecision.retryAfterSeconds());
			}
			String group = AuthzContext.group(exchange);
			if (group == null) {
				return pass(exchange, chain, keyDecision);
			}
			int groupLimit = this.authzStore.snapshot().groupRpmOf(group);
			return this.limiter.acquire("group:" + group, groupLimit).flatMap(groupDecision -> {
				if (!groupDecision.allowed()) {
					return reject(exchange, REJECT_GROUP,
							"请求超出分组 " + group + " 的每分钟额度（" + groupDecision.limit() + " rpm）", requestId,
							groupDecision.retryAfterSeconds());
				}
				return pass(exchange, chain, groupLimit > 0 ? groupDecision : keyDecision);
			});
		});
	}

	private Mono<Void> pass(ServerWebExchange exchange, WebFilterChain chain, RpmRateLimiter.Decision decision) {
		exchange.getResponse().getHeaders().set(HEADER_LIMIT, String.valueOf(Math.max(0, decision.limit())));
		exchange.getResponse().getHeaders().set(HEADER_REMAINING, String.valueOf(decision.remaining()));
		return chain.filter(exchange);
	}

	private Mono<Void> reject(ServerWebExchange exchange, String code, String message, String requestId,
			long retryAfterSeconds) {
		AuthzContext.markRejected(exchange, code, message);
		exchange.getResponse().getHeaders().set(HEADER_REMAINING, "0");
		return AuthzErrors.write(exchange, HttpStatus.TOO_MANY_REQUESTS, code, message, requestId,
				Math.max(1L, retryAfterSeconds));
	}

}
