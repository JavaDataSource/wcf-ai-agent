package com.wcf.wcfimagesearchmcpserver.tools;

import org.springframework.ai.tool.execution.ToolCallResultConverter;

import java.lang.reflect.Type;

/**
 * 直接把工具返回值作为纯文本传给 MCP 客户端。
 * <p>
 * Spring AI 默认会把 String 返回值再 JSON 编码一层（变成带引号的字符串字面量），
 * 导致 MCP 文本内容出现双重转义。图片搜索返回的本来就是 JSON 数组，这里保持原样即可。
 */
public class PlainTextToolCallResultConverter implements ToolCallResultConverter {

    @Override
    public String convert(Object result, Type returnType) {
        return result == null ? "" : result.toString();
    }
}
