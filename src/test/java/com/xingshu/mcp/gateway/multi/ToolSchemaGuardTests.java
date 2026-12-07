package com.xingshu.mcp.gateway.multi;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.modelcontextprotocol.spec.McpSchema.Tool;
import org.junit.jupiter.api.Test;

/**
 * 工具 schema 准入契约：脏 schema 只跳过自身，合规 schema 放行；显式声明其他方言的不做 2020-12 校验。
 */
class ToolSchemaGuardTests {

	@Test
	void acceptsValidSchema() {
		assertThat(ToolSchemaGuard.accepts("default", tool("ok", schema(List.of("a", "b"))))).isTrue();
	}

	@Test
	void rejectsDuplicateRequired() {
		// 复现线上问题：required 数组重复项违反 JSON Schema 2020-12 的 uniqueItems
		assertThat(ToolSchemaGuard.accepts("default", tool("bad", schema(List.of("a", "a"))))).isFalse();
	}

	@Test
	void acceptsSchemaWithExplicitOtherDialect() {
		Map<String, Object> schema = schema(List.of("a", "a"));
		schema.put("$schema", "http://json-schema.org/draft-07/schema#");
		assertThat(ToolSchemaGuard.accepts("default", tool("legacy", schema))).isTrue();
	}

	private static Map<String, Object> schema(List<String> required) {
		Map<String, Object> schema = new LinkedHashMap<>();
		schema.put("type", "object");
		schema.put("properties", Map.of("a", Map.of("type", "string")));
		schema.put("required", required);
		return schema;
	}

	private static Tool tool(String name, Map<String, Object> inputSchema) {
		return Tool.builder(name, inputSchema).build();
	}

}
