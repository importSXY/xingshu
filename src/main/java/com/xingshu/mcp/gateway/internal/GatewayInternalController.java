package com.xingshu.mcp.gateway.internal;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.alibaba.cloud.ai.mcp.gateway.core.McpGatewayToolManager;
import com.xingshu.mcp.gateway.metrics.GatewayMetricsRegistry;
import com.xingshu.mcp.gateway.metrics.InstrumentedSyncToolManager;
import io.modelcontextprotocol.server.McpSyncServer;
import io.modelcontextprotocol.spec.McpSchema;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * 网关内部只读端点（《02-网关扩展设计》§6），供管理平台轮询与人工查看。 全部端点由
 * {@link InternalTokenFilter} 做 X-Internal-Token 鉴权。
 */
@RestController
@RequestMapping("/internal/gateway")
public class GatewayInternalController {

	private final ServiceListStatus serviceListStatus;

	private final GatewayMetricsRegistry metricsRegistry;

	private final ObjectProvider<McpSyncServer> mcpSyncServer;

	private final ObjectProvider<McpGatewayToolManager> toolManager;

	public GatewayInternalController(ServiceListStatus serviceListStatus, GatewayMetricsRegistry metricsRegistry,
			ObjectProvider<McpSyncServer> mcpSyncServer, ObjectProvider<McpGatewayToolManager> toolManager) {
		this.serviceListStatus = serviceListStatus;
		this.metricsRegistry = metricsRegistry;
		this.mcpSyncServer = mcpSyncServer;
		this.toolManager = toolManager;
	}

	/** 服务清单生效状态。 */
	@GetMapping("/service-list")
	public Map<String, Object> serviceList() {
		return serviceListStatus.snapshot();
	}

	/**
	 * 当前已注册工具清单（运行时真实状态）。
	 * McpSyncServer.listTools() 内部为 Mono.block()，在 reactor-http-nio 事件循环上
	 * 直接调用会抛 IllegalStateException，必须转移到 boundedElastic 线程执行。
	 */
	@GetMapping("/tools")
	public Mono<List<Map<String, Object>>> tools() {
		return Mono.fromCallable(this::listToolRows).subscribeOn(Schedulers.boundedElastic());
	}

	private List<Map<String, Object>> listToolRows() {
		McpSyncServer server = mcpSyncServer.getIfAvailable();
		if (server == null) {
			return List.of();
		}
		McpGatewayToolManager manager = toolManager.getIfAvailable();
		List<Map<String, Object>> rows = new ArrayList<>();
		for (McpSchema.Tool tool : server.listTools()) {
			Map<String, Object> row = new LinkedHashMap<>();
			row.put("name", tool.name());
			row.put("toolName", GatewayMetricsRegistry.rawToolName(tool.name()));
			String service = GatewayMetricsRegistry.serviceOf(tool.name());
			if (service != null) {
				row.put("service", service);
			}
			row.put("description", tool.description());
			row.put("enabled", enabledOf(manager, tool.name()));
			rows.add(row);
		}
		return rows;
	}

	/** 工具级全量聚合指标。 */
	@GetMapping("/metrics")
	public List<Map<String, Object>> metrics() {
		return metricsRegistry.aggregate();
	}

	/** 单工具聚合 + 最近 200 条调用样本。 */
	@GetMapping("/metrics/{toolName}")
	public Map<String, Object> metricDetail(@PathVariable("toolName") String toolName) {
		Map<String, Object> detail = metricsRegistry.detail(toolName);
		if (detail == null) {
			throw new ResponseStatusException(HttpStatus.NOT_FOUND, "tool not found: " + toolName);
		}
		return detail;
	}

	private static boolean enabledOf(McpGatewayToolManager manager, String toolName) {
		if (manager instanceof InstrumentedSyncToolManager instrumented) {
			Boolean enabled = instrumented.enabledOf(toolName);
			if (enabled != null) {
				return enabled;
			}
		}
		return true;
	}

}
