package com.xingshu.mcp.gateway.authz;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 持有鉴权快照（原子替换），并负责 JSON 解析。
 *
 * <p>解析失败保留旧快照；从未加载成功时 {@link #loaded()} 为 false，鉴权过滤器返回 503，
 * 避免管理端尚未发布配置时网关放行所有请求（fail-closed）。</p>
 */
@Component
public class AuthzStore {

	private static final Logger log = LoggerFactory.getLogger(AuthzStore.class);

	private final JsonMapper jsonMapper;

	private volatile AuthzSnapshot snapshot = AuthzSnapshot.EMPTY;

	private volatile boolean loaded;

	public AuthzStore(JsonMapper jsonMapper) {
		this.jsonMapper = jsonMapper;
	}

	public boolean loaded() {
		return this.loaded;
	}

	public AuthzSnapshot snapshot() {
		return this.snapshot;
	}

	/** 当前生效快照版本（管理端发布时自增），0 表示尚未加载。 */
	public long version() {
		return this.snapshot.version();
	}

	/**
	 * 解析并替换快照。
	 * @return true 表示已应用；false 表示内容非法、保留旧快照
	 */
	public boolean apply(String content) {
		if (content == null || content.isBlank()) {
			log.warn("[authz] 忽略空的鉴权配置内容，保留当前快照（version={}）", this.snapshot.version());
			return false;
		}
		try {
			AuthzSnapshot parsed = parse(content);
			this.snapshot = parsed;
			this.loaded = true;
			log.info("[authz] 鉴权快照已更新 version={} keys={} groups={}", parsed.version(),
					parsed.keysByPrefix().size(), parsed.groupRpm().size());
			return true;
		}
		catch (RuntimeException ex) {
			log.error("[authz] 鉴权配置解析失败，保留旧快照（version={}）", this.snapshot.version(), ex);
			return false;
		}
	}

	AuthzSnapshot parse(String content) {
		JsonNode root = this.jsonMapper.readTree(content);
		if (root == null || !root.isObject()) {
			throw new IllegalArgumentException("鉴权配置根节点必须是对象");
		}
		long version = longValue(root.get("version"), System.currentTimeMillis());

		Map<String, AuthzSnapshot.KeyRule> keys = new HashMap<>();
		JsonNode keysNode = root.get("keys");
		if (keysNode != null && keysNode.isArray()) {
			for (JsonNode node : keysNode) {
				AuthzSnapshot.KeyRule rule = parseKey(node);
				if (rule == null) {
					continue;
				}
				keys.put(rule.prefix(), rule);
			}
		}

		Map<String, Integer> groupRpm = new LinkedHashMap<>();
		JsonNode groupsNode = root.get("groups");
		if (groupsNode != null && groupsNode.isArray()) {
			for (JsonNode node : groupsNode) {
				String name = text(node.get("name"), null);
				if (name == null || name.isBlank()) {
					continue;
				}
				int rpm = intValue(node.get("rpm"), 0);
				if (rpm > 0) {
					groupRpm.put(name, rpm);
				}
			}
		}
		return new AuthzSnapshot(version, keys, groupRpm);
	}

	private AuthzSnapshot.KeyRule parseKey(JsonNode node) {
		if (node == null || !node.isObject()) {
			return null;
		}
		String hash = text(node.get("hash"), null);
		if (hash == null || hash.length() != 64) {
			log.warn("[authz] 跳过非法密钥节点：hash 缺失或长度不为 64");
			return null;
		}
		String prefix = text(node.get("prefix"), null);
		if (prefix == null || prefix.isBlank()) {
			log.warn("[authz] 跳过非法密钥节点：prefix 缺失（keyId={}）", longValue(node.get("id"), 0L));
			return null;
		}
		Set<String> groups = new LinkedHashSet<>();
		JsonNode groupsNode = node.get("groups");
		if (groupsNode != null && groupsNode.isArray()) {
			for (JsonNode group : groupsNode) {
				String name = text(group, null);
				if (name != null && !name.isBlank()) {
					groups.add(name);
				}
			}
		}
		return new AuthzSnapshot.KeyRule(longObject(node.get("id")), longObject(node.get("tenantId")),
				text(node.get("tenantName"), ""), text(node.get("keyName"), ""), prefix, hash.toLowerCase(),
				intValue(node.get("rpm"), 600), parseInstant(text(node.get("expiresAt"), null)),
				parseInstant(text(node.get("rotatingUntil"), null)),
				boolValue(node.get("tenantDisabled"), false), groups);
	}

	private static Instant parseInstant(String value) {
		if (value == null || value.isBlank()) {
			return null;
		}
		try {
			return Instant.parse(value);
		}
		catch (DateTimeParseException ignored) {
			// 兼容不带时区的历史格式
		}
		try {
			return LocalDateTime.parse(value).atZone(ZoneId.systemDefault()).toInstant();
		}
		catch (DateTimeParseException ex) {
			// fail-closed：时间格式非法时按已过期处理，避免密钥被永久放行
			log.warn("[authz] 无法解析时间字段 [{}]，按已过期处理", value);
			return Instant.EPOCH;
		}
	}

	private static boolean boolValue(JsonNode node, boolean defaultValue) {
		if (node == null || node.isNull()) {
			return defaultValue;
		}
		return node.isBoolean() ? node.asBoolean(defaultValue) : Boolean.parseBoolean(text(node, "false"));
	}

	private static String text(JsonNode node, String defaultValue) {
		if (node == null || node.isNull()) {
			return defaultValue;
		}
		String value = node.asString(null);
		return value == null ? defaultValue : value;
	}

	private static int intValue(JsonNode node, int defaultValue) {
		if (node == null || node.isNull()) {
			return defaultValue;
		}
		if (node.isNumber()) {
			return node.asInt(defaultValue);
		}
		String value = text(node, null);
		if (value == null || value.isBlank()) {
			return defaultValue;
		}
		try {
			return Integer.parseInt(value.trim());
		}
		catch (NumberFormatException ex) {
			return defaultValue;
		}
	}

	private static long longValue(JsonNode node, long defaultValue) {
		if (node == null || node.isNull()) {
			return defaultValue;
		}
		if (node.isNumber()) {
			return node.asLong(defaultValue);
		}
		String value = text(node, null);
		if (value == null || value.isBlank()) {
			return defaultValue;
		}
		try {
			return Long.parseLong(value.trim());
		}
		catch (NumberFormatException ex) {
			return defaultValue;
		}
	}

	private static Long longObject(JsonNode node) {
		if (node == null || node.isNull()) {
			return null;
		}
		if (node.isNumber()) {
			return node.asLong(0L);
		}
		String value = text(node, null);
		if (value == null || value.isBlank()) {
			return null;
		}
		try {
			return Long.parseLong(value.trim());
		}
		catch (NumberFormatException ex) {
			return null;
		}
	}

}
