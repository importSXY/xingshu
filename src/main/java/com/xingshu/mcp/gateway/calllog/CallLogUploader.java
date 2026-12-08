package com.xingshu.mcp.gateway.calllog;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import com.xingshu.mcp.gateway.internal.GatewayInternalProperties;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestClient;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import tools.jackson.databind.json.JsonMapper;

/**
 * 调用明细异步批量上报（PRD §10.4）：内存有界队列 + 定时 flush，HTTP 失败整批重排队。
 *
 * <p>上报使用独立守护线程，MCP 请求线程只做 {@code offer}，不会因管理端变慢而阻塞。</p>
 */
@Component
public class CallLogUploader {

	private static final Logger log = LoggerFactory.getLogger(CallLogUploader.class);

	private static final String INTERNAL_TOKEN_HEADER = "X-Internal-Token";

	private final CallLogProperties properties;

	/** 上报令牌的回退来源：与 /internal/gateway/** 共用同一个内部令牌。 */
	private final GatewayInternalProperties internalProperties;

	private final JsonMapper jsonMapper;

	private final BlockingQueue<CallLogEntry> queue;

	private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
		Thread thread = new Thread(runnable, "call-log-uploader");
		thread.setDaemon(true);
		return thread;
	});

	private final AtomicLong lastWarnAt = new AtomicLong();

	/** 因队列满 / 重试挤爆而丢弃的明细数（PRD 可观测项 droppedCallLogs）。 */
	private final AtomicLong dropped = new AtomicLong();

	@Value("${server.port:18080}")
	private int serverPort = 18080;

	private volatile RestClient restClient;

	private volatile String instanceId = "";

	private volatile boolean running;

	public CallLogUploader(CallLogProperties properties, GatewayInternalProperties internalProperties,
			JsonMapper jsonMapper) {
		this.properties = properties;
		this.internalProperties = internalProperties;
		this.jsonMapper = jsonMapper;
		this.queue = new ArrayBlockingQueue<>(Math.max(100, properties.getQueueCapacity()));
	}

	@PostConstruct
	public void start() {
		if (!this.properties.isEnabled()) {
			log.info("[call-log] 调用明细采集已关闭（xingshu.mcp.gateway.call-log.enabled=false）");
			return;
		}
		if (!StringUtils.hasText(this.properties.getEndpoint())) {
			// 上报未就绪时 CallLogFilter 会整体跳过采集，不会留下永远投不出去的内存队列
			log.warn("[call-log] 未配置 xingshu.mcp.gateway.call-log.endpoint，调用明细采集已关闭"
					+ "（CallLogFilter 将跳过所有请求，调用日志页面会一直为空）");
			return;
		}
		if (!StringUtils.hasText(resolveToken())) {
			log.warn("[call-log] 未配置上报令牌：call-log.token 与 xingshu.mcp.gateway.internal-token 均为空，"
					+ "管理端 /internal/gateway/call-logs 会以 401 拒绝，调用日志页面将一直为空");
		}
		SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
		factory.setConnectTimeout(Math.max(100, this.properties.getConnectTimeoutMs()));
		factory.setReadTimeout(Math.max(100, this.properties.getReadTimeoutMs()));
		this.restClient = RestClient.builder().requestFactory(factory).build();
		this.instanceId = resolveInstanceId();
		this.running = true;
		long interval = Math.max(500L, this.properties.getFlushIntervalMs());
		this.scheduler.scheduleWithFixedDelay(this::safeFlush, interval, interval, TimeUnit.MILLISECONDS);
		log.info("[call-log] 调用明细上报已启动 endpoint={} instance={} batch={} interval={}ms",
				this.properties.getEndpoint(), this.instanceId, this.properties.getBatchSize(), interval);
	}

	public boolean isRunning() {
		return this.running;
	}

	public String instanceId() {
		return this.instanceId;
	}

	/** 已丢弃明细数（队列满或重试无法入队）。 */
	public long dropped() {
		return this.dropped.get();
	}

	/** 当前待上报条数。 */
	public int backlog() {
		return this.queue.size();
	}

	public void offer(CallLogEntry entry) {
		if (!this.running || entry == null) {
			return;
		}
		if (!this.queue.offer(entry)) {
			// 队列满：丢弃最旧一条，保留最新调用，避免内存无界增长
			this.queue.poll();
			this.dropped.incrementAndGet();
			if (!this.queue.offer(entry)) {
				this.dropped.incrementAndGet();
			}
			warnThrottled("[call-log] 上报队列已满，丢弃最旧明细（capacity={}）", this.properties.getQueueCapacity());
		}
	}

	private void safeFlush() {
		try {
			flush();
		}
		catch (Exception ex) {
			warnThrottled("[call-log] 上报异常: {}", ex.getMessage());
		}
	}

	void flush() {
		if (!this.running || this.restClient == null) {
			return;
		}
		List<CallLogEntry> batch = new ArrayList<>(Math.max(1, this.properties.getBatchSize()));
		this.queue.drainTo(batch, Math.max(1, this.properties.getBatchSize()));
		if (batch.isEmpty()) {
			return;
		}
		Map<String, Object> payload = new LinkedHashMap<>();
		payload.put("instanceId", this.instanceId);
		payload.put("logs", batch.stream().map(CallLogEntry::toPayload).toList());
		String body;
		try {
			body = this.jsonMapper.writeValueAsString(payload);
		}
		catch (Exception ex) {
			log.warn("[call-log] 序列化调用明细失败，丢弃 {} 条", batch.size(), ex);
			return;
		}
		String token = resolveToken();
		if (!StringUtils.hasText(token)) {
			// 令牌缺失属确定性失败，重试只会把队列塞满并拖累后续正常上报
			this.dropped.addAndGet(batch.size());
			warnThrottled("[call-log] 缺少内部令牌，丢弃 {} 条明细（请配置 MCP_GATEWAY_INTERNAL_TOKEN）", batch.size());
			return;
		}
		try {
			this.restClient.post()
				.uri(this.properties.getEndpoint())
				.contentType(MediaType.APPLICATION_JSON)
				.header(INTERNAL_TOKEN_HEADER, token)
				.body(body)
				.retrieve()
				.toBodilessEntity();
		}
		catch (Exception ex) {
			warnThrottled("[call-log] 上报调用明细失败（{} 条），稍后重试: {}", batch.size(), ex.getMessage());
			requeue(batch);
		}
	}

	private void requeue(List<CallLogEntry> batch) {
		for (CallLogEntry entry : batch) {
			if (!this.queue.offer(entry)) {
				this.dropped.addAndGet(batch.size());
				warnThrottled("[call-log] 队列已满，丢弃 {} 条待重试明细", batch.size());
				return;
			}
		}
	}

	@PreDestroy
	public void stop() {
		this.running = false;
		this.scheduler.shutdownNow();
		try {
			flush();
		}
		catch (Exception ex) {
			log.warn("[call-log] 停止前 flush 失败: {}", ex.getMessage());
		}
	}

	/**
	 * 上报令牌：优先 {@code call-log.token}，留空则复用 {@code xingshu.mcp.gateway.internal-token}。
	 *
	 * <p>两个配置项独立存在容易漂移：曾经 internal-token 在 dev 下有默认值、call-log.token 没有，
	 * 结果管理端一切正常、唯独调用日志 401 静默丢数。这里统一兜底，避免同一份令牌配两遍。</p>
	 */
	private String resolveToken() {
		if (StringUtils.hasText(this.properties.getToken())) {
			return this.properties.getToken();
		}
		return this.internalProperties == null ? null : this.internalProperties.getInternalToken();
	}

	private String resolveInstanceId() {
		if (StringUtils.hasText(this.properties.getInstanceId())) {
			return this.properties.getInstanceId();
		}
		String host;
		try {
			host = InetAddress.getLocalHost().getHostName();
		}
		catch (Exception ex) {
			host = "localhost";
		}
		return host + ":" + this.serverPort;
	}

	private void warnThrottled(String format, Object... args) {
		long now = System.currentTimeMillis();
		long last = this.lastWarnAt.get();
		if (now - last < 30_000L || !this.lastWarnAt.compareAndSet(last, now)) {
			return;
		}
		log.warn(format, args);
	}

}
