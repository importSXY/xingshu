package com.xingshu.mcp.gateway.metrics;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import com.alibaba.cloud.ai.mcp.gateway.core.McpGatewayToolDefinition;
import com.alibaba.cloud.ai.mcp.gateway.core.McpGatewayToolManager;
import com.alibaba.cloud.ai.mcp.gateway.nacos.callback.NacosMcpGatewayToolCallback;
import com.alibaba.cloud.ai.mcp.gateway.nacos.definition.NacosMcpGatewayToolDefinition;
import com.xingshu.mcp.gateway.internal.GatewayToolRegistry;
import com.xingshu.mcp.gateway.multi.ToolSchemaGuard;
import io.modelcontextprotocol.server.McpServerFeatures.SyncToolSpecification;
import io.modelcontextprotocol.server.McpSyncServer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.ai.mcp.McpToolUtils;

/**
 * 带指标探针的同步工具管理器：替换官方 NacosMcpSyncGatewayToolsProvider（官方 Bean 标注了
 * {@code @ConditionalOnMissingBean}，本实现注册后官方自动退位）。
 *
 * <p>
 * 除指标外还承担两项工程职责：
 * </p>
 * <ol>
 * <li><b>注册表写入</b>：新增/移除工具时同步维护 {@link GatewayToolRegistry}；</li>
 * <li><b>删除幂等</b>：上游 2.1.0.1 的 {@code cleanupStaleServices} 对同一工具调用两次
 * {@code removeTool}（try 内一次、try 外一次），第二次必然抛「工具不存在」异常并打断后续清理。
 * 这里把「工具不存在」收敛为静默成功，使上游缺陷不产生副作用。</li>
 * </ol>
 */
public class InstrumentedSyncToolManager implements McpGatewayToolManager {

	private static final Logger log = LoggerFactory.getLogger(InstrumentedSyncToolManager.class);

	private final McpSyncServer mcpSyncServer;

	private final GatewayMetricsRegistry metricsRegistry;

	private final GatewayToolRegistry toolRegistry;

	/** 所属虚拟 MCP Server 分组（单 Server 模式为 null）。 */
	private final String group;

	/** 工具名 → 原始回调（remove 时 close 释放 Nacos 监听器）。 */
	private final Map<String, NacosMcpGatewayToolCallback> rawCallbacks = new ConcurrentHashMap<>();

	/** 工具名 → 工具定义（供内部端点输出 enabled 等元数据）。 */
	private final Map<String, McpGatewayToolDefinition> definitions = new ConcurrentHashMap<>();

	public InstrumentedSyncToolManager(McpSyncServer mcpSyncServer, GatewayMetricsRegistry metricsRegistry,
			GatewayToolRegistry toolRegistry) {
		this(mcpSyncServer, metricsRegistry, toolRegistry, null);
	}

	public InstrumentedSyncToolManager(McpSyncServer mcpSyncServer, GatewayMetricsRegistry metricsRegistry,
			GatewayToolRegistry toolRegistry, String group) {
		this.mcpSyncServer = mcpSyncServer;
		this.metricsRegistry = metricsRegistry;
		this.toolRegistry = toolRegistry;
		this.group = group;
	}

	@Override
	public void addTool(McpGatewayToolDefinition toolDefinition) {
		NacosMcpGatewayToolCallback raw = new NacosMcpGatewayToolCallback(toolDefinition);
		SyncToolSpecification specification = McpToolUtils
			.toSyncToolSpecification(new InstrumentedToolCallback(raw, this.metricsRegistry));
		// schema 不合规的工具跳过注册，避免 addTool 抛异常打断同批工具；已有同名工具保持原样
		if (!ToolSchemaGuard.accepts(this.group, specification.tool())) {
			closeQuietly(raw);
			return;
		}
		try {
			removeTool(toolDefinition.name());
		}
		catch (Exception e) {
			log.warn("cleanup before re-register tool [{}] failed: {}", toolDefinition.name(), e.getMessage());
		}
		this.rawCallbacks.put(toolDefinition.name(), raw);
		this.definitions.put(toolDefinition.name(), toolDefinition);
		try {
			this.mcpSyncServer.addTool(specification);
		}
		catch (RuntimeException e) {
			// 预检通过但注册仍失败：回滚登记，避免注册表与实际能力不一致
			this.rawCallbacks.remove(toolDefinition.name());
			this.definitions.remove(toolDefinition.name());
			closeQuietly(raw);
			log.warn("register tool [{}] on MCP server failed: {}", toolDefinition.name(), e.getMessage());
			return;
		}
		this.toolRegistry.register(toolDefinition.name(), remoteToolNameOf(toolDefinition),
				toolDefinition.getDescription(), toolDefinition.getEnabled(), this.group);
		log.info("registered instrumented tool [{}]", toolDefinition.name());
	}

	private static void closeQuietly(NacosMcpGatewayToolCallback raw) {
		try {
			raw.close();
		}
		catch (Exception e) {
			log.debug("close rejected tool callback failed: {}", e.getMessage());
		}
	}

	@Override
	public void removeTool(String toolName) {
		NacosMcpGatewayToolCallback raw = this.rawCallbacks.remove(toolName);
		this.definitions.remove(toolName);
		this.toolRegistry.unregister(toolName);
		if (raw != null) {
			try {
				raw.close();
			}
			catch (Exception e) {
				log.warn("close callback for tool [{}] failed: {}", toolName, e.getMessage());
			}
		}
		try {
			this.mcpSyncServer.removeTool(toolName);
		}
		catch (Exception e) {
			// 幂等语义：工具本就不在 MCP Server 上（已被移除或从未注册）视为成功
			log.debug("tool [{}] was not registered on MCP server, ignore: {}", toolName, e.getMessage());
		}
	}

	/** 供内部端点查询工具 enabled 元数据；未知工具返回 null。 */
	@Nullable
	public Boolean enabledOf(String toolName) {
		McpGatewayToolDefinition definition = this.definitions.get(toolName);
		return definition == null ? null : definition.getEnabled();
	}

	@Nullable
	private static String remoteToolNameOf(McpGatewayToolDefinition definition) {
		if (definition instanceof NacosMcpGatewayToolDefinition nacosDefinition) {
			return nacosDefinition.getRemoteToolName();
		}
		return null;
	}

}
