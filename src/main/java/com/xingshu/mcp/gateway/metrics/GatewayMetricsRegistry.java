package com.xingshu.mcp.gateway.metrics;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

/**
 * 网关内调用指标注册中心（《02-网关扩展设计》§4.1）。 只聚合统计，不做阈值判定；命名规则为
 * {service}_tools_{tool}。
 */
@Component
public class GatewayMetricsRegistry {

	/** 每工具最近调用样本容量。 */
	static final int SAMPLE_CAPACITY = 200;

	/** 注册名分隔符：{service}_tools_{tool}。 */
	private static final String TOOL_SEPARATOR = "_tools_";

	private final ConcurrentMap<String, ToolMetrics> metrics = new ConcurrentHashMap<>();

	public void record(String toolName, long costMs, boolean success, @Nullable String error) {
		metrics.computeIfAbsent(toolName, k -> new ToolMetrics(SAMPLE_CAPACITY)).record(costMs, success, error);
	}

	/** 工具级全量聚合（服务聚合由前缀规则在管理端推导）。 */
	public List<Map<String, Object>> aggregate() {
		List<Map<String, Object>> rows = new ArrayList<>();
		metrics.forEach((toolName, m) -> rows.add(row(toolName, m.aggregate())));
		return rows;
	}

	/** 单工具聚合 + 最近调用样本；工具不存在时返回 null。 */
	@Nullable
	public Map<String, Object> detail(String toolName) {
		ToolMetrics m = metrics.get(toolName);
		if (m == null) {
			return null;
		}
		Map<String, Object> row = row(toolName, m.aggregate());
		List<Map<String, Object>> samples = new ArrayList<>();
		for (CallSample sample : m.sampleSnapshot()) {
			samples.add(sample.toMap());
		}
		row.put("samples", samples);
		return row;
	}

	private Map<String, Object> row(String toolName, Map<String, Object> aggregate) {
		Map<String, Object> row = new LinkedHashMap<>();
		row.put("toolName", toolName);
		String service = serviceOf(toolName);
		if (service != null) {
			row.put("service", service);
		}
		row.putAll(aggregate);
		return row;
	}

	@Nullable
	public static String serviceOf(String registeredToolName) {
		int idx = registeredToolName.indexOf(TOOL_SEPARATOR);
		return idx > 0 ? registeredToolName.substring(0, idx) : null;
	}

	public static String rawToolName(String registeredToolName) {
		int idx = registeredToolName.indexOf(TOOL_SEPARATOR);
		return idx > 0 ? registeredToolName.substring(idx + TOOL_SEPARATOR.length()) : registeredToolName;
	}

}
