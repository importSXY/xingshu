package com.xingshu.mcp.gateway.metrics;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;
import org.springframework.lang.Nullable;

/**
 * 指标探针回调：包裹官方 NacosMcpGatewayToolCallback，记录成功率与耗时，透传原始语义。
 */
public class InstrumentedToolCallback implements ToolCallback {

	private static final Logger log = LoggerFactory.getLogger(InstrumentedToolCallback.class);

	private static final String ERROR_PREFIX = "Error:";

	private final ToolCallback delegate;

	private final GatewayMetricsRegistry registry;

	public InstrumentedToolCallback(ToolCallback delegate, GatewayMetricsRegistry registry) {
		this.delegate = delegate;
		this.registry = registry;
	}

	@Override
	public ToolDefinition getToolDefinition() {
		return delegate.getToolDefinition();
	}

	@Override
	public ToolMetadata getToolMetadata() {
		return delegate.getToolMetadata();
	}

	@Override
	public String call(String toolInput) {
		long start = System.nanoTime();
		String toolName = toolName();
		try {
			String result = delegate.call(toolInput);
			record(start, toolName, result);
			return result;
		}
		catch (RuntimeException e) {
			registry.record(toolName, elapsedMs(start), false, e.toString());
			throw e;
		}
	}

	@Override
	public String call(String toolInput, @Nullable ToolContext toolContext) {
		long start = System.nanoTime();
		String toolName = toolName();
		try {
			String result = delegate.call(toolInput, toolContext);
			record(start, toolName, result);
			return result;
		}
		catch (RuntimeException e) {
			registry.record(toolName, elapsedMs(start), false, e.toString());
			throw e;
		}
	}

	private void record(long start, String toolName, @Nullable String result) {
		long costMs = elapsedMs(start);
		if (result != null && result.startsWith(ERROR_PREFIX)) {
			registry.record(toolName, costMs, false, result);
		}
		else {
			registry.record(toolName, costMs, true, null);
		}
	}

	private String toolName() {
		try {
			return getToolDefinition().name();
		}
		catch (RuntimeException e) {
			log.warn("resolve tool name failed", e);
			return "unknown";
		}
	}

	private static long elapsedMs(long startNanos) {
		return (System.nanoTime() - startNanos) / 1_000_000;
	}

}
