package com.xingshu.mcp.gateway.metrics;

import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 单次调用样本（用于 /internal/gateway/metrics/{toolName} 的最近调用环形缓冲）。
 */
public record CallSample(Instant at, long costMs, boolean success, String error) {

	public Map<String, Object> toMap() {
		Map<String, Object> map = new LinkedHashMap<>();
		map.put("time", DateTimeFormatter.ISO_INSTANT.format(at));
		map.put("costMs", costMs);
		map.put("success", success);
		if (error != null) {
			map.put("error", error);
		}
		return map;
	}

}
