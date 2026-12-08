package com.xingshu.mcp.gateway.calllog;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 单条调用明细（PRD §10.5 上报字段）。
 *
 * <p>只保留可聚合的标量字段：不落请求/响应报文，避免敏感参数与响应体内容量膨胀。</p>
 */
public record CallLogEntry(
		String requestId,
		LocalDateTime calledAt,
		String method,
		String toolName,
		String service,
		String serverGroup,
		Long tenantId,
		String tenantName,
		Long apiKeyId,
		String keyPrefix,
		String clientName,
		String remoteAddr,
		String userAgent,
		String resultCode,
		boolean error,
		String rejectReason,
		int latencyMs,
		int responseBytes) {

	public Map<String, Object> toPayload() {
		Map<String, Object> payload = new LinkedHashMap<>();
		payload.put("requestId", this.requestId);
		payload.put("calledAt", this.calledAt == null ? LocalDateTime.now().toString() : this.calledAt.toString());
		payload.put("method", nullSafe(this.method));
		payload.put("toolName", nullSafe(this.toolName));
		payload.put("service", nullSafe(this.service));
		payload.put("serverGroup", nullSafe(this.serverGroup));
		payload.put("tenantId", this.tenantId);
		payload.put("tenantName", nullSafe(this.tenantName));
		payload.put("apiKeyId", this.apiKeyId);
		payload.put("keyPrefix", nullSafe(this.keyPrefix));
		payload.put("clientName", nullSafe(this.clientName));
		payload.put("remoteAddr", nullSafe(this.remoteAddr));
		payload.put("userAgent", nullSafe(this.userAgent));
		payload.put("resultCode", nullSafe(this.resultCode));
		payload.put("error", this.error);
		payload.put("rejectReason", nullSafe(this.rejectReason));
		payload.put("latencyMs", this.latencyMs);
		payload.put("responseBytes", this.responseBytes);
		return payload;
	}

	private static String nullSafe(String value) {
		return value == null ? "" : value;
	}

}
