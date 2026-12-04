package com.xingshu.mcp.gateway.internal;

import com.alibaba.cloud.ai.mcp.gateway.core.McpGatewayToolManager;
import com.alibaba.cloud.ai.mcp.gateway.nacos.properties.NacosMcpGatewayProperties;
import com.alibaba.cloud.ai.mcp.nacos.service.NacosMcpOperationService;

import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
import org.springframework.beans.factory.support.BeanDefinitionRegistryPostProcessor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 修复版 watcher 装配：替换 OSS 自动装配的 {@code nacosInstanceWatcher}。
 *
 * <p>
 * OSS {@code NacosMcpGatewayAutoConfiguration#nacosInstanceWatcher} 没有
 * {@code @ConditionalOnMissingBean}，自定义同类 bean 无法让其退位，同名注册又会被
 * 自动装配覆盖（user config 先注册、auto config 后注册），因此用
 * {@link BeanDefinitionRegistryPostProcessor} 直接移除其 bean 定义，再注册修复版。
 * </p>
 *
 * <p>
 * 执行顺序保证：注册全部 @Configuration（含 auto-configuration）的
 * ConfigurationClassPostProcessor 是 PriorityOrdered，先于本后处理器执行，
 * 移除时 OSS bean 定义必然已存在。
 * </p>
 */
@Configuration
@ConditionalOnProperty(prefix = "spring.ai.alibaba.mcp.gateway", name = "enabled", havingValue = "true")
public class GatewayWatcherFixConfiguration {

	/** OSS 自动装配的 watcher bean 名（方法名）。 */
	static final String OSS_WATCHER_BEAN_NAME = "nacosInstanceWatcher";

	/** 移除 OSS 有缺陷的 watcher bean 定义。必须 static，避免提前实例化本配置类。 */
	@Bean
	static BeanDefinitionRegistryPostProcessor ossWatcherBeanDefinitionRemover() {
		return new BeanDefinitionRegistryPostProcessor() {
			@Override
			public void postProcessBeanDefinitionRegistry(BeanDefinitionRegistry registry) {
				if (registry.containsBeanDefinition(OSS_WATCHER_BEAN_NAME)) {
					registry.removeBeanDefinition(OSS_WATCHER_BEAN_NAME);
				}
			}

			@Override
			public void postProcessBeanFactory(ConfigurableListableBeanFactory beanFactory) {
				// no-op
			}
		};
	}

	@Bean(destroyMethod = "stop")
	public FixedNacosMcpGatewayToolsWatcher fixedNacosMcpGatewayToolsWatcher(McpGatewayToolManager toolManager,
			NacosMcpOperationService operationService, NacosMcpGatewayProperties gatewayProperties) {
		return new FixedNacosMcpGatewayToolsWatcher(toolManager, operationService, gatewayProperties);
	}

}
