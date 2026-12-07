package com.xingshu.mcp.gateway.multi;

import java.util.ArrayList;
import java.util.List;

import com.alibaba.cloud.ai.mcp.gateway.nacos.callback.NacosMcpGatewayToolCallback;
import com.alibaba.cloud.ai.mcp.gateway.nacos.properties.NacosMcpGatewayProperties;
import com.alibaba.cloud.ai.mcp.gateway.nacos.tools.NacosMcpGatewayToolsInitializer;
import com.alibaba.cloud.ai.mcp.gateway.nacos.watcher.NacosMcpGatewayToolsWatcher;
import com.alibaba.cloud.ai.mcp.nacos.service.NacosMcpOperationService;
import com.xingshu.mcp.gateway.internal.GatewayToolRegistry;
import com.xingshu.mcp.gateway.metrics.GatewayMetricsRegistry;
import com.xingshu.mcp.gateway.metrics.InstrumentedSyncToolManager;
import com.xingshu.mcp.gateway.metrics.InstrumentedToolCallback;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpServerFeatures.SyncToolSpecification;
import io.modelcontextprotocol.server.McpSyncServer;
import io.modelcontextprotocol.spec.McpSchema.ServerCapabilities;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.mcp.McpToolUtils;
import org.springframework.ai.mcp.server.webflux.transport.WebFluxStreamableServerTransportProvider;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerResponse;
import tools.jackson.databind.json.JsonMapper;

/**
 * 一个虚拟 MCP Server 的运行时：独立传输端点 + 独立 {@link McpSyncServer} + 独立工具管理器 / 监听器。
 *
 * <p>
 * 工具集合由 {@link GatewayServerSpec#serviceNames()} 决定，工具名沿用 {@code {service}_tools_{tool}}，
 * 因此同一批上游服务可以并存于不同分组而互不干扰。分组内工具的增删由官方 watcher 与自愈对账共同维护。
 * </p>
 */
public class GroupServer {

	private static final Logger log = LoggerFactory.getLogger(GroupServer.class);

	private final GatewayServerSpec spec;

	private final NacosMcpOperationService nacosService;

	private final GatewayToolRegistry toolRegistry;

	/** 分组私有清单：watcher / initializer 只读取本对象，避免全局变量串组。 */
	private final NacosMcpGatewayProperties properties = new NacosMcpGatewayProperties();

	private final WebFluxStreamableServerTransportProvider transport;

	private final McpSyncServer server;

	private final InstrumentedSyncToolManager toolManager;

	private final List<ToolCallback> initialCallbacks;

	private volatile NacosMcpGatewayToolsWatcher watcher;

	public GroupServer(GatewayServerSpec spec, NacosMcpOperationService nacosService,
			GatewayMetricsRegistry metricsRegistry, GatewayToolRegistry toolRegistry, JsonMapper jsonMapper) {
		this.spec = spec;
		this.nacosService = nacosService;
		this.toolRegistry = toolRegistry;
		this.properties.setServiceNames(new ArrayList<>(spec.serviceNames()));

		this.initialCallbacks = loadInitialTools();
		// 逐个校验 schema：上游脏 schema 只剔除该工具，不能让整个分组（端点）构建失败
		List<ToolCallback> acceptedCallbacks = new ArrayList<>(this.initialCallbacks.size());
		List<SyncToolSpecification> specifications = new ArrayList<>(this.initialCallbacks.size());
		for (ToolCallback callback : this.initialCallbacks) {
			SyncToolSpecification specification = McpToolUtils
				.toSyncToolSpecification(new InstrumentedToolCallback(callback, metricsRegistry));
			if (!ToolSchemaGuard.accepts(spec.name(), specification.tool())) {
				continue;
			}
			acceptedCallbacks.add(callback);
			specifications.add(specification);
		}

		this.transport = WebFluxStreamableServerTransportProvider.builder()
			.jsonMapper(new JacksonMcpJsonMapper(jsonMapper))
			.messageEndpoint(spec.endpoint())
			.build();

		McpServer.StreamableSyncSpecification builder = McpServer.sync(this.transport);
		builder.serverInfo(spec.serverName(), spec.serverVersion());
		builder.capabilities(ServerCapabilities.builder().tools(true).build());
		if (!specifications.isEmpty()) {
			builder.tools(specifications);
		}
		this.server = builder.build();
		this.toolManager = new InstrumentedSyncToolManager(this.server, metricsRegistry, toolRegistry, spec.name());

		for (ToolCallback callback : acceptedCallbacks) {
			ToolDefinition definition = callback.getToolDefinition();
			this.toolRegistry.register(definition.name(), null, definition.description(), null, spec.name());
		}
		if (!spec.serviceNames().isEmpty()) {
			startWatcher();
		}
		log.info("虚拟 MCP Server 已启动 [{}]，端点 {}，serverInfo {}/{}，初始工具 {} 个（schema 不合规跳过 {} 个）", spec.name(),
				spec.endpoint(), spec.serverName(), spec.serverVersion(), acceptedCallbacks.size(),
				this.initialCallbacks.size() - acceptedCallbacks.size());
	}

	public GatewayServerSpec spec() {
		return this.spec;
	}

	public InstrumentedSyncToolManager toolManager() {
		return this.toolManager;
	}

	/** 分组当前生效的服务清单（watcher 动态更新后与 spec 可能不同）。 */
	public List<String> serviceNames() {
		List<String> names = this.properties.getServiceNames();
		return (names == null) ? List.of() : List.copyOf(names);
	}

	@SuppressWarnings("unchecked")
	public RouterFunction<ServerResponse> routerFunction() {
		return (RouterFunction<ServerResponse>) this.transport.getRouterFunction();
	}

	/**
	 * 原地更新服务清单：watcher 增量增删工具，随后的自愈对账补齐漏项。
	 */
	public synchronized void updateServiceNames(List<String> names) {
		this.properties.setServiceNames(new ArrayList<>(names));
		if (names.isEmpty()) {
			return;
		}
		if (this.watcher == null) {
			startWatcher();
			return;
		}
		try {
			this.watcher.handleChange();
		}
		catch (Exception e) {
			log.error("虚拟 MCP Server [{}] 增量更新工具失败，等待周期对账", this.spec.name(), e);
		}
	}

	private synchronized void startWatcher() {
		if (this.watcher != null) {
			return;
		}
		this.watcher = new NacosMcpGatewayToolsWatcher(this.toolManager, this.nacosService, this.properties);
		log.info("虚拟 MCP Server [{}] 已启动 Nacos 工具监听", this.spec.name());
	}

	private List<ToolCallback> loadInitialTools() {
		if (this.spec.serviceNames().isEmpty()) {
			return List.of();
		}
		try {
			List<ToolCallback> callbacks = new NacosMcpGatewayToolsInitializer(this.nacosService, this.properties)
				.initializeTools();
			return (callbacks == null) ? List.of() : callbacks;
		}
		catch (Exception e) {
			log.error("虚拟 MCP Server [{}] 加载初始工具失败，等待周期对账补齐", this.spec.name(), e);
			return List.of();
		}
	}

	/**
	 * 关闭分组：停止监听、摘除本组工具、释放上游回调，最后关闭 server 与传输。
	 */
	public void close() {
		NacosMcpGatewayToolsWatcher current = this.watcher;
		this.watcher = null;
		if (current != null) {
			try {
				current.stop();
			}
			catch (Exception e) {
				log.warn("停止虚拟 MCP Server [{}] 监听失败: {}", this.spec.name(), e.getMessage());
			}
		}
		for (GatewayToolRegistry.ToolEntry entry : this.toolRegistry.snapshot()) {
			if (this.spec.name().equals(entry.group())) {
				try {
					this.toolManager.removeTool(entry.name());
				}
				catch (Exception e) {
					log.warn("移除工具 [{}] 失败: {}", entry.name(), e.getMessage());
				}
			}
		}
		for (ToolCallback callback : this.initialCallbacks) {
			if (callback instanceof NacosMcpGatewayToolCallback nacosCallback) {
				try {
					nacosCallback.close();
				}
				catch (Exception e) {
					log.warn("释放初始工具回调失败: {}", e.getMessage());
				}
			}
		}
		try {
			this.server.closeGracefully();
		}
		catch (Exception e) {
			log.warn("关闭虚拟 MCP Server [{}] 失败: {}", this.spec.name(), e.getMessage());
		}
		try {
			this.transport.closeGracefully();
		}
		catch (Exception e) {
			log.warn("关闭虚拟 MCP Server [{}] 传输失败: {}", this.spec.name(), e.getMessage());
		}
		log.info("虚拟 MCP Server 已关闭 [{}]", this.spec.name());
	}

}
