package com.xingshu.mcp.gateway.internal;

import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import com.alibaba.cloud.ai.mcp.gateway.nacos.properties.NacosMcpGatewayProperties;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * 服务清单生效状态（《02-网关扩展设计》§3.2）。 动态清单扩展由 DynamicServiceListRefresher 订阅
 * Nacos 配置后调用 markRefresh / markConfigError 更新状态；无远端配置时仍来自启动配置（BOOTSTRAP_YML）。
 */
@Component
public class ServiceListStatus {

	/** 清单来源：Nacos 配置中心 / 启动配置。 */
	public static final String SOURCE_NACOS_CONFIG = "NACOS_CONFIG";

	public static final String SOURCE_BOOTSTRAP_YML = "BOOTSTRAP_YML";

	private final ObjectProvider<NacosMcpGatewayProperties> gatewayProperties;

	private volatile String source = SOURCE_BOOTSTRAP_YML;

	private volatile Instant lastRefreshTime;

	private volatile String lastTrigger;

	private final AtomicLong configErrorCount = new AtomicLong();

	private volatile String lastError;

	/** Nacos 配置监听是否已注册成功（false 时清单变更只能靠 30s 回读兜底）。 */
	private volatile boolean listenerRegistered;

	/** 最近一次回读远端配置的时间（心跳，用于区分「监听正常但无变更」与「链路已断」）。 */
	private volatile Instant lastReadTime;

	/** 最近一次回读失败原因。 */
	private volatile String lastReadError;

	/** 当前生效的虚拟 MCP Server 分组快照（多 Server 模式）。 */
	private volatile List<Map<String, Object>> servers = List.of();

	public ServiceListStatus(ObjectProvider<NacosMcpGatewayProperties> gatewayProperties) {
		this.gatewayProperties = gatewayProperties;
	}

	/** 应用清单成功后写入当前分组快照。 */
	public void markServers(List<Map<String, Object>> servers) {
		this.servers = (servers == null) ? List.of() : List.copyOf(servers);
	}

	/** 一次清单刷新成功后调用。 */
	public void markRefresh(String source, String trigger) {
		this.source = source;
		this.lastTrigger = trigger;
		this.lastRefreshTime = Instant.now();
	}

	/** 清单解析 / 应用失败后调用（保留上一次生效值）。 */
	public void markConfigError(String error) {
		this.configErrorCount.incrementAndGet();
		this.lastError = error;
	}

	/** 配置监听注册结果。 */
	public void markListening(boolean registered) {
		this.listenerRegistered = registered;
	}

	/** 回读远端配置成功（心跳，含「远端无配置」）。 */
	public void markReadSuccess() {
		this.lastReadTime = Instant.now();
		this.lastReadError = null;
	}

	/** 回读远端配置失败（超时 / 连接异常）。 */
	public void markReadError(String error) {
		this.lastReadTime = Instant.now();
		this.lastReadError = error;
	}

	public Map<String, Object> snapshot() {
		Map<String, Object> map = new LinkedHashMap<>();
		map.put("serviceNames", currentServiceNames());
		map.put("servers", this.servers);
		map.put("source", source);
		if (lastRefreshTime != null) {
			map.put("lastRefreshTime", DateTimeFormatter.ISO_INSTANT.format(lastRefreshTime));
		}
		if (lastTrigger != null) {
			map.put("lastTrigger", lastTrigger);
		}
		map.put("listenerRegistered", listenerRegistered);
		if (lastReadTime != null) {
			map.put("lastReadTime", DateTimeFormatter.ISO_INSTANT.format(lastReadTime));
		}
		if (lastReadError != null) {
			map.put("lastReadError", lastReadError);
		}
		map.put("configErrorCount", configErrorCount.get());
		if (lastError != null) {
			map.put("lastError", lastError);
		}
		return map;
	}

	private List<String> currentServiceNames() {
		if (!this.servers.isEmpty()) {
			Set<String> names = new LinkedHashSet<>();
			for (Map<String, Object> row : this.servers) {
				if (row.get("serviceNames") instanceof List<?> list) {
					for (Object item : list) {
						if (item instanceof String name && !name.isBlank()) {
							names.add(name);
						}
					}
				}
			}
			return new ArrayList<>(names);
		}
		NacosMcpGatewayProperties properties = gatewayProperties.getIfAvailable();
		if (properties == null || properties.getServiceNames() == null) {
			return List.of();
		}
		return new ArrayList<>(properties.getServiceNames());
	}

}
