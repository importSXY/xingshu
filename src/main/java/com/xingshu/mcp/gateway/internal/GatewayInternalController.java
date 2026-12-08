package com.xingshu.mcp.gateway.internal;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.xingshu.mcp.gateway.authz.AuthzRefresher;
import com.xingshu.mcp.gateway.authz.AuthzStore;
import com.xingshu.mcp.gateway.calllog.CallLogUploader;
import com.xingshu.mcp.gateway.consumer.ConsumerRegistry;
import com.xingshu.mcp.gateway.metrics.GatewayMetricsRegistry;
import com.xingshu.mcp.gateway.multi.DynamicMcpServerManager;
import com.xingshu.mcp.gateway.ratelimit.RpmRateLimiter;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * 网关内部只读端点（《02-网关扩展设计》§6），供管理平台轮询与人工查看。 全部端点由
 * {@link InternalTokenFilter} 做 X-Internal-Token 鉴权。
 */
@RestController
@RequestMapping("/internal/gateway")
public class GatewayInternalController {

	private final ServiceListStatus serviceListStatus;

	private final GatewayMetricsRegistry metricsRegistry;

	private final GatewayToolRegistry toolRegistry;

	private final DynamicMcpServerManager serverManager;

	private final ConsumerRegistry consumerRegistry;

	private final AuthzStore authzStore;

	private final AuthzRefresher authzRefresher;

	private final CallLogUploader callLogUploader;

	private final RpmRateLimiter rateLimiter;

	public GatewayInternalController(ServiceListStatus serviceListStatus, GatewayMetricsRegistry metricsRegistry,
			GatewayToolRegistry toolRegistry, DynamicMcpServerManager serverManager,
			ConsumerRegistry consumerRegistry, AuthzStore authzStore, AuthzRefresher authzRefresher,
			CallLogUploader callLogUploader, RpmRateLimiter rateLimiter) {
		this.serviceListStatus = serviceListStatus;
		this.metricsRegistry = metricsRegistry;
		this.toolRegistry = toolRegistry;
		this.serverManager = serverManager;
		this.consumerRegistry = consumerRegistry;
		this.authzStore = authzStore;
		this.authzRefresher = authzRefresher;
		this.callLogUploader = callLogUploader;
		this.rateLimiter = rateLimiter;
	}

	/** 服务清单生效状态。 */
	@GetMapping("/service-list")
	public Map<String, Object> serviceList() {
		return this.serviceListStatus.snapshot();
	}

	/** 当前生效的虚拟 MCP Server 分组（多 Server 模式）。 */
	@GetMapping("/servers")
	public List<Map<String, Object>> servers() {
		return this.serverManager.snapshot();
	}

	/**
	 * 当前已注册工具清单（运行时真实状态）。
	 *
	 * <p>
	 * 取数来自 {@link GatewayToolRegistry}，不再调用 {@code McpSyncServer.listTools()}：后者内部是
	 * {@code Mono.block()}，在 reactor-http-nio 事件循环线程上直接调用会抛
	 * {@code IllegalStateException}，此前必须整体切到 {@code boundedElastic} 才能工作。
	 * </p>
	 */
	@GetMapping("/tools")
	public List<Map<String, Object>> tools() {
		List<Map<String, Object>> rows = new ArrayList<>();
		for (GatewayToolRegistry.ToolEntry entry : this.toolRegistry.snapshot()) {
			Map<String, Object> row = new LinkedHashMap<>();
			row.put("name", entry.name());
			row.put("toolName", entry.remoteToolName());
			if (entry.service() != null) {
				row.put("service", entry.service());
			}
			if (entry.group() != null) {
				row.put("server", entry.group());
			}
			row.put("description", entry.description());
			row.put("enabled", entry.enabled() == null || entry.enabled());
			rows.add(row);
		}
		return rows;
	}

	/** 消费端（MCP 客户端）活跃度快照：谁在调、调了多少次、最近什么时候调。 */
	@GetMapping("/consumers")
	public List<Map<String, Object>> consumers() {
		return this.consumerRegistry.snapshot();
	}

	/** 鉴权 / 限流 / 明细上报运行态（PRD 可观测项）。 */
	@GetMapping("/authz")
	public Map<String, Object> authz() {
		Map<String, Object> row = new LinkedHashMap<>();
		row.put("authzVersion", this.authzStore.version());
		row.put("authzLoaded", this.authzStore.loaded());
		row.put("authzLastError", this.authzRefresher.lastError());
		row.put("rateLimitDegraded", this.rateLimiter.degraded());
		row.put("callLogBacklog", this.callLogUploader.backlog());
		row.put("droppedCallLogs", this.callLogUploader.dropped());
		return row;
	}

	/** 工具级全量聚合指标。 */
	@GetMapping("/metrics")
	public List<Map<String, Object>> metrics() {
		return this.metricsRegistry.aggregate();
	}

	/** 单工具聚合 + 最近 200 条调用样本。 */
	@GetMapping("/metrics/{toolName}")
	public Map<String, Object> metricDetail(@PathVariable("toolName") String toolName) {
		Map<String, Object> detail = this.metricsRegistry.detail(toolName);
		if (detail == null) {
			throw new ResponseStatusException(HttpStatus.NOT_FOUND, "tool not found: " + toolName);
		}
		return detail;
	}

}
