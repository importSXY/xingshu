package com.xingshu.mcp.gateway.internal;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.xingshu.mcp.gateway.metrics.GatewayMetricsRegistry;

/**
 * 网关已注册工具元数据注册表（唯一事实源）。
 *
 * <p>
 * 工具的注册有两条路径：启动期 {@code McpGatewayToolCallbackProvider}（由 Spring AI 的 MCP
 * Server 自动装配注册）与运行期 {@code McpGatewayToolManager}（watcher 增删）。两条路径都写入本
 * 注册表，从而：
 * </p>
 * <ul>
 * <li>内部端点不再需要访问 {@code McpSyncServer}（其 {@code listTools()} 内部是
 * {@code Mono.block()}，在 reactor 事件循环线程上调用会抛异常）；</li>
 * <li>下线清理与自愈对账以本表为「实际状态」，不依赖上游 watcher 的私有缓存。</li>
 * </ul>
 */
@Component
public class GatewayToolRegistry {

	private static final Logger log = LoggerFactory.getLogger(GatewayToolRegistry.class);

	/**
	 * 已注册工具元数据。命名规则沿用 {@code {service}_tools_{tool}}；{@code group} 为所属虚拟
	 * MCP Server（多 Server 模式下用于按分组清理与统计）。
	 */
	public record ToolEntry(String name, String service, String remoteToolName, String description,
			@Nullable Boolean enabled, @Nullable String group) {
	}

	private final ConcurrentMap<String, ToolEntry> tools = new ConcurrentHashMap<>();

	/**
	 * 记录一次工具注册。{@code remoteToolName} 为 null 时按命名约定反解。
	 */
	public void register(String name, @Nullable String remoteToolName, @Nullable String description,
			@Nullable Boolean enabled) {
		register(name, remoteToolName, description, enabled, null);
	}

	/**
	 * 记录一次工具注册并归属到虚拟 MCP Server 分组。
	 */
	public void register(String name, @Nullable String remoteToolName, @Nullable String description,
			@Nullable Boolean enabled, @Nullable String group) {
		String service = GatewayMetricsRegistry.serviceOf(name);
		String raw = (remoteToolName != null && !remoteToolName.isBlank()) ? remoteToolName
				: GatewayMetricsRegistry.rawToolName(name);
		ToolEntry previous = this.tools.put(name, new ToolEntry(name, service, raw, description, enabled, group));
		if (previous == null) {
			log.debug("工具注册表新增 [{}]（服务 {}，分组 {}）", name, service, group);
		}
	}

	public void unregister(String name) {
		if (this.tools.remove(name) != null) {
			log.debug("工具注册表移除 [{}]", name);
		}
	}

	public boolean contains(String name) {
		return this.tools.containsKey(name);
	}

	/** 已注册工具名快照。 */
	public Set<String> names() {
		return new LinkedHashSet<>(this.tools.keySet());
	}

	/** 按名称排序的工具快照，供内部端点稳定输出。 */
	public List<ToolEntry> snapshot() {
		List<ToolEntry> entries = new ArrayList<>(this.tools.values());
		entries.sort(Comparator.comparing(ToolEntry::name));
		return entries;
	}

	public int size() {
		return this.tools.size();
	}

	/** 指定分组的工具数量。 */
	public int countByGroup(@Nullable String group) {
		int count = 0;
		for (ToolEntry entry : this.tools.values()) {
			if (group != null && group.equals(entry.group())) {
				count++;
			}
		}
		return count;
	}

}
