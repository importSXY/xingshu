/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.xingshu.mcp.gateway.internal;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import com.alibaba.cloud.ai.mcp.gateway.core.McpGatewayToolManager;
import com.alibaba.cloud.ai.mcp.gateway.nacos.definition.NacosMcpGatewayToolDefinition;
import com.alibaba.cloud.ai.mcp.gateway.nacos.properties.NacosMcpGatewayProperties;
import com.alibaba.cloud.ai.mcp.gateway.nacos.watcher.NacosMcpGatewayToolsWatcher;
import com.alibaba.cloud.ai.mcp.nacos.service.NacosMcpOperationService;
import com.alibaba.nacos.api.ai.model.mcp.McpServerDetailInfo;
import com.alibaba.nacos.api.ai.model.mcp.McpServerRemoteServiceConfig;
import com.alibaba.nacos.api.ai.model.mcp.McpServiceRef;
import com.alibaba.nacos.api.ai.model.mcp.McpTool;
import com.alibaba.nacos.api.ai.model.mcp.McpToolMeta;
import com.alibaba.nacos.api.ai.model.mcp.McpToolSpecification;
import com.alibaba.nacos.common.utils.CollectionUtils;
import com.alibaba.nacos.common.utils.JacksonUtils;
import com.alibaba.nacos.common.utils.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 修复版 Nacos watcher，替换 OSS {@link NacosMcpGatewayToolsWatcher}（1.1.2.x）。
 *
 * <p>
 * 代码复制自 spring-ai-alibaba-autoconfigure-mcp-gateway 1.1.2.1 sources（1.1.2.3 同源，
 * 《02-网关扩展设计》§7 已登记该上游缺陷），diff 语义与上游保持一致，仅修复三处：
 * </p>
 * <ol>
 * <li><b>新增工具永久丢失</b>：注册循环里 {@code return} 应为 {@code continue}。
 * 管理端追加的新工具排在 tools 数组末尾，而数组前部的存量工具不在本轮更新集，
 * 循环首个元素即 return，新工具永远不会被注册。</li>
 * <li><b>缓存提前更新</b>：上游在比对/应用之前就写入 serviceDetailInfoCache，
 * 一旦本轮应用失败（含缺陷 1），下轮轮询新旧一致、不再产生 diff，变更永久丢失、
 * 只能重启恢复。修复为全部应用成功后才写缓存，失败保留下轮重试。</li>
 * <li><b>cleanupStaleServices 重复删除</b>：同一工具 removeTool 调用两次且第二次在
 * try 外，第二次必然抛异常打断后续清理。合并为一次。</li>
 * </ol>
 *
 * <p>
 * 继承 OSS watcher 仅为保持类型兼容（{@code DynamicServiceListRefresher} 注入
 * {@code ObjectProvider<NacosMcpGatewayToolsWatcher>}）；父类私有实现一律不调用，
 * 父类构造器启动的 30s 轮询通过虚分派执行本类的 {@link #handleChange()}。
 * </p>
 */
public class FixedNacosMcpGatewayToolsWatcher extends NacosMcpGatewayToolsWatcher {

	private static final Logger log = LoggerFactory.getLogger(FixedNacosMcpGatewayToolsWatcher.class);

	private final NacosMcpGatewayProperties gatewayProperties;

	private final NacosMcpOperationService operationService;

	/** 本类私有的服务详情缓存（父类 cache 为 private 且不再被使用）。 */
	private final Map<String, McpServerDetailInfo> detailCache = new ConcurrentHashMap<>();

	public FixedNacosMcpGatewayToolsWatcher(McpGatewayToolManager toolManager,
			NacosMcpOperationService operationService, NacosMcpGatewayProperties gatewayProperties) {
		super(toolManager, operationService, gatewayProperties);
		this.operationService = operationService;
		this.gatewayProperties = gatewayProperties;
	}

	@Override
	public void stop() {
		super.stop();
		this.detailCache.clear();
	}

	@Override
	public void handleChange() {
		List<String> serviceNames = this.gatewayProperties.getServiceNames();
		if (CollectionUtils.isEmpty(serviceNames)) {
			// 全部服务已下线（空清单）同样需要摘除工具：上游此处直接 return 会导致工具残留
			log.warn("服务清单为空（全部服务已下线），清理全部已注册服务工具");
			cleanupStaleServices(new HashSet<>());
			return;
		}
		Set<String> currentServices = new HashSet<>(serviceNames);
		for (String serviceName : serviceNames) {
			updateServiceTools(serviceName);
		}
		cleanupStaleServices(currentServices);
	}

	/**
	 * 单服务工具收敛：从 Nacos 拉取最新详情，与本地缓存 diff 后增删工具。
	 * 任一步骤异常都不写缓存，下个 30s 轮询周期自动重试。
	 */
	private void updateServiceTools(String mcpName) {
		try {
			McpServerDetailInfo mcpServerDetail = this.operationService.getServerDetail(mcpName);
			if (mcpServerDetail == null) {
				log.warn("No service detail info found for service: {}, do not update", mcpName);
				return;
			}
			McpServerDetailInfo oldMcpServerDetail = this.detailCache.get(mcpName);
			Set<String> needToDeleteTools = new HashSet<>();
			Set<String> needToUpdateTools = new HashSet<>();
			compareToolsChange(oldMcpServerDetail, mcpServerDetail, needToDeleteTools, needToUpdateTools);
			if (log.isDebugEnabled()) {
				log.debug("Nacos mcp service info (name {}): {}", mcpName, JacksonUtils.toJson(mcpServerDetail));
				log.debug("Need to update tools (name {}): {}", mcpName, JacksonUtils.toJson(needToUpdateTools));
				log.debug("Need to delete tools (name {}): {}", mcpName, JacksonUtils.toJson(needToDeleteTools));
			}
			McpToolSpecification toolSpec = mcpServerDetail.getToolSpec();
			McpServerRemoteServiceConfig remoteServerConfig = mcpServerDetail.getRemoteServerConfig();
			String protocol = mcpServerDetail.getProtocol();
			if (!needToUpdateTools.isEmpty() && toolSpec != null && toolSpec.getTools() != null) {
				Map<String, McpToolMeta> toolsMeta = toolSpec.getToolsMeta();
				for (McpTool tool : toolSpec.getTools()) {
					if (!needToUpdateTools.contains(tool.getName())) {
						// 修复 1：上游此处为 return，排在数组末尾的新增工具会被整体跳过
						continue;
					}
					String toolName = tool.getName();
					NacosMcpGatewayToolDefinition toolDefinition = NacosMcpGatewayToolDefinition.builder()
						.name(mcpServerDetail.getName() + "_tools_" + toolName)
						.description(tool.getDescription())
						.inputSchema(tool.getInputSchema())
						.protocol(protocol)
						.remoteServerConfig(remoteServerConfig)
						.toolsMeta(toolsMeta.get(toolName))
						.build();
					this.toolManager.addTool(toolDefinition);
					log.info("Added/updated tool: {} for service: {}", toolName, mcpName);
				}
			}
			if (!needToDeleteTools.isEmpty()) {
				for (String toolName : needToDeleteTools) {
					this.toolManager.removeTool(mcpServerDetail.getName() + "_tools_" + toolName);
					log.info("Removed tool: {} for service: {}", toolName, mcpName);
				}
			}
			// 修复 2：全部应用成功后才推进缓存，失败留下轮重试（上游在比对前就写缓存，失败即永久丢失）
			this.detailCache.put(mcpName, mcpServerDetail);
		}
		catch (Exception e) {
			log.error("Failed to update tools for service: {}, will retry in next polling cycle", mcpName, e);
		}
	}

	/**
	 * 比对新旧服务详情，产出需删除/需更新的工具名集合。 与上游
	 * {@code NacosMcpGatewayToolsWatcher#compareToolsChange} 逻辑保持一致（自包含、无私有状态依赖）。
	 */
	private static void compareToolsChange(McpServerDetailInfo oldMcpServerDetail, McpServerDetailInfo mcpServerDetail,
			Set<String> needToDeleteTools, Set<String> needToUpdateTools) {
		boolean isHaveOldTools = true;
		boolean isHaveNewTools = true;
		if (oldMcpServerDetail == null || oldMcpServerDetail.getToolSpec() == null
				|| oldMcpServerDetail.getToolSpec().getTools() == null
				|| oldMcpServerDetail.getToolSpec().getToolsMeta() == null) {
			isHaveOldTools = false;
		}
		if (mcpServerDetail == null || mcpServerDetail.getToolSpec() == null
				|| mcpServerDetail.getToolSpec().getTools() == null
				|| mcpServerDetail.getToolSpec().getToolsMeta() == null) {
			isHaveNewTools = false;
		}
		String oldProtocol = null;
		if (oldMcpServerDetail != null) {
			oldProtocol = oldMcpServerDetail.getProtocol();
		}
		if (!StringUtils.equals(oldProtocol, "http") && !StringUtils.equals(oldProtocol, "https")
				&& !StringUtils.equals(oldProtocol, "mcp-sse") && !StringUtils.equals(oldProtocol, "mcp-streamable")) {
			isHaveOldTools = false;
		}
		String newProtocol = mcpServerDetail.getProtocol();

		if (!StringUtils.equals(newProtocol, "http") && !StringUtils.equals(newProtocol, "https")
				&& !StringUtils.equals(newProtocol, "mcp-sse") && !StringUtils.equals(newProtocol, "mcp-streamable")) {
			isHaveNewTools = false;
		}

		if (!isHaveOldTools && isHaveNewTools) {
			List<McpTool> tools = mcpServerDetail.getToolSpec().getTools();
			Map<String, McpToolMeta> toolsMeta = mcpServerDetail.getToolSpec().getToolsMeta();
			for (McpTool tool : tools) {
				String toolName = tool.getName();
				if (toolsMeta != null && toolsMeta.get(toolName) != null && toolsMeta.get(toolName).isEnabled()) {
					needToUpdateTools.add(toolName);
				}
			}
			return;
		}
		if (isHaveOldTools && !isHaveNewTools) {
			List<McpTool> tools = oldMcpServerDetail.getToolSpec().getTools();
			Map<String, McpToolMeta> toolsMeta = oldMcpServerDetail.getToolSpec().getToolsMeta();
			for (McpTool tool : tools) {
				String toolName = tool.getName();
				if (toolsMeta != null && toolsMeta.get(toolName) != null && toolsMeta.get(toolName).isEnabled()) {
					needToDeleteTools.add(toolName);
				}
			}
			return;
		}
		if (!isHaveOldTools && !isHaveNewTools) {
			return;
		}

		List<McpTool> oldTools = oldMcpServerDetail.getToolSpec().getTools();
		List<McpTool> newTools = mcpServerDetail.getToolSpec().getTools();

		Map<String, McpToolMeta> oldToolsMeta = oldMcpServerDetail.getToolSpec().getToolsMeta();
		Map<String, McpToolMeta> newToolsMeta = mcpServerDetail.getToolSpec().getToolsMeta();

		Map<String, McpTool> oldAvailableToolMap = new HashMap<>();
		Map<String, McpTool> newAvailableToolMap = new HashMap<>();
		for (McpTool tool : oldTools) {
			if (oldToolsMeta != null && oldToolsMeta.get(tool.getName()) != null
					&& oldToolsMeta.get(tool.getName()).isEnabled()) {
				oldAvailableToolMap.put(tool.getName(), tool);
			}
		}
		for (McpTool tool : newTools) {
			if (newToolsMeta != null && newToolsMeta.get(tool.getName()) != null
					&& newToolsMeta.get(tool.getName()).isEnabled()) {
				newAvailableToolMap.put(tool.getName(), tool);
			}
		}

		String oldVersion = oldMcpServerDetail.getVersionDetail().getVersion();
		String newVersion = mcpServerDetail.getVersionDetail().getVersion();
		McpServiceRef oldServiceRef = oldMcpServerDetail.getRemoteServerConfig().getServiceRef();
		McpServiceRef newServiceRef = mcpServerDetail.getRemoteServerConfig().getServiceRef();
		boolean isSameService = StringUtils.equals(oldServiceRef.getServiceName(), newServiceRef.getServiceName())
				&& StringUtils.equals(oldServiceRef.getNamespaceId(), newServiceRef.getNamespaceId())
				&& StringUtils.equals(oldServiceRef.getGroupName(), newServiceRef.getGroupName());
		if (!StringUtils.equals(oldVersion, newVersion) || !isSameService
				|| !StringUtils.equals(oldProtocol, newProtocol)) {
			needToUpdateTools.addAll(newAvailableToolMap.keySet());
			needToDeleteTools.addAll(oldAvailableToolMap.keySet());
			needToDeleteTools.removeAll(needToUpdateTools);
			return;
		}

		for (String toolName : newAvailableToolMap.keySet()) {
			if (!oldAvailableToolMap.containsKey(toolName)) {
				needToUpdateTools.add(toolName);
				continue;
			}
			McpTool newTool = newAvailableToolMap.get(toolName);
			McpTool oldTool = oldAvailableToolMap.get(toolName);
			McpToolMeta newToolMeta = newToolsMeta.get(toolName);
			McpToolMeta oldToolMeta = oldToolsMeta.get(toolName);
			boolean isSameTool = StringUtils.equals(JacksonUtils.toJson(newTool), JacksonUtils.toJson(oldTool));
			boolean isSameMeta = StringUtils.equals(JacksonUtils.toJson(newToolMeta), JacksonUtils.toJson(oldToolMeta));
			if (!isSameTool || !isSameMeta) {
				needToUpdateTools.add(toolName);
			}
			oldAvailableToolMap.remove(toolName);
		}
		needToDeleteTools.addAll(oldAvailableToolMap.keySet());
	}

	/** 清理已下线服务的全部工具（修复 3：每个工具只 remove 一次）。 */
	private void cleanupStaleServices(Set<String> currentServices) {
		Set<String> staleServices = new HashSet<>(this.detailCache.keySet());
		staleServices.removeAll(currentServices);
		for (String staleService : staleServices) {
			McpServerDetailInfo staleServerDetail = this.detailCache.get(staleService);
			McpToolSpecification mcpToolSpec = staleServerDetail.getToolSpec();
			if (mcpToolSpec != null && mcpToolSpec.getTools() != null) {
				for (McpTool tool : mcpToolSpec.getTools()) {
					try {
						this.toolManager.removeTool(staleServerDetail.getName() + "_tools_" + tool.getName());
						log.info("Removed tool: {} for stale service: {}", tool.getName(), staleService);
					}
					catch (Exception e) {
						log.error("Failed to remove tool: {} for service: {}", tool.getName(), staleService, e);
					}
				}
			}
			this.detailCache.remove(staleService);
		}
	}

}
