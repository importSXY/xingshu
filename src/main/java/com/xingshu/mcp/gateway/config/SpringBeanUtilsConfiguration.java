package com.xingshu.mcp.gateway.config;

import com.alibaba.cloud.ai.mcp.gateway.core.utils.SpringBeanUtils;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationContextAware;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 初始化上游 {@link SpringBeanUtils} 的静态 ApplicationContext。
 *
 * <p>
 * 上游 {@code NacosMcpGatewayToolCallback} 的构造函数强依赖 {@code SpringBeanUtils.getBean(...)}
 * 取 {@code NacosMcpOperationService} 与 {@code WebClient.Builder}，而该静态上下文只由两个自动装配写入：
 * </p>
 * <ul>
 * <li>{@code McpGatewayServerAutoConfiguration}：要求 {@code spring.ai.alibaba.mcp.gateway.enabled=true}；</li>
 * <li>{@code McpGatewayMultiServerWebFluxAutoConfiguration}：要求
 * {@code spring.ai.alibaba.mcp.gateway.multi-server.enabled=true}。</li>
 * </ul>
 * <p>
 * 本项目用自研的多 Server 运行时（{@code xingshu.mcp.gateway.multi-server}），上述开关均为 false，
 * 两个自动装配都不会生效，静态上下文保持为 null：初始工具加载被内部 catch 吞成 WARN，
 * 清单变更时 watcher 线程则抛出 {@code ApplicationContext has not been initialized}，工具无法注册。
 * </p>
 * <p>
 * 这里以 {@link BeanFactoryPostProcessor} 形式注册（静态 {@code @Bean}），该类型在所有普通单例之前实例化，
 * 因此能保证任何 {@code GroupServer} / 回调创建之前上下文已就绪。
 * </p>
 */
@Configuration(proxyBeanMethods = false)
public class SpringBeanUtilsConfiguration {

	@Bean
	static SpringBeanUtilsInitializer springBeanUtilsInitializer() {
		return new SpringBeanUtilsInitializer();
	}

	/**
	 * 早期把上下文写入 {@link SpringBeanUtils}；本身不修改 BeanDefinition，流程上等价于 no-op 后处理器。
	 */
	static class SpringBeanUtilsInitializer implements BeanFactoryPostProcessor, ApplicationContextAware {

		@Override
		public void setApplicationContext(ApplicationContext applicationContext) throws BeansException {
			SpringBeanUtils.getInstance().setApplicationContext(applicationContext);
		}

		@Override
		public void postProcessBeanFactory(ConfigurableListableBeanFactory beanFactory) {
			// 仅借助 BeanFactoryPostProcessor 的早期实例化时机，无需改动 BeanDefinition
		}

	}

}
