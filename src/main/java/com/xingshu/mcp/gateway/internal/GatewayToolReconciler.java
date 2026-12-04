package com.xingshu.mcp.gateway.internal;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.alibaba.cloud.ai.mcp.gateway.core.McpGatewayToolManager;
import com.alibaba.cloud.ai.mcp.gateway.nacos.definition.NacosMcpGatewayToolDefinition;
import com.alibaba.cloud.ai.mcp.gateway.nacos.properties.NacosMcpGatewayProperties;
import com.alibaba.cloud.ai.mcp.nacos.service.NacosMcpOperationService;
import com.alibaba.cloud.ai.mcp.utils.NacosMcpProtocol;
import com.alibaba.nacos.api.ai.model.mcp.McpServerDetailInfo;
import com.alibaba.nacos.api.ai.model.mcp.McpServerRemoteServiceConfig;
import com.alibaba.nacos.api.ai.model.mcp.McpTool;
import com.alibaba.nacos.api.ai.model.mcp.McpToolMeta;
import com.alibaba.nacos.api.ai.model.mcp.McpToolSpecification;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * 工具自愈对账器。
 *
 * <p>
 * 上游 2.1.0.1 的 {@code NacosMcpGatewayToolsWatcher} 仍有两个会导致「工具永久丢失」的缺陷：
 * </p>
 * <ol>
 * <li>先写 {@code serviceDetailInfoCache} 再应用工具变更：应用阶段抛异常后，下一轮轮询会因缓存命中
 * 而直接跳过该服务，直到进程重启才可能恢复；</li>
 * <li>{@code serviceNames} 为空时直接 return，不做下线清理。</li>
 * </ol>
 * <p>
 * 本类以「Nacos 中的期望状态」为准，周期性对账 {@link GatewayToolRegistry} 中记录的「实际状态」，补齐缺失
 * 工具、摘除多余工具与已下线服务的工具，使上述缺陷不再产生持久故障。对账是幂等的，可与上游增量更新共存。
 * </p>
 */
@Component
@ConditionalOnProperty(prefix = "spring.ai.alibaba.mcp.gateway", name = "enabled", havingValue = "true")
public class GatewayToolReconciler {

	private static final Logger log = LoggerFactory.getLogger(GatewayToolReconciler.class);

	private static final String TOOL_NAME_SEPARATOR = "_tools_";

	private static final String PROTOCOL_SSE = "mcp-sse";

	private final NacosMcpOperationService nacosMcpOperationService;

	private final NacosMcpGatewayProperties gatewayProperties;

	private final ObjectProvider<McpGatewayToolManager> toolManagerProvider;

	private final GatewayToolRegistry toolRegistry;

	public GatewayToolReconciler(NacosMcpOperationService nacosMcpOperationService,
			NacosMcpGatewayProperties gatewayProperties, ObjectProvider<McpGatewayToolManager> toolManagerProvider,
			GatewayToolRegistry toolRegistry) {
		this.nacosMcpOperationService = nacosMcpOperationService;
		this.gatewayProperties = gatewayProperties;
		this.toolManagerProvider = toolManagerProvider;
		this.toolRegistry = toolRegistry;
	}

	/**
	 * 执行一轮对账。
	 * @return 本轮变更的工具数量（新增 + 摘除），0 表示已收敛
	 */
	public int reconcile() {
		McpGatewayToolManager toolManager = this.toolManagerProvider.getIfAvailable();
		if (toolManager == null) {
			log.debug("no McpGatewayToolManager available, skip reconcile");
			return 0;
		}
		Set<String> desiredServices = new LinkedHashSet<>();
		List<String> configured = this.gatewayProperties.getServiceNames();
		if (configured != null) {
			for (String name : configured) {
				if (name != null && !name.isBlank()) {
					desiredServices.add(name.trim());
				}
			}
		}

		int changes = 0;
		// 1. 已下线服务的工具清理（含清单被清空的情况）
		for (GatewayToolRegistry.ToolEntry entry : this.toolRegistry.snapshot()) {
			if (entry.service() == null || desiredServices.contains(entry.service())) {
				continue;
			}
			if (removeTool(toolManager, entry.name())) {
				changes++;
			}
		}

		// 2. 在线服务逐一对账
		for (String serviceName : desiredServices) {
			changes += reconcileService(toolManager, serviceName);
		}
		if (changes > 0) {
			log.info("工具自愈对账完成，本轮变更 {} 个工具，当前注册工具数 {}", changes, this.toolRegistry.size());
		}
		return changes;
	}

	private int reconcileService(McpGatewayToolManager toolManager, String serviceName) {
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
				log.info("自愈补齐缺失工具 [{}]（服务 {}）", registeredName, serviceName);
			}
			catch (Exception e) {
				log.error("自愈补齐工具失败 [{}]（服务 {}）: {}", registeredName, serviceName, e.getMessage());
			}
		}

		for (GatewayToolRegistry.ToolEntry entry : this.toolRegistry.snapshot()) {
			if (!entry.name().startsWith(prefix) || desiredTools.contains(entry.name())) {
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
