package com.xingshu.mcp.gateway.internal;

import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

import com.alibaba.cloud.ai.mcp.gateway.core.McpGatewayToolManager;
import com.alibaba.cloud.ai.mcp.gateway.nacos.definition.NacosMcpGatewayToolDefinition;
import com.alibaba.cloud.ai.mcp.nacos.service.NacosMcpOperationService;
import com.alibaba.cloud.ai.mcp.utils.NacosMcpProtocol;
import com.alibaba.nacos.api.ai.model.mcp.McpServerDetailInfo;
import com.alibaba.nacos.api.ai.model.mcp.McpServerRemoteServiceConfig;
import com.alibaba.nacos.api.ai.model.mcp.McpTool;
import com.alibaba.nacos.api.ai.model.mcp.McpToolMeta;
import com.alibaba.nacos.api.ai.model.mcp.McpToolSpecification;
import com.xingshu.mcp.gateway.multi.DynamicMcpServerManager;
import com.xingshu.mcp.gateway.multi.GroupServer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * 工具自愈对账器（多虚拟 Server 版）。
 *
 * <p>
 * 上游 {@code NacosMcpGatewayToolsWatcher} 仍有两个会导致「工具永久丢失」的缺陷：
 * </p>
 * <ol>
 * <li>先写 {@code serviceDetailInfoCache} 再应用工具变更：应用阶段抛异常后，下一轮轮询会因缓存命中
 * 而直接跳过该服务，直到进程重启才可能恢复；</li>
 * <li>{@code serviceNames} 为空时直接 return，不做下线清理。</li>
 * </ol>
 * <p>
 * 本类以「Nacos 中的期望状态」为准，按分组周期性对账 {@link GatewayToolRegistry} 中记录的「实际状态」，
 * 补齐缺失工具、摘除多余工具与已下线服务的工具。对账是幂等的，可与上游增量更新共存。
 * </p>
 */
@Component
@ConditionalOnProperty(prefix = "xingshu.mcp.gateway.multi-server", name = "enabled", havingValue = "true",
		matchIfMissing = true)
public class GatewayToolReconciler {

	private static final Logger log = LoggerFactory.getLogger(GatewayToolReconciler.class);

	private static final String TOOL_NAME_SEPARATOR = "_tools_";

	private static final String PROTOCOL_SSE = "mcp-sse";

	private final NacosMcpOperationService nacosMcpOperationService;

	private final GatewayToolRegistry toolRegistry;

	private final DynamicMcpServerManager serverManager;

	public GatewayToolReconciler(NacosMcpOperationService nacosMcpOperationService, GatewayToolRegistry toolRegistry,
			DynamicMcpServerManager serverManager) {
		this.nacosMcpOperationService = nacosMcpOperationService;
		this.toolRegistry = toolRegistry;
		this.serverManager = serverManager;
	}

	/**
	 * 全量对账：遍历所有活跃分组。
	 * @return 本轮变更的工具数量（新增 + 摘除），0 表示已收敛
	 */
	public int reconcile() {
		int changes = 0;
		for (GroupServer group : this.serverManager.activeGroups()) {
			changes += reconcileGroup(group);
		}
		if (changes > 0) {
			log.info("工具自愈对账完成，本轮变更 {} 个工具，当前注册工具数 {}", changes, this.toolRegistry.size());
		}
		return changes;
	}

	/**
	 * 单分组对账：只处理归属该分组的工具，避免跨组误删。
	 * @return 本轮变更的工具数量
	 */
	public int reconcileGroup(GroupServer group) {
		String groupName = group.spec().name();
		McpGatewayToolManager toolManager = group.toolManager();
		Set<String> desiredServices = new LinkedHashSet<>();
		for (String name : group.serviceNames()) {
			if (name != null && !name.isBlank()) {
				desiredServices.add(name.trim());
			}
		}

		int changes = 0;
		// 1. 本组已下线服务的工具清理（含清单被清空的情况）
		for (GatewayToolRegistry.ToolEntry entry : this.toolRegistry.snapshot()) {
			if (!groupName.equals(entry.group())) {
				continue;
			}
			if (entry.service() == null || desiredServices.contains(entry.service())) {
				continue;
			}
			if (removeTool(toolManager, entry.name())) {
				changes++;
			}
		}

		// 2. 在线服务逐一对账
		for (String serviceName : desiredServices) {
			changes += reconcileService(groupName, toolManager, serviceName);
		}
		return changes;
	}

	private int reconcileService(String groupName, McpGatewayToolManager toolManager, String serviceName) {
		McpServerDetailInfo detail;
		try {
			detail = this.nacosMcpOperationService.getServerDetail(serviceName);
		}
		catch (Exception e) {
			log.warn("获取 MCP 服务详情失败，跳过本轮对账 [{}]: {}", serviceName, e.getMessage());
			return 0;
		}
		if (detail == null) {
			log.warn("MCP 服务详情为空，跳过对账 [{}]", serviceName);
			return 0;
		}
		McpToolSpecification toolSpec = detail.getToolSpec();
		McpServerRemoteServiceConfig remoteConfig = detail.getRemoteServerConfig();
		if (toolSpec == null || toolSpec.getTools() == null || toolSpec.getToolsMeta() == null || remoteConfig == null) {
			return 0;
		}
		String protocol = NacosMcpProtocol.resolve(detail);
		if (!isSupportedProtocol(protocol)) {
			return 0;
		}

		String prefix = detail.getName() + TOOL_NAME_SEPARATOR;
		Map<String, McpToolMeta> toolsMeta = toolSpec.getToolsMeta();
		Set<String> desiredTools = new LinkedHashSet<>();
		int changes = 0;
		for (McpTool tool : toolSpec.getTools()) {
			McpToolMeta meta = toolsMeta.get(tool.getName());
			if (meta == null || !meta.isEnabled()) {
				continue;
			}
			String registeredName = prefix + tool.getName();
			desiredTools.add(registeredName);
			if (this.toolRegistry.contains(registeredName)) {
				continue;
			}
			try {
				toolManager.addTool(NacosMcpGatewayToolDefinition.builder()
					.name(registeredName)
					.remoteToolName(tool.getName())
					.description(tool.getDescription())
					.inputSchema(tool.getInputSchema())
					.protocol(protocol)
					.remoteServerConfig(remoteConfig)
					.toolsMeta(meta)
					.build());
				changes++;
				log.info("自愈补齐缺失工具 [{}]（服务 {}，分组 {}）", registeredName, serviceName, groupName);
			}
			catch (Exception e) {
				log.error("自愈补齐工具失败 [{}]（服务 {}，分组 {}）: {}", registeredName, serviceName, groupName,
						e.getMessage());
			}
		}

		for (GatewayToolRegistry.ToolEntry entry : this.toolRegistry.snapshot()) {
			if (!groupName.equals(entry.group()) || !entry.name().startsWith(prefix)
					|| desiredTools.contains(entry.name())) {
				continue;
			}
			if (removeTool(toolManager, entry.name())) {
				changes++;
			}
		}
		return changes;
	}

	private boolean removeTool(McpGatewayToolManager toolManager, String toolName) {
		try {
			toolManager.removeTool(toolName);
			log.info("自愈摘除多余工具 [{}]", toolName);
			return true;
		}
		catch (Exception e) {
			log.error("自愈摘除工具失败 [{}]: {}", toolName, e.getMessage());
			return false;
		}
	}

	private static boolean isSupportedProtocol(@Nullable String protocol) {
		return NacosMcpProtocol.isStreamable(protocol) || PROTOCOL_SSE.equalsIgnoreCase(protocol);
	}

}
