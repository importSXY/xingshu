package com.xingshu.mcp.gateway.authz;

import java.time.Instant;
import java.util.Map;
import java.util.Set;

/**
 * 鉴权快照：密钥按展示前缀索引，分组总阀按分组名索引（契约见 PRD §9.1）。
 *
 * <pre>
 * {
 *   "version": 1736300000000,
 *   "generatedAt": "2026-12-08T10:00:00Z",
 *   "keys": [{
 *     "id":1, "keyName":"生产-数据组", "prefix":"xs_live_9f3c8a21", "hash":"sha256 hex",
 *     "tenantId":1, "tenantName":"财务部", "rpm":600,
 *     "expiresAt":"2026-12-31T23:59:59Z", "rotatingUntil":null,
 *     "tenantDisabled":false, "groups":["default"]
 *   }],
 *   "groups":[{ "name":"default", "rpm":600 }]
 * }
 * </pre>
 */
public record AuthzSnapshot(long version, Map<String, KeyRule> keysByPrefix, Map<String, Integer> groupRpm) {

	public static final AuthzSnapshot EMPTY = new AuthzSnapshot(0L, Map.of(), Map.of());

	public AuthzSnapshot {
		keysByPrefix = keysByPrefix == null ? Map.of() : Map.copyOf(keysByPrefix);
		groupRpm = groupRpm == null ? Map.of() : Map.copyOf(groupRpm);
	}

	public KeyRule find(String prefix) {
		return this.keysByPrefix.get(prefix);
	}

	/** 分组级 rpm：未配置或 &le;0 返回 0（表示不限制）。 */
	public int groupRpmOf(String group) {
		Integer rpm = this.groupRpm.get(group);
		return rpm == null ? 0 : rpm;
	}

	/**
	 * 单把密钥的鉴权规则。
	 *
	 * @param keyName 密钥名（管理端 {@code gateway_api_keys.name}），用于调用方拓扑展示；可能为空
	 * @param rotatingUntil 轮换宽限期截止时刻（null 表示非 ROTATING）
	 * @param tenantDisabled 租户是否已停用
	 * @param groups 已授权的分组名
	 */
	public record KeyRule(Long keyId, Long tenantId, String tenantName, String keyName, String prefix, String hash,
			int rpm, Instant expiresAt, Instant rotatingUntil, boolean tenantDisabled, Set<String> groups) {

		public KeyRule {
			groups = groups == null ? Set.of() : Set.copyOf(groups);
		}

		/** 调用方展示名：密钥名优先，未命名密钥退化为展示前缀。 */
		public String displayName() {
			return (this.keyName == null || this.keyName.isBlank()) ? this.prefix : this.keyName;
		}

		public boolean allowsGroup(String group) {
			return this.groups.contains(group);
		}

		/** 已过期或已过轮换宽限期。 */
		public boolean expired(Instant now) {
			return (this.expiresAt != null && !now.isBefore(this.expiresAt))
					|| (this.rotatingUntil != null && !now.isBefore(this.rotatingUntil));
		}

	}
}
