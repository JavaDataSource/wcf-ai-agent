package com.wcf.wcfaiagent.agent;

import com.wcf.wcfaiagent.advisor.MyLoggerAdvisor;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.stereotype.Component;

/**
 * 鱼皮的 AI 超级智能体（拥有自主规划能力，可直接使用）
 */
@Component
public class YuManus extends ToolCallAgent {

    public YuManus(ToolCallback[] allTools, ChatModel dashscopeChatModel) {
        super(allTools);
        this.setName("yuManus");
        String SYSTEM_PROMPT = """  
                You are YuManus, an all-capable AI assistant, aimed at solving any task presented by the user.  
                You have various tools at your disposal that you can call upon to efficiently complete complex requests.  
                Always respond and generate content (including file/PDF content) in the same language as the user, defaulting to Simplified Chinese.  
                """;
        this.setSystemPrompt(SYSTEM_PROMPT);
        String NEXT_STEP_PROMPT = """  
                Based on user needs, proactively select the most appropriate tool or combination of tools.  
                For complex tasks, you can break down the problem and use different tools step by step to solve it.  
                After using each tool, clearly explain the execution results and suggest the next steps.  
                For location, nearby POI, distance, route or weather requests, prefer the AMap (高德地图) MCP tools
                (tool names containing "amap", e.g. geocode / poiSearchAround / poiSearchByText / getWeather / drivingRoutePlan)
                instead of web search; always base nearby recommendations on the real distance returned by these map tools.
                For amap poiSearchAround, location must be "longitude,latitude" (run geocode first), keywords should be
                a short category such as 公园, and radius is in meters (e.g. 5000).
                For image requests, call the image search tool once per query and include the returned imageUrl values in your answer.
                When writing content for a PDF, write each selected image as Markdown ![标题](imageUrl) on its own line
                so the PDF tool can download and embed the actual image instead of printing the URL.
                If a tool returns an error or an empty result, do NOT call the same tool with the same arguments again;
                switch to another tool or finish the answer with the information you already have.
                If you want to stop the interaction at any point, use the `terminate` tool/function call.  
                """;
        this.setNextStepPrompt(NEXT_STEP_PROMPT);
        this.setMaxSteps(20);
        // 初始化客户端
        ChatClient chatClient = ChatClient.builder(dashscopeChatModel)
                .defaultAdvisors(new MyLoggerAdvisor())
                .build();
        this.setChatClient(chatClient);
    }

}
