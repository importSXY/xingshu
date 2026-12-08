package com.xingshu.mcp.gateway.multi;

import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.json.schema.JsonSchemaValidator;
import io.modelcontextprotocol.spec.McpSchema.Tool;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 工具 schema 准入校验（SEP-1613 / JSON Schema 2020-12）。
 *
 * <p>
 * 上游服务注册的工具 schema 可能不合规，例如 {@code required} 数组里出现重复项。
 * {@code McpServer.build()} / {@code McpSyncServer.addTool()} 是<b>整批</b>校验的，
 * 只要有一个工具不合规就抛 {@link IllegalArgumentException}，整个分组随之构建失败，
 * 该分组的端点（如 {@code /mcp}）根本不会注册，所有客户端都拿不到工具。
 * </p>
 *
 * <p>
 * 因此这里在装配前逐个校验：不合规的工具只跳过自身并告警，同组其余工具与端点照常工作。
 * 校验器直接取自 SDK 的默认实现（{@link McpJsonDefaults#getSchemaValidator()}），
 * 与 {@code McpServer} 内部用的是同一个实例，结论不会出现「预检通过、注册仍失败」的偏差。
 * </p>
 */
public final class ToolSchemaGuard {

	private static final Logger log = LoggerFactory.getLogger(ToolSchemaGuard.class);

	private static final JsonSchemaValidator VALIDATOR = McpJsonDefaults.getSchemaValidator();

	private ToolSchemaGuard() {
	}

	/**
	 * 校验工具 schema 能否注册到 MCP Server。
	 *
	 * @param group 所属分组名，仅用于日志定位（单 Server 模式可为 {@code null}）
	 * @param tool 待注册工具
	 * @return 通过返回 {@code true}；schema 不合规返回 {@code false} 并打 WARN
	 */
	public static boolean accepts(String group, Tool tool) {
		String toolName = String.valueOf(tool.name());
		try {
			VALIDATOR.assertConforms("Tool '" + toolName + "' inputSchema", tool.inputSchema());
			VALIDATOR.assertConforms("Tool '" + toolName + "' outputSchema", tool.outputSchema());
			return true;
		}
		catch (IllegalArgumentException e) {
			log.warn("分组 [{}] 跳过 schema 不合规的工具 [{}]，同组其余工具不受影响: {}", label(group), toolName,
					e.getMessage());
			return false;
		}
		catch (RuntimeException e) {
			// 校验器本身异常时保守跳过，不能让单个工具的脏数据拖垮整个分组
			log.warn("分组 [{}] 校验工具 [{}] schema 失败，保守跳过: {}", label(group), toolName, e.getMessage());
			return false;
		}
	}

	private static String label(String group) {
		return (group == null || group.isBlank()) ? "-" : group;
	}

}
