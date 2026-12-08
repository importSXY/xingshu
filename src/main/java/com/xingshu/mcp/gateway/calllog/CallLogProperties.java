package com.xingshu.mcp.gateway.calllog;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 调用明细采集配置（PRD §7.2 / §10.4）。
 *
 * <p>网关只采集 {@code tools/call}，异步批量上报到管理端内部接口；上报失败重排队，
 * 不阻塞 MCP 请求。</p>
 */
@Component
@ConfigurationProperties(prefix = "xingshu.mcp.gateway.call-log")
public class CallLogProperties {

	private boolean enabled = true;

	/** 管理端内部接收地址，例如 http://127.0.0.1:8081/internal/gateway/call-logs；为空则整体关闭采集。 */
	private String endpoint = "";

	/**
	 * 内部令牌（与管理端 xingshu.gateway.internal-token 一致）。
	 *
	 * <p>留空时回退到 {@code xingshu.mcp.gateway.internal-token}，避免同一份令牌配两遍后漂移。</p>
	 */
	private String token = "";

	/** 实例标识；为空时自动生成 host:port 形式。 */
	private String instanceId = "";

	private int batchSize = 100;

	private long flushIntervalMs = 2000L;

	private int queueCapacity = 20000;

	/** 请求体最大字节数，超过则不解析（避免大报文进内存）；报文本就不落库。 */
	private int maxRequestBytes = 65536;

	private int connectTimeoutMs = 1000;

	private int readTimeoutMs = 3000;

	public boolean isEnabled() {
		return this.enabled;
	}

	public void setEnabled(boolean enabled) {
		this.enabled = enabled;
	}

	public String getEndpoint() {
		return this.endpoint;
	}

	public void setEndpoint(String endpoint) {
		this.endpoint = endpoint;
	}

	public String getToken() {
		return this.token;
	}

	public void setToken(String token) {
		this.token = token;
	}

	public String getInstanceId() {
		return this.instanceId;
	}

	public void setInstanceId(String instanceId) {
		this.instanceId = instanceId;
	}

	public int getBatchSize() {
		return this.batchSize;
	}

	public void setBatchSize(int batchSize) {
		this.batchSize = batchSize;
	}

	public long getFlushIntervalMs() {
		return this.flushIntervalMs;
	}

	public void setFlushIntervalMs(long flushIntervalMs) {
		this.flushIntervalMs = flushIntervalMs;
	}

	public int getQueueCapacity() {
		return this.queueCapacity;
	}

	public void setQueueCapacity(int queueCapacity) {
		this.queueCapacity = queueCapacity;
	}

	public int getMaxRequestBytes() {
		return this.maxRequestBytes;
	}

	public void setMaxRequestBytes(int maxRequestBytes) {
		this.maxRequestBytes = maxRequestBytes;
	}

	public int getConnectTimeoutMs() {
		return this.connectTimeoutMs;
	}

	public void setConnectTimeoutMs(int connectTimeoutMs) {
		this.connectTimeoutMs = connectTimeoutMs;
	}

	public int getReadTimeoutMs() {
		return this.readTimeoutMs;
	}

	public void setReadTimeoutMs(int readTimeoutMs) {
		this.readTimeoutMs = readTimeoutMs;
	}

}
