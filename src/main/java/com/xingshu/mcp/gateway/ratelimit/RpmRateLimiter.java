package com.xingshu.mcp.gateway.ratelimit;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

/**
 * 基于 Redis 的 rpm 固定窗口计数器。
 *
 * <p>Lua 保证 {@code INCR + EXPIRE} 原子；key 形如 {@code mcp:rl:<bucket>:<windowId>}，
 * 窗口天然过期，无需清理任务。Redis 异常 / 超时会短路一段时间（{@code circuit-open-millis}），
 * 期间按 {@code fail-open} 放行，避免拖慢每条 MCP 请求。</p>
 */
@Component
public class RpmRateLimiter {

	private static final Logger log = LoggerFactory.getLogger(RpmRateLimiter.class);

	private static final DefaultRedisScript<Long> INCR_WITH_TTL = new DefaultRedisScript<>(
			"local c = redis.call('INCR', KEYS[1]) "
					+ "if c == 1 then redis.call('EXPIRE', KEYS[1], ARGV[1]) end "
					+ "return c",
			Long.class);

	private final ObjectProvider<ReactiveStringRedisTemplate> templateProvider;

	private final RateLimitProperties properties;

	private final AtomicLong suspendedUntil = new AtomicLong();

	private final AtomicBoolean suspendWarned = new AtomicBoolean(false);

	public RpmRateLimiter(ObjectProvider<ReactiveStringRedisTemplate> templateProvider,
			RateLimitProperties properties) {
		this.templateProvider = templateProvider;
		this.properties = properties;
	}

	/** 是否处于降级（Redis 异常）窗口：此时按 fail-open 放行。 */
	public boolean degraded() {
		return System.currentTimeMillis() < this.suspendedUntil.get();
	}

	/**
	 * 尝试获取一次配额。
	 *
	 * @param bucket 逻辑计数桶（密钥级 {@code key:<id>}，分组级 {@code group:<name>}）
	 * @param limit  窗口内允许的请求数；&le;0 表示不限制
	 */
	public Mono<Decision> acquire(String bucket, int limit) {
		if (!this.properties.isEnabled() || limit <= 0) {
			return Mono.just(Decision.allowed(limit, 0L));
		}
		ReactiveStringRedisTemplate template = this.templateProvider.getIfAvailable();
		if (template == null) {
			return Mono.just(Decision.allowed(limit, 0L));
		}
		long now = System.currentTimeMillis();
		if (now < this.suspendedUntil.get()) {
			return Mono.just(Decision.allowed(limit, 0L));
		}
		long windowSeconds = Math.max(1L, this.properties.getWindowSeconds());
		long windowId = now / 1000L / windowSeconds;
		String key = this.properties.getKeyPrefix() + ":" + bucket + ":" + windowId;
		long ttl = windowSeconds + 1L;
		return template.execute(INCR_WITH_TTL, List.of(key), String.valueOf(ttl))
			.next()
			.timeout(Duration.ofMillis(Math.max(50L, this.properties.getTimeoutMillis())))
			.map(count -> decide(count, limit, windowSeconds, now))
			.switchIfEmpty(Mono.fromSupplier(() -> Decision.allowed(limit, 0L)))
			.onErrorResume(ex -> {
				suspend("调用 Redis 限流失败: " + ex.getMessage());
				return Mono.just(this.properties.isFailOpen() ? Decision.allowed(limit, 0L)
						: Decision.denied(limit, limit, 1L));
			});
	}

	private Decision decide(Long count, int limit, long windowSeconds, long nowMillis) {
		this.suspendWarned.set(false);
		long used = count == null ? 0L : count;
		if (used > limit) {
			long retryAfter = windowSeconds - (nowMillis / 1000L % windowSeconds);
			return Decision.denied(limit, used, Math.max(1L, retryAfter));
		}
		return Decision.allowed(limit, used);
	}

	private void suspend(String reason) {
		this.suspendedUntil.set(System.currentTimeMillis() + Math.max(1000L, this.properties.getCircuitOpenMillis()));
		if (this.suspendWarned.compareAndSet(false, true)) {
			log.warn("[ratelimit] {}，{}ms 内按 fail-open={} 处理", reason, this.properties.getCircuitOpenMillis(),
					this.properties.isFailOpen());
		}
	}

	/**
	 * 单次配额判定结果。
	 *
	 * @param limit             窗口上限
	 * @param used              当前窗口已用（含本次）
	 * @param retryAfterSeconds 建议重试间隔（秒）
	 */
	public record Decision(boolean allowed, int limit, long used, long retryAfterSeconds) {

		static Decision allowed(int limit, long used) {
			return new Decision(true, limit, used, 0L);
		}

		static Decision denied(int limit, long used, long retryAfterSeconds) {
			return new Decision(false, limit, used, retryAfterSeconds);
		}

		public long remaining() {
			return Math.max(0L, this.limit - this.used);
		}

	}

}
