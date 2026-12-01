package com.wcf.wcfaiagent.tools;

import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 集中的工具注册类
 */
@Configuration
public class ToolRegistration {

    @Value("${search-api.api-key}")
    private String searchApiKey;

    /**
     * MCP 客户端自动配置提供的工具回调（高德地图、图片搜索等）。
     * 由 spring-ai-starter-mcp-client 依据 spring.ai.mcp.client.* 配置创建；
     * 未启用 MCP 时这里为空，不影响本地工具。
     * <p>
     * 注意：之前只注册了本地工具，即使启动了 MCP 服务，智能体也拿不到 MCP 工具，
     * 导致"查附近地点"这类任务退化成联网搜索，推荐结果与位置/距离完全不符。
     */
    private final ObjectProvider<ToolCallbackProvider> mcpToolCallbackProviders;

    public ToolRegistration(ObjectProvider<ToolCallbackProvider> mcpToolCallbackProviders) {
        this.mcpToolCallbackProviders = mcpToolCallbackProviders;
    }

    @Bean
    public ToolCallback[] allTools() {
        FileOperationTool fileOperationTool = new FileOperationTool();
        WebSearchTool webSearchTool = new WebSearchTool(searchApiKey);
        WebScrapingTool webScrapingTool = new WebScrapingTool();
        ResourceDownloadTool resourceDownloadTool = new ResourceDownloadTool();
        TerminalOperationTool terminalOperationTool = new TerminalOperationTool();
        PDFGenerationTool pdfGenerationTool = new PDFGenerationTool();
        TerminateTool terminateTool = new TerminateTool();
        List<ToolCallback> tools = new ArrayList<>(Arrays.asList(ToolCallbacks.from(
                fileOperationTool,
                webSearchTool,
                webScrapingTool,
                resourceDownloadTool,
                terminalOperationTool,
                pdfGenerationTool,
                terminateTool
        )));
        // 合并 MCP 服务提供的工具（如高德地图的 geocode / poiSearchAround / getWeather 等）
        mcpToolCallbackProviders.orderedStream()
                .flatMap(provider -> Arrays.stream(provider.getToolCallbacks()))
                .forEach(tools::add);
        return tools.toArray(ToolCallback[]::new);
    }

}
