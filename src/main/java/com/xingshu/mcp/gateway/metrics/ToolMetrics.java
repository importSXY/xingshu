package com.xingshu.mcp.gateway.metrics;

import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * 单工具聚合指标 + 最近调用样本环形缓冲（《02-网关扩展设计》§4.1）。
 */
class ToolMetrics {

	private static final int MAX_ERROR_LENGTH = 500;

	private final LongAdder total = new LongAdder();

	private final LongAdder success = new LongAdder();

	private final LongAdder fail = new LongAdder();

	private final LongAdder totalLatencyMs = new LongAdder();

	private final AtomicLong maxLatencyMs = new AtomicLong();

	private volatile Instant lastCallTime;

	private volatile String lastError;

	private final CallSample[] samples;

	private int sampleCursor;

	ToolMetrics(int sampleCapacity) {
		this.samples = new CallSample[sampleCapacity];
	}

	void record(long costMs, boolean ok, String error) {
		total.increment();
		if (ok) {
			success.increment();
		}
		else {
			fail.increment();
			lastError = truncate(error);
		}
		totalLatencyMs.add(costMs);
		maxLatencyMs.updateAndGet(v -> Math.max(v, costMs));
		Instant now = Instant.now();
		lastCallTime = now;
		synchronized (this) {
			samples[sampleCursor] = new CallSample(now, costMs, ok, truncate(error));
			sampleCursor = (sampleCursor + 1) % samples.length;
		}
	}

	Map<String, Object> aggregate() {
		Map<String, Object> map = new LinkedHashMap<>();
		long totalCount = total.sum();
		map.put("total", totalCount);
		map.put("success", success.sum());
		map.put("fail", fail.sum());
		map.put("avgLatencyMs", totalCount > 0 ? totalLatencyMs.sum() / totalCount : 0);
		map.put("maxLatencyMs", maxLatencyMs.get());
		if (lastCallTime != null) {
			map.put("lastCallTime", DateTimeFormatter.ISO_INSTANT.format(lastCallTime));
		}
		if (lastError != null) {
			map.put("lastError", lastError);
		}
		return map;
	}

	/** 最近样本快照（按时间升序）。 */
	List<CallSample> sampleSnapshot() {
		List<CallSample> result = new ArrayList<>();
		synchronized (this) {
			int size = samples.length;
			for (int i = 0; i < size; i++) {
				CallSample sample = samples[(sampleCursor + i) % size];
				if (sample != null) {
					result.add(sample);
				}
			}
		}
		return result;
	}

	private static String truncate(String error) {
		if (error == null) {
			return null;
		}
		return error.length() > MAX_ERROR_LENGTH ? error.substring(0, MAX_ERROR_LENGTH) : error;
	}

}
