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

import com.alibaba.cloud.ai.mcp.gateway.nacos.properties.NacosMcpGatewayProperties;
import com.alibaba.cloud.ai.mcp.nacos.service.NacosMcpOperationService;
import com.alibaba.nacos.api.config.ConfigService;
import com.alibaba.nacos.api.config.listener.AbstractListener;
import com.alibaba.nacos.api.exception.NacosException;
import com.xingshu.mcp.gateway.multi.DynamicMcpServerManager;
import com.xingshu.mcp.gateway.multi.GatewayServerSpec;
import com.xingshu.mcp.gateway.multi.MultiServerProperties;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * 多虚拟 MCP Server 清单监听与收敛。
 *
 * <p>
 * 管理端全量发布 {@code mcp-gateway-service-list.json}，契约同时兼容两种形态：
 * </p>
 *
 * <pre>
 * // 多 Server（新）
 * {"serviceNames":[...并集...],
 *  "servers":[{"name":"finance","endpoint":"/mcp/finance","serverName":"xingshu-finance",
 *              "serverVersion":"1.0.0","serviceNames":["order-service"]}]}
 *
 * // 单 Server（旧，映射为 default 组，端点 /mcp）
 * {"serviceNames":["order-service"]}
 * </pre>
 *
 * <p>
 * 组件职责：注册/回读 Nacos 配置、解析并校验清单、交给 {@link DynamicMcpServerManager} 增量收敛、
 * 更新 {@link ServiceListStatus} 快照，以及周期性触发工具自愈对账。
 * </p>
 */
@Component
@ConditionalOnProperty(prefix = "xingshu.mcp.gateway.multi-server", name = "enabled", havingValue = "true",
		matchIfMissing = true)
public class DynamicServiceListRefresher implements SmartInitializingSingleton {

	private static final Logger log = LoggerFactory.getLogger(DynamicServiceListRefresher.class);

	private static final long GET_CONFIG_TIMEOUT_MS = 5000L;

	/** 监听注册失败后的重试间隔。 */
	private static final long LISTENER_RETRY_SECONDS = 10L;

	/** 配置回读兜底间隔（与 watcher 的 30s 轮询同频）。 */
	private static final long CONFIG_RECONCILE_INTERVAL_SECONDS = 30L;

	private static final String DEFAULT_GROUP = "default";

	private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
	};

	private final NacosMcpGatewayProperties gatewayProperties;

	private final NacosMcpOperationService operationService;

	private final ServiceListStatus status;

	private final GatewayInternalProperties properties;

	private final MultiServerProperties multiServerProperties;

	private final DynamicMcpServerManager serverManager;

	private final GatewayToolReconciler toolReconciler;

	/** Jackson 3（Spring Boot 4 / Spring AI 2.x 默认），不再依赖传递进来的 Jackson 2。 */
	private final JsonMapper jsonMapper = JsonMapper.builder().build();

	private final ExecutorService listenerExecutor = Executors.newSingleThreadExecutor(runnable -> {
		Thread thread = new Thread(runnable, "service-list-refresher");
		thread.setDaemon(true);
		return thread;
	});

	/** 监听重试 + 回读兜底 + 工具对账共用的调度线程。 */
	private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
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

	/** 上次成功应用的清单，用于跳过无变更回读。 */
	private volatile List<GatewayServerSpec> lastApplied = List.of();

	public DynamicServiceListRefresher(NacosMcpGatewayProperties gatewayProperties,
			NacosMcpOperationService operationService, ServiceListStatus status, GatewayInternalProperties properties,
			MultiServerProperties multiServerProperties, DynamicMcpServerManager serverManager,
			GatewayToolReconciler toolReconciler) {
		this.gatewayProperties = gatewayProperties;
		this.operationService = operationService;
		this.status = status;
		this.properties = properties;
		this.multiServerProperties = multiServerProperties;
		this.serverManager = serverManager;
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
			log.error("启动读取服务清单失败，回退到启动配置", e);
			applyLocalBootstrap("BOOTSTRAP_YML");
		}
		// 3. 回读兜底：推送丢失/断链/监听注册失败时，≤30s 内仍可收敛
		this.scheduler.scheduleWithFixedDelay(() -> reconcileConfig(config), CONFIG_RECONCILE_INTERVAL_SECONDS,
				CONFIG_RECONCILE_INTERVAL_SECONDS, TimeUnit.SECONDS);
		// 4. 工具自愈对账：以 Nacos 期望状态校正运行态工具集合
		long reconcileInterval = config.getReconcileIntervalSeconds();
		if (reconcileInterval > 0) {
			this.scheduler.scheduleWithFixedDelay(this::safeReconcileTools, reconcileInterval, reconcileInterval,
					TimeUnit.SECONDS);
		}
		log.info("多 Server 清单守护已启动 [{}@{}]，trigger-immediate={}，回读间隔={}s，工具对账间隔={}s", config.getDataId(),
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
	private void reconcileConfig(GatewayInternalProperties.ServiceList config) {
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
					applyLocalBootstrap("BOOTSTRAP_YML");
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
			if ("BOOTSTRAP_REMOTE".equals(trigger)) {
				applyLocalBootstrap("BOOTSTRAP_YML");
			}
		}
	}

	/** 无远端清单时，以 yml 的 service-names 构造 default 分组兜底。 */
	private void applyLocalBootstrap(String trigger) {
		List<String> names = this.gatewayProperties.getServiceNames();
		if (names == null || names.isEmpty()) {
			log.info("启动配置中没有服务清单，等待远端配置下发");
			return;
		}
		List<GatewayServerSpec> specs = List.of(new GatewayServerSpec(DEFAULT_GROUP,
				this.multiServerProperties.getDefaultEndpoint(), this.multiServerProperties.getDefaultServerName(),
				this.multiServerProperties.getDefaultServerVersion(), names));
		applySpecs(specs, ServiceListStatus.SOURCE_BOOTSTRAP_YML, trigger, true);
	}

	/**
	 * 清单变更入口（启动读取 + 配置监听 + 回读兜底）。
	 *
	 * <p>
	 * 解析失败 → 保留旧清单并标记错误；成功且内容变化 → 交给多 Server 管理器收敛。
	 * 内容未变化的回读不触发收敛，避免每 30s 空跑一次全量 diff。
	 * </p>
	 */
	private void apply(String content, String trigger) {
		List<GatewayServerSpec> specs = parse(content);
		if (specs == null) {
			return;
		}
		applySpecs(specs, ServiceListStatus.SOURCE_NACOS_CONFIG, trigger, "BOOTSTRAP_REMOTE".equals(trigger));
	}

	private void applySpecs(List<GatewayServerSpec> specs, String source, String trigger, boolean force) {
		synchronized (this.refreshLock) {
			if (!force && specs.equals(this.lastApplied)) {
				log.debug("服务清单未变化（{}），跳过收敛", trigger);
				return;
			}
			this.serverManager.reconcile(specs);
			this.lastApplied = specs;
			this.status.markServers(this.serverManager.snapshot());
			if (force || this.properties.getServiceList().isTriggerImmediate()) {
				safeReconcileTools();
			}
			this.status.markRefresh(source, trigger);
		}
		log.info("服务清单已更新（{}），共 {} 个分组", trigger, specs.size());
	}

	/**
	 * 解析并校验清单内容。返回 null 表示非法（已标记 {@link ServiceListStatus#markConfigError(String)}）。
	 */
	private List<GatewayServerSpec> parse(String content) {
		try {
			Map<String, Object> root = this.jsonMapper.readValue(content, MAP_TYPE);
			if (root == null) {
				return invalid("清单为空");
			}
			Object serversNode = root.get("servers");
			if (serversNode instanceof List<?> list) {
				return parseServers(list);
			}
			if (root.get("serviceNames") instanceof List<?> list) {
				return List.of(new GatewayServerSpec(DEFAULT_GROUP,
						this.multiServerProperties.getDefaultEndpoint(),
						this.multiServerProperties.getDefaultServerName(),
						this.multiServerProperties.getDefaultServerVersion(), stringList(list, true)));
			}
			return invalid("缺少 servers 或 serviceNames 数组");
		}
		catch (Exception e) {
			return invalid("JSON 解析失败: " + e.getMessage());
		}
	}

	private List<GatewayServerSpec> parseServers(List<?> list) {
		List<GatewayServerSpec> specs = new ArrayList<>();
		Set<String> names = new LinkedHashSet<>();
		for (Object item : list) {
			if (!(item instanceof Map<?, ?> entry)) {
				return invalid("servers 元素必须是对象");
			}
			String name = text(entry.get("name"));
			if (name == null) {
				return invalid("servers 元素缺少 name");
			}
			if (!names.add(name)) {
				return invalid("servers 存在重复 name: " + name);
			}
			String endpoint = defaultIfBlank(text(entry.get("endpoint")),
					this.multiServerProperties.getDefaultEndpoint());
			String serverName = defaultIfBlank(text(entry.get("serverName")),
					this.multiServerProperties.getDefaultServerName());
			String serverVersion = defaultIfBlank(text(entry.get("serverVersion")),
					this.multiServerProperties.getDefaultServerVersion());
			Object servicesNode = entry.get("serviceNames");
			List<String> services = (servicesNode instanceof List<?> servicesList)
					? stringList(servicesList, true) : List.of();
			try {
				specs.add(new GatewayServerSpec(name, endpoint, serverName, serverVersion, services));
			}
			catch (IllegalArgumentException e) {
				return invalid("servers 元素非法（" + name + "）: " + e.getMessage());
			}
		}
		return specs;
	}

	private static List<String> stringList(List<?> list, boolean skipBlank) {
		Set<String> values = new LinkedHashSet<>();
		for (Object item : list) {
			if (!(item instanceof String value)) {
				continue;
			}
			if (skipBlank && value.isBlank()) {
				continue;
			}
			values.add(value.strip());
		}
		return new ArrayList<>(values);
	}

	private static String text(Object value) {
		return (value instanceof String text && !text.isBlank()) ? text.strip() : null;
	}

	private static String defaultIfBlank(String value, String fallback) {
		return (value == null || value.isBlank()) ? fallback : value;
	}

	private List<GatewayServerSpec> invalid(String reason) {
		String message = "服务清单配置非法（" + reason + "），保留旧清单";
		log.warn(message);
		this.status.markConfigError(message);
		return null;
	}

}
