package com.xingshu.mcp.gateway.metrics;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import com.alibaba.cloud.ai.mcp.gateway.core.McpGatewayToolDefinition;
import com.alibaba.cloud.ai.mcp.gateway.core.McpGatewayToolManager;
import com.alibaba.cloud.ai.mcp.gateway.nacos.callback.NacosMcpGatewayToolCallback;
import io.modelcontextprotocol.server.McpSyncServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.ai.mcp.McpToolUtils;
import org.springframework.lang.Nullable;

/**
 * 带指标探针的同步工具管理器：替换官方 NacosMcpSyncGatewayToolsProvider（官方 Bean 标注了
 * @ConditionalOnMissingBean，本实现注册后官方自动退位），语义与官方保持一致。
 */
public class InstrumentedSyncToolManager implements McpGatewayToolManager {

	private static final Logger log = LoggerFactory.getLogger(InstrumentedSyncToolManager.class);

	private final McpSyncServer mcpSyncServer;

	private final GatewayMetricsRegistry registry;

	/** 工具名 → 原始回调（remove 时 close 释放 Nacos 监听器）。 */
	private final Map<String, NacosMcpGatewayToolCallback> rawCallbacks = new ConcurrentHashMap<>();

	/** 工具名 → 工具定义（供 /internal/gateway/tools 输出 enabled 等元数据）。 */
	private final Map<String, McpGatewayToolDefinition> definitions = new ConcurrentHashMap<>();

	public InstrumentedSyncToolManager(McpSyncServer mcpSyncServer, GatewayMetricsRegistry registry) {
		this.mcpSyncServer = mcpSyncServer;
		this.registry = registry;
	}

	@Override
	public void addTool(McpGatewayToolDefinition toolDefinition) {
		try {
			removeTool(toolDefinition.name());
		}
		catch (Exception e) {
			log.warn("cleanup before re-register tool [{}] failed: {}", toolDefinition.name(), e.getMessage());
		}
		NacosMcpGatewayToolCallback raw = new NacosMcpGatewayToolCallback(toolDefinition);
		rawCallbacks.put(toolDefinition.name(), raw);
		definitions.put(toolDefinition.name(), toolDefinition);
		mcpSyncServer.addTool(McpToolUtils.toSyncToolSpecification(new InstrumentedToolCallback(raw, registry)));
		log.info("registered instrumented tool [{}]", toolDefinition.name());
	}

	@Override
	public void removeTool(String toolName) {
		NacosMcpGatewayToolCallback raw = rawCallbacks.remove(toolName);
		definitions.remove(toolName);
		if (raw != null) {
			raw.close();
		}
		mcpSyncServer.removeTool(toolName);
	}

	/** 供 /internal/gateway/tools 查询工具 enabled 元数据；未知工具返回 null。 */
	@Nullable
	public Boolean enabledOf(String toolName) {
		McpGatewayToolDefinition definition = definitions.get(toolName);
		return definition == null ? null : definition.getEnabled();
	}

}
