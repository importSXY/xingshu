package com.xingshu.mcp.gateway.ratelimit;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * rpm 限流配置（PRD §8.3）。
 *
 * <p>密钥级与分组级额度共用 Redis 固定 60s 窗口计数；Redis 不可用时默认 fail-open，
 * 避免限流组件故障放大为全站不可用。</p>
 */
@Component
@ConfigurationProperties(prefix = "xingshu.mcp.gateway.rate-limit")
public class RateLimitProperties {

	private boolean enabled = true;

	/** Redis key 前缀，多环境共用一个 Redis 时用于隔离。 */
	private String keyPrefix = "mcp:rl";

	/** 计数窗口（秒），与 rpm 语义对应。 */
	private long windowSeconds = 60L;

	/** 单次 Redis 调用超时，超时按 fail-open 处理。 */
	private long timeoutMillis = 300L;

	/** Redis 连续失败后暂停调用时长，避免每个请求都等待连接超时。 */
	private long circuitOpenMillis = 30000L;

	private boolean failOpen = true;

	public boolean isEnabled() {
		return this.enabled;
	}

	public void setEnabled(boolean enabled) {
		this.enabled = enabled;
	}

	public String getKeyPrefix() {
		return this.keyPrefix;
	}

	public void setKeyPrefix(String keyPrefix) {
		this.keyPrefix = keyPrefix;
	}

	public long getWindowSeconds() {
		return this.windowSeconds;
	}

	public void setWindowSeconds(long windowSeconds) {
		this.windowSeconds = windowSeconds;
	}

	public long getTimeoutMillis() {
		return this.timeoutMillis;
	}

	public void setTimeoutMillis(long timeoutMillis) {
		this.timeoutMillis = timeoutMillis;
	}

	public long getCircuitOpenMillis() {
		return this.circuitOpenMillis;
	}

	public void setCircuitOpenMillis(long circuitOpenMillis) {
		this.circuitOpenMillis = circuitOpenMillis;
	}

	public boolean isFailOpen() {
		return this.failOpen;
	}

	public void setFailOpen(boolean failOpen) {
		this.failOpen = failOpen;
	}

}
