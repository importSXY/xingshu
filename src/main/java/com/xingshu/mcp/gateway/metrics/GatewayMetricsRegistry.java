package com.xingshu.mcp.gateway.metrics;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

/**
 * 网关内调用指标注册中心（《02-网关扩展设计》§4.1）。 只聚合统计，不做阈值判定；命名规则为
 * {service}_tools_{tool}。
 *
 * <p>
 * 分组会被清单变更反复重建，而注册键是工具名：若只增不删，进程长期运行后 map 会随历史工具名无限增长。
 * 因此这里有两道保护：{@link #retainServices(Collection)} 在每次清单收敛后清理已下线服务的指标，
 * 以及 {@link #MAX_TOOLS} 作为兜底上限。
 * </p>
 */
@Component
public class GatewayMetricsRegistry {

	private static final Logger log = LoggerFactory.getLogger(GatewayMetricsRegistry.class);

	/** 每工具最近调用样本容量。 */
	static final int SAMPLE_CAPACITY = 200;

	/** 注册工具数上限：防止清单抖动或关闭路径异常时无界增长。 */
	static final int MAX_TOOLS = 4096;

	/** 注册名分隔符：{service}_tools_{tool}。 */
	private static final String TOOL_SEPARATOR = "_tools_";

	private final ConcurrentMap<String, ToolMetrics> metrics = new ConcurrentHashMap<>();

	private final AtomicBoolean overflowWarned = new AtomicBoolean();

	public void record(String toolName, long costMs, boolean success, @Nullable String error) {
		ToolMetrics existing = metrics.get(toolName);
		if (existing == null) {
			if (metrics.size() >= MAX_TOOLS) {
				if (overflowWarned.compareAndSet(false, true)) {
					log.warn("指标注册表已达上限 {}，新工具指标将被忽略；请检查分组是否被反复重建", MAX_TOOLS);
				}
				return;
			}
			existing = metrics.computeIfAbsent(toolName, k -> new ToolMetrics(SAMPLE_CAPACITY));
		}
		existing.record(costMs, success, error);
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

	/**
	 * 只保留当前仍在清单中的服务指标，返回清理条数。
	 *
	 * @param activeServices 所有存活分组当前引用的上游服务名
	 */
	public int retainServices(Collection<String> activeServices) {
		Set<String> keep = new HashSet<>(activeServices);
		int before = metrics.size();
		metrics.keySet().removeIf(registered -> {
			String service = serviceOf(registered);
			return service != null && !keep.contains(service);
		});
		int removed = before - metrics.size();
		if (removed > 0) {
			log.debug("指标清理：移除 {} 个已下线服务的工具指标，剩余 {} 个", removed, metrics.size());
		}
		return removed;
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
