package com.wcf.wcfimagesearchmcpserver.tools;

import cn.hutool.core.util.StrUtil;
import cn.hutool.http.HttpUtil;
import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.Map;

/**
 * 图片搜索工具：通过 SearchAPI 的 google_images 引擎搜索网络图片。
 * <p>
 * 复用网页搜索同一个 SearchAPI Key（无需额外申请 Pexels Key），
 * 返回 JSON 数组，每项包含 title / imageUrl / thumbnailUrl / sourceUrl，
 * 便于大模型在回答中直接引用图片链接。
 */
@Service
@Slf4j
public class ImageSearchTool {

    // SearchAPI 的搜索接口地址
    private static final String API_URL = "https://www.searchapi.io/api/v1/search";

    // 单次最多返回的图片数量，避免返回内容过长占用模型上下文
    private static final int MAX_IMAGES = 8;

    private final String apiKey;

    public ImageSearchTool(@Value("${search-api.api-key:${SEARCH_API_KEY:}}") String apiKey) {
        this.apiKey = StrUtil.trim(apiKey);
    }

    @Tool(description = "Search images from the web. Returns a JSON array of image results, "
            + "each item contains title, imageUrl, thumbnailUrl and sourceUrl. "
            + "Use the imageUrl values when the user asks for pictures.",
            resultConverter = PlainTextToolCallResultConverter.class)
    public String searchImage(@ToolParam(description = "Search query keyword") String query) {
        if (StrUtil.isBlank(query)) {
            return error("搜索关键词不能为空");
        }
        if (!isConfigured()) {
            return error("图片搜索未配置 API Key，请设置 search-api.api-key 或 SEARCH_API_KEY 环境变量（SearchAPI）");
        }
        try {
            Map<String, Object> params = new HashMap<>();
            params.put("engine", "google_images");
            params.put("q", query);
            params.put("hl", "zh-cn");
            params.put("api_key", apiKey);
            String response = HttpUtil.get(API_URL, params, 30_000);
            JSONObject json = JSONUtil.parseObj(response);

            String apiError = json.getStr("error");
            if (StrUtil.isNotBlank(apiError)) {
                log.warn("图片搜索接口返回错误: query={}, error={}", query, apiError);
                return error("图片搜索失败：" + apiError);
            }

            JSONArray images = json.getJSONArray("images");
            if (images == null || images.isEmpty()) {
                return error("未找到与「" + query + "」相关的图片");
            }

            JSONArray result = new JSONArray();
            for (Object item : images) {
                if (result.size() >= MAX_IMAGES) {
                    break;
                }
                JSONObject image = (JSONObject) item;
                JSONObject original = image.getJSONObject("original");
                String imageUrl = original == null ? null : original.getStr("link");
                if (StrUtil.isBlank(imageUrl)) {
                    continue;
                }
                JSONObject source = image.getJSONObject("source");
                JSONObject entry = new JSONObject();
                entry.set("title", StrUtil.blankToDefault(image.getStr("title"), ""));
                entry.set("imageUrl", imageUrl);
                entry.set("thumbnailUrl", StrUtil.blankToDefault(image.getStr("thumbnail"), ""));
                entry.set("sourceUrl", source == null ? "" : StrUtil.blankToDefault(source.getStr("link"), ""));
                result.add(entry);
            }
            if (result.isEmpty()) {
                return error("未找到与「" + query + "」相关的图片");
            }
            return result.toString();
        } catch (Exception e) {
            log.error("图片搜索失败: query={}", query, e);
            return error("图片搜索失败：" + StrUtil.blankToDefault(e.getMessage(), e.getClass().getSimpleName()));
        }
    }

    /**
     * 是否已配置有效的 API Key（排除占位符，避免拿着无效 Key 反复请求）
     */
    private boolean isConfigured() {
        return StrUtil.isNotBlank(apiKey)
                && !apiKey.contains("改为")
                && !apiKey.contains("your-api-key")
                && !apiKey.contains("API Key");
    }

    /**
     * 返回统一的错误结构，便于模型识别失败原因并停止重复调用同一工具
     */
    private String error(String message) {
        JSONObject json = new JSONObject();
        json.set("error", message);
        return json.toString();
    }
}
