package com.xingshu.mcp.gateway.internal;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import jakarta.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import com.alibaba.cloud.ai.mcp.gateway.nacos.properties.NacosMcpGatewayProperties;
import com.alibaba.cloud.ai.mcp.gateway.nacos.watcher.NacosMcpGatewayToolsWatcher;
import com.alibaba.cloud.ai.mcp.nacos.service.NacosMcpOperationService;
import com.alibaba.nacos.api.config.ConfigService;
import com.alibaba.nacos.api.config.listener.AbstractListener;
import com.alibaba.nacos.api.exception.NacosException;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * 动态服务清单监听（《02-网关扩展设计》§3.2）。
 *
 * <p>
 * 管理端 admin-service 通过 {@code ServiceListPublisher} 全量发布服务清单到 Nacos 配置
 * {@code mcp-gateway-service-list.json}（group {@code mcp-gateway}）。本组件订阅该配置：
 * </p>
 * <ol>
 * <li><b>注册监听</b>：与首次读取解耦，读取超时/失败不影响监听注册；注册失败按 10s 退避重试，
 * 直至成功（避免启动瞬间 Nacos 连接未就绪导致进程全程不监听）。</li>
 * <li><b>启动读取</b>：存在远端清单则 {@code setServiceNames} 覆盖启动配置（yml 兜底），不存在则保留 yml 清单。</li>
 * <li><b>30s 回读兜底</b>：定时重新 {@code getConfig} 并与内存清单比对，不一致即走同一条
 * {@code apply} 路径收敛。配置推送丢失、长连接断链、监听注册失败时不再需要重启网关。</li>
 * <li><b>工具自愈对账</b>：独立周期调用 {@link GatewayToolReconciler}，兜住上游 watcher 的缓存缺陷。</li>
 * <li>解析失败（非法 JSON / 缺 serviceNames 数组 / 元素空串）→ 保留旧清单并标记
 * {@link ServiceListStatus#markConfigError(String)}；空数组为合法状态，表示全部服务均已下线。</li>
 * </ol>
 */
@Component
@ConditionalOnProperty(prefix = "spring.ai.alibaba.mcp.gateway", name = "enabled", havingValue = "true")
public class DynamicServiceListRefresher implements SmartInitializingSingleton {

	private static final Logger log = LoggerFactory.getLogger(DynamicServiceListRefresher.class);

	private static final long GET_CONFIG_TIMEOUT_MS = 5000L;

	/** 监听注册失败后的重试间隔。 */
	private static final long LISTENER_RETRY_SECONDS = 10L;

	/** 配置回读兜底间隔（与 watcher 的 30s 轮询同频）。 */
	private static final long CONFIG_RECONCILE_INTERVAL_SECONDS = 30L;

	private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
	};

	private final NacosMcpGatewayProperties gatewayProperties;

	private final NacosMcpOperationService operationService;

	private final ServiceListStatus status;

	private final GatewayInternalProperties properties;

	private final ObjectProvider<NacosMcpGatewayToolsWatcher> watcherProvider;

	private final GatewayToolReconciler toolReconciler;

	/** Jackson 3（Spring Boot 4 / Spring AI 2.x 默认），不再依赖传递进来的 Jackson 2。 */
	private final JsonMapper jsonMapper = JsonMapper.builder().build();

	private final ExecutorService listenerExecutor = Executors
		.newSingleThreadExecutor(runnable -> {
			Thread thread = new Thread(runnable, "service-list-refresher");
			thread.setDaemon(true);
			return thread;
		});

	/** 监听重试 + 回读兜底 + 工具对账共用的调度线程。 */
	private final ScheduledExecutorService scheduler = Executors
		.newSingleThreadScheduledExecutor(runnable -> {
			Thread thread = new Thread(runnable, "service-list-reconciler");
			thread.setDaemon(true);
			return thread;
		});

	/** 监听器实例复用：重试注册时按同一 key 覆盖，不会产生重复回调。 */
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

	private final Object refreshLock = new Object();

	private volatile boolean listenerRegistered;

	private final AtomicBoolean listenerRetryScheduled = new AtomicBoolean(false);

	public DynamicServiceListRefresher(NacosMcpGatewayProperties gatewayProperties,
			NacosMcpOperationService operationService, ServiceListStatus status, GatewayInternalProperties properties,
			ObjectProvider<NacosMcpGatewayToolsWatcher> watcherProvider, GatewayToolReconciler toolReconciler) {
		this.gatewayProperties = gatewayProperties;
		this.operationService = operationService;
		this.status = status;
		this.properties = properties;
		this.watcherProvider = watcherProvider;
		this.toolReconciler = toolReconciler;
	}

	@Override
	public void afterSingletonsInstantiated() {
		GatewayInternalProperties.ServiceList config = this.properties.getServiceList();
		// 1. 先注册监听：即使随后的 getConfig 超时，后续变更仍能收到推送
		ensureListener(config);
		// 2. 启动读取一次远端清单（远端存在则以远端为准，避免重启后残留旧工具）
		try {
			readRemote(config, "BOOTSTRAP_REMOTE");
		}
		catch (Exception e) {
			log.error("启动读取服务清单失败，保留启动配置", e);
		}
		// 3. 回读兜底：推送丢失/断链/监听注册失败时，≤30s 内仍可收敛
		this.scheduler.scheduleWithFixedDelay(() -> reconcile(config), CONFIG_RECONCILE_INTERVAL_SECONDS,
				CONFIG_RECONCILE_INTERVAL_SECONDS, TimeUnit.SECONDS);
		// 4. 工具自愈对账：以 Nacos 期望状态校正运行态工具集合
		long reconcileInterval = config.getReconcileIntervalSeconds();
		if (reconcileInterval > 0) {
			this.scheduler.scheduleWithFixedDelay(this::safeReconcileTools, reconcileInterval, reconcileInterval,
					TimeUnit.SECONDS);
		}
		log.info("服务清单守护已启动 [{}@{}]，trigger-immediate={}，回读间隔={}s，工具对账间隔={}s", config.getDataId(),
				config.getGroup(), config.isTriggerImmediate(), CONFIG_RECONCILE_INTERVAL_SECONDS, reconcileInterval);
	}

	@PreDestroy
	public void destroy() {
		this.scheduler.shutdownNow();
		this.listenerExecutor.shutdownNow();
	}

	private void safeReconcileTools() {
		try {
			this.toolReconciler.reconcile();
		}
		catch (Exception e) {
			log.error("工具自愈对账异常: {}", e.getMessage(), e);
		}
	}

	/**
	 * 注册 Nacos 配置监听（幂等）：失败时按 {@link #LISTENER_RETRY_SECONDS} 重试，直到成功。
	 */
	private synchronized void ensureListener(GatewayInternalProperties.ServiceList config) {
		if (this.listenerRegistered) {
			return;
		}
		ConfigService configService = configServiceOrNull("注册监听");
		if (configService == null) {
			this.status.markListening(false);
			scheduleListenerRetry(config);
			return;
		}
		try {
			configService.addListener(config.getDataId(), config.getGroup(), this.configListener);
			this.listenerRegistered = true;
			this.status.markListening(true);
			log.info("已监听服务清单配置 [{}@{}]", config.getDataId(), config.getGroup());
		}
		catch (NacosException e) {
			this.status.markListening(false);
			this.status.markConfigError("注册服务清单监听失败: " + e.getMessage());
			log.error("注册服务清单监听失败 [{}@{}]，{}s 后重试", config.getDataId(), config.getGroup(),
					LISTENER_RETRY_SECONDS, e);
			scheduleListenerRetry(config);
		}
	}

	private void scheduleListenerRetry(GatewayInternalProperties.ServiceList config) {
		// 只允许一个重试任务在排：回读线程与重试线程都会调 ensureListener，避免任务堆积
		if (!this.listenerRetryScheduled.compareAndSet(false, true)) {
			return;
		}
		try {
			this.scheduler.schedule(() -> {
				this.listenerRetryScheduled.set(false);
				ensureListener(config);
			}, LISTENER_RETRY_SECONDS, TimeUnit.SECONDS);
		}
		catch (Exception e) {
			this.listenerRetryScheduled.set(false);
			log.warn("调度服务清单监听重试失败: {}", e.getMessage());
		}
	}

	/** 获取 Nacos ConfigService；异常时记录状态并返回 null（由调用方降级/重试）。 */
	private ConfigService configServiceOrNull(String scene) {
		try {
			return this.operationService.getConfigService();
		}
		catch (Exception e) {
			this.status.markReadError("获取 Nacos ConfigService 失败: " + e.getMessage());
			log.error("获取 Nacos ConfigService 失败（{}）", scene, e);
			return null;
		}
	}

	/**
	 * 回读兜底：重新拉取远端清单并与内存比对，不一致则走 {@code apply}（含重新注册缺失的监听）。
	 */
	private void reconcile(GatewayInternalProperties.ServiceList config) {
		try {
			if (!this.listenerRegistered) {
				ensureListener(config);
			}
			readRemote(config, "PERIODIC_RECONCILE");
		}
		catch (Exception e) {
			log.warn("服务清单回读异常: {}", e.getMessage());
		}
	}

	/**
	 * 读取远端清单并应用。读取失败只记录状态，不改变当前清单。
	 */
	private void readRemote(GatewayInternalProperties.ServiceList config, String trigger) {
		ConfigService configService = configServiceOrNull("回读清单");
		if (configService == null) {
			return;
		}
		try {
			String content = configService.getConfig(config.getDataId(), config.getGroup(), GET_CONFIG_TIMEOUT_MS);
			this.status.markReadSuccess();
			if (content == null || content.isBlank()) {
				if ("BOOTSTRAP_REMOTE".equals(trigger)) {
					log.info("远端无服务清单配置 [{}@{}]，使用启动配置（BOOTSTRAP_YML）", config.getDataId(),
							config.getGroup());
				}
				else {
					log.debug("远端无服务清单配置，保留当前清单（{}）", trigger);
				}
				return;
			}
			apply(content, trigger);
		}
		catch (NacosException e) {
			this.status.markReadError("读取服务清单配置失败: " + e.getMessage());
			log.error("读取服务清单配置失败 [{}@{}]（{}），保留当前清单", config.getDataId(), config.getGroup(), trigger,
					e);
		}
	}

	/**
	 * 清单变更入口（启动读取 + 配置监听 + 回读兜底）。
	 *
	 * <p>
	 * 解析失败 → 保留旧清单并标记错误；成功且内容变化 → 更新 properties、按需立即收敛、更新来源标记。
	 * 内容未变化的回读不触发收敛，避免每 30s 空跑一次全量 diff。
	 * </p>
	 */
	private void apply(String content, String trigger) {
		List<String> names = parseServiceNames(content);
		if (names == null) {
			return;
		}
		synchronized (this.refreshLock) {
			List<String> current = this.gatewayProperties.getServiceNames();
			boolean unchanged = names.equals(current == null ? List.<String>of() : current);
			boolean bootstrap = "BOOTSTRAP_REMOTE".equals(trigger);
			if (unchanged && !bootstrap) {
				log.debug("服务清单未变化（{}），跳过收敛", trigger);
				return;
			}
			this.gatewayProperties.setServiceNames(names);
			if (bootstrap || this.properties.getServiceList().isTriggerImmediate()) {
				converge();
			}
			this.status.markRefresh(ServiceListStatus.SOURCE_NACOS_CONFIG, trigger);
		}
		log.info("服务清单已更新（{}），共 {} 个服务: {}", trigger, names.size(), names);
	}

	/**
	 * 解析并校验清单内容。返回 null 表示非法（已标记 {@link ServiceListStatus#markConfigError(String)}）。
	 */
	private List<String> parseServiceNames(String content) {
		try {
			Map<String, Object> root = this.jsonMapper.readValue(content, MAP_TYPE);
			Object serviceNames = (root == null) ? null : root.get("serviceNames");
			// 空数组是合法状态（全部服务均已下线），仅缺字段/非数组才拒绝
			if (!(serviceNames instanceof List<?> list)) {
				return invalid("缺少 serviceNames 数组");
			}
			Set<String> names = new LinkedHashSet<>();
			for (Object item : list) {
				if (!(item instanceof String name) || name.isBlank()) {
					return invalid("serviceNames 包含空元素");
				}
				names.add(name.strip());
			}
			return new ArrayList<>(names);
		}
		catch (Exception e) {
			return invalid("JSON 解析失败: " + e.getMessage());
		}
	}

	private List<String> invalid(String reason) {
		String message = "服务清单配置非法（" + reason + "），保留旧清单";
		log.warn(message);
		this.status.markConfigError(message);
		return null;
	}

	/**
	 * 收敛工具：先走官方 watcher（增量更新，含新增/更新/移除已缓存服务的工具）， 再跑一轮自愈对账补齐 watcher
	 * 因缓存缺陷漏掉的工具、清理已下线服务的工具。
	 */
	private void converge() {
		NacosMcpGatewayToolsWatcher watcher = this.watcherProvider.getIfAvailable();
		if (watcher != null) {
			try {
				watcher.handleChange();
			}
			catch (Exception e) {
				log.error("watcher.handleChange 执行失败", e);
			}
		}
		safeReconcileTools();
	}

}
