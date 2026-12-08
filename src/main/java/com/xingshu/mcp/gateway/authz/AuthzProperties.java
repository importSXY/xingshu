package com.xingshu.mcp.gateway.authz;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 鉴权快照配置（《MCP 分组授权与限流 PRD》§9.1）。
 *
 * <p>管理端全量发布 {@code mcp-gateway-authz.json}，网关监听并维护租户 / 密钥 / 分组授权 /
 * 分组限流的内存快照，请求路径上不再回查管理端。</p>
 */
@Component
@ConfigurationProperties(prefix = "xingshu.mcp.gateway.authz")
public class AuthzProperties {

	/** 关闭后不再校验 API Key（仅用于本地排障，生产禁止关闭）。 */
	private boolean enabled = true;

	/** 鉴权快照 dataId（与管理端 xingshu.nacos.authz.data-id 一致）。 */
	private String dataId = "mcp-gateway-authz.json";

	/** 鉴权快照 group（与管理端 xingshu.nacos.authz.group 一致）。 */
	private String group = "mcp-gateway";

	/** 配置回读兜底间隔（秒），兜住监听丢失 / 断链。 */
	private long refreshIntervalSeconds = 30L;

	public boolean isEnabled() {
		return this.enabled;
	}

	public void setEnabled(boolean enabled) {
		this.enabled = enabled;
	}

	public String getDataId() {
		return this.dataId;
	}

	public void setDataId(String dataId) {
		this.dataId = dataId;
	}

	public String getGroup() {
		return this.group;
	}

	public void setGroup(String group) {
		this.group = group;
	}

	public long getRefreshIntervalSeconds() {
		return this.refreshIntervalSeconds;
	}

	public void setRefreshIntervalSeconds(long refreshIntervalSeconds) {
		this.refreshIntervalSeconds = refreshIntervalSeconds;
	}

}
