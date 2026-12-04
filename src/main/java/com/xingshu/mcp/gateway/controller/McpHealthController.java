package com.xingshu.mcp.gateway.controller;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.HashMap;
import java.util.Map;

/**
 * @author xiaoyingshang
 * @date 2026/6/8 17:34
 * @description
 */
@RestController
public class McpHealthController {

    @Value("${spring.application.name:mcp-gateway}")
    private String applicationName;

    @Value("${spring.ai.mcp.server.name:unknown}")
    private String mcpServerName;

    @Value("${spring.ai.mcp.server.version:unknown}")
    private String mcpServerVersion;

    @Value("${spring.ai.alibaba.mcp.gateway.enabled:false}")
    private boolean mcpGatewayEnabled;

    @GetMapping("/mcp/health")
    public Map<String, Object> checkMcpHealth() {
        Map<String, Object> result = new HashMap<>();
        result.put("status", "UP");
        result.put("application", applicationName);
        result.put("timestamp", System.currentTimeMillis());

        Map<String, Object> mcpInfo = new HashMap<>();
        mcpInfo.put("serverName", mcpServerName);
        mcpInfo.put("version", mcpServerVersion);
        mcpInfo.put("enabled", mcpGatewayEnabled);

        result.put("mcp", mcpInfo);

        return result;
    }

    @GetMapping("/mcp/info")
    public Map<String, Object> getMcpInfo() {
        Map<String, Object> info = new HashMap<>();
        info.put("gatewayName", applicationName);
        info.put("mcpServerName", mcpServerName);
        info.put("mcpServerVersion", mcpServerVersion);
        info.put("mcpGatewayEnabled", mcpGatewayEnabled);
        info.put("timestamp", System.currentTimeMillis());
        return info;
    }
}
