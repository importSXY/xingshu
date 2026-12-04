package com.xingshu.mcp.gateway.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.reactive.config.CorsRegistry;
import org.springframework.web.reactive.config.WebFluxConfigurer;

import java.util.Arrays;

/**
 * 跨域配置：允许来源由 xingshu.mcp.gateway.cors.allowed-origins（或环境变量
 * CORS_ALLOWED_ORIGINS）指定，支持通配符，默认仅放行本地前端，避免默认全网开放。
 *
 * @author starliu
 * @date 2023/4/10 3:29 PM
 */
@Configuration
public class CorsConfig implements WebFluxConfigurer {

  private final String[] allowedOrigins;

  public CorsConfig(
      @Value("${xingshu.mcp.gateway.cors.allowed-origins:http://localhost:5173,http://localhost:8081}") String[] allowedOrigins) {
    this.allowedOrigins = Arrays.stream(allowedOrigins)
            .filter(origin -> origin != null && !origin.isBlank())
            .map(String::trim)
            .toArray(String[]::new);
  }

  @Override
  public void addCorsMappings(CorsRegistry registry) {
    if (allowedOrigins.length == 0) {
      // 未配置任何来源时不注册跨域规则（仅同源可用）
      return;
    }
    registry.addMapping("/**")
            // 注意：当 allowCredentials 为 true 时不能使用 allowedOrigins("*")，必须使用 pattern 形式
            .allowedOriginPatterns(allowedOrigins)
            .allowCredentials(true)
            .allowedHeaders("*")
            .allowedMethods("*")
            .maxAge(3600);
  }
}
