package com.xingshu.mcp.gateway.consumer;

import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.LongAdder;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 消费端（MCP 客户端）活跃度注册中心。
 *
 * <p>
 * 网关没有接入鉴权，无法拿到可信的调用方身份，因此这里以「客户端自报头（X-MCP-Client）＞
 * User-Agent 产品名 + 来源地址」作为身份，仅用于展示「谁在调用、调了多少次、最近什么时候调」，
 * 不作为鉴权或限流依据。
 * </p>
 *
 * <p>
 * 计数是进程内累计值，随注册中心生命周期存续；条目上限 {@link #MAX_CONSUMERS}，超出后淘汰最久未活跃的
 * 客户端，避免被随机 User-Agent 或扫描流量打爆内存。
 * </p>
 */
@Component
public class ConsumerRegistry {

	private static final Logger log = LoggerFactory.getLogger(ConsumerRegistry.class);

	/** 最多跟踪的消费端数量。 */
	static final int MAX_CONSUMERS = 256;

	/** 每个消费端保留的最近端点数量。 */
	static final int MAX_ENDPOINTS = 8;

	/** 活跃窗口：最近一次请求在 5 分钟内视为活跃。 */
	static final Duration ACTIVE_WINDOW = Duration.ofMinutes(5);

	/** 单字段截断长度，避免异常请求头把快照撑大。 */
	static final int MAX_FIELD_LENGTH = 200;

	private final ConcurrentMap<String, Stats> consumers = new ConcurrentHashMap<>();

	/**
	 * 记录一次 MCP 端点请求。
	 *
	 * @param key 身份键（鉴权后的 keyId 优先，未鉴权时退回客户端特征）
	 * @param name 展示名（密钥名优先，未命名密钥为展示前缀）
	 * @param keyPrefix 密钥展示前缀（可空，仅鉴权通过时有）
	 * @param tenantName 密钥所属租户名（可空）
	 * @param userAgent 原始 User-Agent（可空）
	 * @param address 来源地址（可空）
	 * @param endpoint 请求端点（如 /mcp、/mcp/finance）
	 */
	public void recordRequest(String key, String name, String keyPrefix, String tenantName, String userAgent,
			String address, String endpoint) {
		Stats stats = this.consumers.get(key);
		if (stats == null) {
			evictIfFull();
			stats = this.consumers.computeIfAbsent(key, k -> new Stats(name, keyPrefix, tenantName));
		}
		stats.touch(userAgent, address, endpoint);
	}

	/** 记录响应状态：4xx/5xx 计入失败数（请求数已在进入时计数）。 */
	public void recordStatus(String key, int statusCode) {
		Stats stats = this.consumers.get(key);
		if (stats != null && statusCode >= 400) {
			stats.failures.increment();
		}
	}

	/** 消费端快照：按最近活跃倒序，供管理端拓扑与排查使用。 */
	public List<Map<String, Object>> snapshot() {
		Instant now = Instant.now();
		List<Stats> sorted = new ArrayList<>(this.consumers.values());
		sorted.sort(Comparator.comparing((Stats s) -> s.lastSeen).reversed()
			.thenComparingLong(s -> -s.requests.sum()));
		List<Map<String, Object>> rows = new ArrayList<>(sorted.size());
		for (Stats stats : sorted) {
			rows.add(stats.toView(now));
		}
		return rows;
	}

	/** 当前跟踪的消费端数量。 */
	public int size() {
		return this.consumers.size();
	}

	private void evictIfFull() {
		if (this.consumers.size() < MAX_CONSUMERS) {
			return;
		}
		Stats coldest = null;
		for (Stats stats : this.consumers.values()) {
			if (coldest == null || stats.lastSeen.isBefore(coldest.lastSeen)) {
				coldest = stats;
			}
		}
		if (coldest != null) {
			this.consumers.values().remove(coldest);
			log.debug("消费端跟踪已达上限 {}，淘汰最久未活跃条目 [{}]", MAX_CONSUMERS, coldest.name);
		}
	}

	private static String truncate(String value) {
		if (value == null) {
			return null;
		}
		String trimmed = value.trim();
		if (trimmed.isEmpty()) {
			return null;
		}
		return trimmed.length() > MAX_FIELD_LENGTH ? trimmed.substring(0, MAX_FIELD_LENGTH) : trimmed;
	}

	private static final class Stats {

		private final String name;

		/** 密钥展示前缀与租户名：仅鉴权通过的请求有值，用于前端副标题。 */
		private final String keyPrefix;

		private final String tenantName;

		private final Instant firstSeen = Instant.now();

		private final LongAdder requests = new LongAdder();

		private final LongAdder failures = new LongAdder();

		private final Set<String> endpoints = new LinkedHashSet<>();

		private volatile Instant lastSeen = Instant.now();

		private volatile String userAgent;

		private volatile String address;

		private Stats(String name, String keyPrefix, String tenantName) {
			this.name = name;
			this.keyPrefix = keyPrefix;
			this.tenantName = tenantName;
		}

		private void touch(String userAgent, String address, String endpoint) {
			this.requests.increment();
			this.lastSeen = Instant.now();
			String ua = truncate(userAgent);
			if (ua != null) {
				this.userAgent = ua;
			}
			String addr = truncate(address);
			if (addr != null) {
				this.address = addr;
			}
			if (endpoint != null) {
				synchronized (this) {
					if (this.endpoints.size() < MAX_ENDPOINTS) {
						this.endpoints.add(endpoint);
					}
				}
			}
		}

		private Map<String, Object> toView(Instant now) {
			List<String> endpointList;
			synchronized (this) {
				endpointList = new ArrayList<>(this.endpoints);
			}
			Map<String, Object> row = new LinkedHashMap<>();
			row.put("name", this.name);
			row.put("requests", this.requests.sum());
			row.put("failures", this.failures.sum());
			row.put("active", Duration.between(this.lastSeen, now).compareTo(ACTIVE_WINDOW) <= 0);
			row.put("firstSeen", DateTimeFormatter.ISO_INSTANT.format(this.firstSeen));
			row.put("lastSeen", DateTimeFormatter.ISO_INSTANT.format(this.lastSeen));
			if (this.keyPrefix != null) {
				row.put("keyPrefix", this.keyPrefix);
			}
			if (this.tenantName != null && !this.tenantName.isBlank()) {
				row.put("tenantName", this.tenantName);
			}
			if (this.userAgent != null) {
				row.put("userAgent", this.userAgent);
			}
			if (this.address != null) {
				row.put("address", this.address);
			}
			if (!endpointList.isEmpty()) {
				row.put("endpoints", endpointList);
			}
			return row;
		}

	}

}
