package com.xingshu.mcp.gateway.authz;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;

import com.xingshu.mcp.gateway.internal.GatewayInternalProperties;
import com.xingshu.mcp.gateway.multi.DynamicMcpServerManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

/**
 * MCP 入口 API Key 鉴权（PRD §8.1）。
 *
 * <p>顺序：{@code Authorization: Bearer <key>}（兼容 {@code X-API-Key}）→ 展示前缀查表 →
 * SHA-256 指纹常量时间比对 → 过期校验 → 分组授权校验。任何失败都在路由前短路，
 * 返回 401/403/503 与统一错误码，并写入 {@link AuthzContext} 供调用明细记录拒绝原因。</p>
 */
@Component
@org.springframework.core.annotation.Order(Ordered.HIGHEST_PRECEDENCE + 30)
public class ApiKeyAuthFilter implements WebFilter {

	private static final Logger log = LoggerFactory.getLogger(ApiKeyAuthFilter.class);

	/** 与管理端 {@code ApiKeyCodec.DISPLAY_PREFIX_LENGTH} 保持一致。 */
	private static final int PREFIX_LENGTH = 16;

	private static final String BEARER = "Bearer ";

	private static final String REQUEST_ID_HEADER = "X-Request-Id";

	/** 管理端内部令牌请求头（与 /internal/gateway/** 一致）。 */
	private static final String INTERNAL_TOKEN_HEADER = "X-Internal-Token";

	private final AuthzProperties properties;

	private final AuthzStore store;

	private final DynamicMcpServerManager serverManager;

	private final GatewayInternalProperties internalProperties;

	public ApiKeyAuthFilter(AuthzProperties properties, AuthzStore store, DynamicMcpServerManager serverManager,
			GatewayInternalProperties internalProperties) {
		this.properties = properties;
		this.store = store;
		this.serverManager = serverManager;
		this.internalProperties = internalProperties;
	}

	@Override
	public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
		String path = exchange.getRequest().getPath().value();
		if (!this.properties.isEnabled() || !isMcpPath(path)
				|| exchange.getRequest().getMethod() == HttpMethod.OPTIONS) {
			return chain.filter(exchange);
		}
		String requestId = ensureRequestId(exchange);
		exchange.getAttributes().putIfAbsent(AuthzContext.ATTR_START_NANOS, System.nanoTime());

		String token = extractToken(exchange);
		if (token == null) {
			// 管理端在线调试属管理面行为：凭内部令牌直通，不归属租户密钥，也不计入限流与调用明细
			if (isInternalCall(exchange)) {
				allowInternal(exchange, path);
				return chain.filter(exchange);
			}
			String message = hasInternalTokenHeader(exchange) ? "内部令牌无效，且未提供 API Key（Authorization: Bearer <key>）"
					: "缺少 API Key（Authorization: Bearer <key>）";
			return reject(exchange, HttpStatus.UNAUTHORIZED, "NO_KEY", message, requestId);
		}
		if (!this.store.loaded()) {
			return reject(exchange, HttpStatus.SERVICE_UNAVAILABLE, "AUTHZ_NOT_READY", "鉴权配置尚未就绪，请稍后重试",
					requestId);
		}
		AuthzSnapshot snapshot = this.store.snapshot();
		String prefix = token.length() > PREFIX_LENGTH ? token.substring(0, PREFIX_LENGTH) : token;
		AuthzSnapshot.KeyRule key = snapshot.find(prefix);
		if (key == null || !hashMatches(token, key.hash())) {
			return reject(exchange, HttpStatus.UNAUTHORIZED, "INVALID_KEY", "API Key 无效", requestId);
		}
		if (key.expired(Instant.now())) {
			return reject(exchange, HttpStatus.UNAUTHORIZED, "EXPIRED", "API Key 已过期", requestId);
		}
		if (key.tenantDisabled()) {
			return reject(exchange, HttpStatus.UNAUTHORIZED, "TENANT_DISABLED", "租户已停用", requestId);
		}
		String group = this.serverManager.groupOfPath(path);
		if (group == null) {
			// 路由层会返回 404；这里按 default 分组做授权判定，避免未注册端点绕过
			group = "default";
		}
		if (!key.allowsGroup(group)) {
			log.info("[authz] 密钥未授权分组 keyId={} tenant={} group={} path={}", key.keyId(),
					key.tenantName(), group, path);
			return reject(exchange, HttpStatus.FORBIDDEN, "NO_GROUP_PERM", "该 API Key 未被授权访问分组 " + group,
					requestId);
		}
		exchange.getAttributes().put(AuthzContext.ATTR_KEY, key);
		exchange.getAttributes().put(AuthzContext.ATTR_GROUP, group);
		return chain.filter(exchange);
	}

	/** 内部令牌直通：按路径归组，供下游读取分组名。 */
	private void allowInternal(ServerWebExchange exchange, String path) {
		AuthzContext.markInternal(exchange);
		String group = this.serverManager.groupOfPath(path);
		exchange.getAttributes().put(AuthzContext.ATTR_GROUP, group == null ? "default" : group);
		log.debug("[authz] 内部令牌直通（管理面请求）: {}", path);
	}

	private boolean isInternalCall(ServerWebExchange exchange) {
		String expected = this.internalProperties.getInternalToken();
		String actual = exchange.getRequest().getHeaders().getFirst(INTERNAL_TOKEN_HEADER);
		if (expected == null || expected.isBlank() || actual == null || actual.isBlank()) {
			return false;
		}
		return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), actual.getBytes(StandardCharsets.UTF_8));
	}

	private static boolean hasInternalTokenHeader(ServerWebExchange exchange) {
		String actual = exchange.getRequest().getHeaders().getFirst(INTERNAL_TOKEN_HEADER);
		return actual != null && !actual.isBlank();
	}

	private Mono<Void> reject(ServerWebExchange exchange, HttpStatus status, String code, String message,
			String requestId) {
		AuthzContext.markRejected(exchange, code, message);
		return AuthzErrors.write(exchange, status, code, message, requestId);
	}

	/**
	 * 复用/生成请求 ID：优先透传客户端 8~64 位安全字符，否则生成 {@code req_<32hex>}。
	 */
	public static String ensureRequestId(ServerWebExchange exchange) {
		Object existing = exchange.getAttributes().get(AuthzContext.ATTR_REQUEST_ID);
		if (existing instanceof String value) {
			return value;
		}
		String header = exchange.getRequest().getHeaders().getFirst(REQUEST_ID_HEADER);
		String requestId = (header != null && header.matches("[A-Za-z0-9_-]{8,64}")) ? header
				: "req_" + UUID.randomUUID().toString().replace("-", "");
		exchange.getAttributes().put(AuthzContext.ATTR_REQUEST_ID, requestId);
		exchange.getResponse().getHeaders().set(REQUEST_ID_HEADER, requestId);
		return requestId;
	}

	public static boolean isMcpPath(String path) {
		return "/mcp".equals(path) || path.startsWith("/mcp/");
	}

	private static String extractToken(ServerWebExchange exchange) {
		HttpHeaders headers = exchange.getRequest().getHeaders();
		String authorization = headers.getFirst(HttpHeaders.AUTHORIZATION);
		if (authorization != null && authorization.length() > BEARER.length()
				&& authorization.regionMatches(true, 0, BEARER, 0, BEARER.length())) {
			String token = authorization.substring(BEARER.length()).trim();
			if (!token.isEmpty()) {
				return token;
			}
		}
		String apiKey = headers.getFirst("X-API-Key");
		return (apiKey == null || apiKey.isBlank()) ? null : apiKey.trim();
	}

	private static boolean hashMatches(String token, String expectedHash) {
		if (expectedHash == null || expectedHash.isEmpty()) {
			return false;
		}
		String actual = sha256(token);
		return MessageDigest.isEqual(actual.getBytes(StandardCharsets.UTF_8),
				expectedHash.toLowerCase().getBytes(StandardCharsets.UTF_8));
	}

	private static String sha256(String value) {
		try {
			MessageDigest digest = MessageDigest.getInstance("SHA-256");
			return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
		}
		catch (NoSuchAlgorithmException ex) {
			throw new IllegalStateException("JVM 不支持 SHA-256", ex);
		}
	}

}
