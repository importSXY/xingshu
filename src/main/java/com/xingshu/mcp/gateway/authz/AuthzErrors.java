package com.xingshu.mcp.gateway.authz;

import java.nio.charset.StandardCharsets;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/**
 * 鉴权 / 限流失败时的统一错误响应（PRD §8.2）：JSON-RPC 2.0 error 信封，HTTP 状态码与之并存。
 *
 * <pre>
 * {"jsonrpc":"2.0","id":null,"error":{"code":-32001,
 *  "message":"missing or invalid credential: NO_KEY",
 *  "data":{"reason":"NO_KEY","group":"finance"}}}
 * </pre>
 *
 * <p>401 附 {@code WWW-Authenticate: Bearer realm="mcp-gateway"}，429 附 {@code Retry-After}；
 * 明确不返回 {@code resource_metadata} / OAuth 发现链接，避免 MCP 客户端自动进入 OAuth 流程。</p>
 */
public final class AuthzErrors {

	public static final String HEADER_REQUEST_ID = "X-Request-Id";

	/** JSON-RPC 服务端错误码：鉴权 / 限流类统一使用 -32001，细分原因放在 data.reason。 */
	private static final int JSONRPC_AUTH_ERROR = -32001;

	private static final String BEARER_CHALLENGE = "Bearer realm=\"mcp-gateway\"";

	private AuthzErrors() {
	}

	public static Mono<Void> write(ServerWebExchange exchange, HttpStatus status, String code, String message,
			String requestId) {
		return write(exchange, status, code, message, requestId, null);
	}

	public static Mono<Void> write(ServerWebExchange exchange, HttpStatus status, String code, String message,
			String requestId, Long retryAfterSeconds) {
		var response = exchange.getResponse();
		if (response.isCommitted()) {
			return Mono.empty();
		}
		response.setStatusCode(status);
		HttpHeaders headers = response.getHeaders();
		headers.setContentType(new MediaType(MediaType.APPLICATION_JSON, StandardCharsets.UTF_8));
		headers.setCacheControl("no-store");
		if (requestId != null) {
			headers.set(HEADER_REQUEST_ID, requestId);
		}
		if (status == HttpStatus.UNAUTHORIZED) {
			headers.set(HttpHeaders.WWW_AUTHENTICATE, BEARER_CHALLENGE);
		}
		if (retryAfterSeconds != null) {
			headers.set(HttpHeaders.RETRY_AFTER, String.valueOf(retryAfterSeconds));
		}
		String group = AuthzContext.group(exchange);
		String body = "{\"jsonrpc\":\"2.0\",\"id\":null,\"error\":{\"code\":" + JSONRPC_AUTH_ERROR
				+ ",\"message\":\"" + escape(message == null ? code : message + ": " + code)
				+ "\",\"data\":{\"reason\":\"" + escape(code) + "\""
				+ (group == null ? "" : ",\"group\":\"" + escape(group) + "\"")
				+ ",\"requestId\":\"" + escape(requestId == null ? "" : requestId) + "\"}}}";
		byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
		return response.writeWith(Mono.just(response.bufferFactory().wrap(bytes)));
	}

	private static String escape(String value) {
		if (value == null) {
			return "";
		}
		StringBuilder builder = new StringBuilder(value.length() + 8);
		for (int i = 0; i < value.length(); i++) {
			char ch = value.charAt(i);
			switch (ch) {
				case '"' -> builder.append("\\\"");
				case '\\' -> builder.append("\\\\");
				case '\n' -> builder.append("\\n");
				case '\r' -> builder.append("\\r");
				case '\t' -> builder.append("\\t");
				default -> {
					if (ch < 0x20) {
						builder.append(String.format("\\u%04x", (int) ch));
					}
					else {
						builder.append(ch);
					}
				}
			}
		}
		return builder.toString();
	}

}
