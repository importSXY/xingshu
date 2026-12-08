package com.xingshu.mcp.gateway.authz;

import org.springframework.web.server.ServerWebExchange;

/**
 * 请求级鉴权上下文：鉴权过滤器写入，限流与调用明细读取。
 */
public final class AuthzContext {

	public static final String ATTR_KEY = AuthzContext.class.getName() + ".key";

	public static final String ATTR_GROUP = AuthzContext.class.getName() + ".group";

	public static final String ATTR_REQUEST_ID = AuthzContext.class.getName() + ".requestId";

	public static final String ATTR_START_NANOS = AuthzContext.class.getName() + ".startNanos";

	public static final String ATTR_REJECT_CODE = AuthzContext.class.getName() + ".rejectCode";

	public static final String ATTR_REJECT_MESSAGE = AuthzContext.class.getName() + ".rejectMessage";

	public static final String ATTR_INTERNAL = AuthzContext.class.getName() + ".internal";

	private AuthzContext() {
	}

	public static AuthzSnapshot.KeyRule key(ServerWebExchange exchange) {
		Object value = exchange.getAttributes().get(ATTR_KEY);
		return value instanceof AuthzSnapshot.KeyRule rule ? rule : null;
	}

	public static String group(ServerWebExchange exchange) {
		Object value = exchange.getAttributes().get(ATTR_GROUP);
		return value instanceof String group ? group : null;
	}

	public static String requestId(ServerWebExchange exchange) {
		Object value = exchange.getAttributes().get(ATTR_REQUEST_ID);
		return value instanceof String requestId ? requestId : null;
	}

	public static void markRejected(ServerWebExchange exchange, String code, String message) {
		exchange.getAttributes().put(ATTR_REJECT_CODE, code);
		exchange.getAttributes().put(ATTR_REJECT_MESSAGE, message);
	}

	public static String rejectCode(ServerWebExchange exchange) {
		Object value = exchange.getAttributes().get(ATTR_REJECT_CODE);
		return value instanceof String code ? code : null;
	}

	public static String rejectMessage(ServerWebExchange exchange) {
		Object value = exchange.getAttributes().get(ATTR_REJECT_MESSAGE);
		return value instanceof String message ? message : null;
	}

	/**
	 * 标记为管理端内部通道请求（携带合法 {@code X-Internal-Token}）。
	 *
	 * <p>管理端在线调试属管理面行为而非调用方行为，因此这类请求不参与限流、不写调用明细，
	 * 也不归属任何租户密钥。</p>
	 */
	public static void markInternal(ServerWebExchange exchange) {
		exchange.getAttributes().put(ATTR_INTERNAL, Boolean.TRUE);
	}

	public static boolean isInternal(ServerWebExchange exchange) {
		return Boolean.TRUE.equals(exchange.getAttributes().get(ATTR_INTERNAL));
	}

}
