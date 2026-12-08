package com.xingshu.mcp.gateway.calllog;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.concurrent.TimeUnit;

import com.xingshu.mcp.gateway.authz.ApiKeyAuthFilter;
import com.xingshu.mcp.gateway.authz.AuthzContext;
import com.xingshu.mcp.gateway.authz.AuthzSnapshot;
import com.xingshu.mcp.gateway.multi.DynamicMcpServerManager;
import org.reactivestreams.Publisher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpRequestDecorator;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.http.server.reactive.ServerHttpResponseDecorator;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.SignalType;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static com.xingshu.mcp.gateway.authz.ApiKeyAuthFilter.isMcpPath;

/**
 * 调用明细采集（PRD §10.4）。
 *
 * <p>顺序在鉴权（+30）之前（+25），因此 401/403/429 也会被记录并带上 {@code rejectReason}。
 * 只上报 {@code tools/call} 与失败请求；不保存请求/响应报文，仅统计响应字节数。</p>
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 25)
public class CallLogFilter implements WebFilter {

	private static final Logger log = LoggerFactory.getLogger(CallLogFilter.class);

	private static final String METHOD_TOOLS_CALL = "tools/call";

	private static final int TOOL_NAME_MAX = 191;

	private static final int CLIENT_NAME_MAX = 64;

	private static final int USER_AGENT_MAX = 256;

	/** 解析 JSON-RPC 错误用的采样上限 */
	private static final int SAMPLE_CHARS = 4096;

	private final CallLogProperties properties;

	private final CallLogUploader uploader;

	private final JsonMapper jsonMapper;

	private final DynamicMcpServerManager serverManager;

	public CallLogFilter(CallLogProperties properties, CallLogUploader uploader, JsonMapper jsonMapper,
			DynamicMcpServerManager serverManager) {
		this.properties = properties;
		this.uploader = uploader;
		this.jsonMapper = jsonMapper;
		this.serverManager = serverManager;
	}

	@Override
	public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
		ServerHttpRequest request = exchange.getRequest();
		String path = request.getPath().value();
		if (!this.uploader.isRunning() || request.getMethod() != HttpMethod.POST || !isMcpPath(path)) {
			return chain.filter(exchange);
		}
		String requestId = ApiKeyAuthFilter.ensureRequestId(exchange);
		long startNanos = System.nanoTime();
		exchange.getAttributes().putIfAbsent(AuthzContext.ATTR_START_NANOS, startNanos);

		long contentLength = request.getHeaders().getContentLength();
		if (contentLength < 0 || contentLength > this.properties.getMaxRequestBytes()) {
			// 大报文 / chunked：不缓存请求体，仅记录失败请求
			return complete(exchange, chain, null, requestId, startNanos);
		}
		return DataBufferUtils.join(request.getBody())
			.map(CallLogFilter::readAndRelease)
			.defaultIfEmpty(new byte[0])
			.flatMap(bytes -> complete(exchange, chain, bytes, requestId, startNanos));
	}

	private Mono<Void> complete(ServerWebExchange exchange, WebFilterChain chain, byte[] bytes, String requestId,
			long startNanos) {
		String bodyText = bytes == null ? "" : new String(bytes, StandardCharsets.UTF_8);
		JsonNode root = parse(bodyText);
		String method = root == null ? null : text(root.get("method"));
		String toolName = root == null ? "" : text(root.path("params").get("name"));
		boolean toolsCall = METHOD_TOOLS_CALL.equals(method);

		ServerWebExchange mutated = exchange;
		if (bytes != null) {
			mutated = exchange.mutate().request(replay(exchange.getResponse(), exchange.getRequest(), bytes)).build();
		}
		BodyCapture capture = new BodyCapture(SAMPLE_CHARS);
		ServerWebExchange observed = mutated.mutate()
			.response(new CapturingResponse(mutated.getResponse(), capture))
			.build();
		return chain.filter(observed).doFinally(signal -> {
			try {
				emit(observed, capture, requestId, startNanos, method, toolName, toolsCall, signal);
			}
			catch (Exception ex) {
				log.warn("[call-log] 组装调用明细失败: {}", ex.getMessage());
			}
		});
	}

	private void emit(ServerWebExchange exchange, BodyCapture capture, String requestId, long startNanos, String method,
			String toolName, boolean toolsCall, SignalType signal) {
		if (AuthzContext.isInternal(exchange)) {
			// 管理端在线调试属管理面行为，不计入调用方明细/统计
			log.debug("[call-log] 跳过内部调试调用: {}", exchange.getRequest().getPath().value());
			return;
		}
		int status = statusOf(exchange);
		String rejectCode = AuthzContext.rejectCode(exchange);
		String sample = capture.text();
		boolean jsonRpcError = hasJsonRpcError(sample);
		boolean error = status >= 400 || signal == SignalType.ON_ERROR || jsonRpcError;
		// 只上报 tools/call 与失败请求：与 PRD L-1 一致，避免 initialize 等噪音
		if (!toolsCall && !error) {
			return;
		}
		AuthzSnapshot.KeyRule key = AuthzContext.key(exchange);
		String group = AuthzContext.group(exchange);
		if (group == null) {
			group = this.serverManager.groupOfPath(exchange.getRequest().getPath().value());
		}
		long latencyMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
		String service = truncate(this.serverManager.servicesOfGroup(group), 128);
		CallLogEntry entry = new CallLogEntry(requestId, LocalDateTime.now(),
				truncate(method == null ? "" : method, 32), truncate(toolName == null ? "" : toolName, TOOL_NAME_MAX),
				service, truncate(group == null ? "" : group, 64),
				key == null ? null : key.tenantId(), key == null ? "" : nullSafe(key.tenantName()),
				key == null ? null : key.keyId(), key == null ? "" : nullSafe(key.prefix()),
				clientName(exchange), remoteAddr(exchange), userAgent(exchange),
				String.valueOf(status), error, truncate(rejectCode == null ? "" : rejectCode, 32),
				(int) Math.max(0L, latencyMs), (int) Math.min(Integer.MAX_VALUE, capture.bytes()));
		this.uploader.offer(entry);
	}

	private static int statusOf(ServerWebExchange exchange) {
		HttpStatusCode status = exchange.getResponse().getStatusCode();
		return status == null ? 200 : status.value();
	}

	private static ServerHttpRequest replay(ServerHttpResponse response, ServerHttpRequest request, byte[] bytes) {
		return new ServerHttpRequestDecorator(request) {
			@Override
			public Flux<DataBuffer> getBody() {
				if (bytes.length == 0) {
					return Flux.empty();
				}
				return Flux.just(response.bufferFactory().wrap(bytes));
			}
		};
	}

	private static byte[] readAndRelease(DataBuffer buffer) {
		byte[] bytes = new byte[buffer.readableByteCount()];
		buffer.read(bytes);
		DataBufferUtils.release(buffer);
		return bytes;
	}

	private JsonNode parse(String text) {
		if (!StringUtils.hasText(text)) {
			return null;
		}
		try {
			return this.jsonMapper.readTree(text);
		}
		catch (Exception ex) {
			return null;
		}
	}

	private static String text(JsonNode node) {
		if (node == null || node.isNull()) {
			return null;
		}
		return node.asString(null);
	}

	private boolean hasJsonRpcError(String responseSample) {
		JsonNode root = parse(responseSample);
		if (root == null) {
			return false;
		}
		JsonNode error = root.get("error");
		return error != null && !error.isNull();
	}

	private static String clientName(ServerWebExchange exchange) {
		String client = exchange.getRequest().getHeaders().getFirst("X-MCP-Client");
		if (!StringUtils.hasText(client)) {
			client = exchange.getRequest().getHeaders().getFirst("User-Agent");
		}
		return truncate(client == null ? "" : client.trim(), CLIENT_NAME_MAX);
	}

	private static String userAgent(ServerWebExchange exchange) {
		return truncate(nullSafe(exchange.getRequest().getHeaders().getFirst("User-Agent")), USER_AGENT_MAX);
	}

	private static String remoteAddr(ServerWebExchange exchange) {
		InetSocketAddress remote = exchange.getRequest().getRemoteAddress();
		if (remote == null || remote.getAddress() == null) {
			return "";
		}
		return remote.getAddress().getHostAddress();
	}

	private static String nullSafe(String value) {
		return value == null ? "" : value;
	}

	private static String truncate(String value, int max) {
		if (value == null || value.isEmpty() || max <= 0) {
			return value == null ? "" : value;
		}
		return value.length() <= max ? value : value.substring(0, max);
	}

	/** 响应采样：统计字节数，并保留前 4KB 文本用于识别 JSON-RPC error。 */
	private static final class CapturingResponse extends ServerHttpResponseDecorator {

		private final BodyCapture capture;

		private CapturingResponse(ServerHttpResponse delegate, BodyCapture capture) {
			super(delegate);
			this.capture = capture;
		}

		@Override
		public Mono<Void> writeWith(Publisher<? extends DataBuffer> body) {
			Flux<? extends DataBuffer> flux = Flux.from(body).doOnNext(buffer ->
					this.capture.append(buffer.toString(StandardCharsets.UTF_8), buffer.readableByteCount()));
			return super.writeWith(flux);
		}

	}

	/** 线程安全的响应采样容器，容量有上限。 */
	private static final class BodyCapture {

		private final int limit;

		private final StringBuilder text = new StringBuilder();

		private long bytes;

		private BodyCapture(int limit) {
			this.limit = Math.max(0, limit);
		}

		synchronized void append(String chunk, int size) {
			this.bytes += size;
			if (chunk != null && this.text.length() < this.limit) {
				int remaining = this.limit - this.text.length();
				this.text.append(chunk, 0, Math.min(chunk.length(), remaining));
			}
		}

		synchronized long bytes() {
			return this.bytes;
		}

		synchronized String text() {
			return this.text.toString();
		}

	}

}
