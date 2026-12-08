package com.xingshu.mcp.gateway.authz;

import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import com.alibaba.cloud.ai.mcp.nacos.service.NacosMcpOperationService;
import com.alibaba.nacos.api.config.ConfigService;
import com.alibaba.nacos.api.config.listener.AbstractListener;
import com.alibaba.nacos.api.exception.NacosException;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.stereotype.Component;

/**
 * 监听管理端发布的鉴权快照 {@code mcp-gateway-authz.json}。
 *
 * <p>与 {@code DynamicServiceListRefresher} 同构：先注册监听再启动读取，另有周期回读兜底，
 * 保证推送丢失时 ≤ {@code refresh-interval-seconds} 秒收敛。解析失败保留旧快照。</p>
 */
@Component
public class AuthzRefresher implements SmartInitializingSingleton {

	private static final Logger log = LoggerFactory.getLogger(AuthzRefresher.class);

	private static final long GET_CONFIG_TIMEOUT_MS = 5000L;

	private static final long LISTENER_RETRY_SECONDS = 10L;

	private final NacosMcpOperationService operationService;

	private final AuthzStore store;

	private final AuthzProperties properties;

	private final ExecutorService listenerExecutor = Executors.newSingleThreadExecutor(runnable -> {
		Thread thread = new Thread(runnable, "authz-listener");
		thread.setDaemon(true);
		return thread;
	});

	private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
		Thread thread = new Thread(runnable, "authz-reconciler");
		thread.setDaemon(true);
		return thread;
	});

	private final AbstractListener configListener = new AbstractListener() {
		@Override
		public Executor getExecutor() {
			return listenerExecutor;
		}

		@Override
		public void receiveConfigInfo(String configInfo) {
			apply(configInfo, "CONFIG_LISTENER");
		}
	};

	private final AtomicBoolean listenerRetryScheduled = new AtomicBoolean(false);

	private volatile boolean listenerRegistered;

	/** 上次成功应用的内容，避免周期回读重复解析。 */
	private volatile String lastContent;

	/** 最近一次拉取/解析失败原因，供 /internal/gateway/authz 排障。 */
	private volatile String lastError;

	public String lastError() {
		return this.lastError;
	}

	public AuthzRefresher(NacosMcpOperationService operationService, AuthzStore store, AuthzProperties properties) {
		this.operationService = operationService;
		this.store = store;
		this.properties = properties;
	}

	@Override
	public void afterSingletonsInstantiated() {
		if (!this.properties.isEnabled()) {
			log.warn("[authz] 鉴权快照监听已关闭（xingshu.mcp.gateway.authz.enabled=false）");
			return;
		}
		ensureListener();
		readRemote("BOOTSTRAP_REMOTE");

		long interval = Math.max(5L, this.properties.getRefreshIntervalSeconds());
		this.scheduler.scheduleWithFixedDelay(this::safeReconcile, interval, interval, TimeUnit.SECONDS);
		log.info("[authz] 鉴权快照守护已启动 [{}@{}]，回读间隔={}s", this.properties.getDataId(),
				this.properties.getGroup(), interval);
	}

	@PreDestroy
	public void destroy() {
		this.scheduler.shutdownNow();
		this.listenerExecutor.shutdownNow();
	}

	private void safeReconcile() {
		try {
			if (!this.listenerRegistered) {
				ensureListener();
			}
			readRemote("PERIODIC_RECONCILE");
		}
		catch (Exception ex) {
			log.warn("[authz] 鉴权快照回读异常: {}", ex.getMessage());
		}
	}

	private synchronized void ensureListener() {
		if (this.listenerRegistered) {
			return;
		}
		ConfigService configService = configServiceOrNull("注册监听");
		if (configService == null) {
			scheduleListenerRetry();
			return;
		}
		try {
			configService.addListener(this.properties.getDataId(), this.properties.getGroup(), this.configListener);
			this.listenerRegistered = true;
			log.info("[authz] 已监听鉴权快照 [{}@{}]", this.properties.getDataId(), this.properties.getGroup());
		}
		catch (NacosException ex) {
			log.error("[authz] 注册鉴权快照监听失败 [{}@{}]，{}s 后重试", this.properties.getDataId(),
					this.properties.getGroup(), LISTENER_RETRY_SECONDS, ex);
			scheduleListenerRetry();
		}
	}

	private void scheduleListenerRetry() {
		if (!this.listenerRetryScheduled.compareAndSet(false, true)) {
			return;
		}
		try {
			this.scheduler.schedule(() -> {
				this.listenerRetryScheduled.set(false);
				ensureListener();
			}, LISTENER_RETRY_SECONDS, TimeUnit.SECONDS);
		}
		catch (Exception ex) {
			this.listenerRetryScheduled.set(false);
			log.warn("[authz] 调度监听重试失败: {}", ex.getMessage());
		}
	}

	private void readRemote(String trigger) {
		ConfigService configService = configServiceOrNull("回读鉴权快照");
		if (configService == null) {
			return;
		}
		try {
			String content = configService.getConfig(this.properties.getDataId(), this.properties.getGroup(),
					GET_CONFIG_TIMEOUT_MS);
			if (content == null || content.isBlank()) {
				log.debug("[authz] 远端暂无鉴权快照（{}），等待管理端发布", trigger);
				return;
			}
			apply(content, trigger);
		}
		catch (NacosException ex) {
			this.lastError = "read " + trigger + ": " + ex.getMessage();
			log.warn("[authz] 读取鉴权快照失败 [{}@{}]（{}），保留当前快照", this.properties.getDataId(),
					this.properties.getGroup(), trigger, ex);
		}
	}

	private void apply(String content, String trigger) {
		if (content == null || content.equals(this.lastContent)) {
			return;
		}
		if (this.store.apply(content)) {
			this.lastContent = content;
			this.lastError = null;
		}
		else {
			this.lastError = "apply " + trigger + ": invalid payload";
			log.warn("[authz] 鉴权快照应用失败（{}），保留旧快照", trigger);
		}
	}

	private ConfigService configServiceOrNull(String scene) {
		try {
			return this.operationService.getConfigService();
		}
		catch (Exception ex) {
			log.error("[authz] 获取 Nacos ConfigService 失败（{}）", scene, ex);
			return null;
		}
	}

}
