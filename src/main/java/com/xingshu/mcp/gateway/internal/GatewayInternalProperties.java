package com.xingshu.mcp.gateway.internal;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 内部端点（/internal/gateway/**）配置，对应管理端《02-网关扩展设计》§3.3。
 */
@Component
@ConfigurationProperties(prefix = "xingshu.mcp.gateway")
public class GatewayInternalProperties {

	/**
	 * 内部端点令牌。管理平台「网关实例」中填写的 Internal Token 必须与此一致； 未配置时内部端点一律拒绝访问（fail
	 * closed）。
	 */
	private String internalToken;

	/** 动态服务清单（《02-网关扩展设计》§3.3）。 */
	private ServiceList serviceList = new ServiceList();

	public String getInternalToken() {
		return internalToken;
	}

	public void setInternalToken(String internalToken) {
		this.internalToken = internalToken;
	}

	public ServiceList getServiceList() {
		return serviceList;
	}

	public void setServiceList(ServiceList serviceList) {
		this.serviceList = serviceList;
	}

	/**
	 * 服务清单配置契约：admin-service 全量发布，网关 DynamicServiceListRefresher 监听。
	 */
	public static class ServiceList {

		/** 清单配置 dataId。 */
		private String dataId = "mcp-gateway-service-list.json";

		/** 清单配置 group。 */
		private String group = "mcp-gateway";

		/** true 时配置变更立即触发工具收敛；false 仅更新清单、等 30s 轮询生效（稳定性兜底）。 */
		private boolean triggerImmediate = true;

		/**
		 * 工具自愈对账间隔（秒）。以 Nacos 中的期望状态周期性校正已注册工具，兜住上游 watcher
		 * 「缓存先写后应用」导致的工具永久丢失。≤0 表示关闭自愈对账。
		 */
		private long reconcileIntervalSeconds = 300L;

		public long getReconcileIntervalSeconds() {
			return reconcileIntervalSeconds;
		}

		public void setReconcileIntervalSeconds(long reconcileIntervalSeconds) {
			this.reconcileIntervalSeconds = reconcileIntervalSeconds;
		}

		public String getDataId() {
			return dataId;
		}

		public void setDataId(String dataId) {
			this.dataId = dataId;
		}

		public String getGroup() {
			return group;
		}

		public void setGroup(String group) {
			this.group = group;
		}

		public boolean isTriggerImmediate() {
			return triggerImmediate;
		}

		public void setTriggerImmediate(boolean triggerImmediate) {
			this.triggerImmediate = triggerImmediate;
		}

	}

}
