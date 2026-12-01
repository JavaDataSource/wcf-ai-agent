package com.wcf.wcfaiagent.tools;

import cn.hutool.core.io.FileUtil;
import cn.hutool.core.util.StrUtil;
import cn.hutool.http.HttpResponse;
import cn.hutool.http.HttpUtil;
import com.itextpdf.io.image.ImageDataFactory;
import com.itextpdf.kernel.colors.ColorConstants;
import com.itextpdf.kernel.font.PdfFont;
import com.itextpdf.kernel.font.PdfFontFactory;
import com.itextpdf.kernel.pdf.PdfDocument;
import com.itextpdf.kernel.pdf.PdfWriter;
import com.itextpdf.kernel.pdf.action.PdfAction;
import com.itextpdf.layout.Document;
import com.itextpdf.layout.element.Image;
import com.itextpdf.layout.element.Link;
import com.itextpdf.layout.element.Paragraph;
import com.itextpdf.layout.element.Text;
import com.itextpdf.layout.properties.HorizontalAlignment;
import com.itextpdf.layout.properties.TextAlignment;
import com.wcf.wcfaiagent.constant.FileConstant;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

import java.io.File;
import java.io.IOException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * PDF 生成工具
 */
@Slf4j
public class PDFGenerationTool {

    // 标题行：1~6 个 # 开头
    private static final Pattern HEADING_PATTERN = Pattern.compile("^#{1,6}\\s*(.*)$");

    // **加粗** 语法
    private static final Pattern BOLD_PATTERN = Pattern.compile("\\*\\*(.+?)\\*\\*");

    // Markdown 图片语法：![alt](url "可选 title")，只处理 http/https 图片
    private static final Pattern IMAGE_PATTERN = Pattern.compile(
            "!\\[([^\\]]*)\\]\\(\\s*(https?://[^\\s)]+)(?:\\s+\"[^\"]*\")?\\s*\\)");

    // 单张图片最大 10MB，避免下载超大图片导致内存占用过高或耗时过长
    private static final int MAX_IMAGE_BYTES = 10 * 1024 * 1024;

    // 部分图片站点会校验 UA，使用浏览器 UA 提高下载成功率
    private static final String USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
            + "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Safari/537.36";

    // Windows 系统常见中文字体（按优先级排列；ttc 字体集合默认取第 0 个字体）
    private static final String[] FONT_CANDIDATES = {
            "C:/Windows/Fonts/msyh.ttc,0",    // 微软雅黑（常规）
            "C:/Windows/Fonts/simsun.ttc,0",  // 宋体
            "C:/Windows/Fonts/simhei.ttf",    // 黑体
    };

    // 对应的加粗字重（与 FONT_CANDIDATES 顺序一一对应；最后一项表示没有独立粗体，用常规字体模拟）
    private static final String[] BOLD_FONT_CANDIDATES = {
            "C:/Windows/Fonts/msyhbd.ttc,0",  // 微软雅黑 Bold
            "C:/Windows/Fonts/simhei.ttf",    // 黑体（视觉上偏粗，可作宋体的粗体替代）
            "",
    };

    @Tool(description = "Generate a PDF file with given content. "
            + "The content supports simple Markdown syntax: lines starting with '#'/'##'/'###' are rendered as headings, "
            + "text wrapped in **...** is rendered bold, and images written as ![alt](http-url) are downloaded and embedded "
            + "into the PDF. "
            + "Write the content in the same language as the user (usually Simplified Chinese).", returnDirect = false)
    public String generatePDF(
            @ToolParam(description = "Name of the file to save the generated PDF") String fileName,
            @ToolParam(description = "Content to be included in the PDF (Markdown-lite, same language as the user)") String content) {
        String fileDir = FileConstant.FILE_SAVE_DIR + "/pdf";
        String filePath = fileDir + "/" + fileName;
        try {
            // 创建目录
            FileUtil.mkdir(fileDir);
            // 创建 PdfWriter 和 PdfDocument 对象
            try (PdfWriter writer = new PdfWriter(filePath);
                 PdfDocument pdf = new PdfDocument(writer);
                 Document document = new Document(pdf)) {
                // 优先使用系统自带中文字体（中英文渲染都正常），找不到时才退回内置 CJK 字体
                PdfFont font = createFont(FONT_CANDIDATES, "STSongStd-Light");
                // 加粗字体：与常规字体同源；找不到独立粗体字重时用常规字体模拟
                PdfFont boldFont = createFont(BOLD_FONT_CANDIDATES, null);
                if (boldFont == null) {
                    boldFont = font;
                }
                document.setFont(font);
                // 渲染内容（支持简单 Markdown，包括网络图片）
                renderContent(document, font, boldFont, content);
            }
            return "PDF generated successfully to: " + filePath;
        } catch (Exception e) {
            log.error("生成 PDF 失败: {}", filePath, e);
            return "Error generating PDF: " + e.getMessage();
        }
    }

    /**
     * 按候选顺序加载第一个可用的系统字体；全部失败时返回 fallbackName 对应的 iText 内置字体。
     * 注意：内置 CJK 字体（如 STSongStd-Light）对拉丁字符的字距处理很差，
     * 会出现 "W eekly" 这类字符间异常空隙，因此只作为兜底方案。
     *
     * @param candidates   字体文件路径候选（ttc 可带 ",索引" 后缀）
     * @param fallbackName 兜底内置字体名，null 表示无兜底（返回 null 由调用方处理）
     */
    private PdfFont createFont(String[] candidates, String fallbackName) throws IOException {
        for (int i = 0; i < candidates.length; i++) {
            String candidate = candidates[i];
            String realPath = candidate.split(",")[0];
            if (realPath.isEmpty() || !new File(realPath).exists()) {
                continue;
            }
            try {
                return PdfFontFactory.createFont(candidate, PdfFontFactory.EmbeddingStrategy.PREFER_EMBEDDED);
            } catch (Exception e) {
                log.warn("加载字体失败，尝试下一个候选: {} ({})", candidate, e.getMessage());
            }
        }
        if (fallbackName == null) {
            return null;
        }
        log.warn("系统字体均不可用，回退到 iText 内置 CJK 字体: {}", fallbackName);
        return PdfFontFactory.createFont(fallbackName, "UniGB-UCS2-H");
    }

    /**
     * 渲染内容：支持简单 Markdown —— # 标题、**加粗**、- 列表项、![alt](url) 网络图片。
     * 避免模型的 Markdown 标记原样出现在 PDF 里。
     */
    private void renderContent(Document document, PdfFont font, PdfFont boldFont, String content) {
        String normalized = mergeWrappedImages(content);
        String[] lines = normalized.split("\\r?\\n");
        for (String rawLine : lines) {
            String line = rawLine.trim();
            if (line.isEmpty()) {
                continue;
            }
            // 标题行
            Matcher heading = HEADING_PATTERN.matcher(line);
            if (heading.matches()) {
                document.add(new Paragraph(heading.group(1).trim())
                        .setFont(boldFont)
                        .setFontSize(16)
                        .setMarginTop(12));
                continue;
            }
            // 列表项 / 普通段落（可能包含图片）
            String text = line.startsWith("-") ? "• " + line.substring(1).trim() : line;
            renderLineWithImages(document, font, boldFont, text);
        }
    }

    /**
     * 渲染一行内容：文字按 **加粗** 解析；遇到 ![alt](url) 时先输出前面的文字，
     * 再把图片作为独立块插入，最后输出图片后面的文字。
     */
    private void renderLineWithImages(Document document, PdfFont font, PdfFont boldFont, String text) {
        Matcher matcher = IMAGE_PATTERN.matcher(text);
        if (!matcher.find()) {
            Paragraph paragraph = new Paragraph();
            appendWithBold(paragraph, font, boldFont, text);
            document.add(paragraph);
            return;
        }
        Paragraph paragraph = new Paragraph();
        int last = 0;
        do {
            String before = text.substring(last, matcher.start());
            if (StrUtil.isNotBlank(before)) {
                appendWithBold(paragraph, font, boldFont, before);
                document.add(paragraph);
                paragraph = new Paragraph();
            }
            addImage(document, matcher.group(1).trim(), matcher.group(2).trim());
            last = matcher.end();
        } while (matcher.find());
        String after = text.substring(last);
        if (StrUtil.isNotBlank(after)) {
            appendWithBold(paragraph, font, boldFont, after);
            document.add(paragraph);
        }
    }

    /**
     * 下载并插入一张网络图片；失败时降级为可点击的图片说明链接，保证 PDF 仍能正常生成。
     */
    private void addImage(Document document, String alt, String url) {
        byte[] bytes = downloadImage(url);
        if (bytes == null) {
            addImageFallback(document, alt, url);
            return;
        }
        try {
            Image image = new Image(ImageDataFactory.create(bytes));
            // 按页面宽度自适应，同时限制最大高度，避免竖图占满整页
            image.setAutoScale(true);
            image.setMaxHeight(360);
            image.setHorizontalAlignment(HorizontalAlignment.CENTER);
            image.setMarginTop(6);
            image.setMarginBottom(4);
            document.add(image);
            // 图片下方显示 alt 文案作为图注
            if (StrUtil.isNotBlank(alt)) {
                document.add(new Paragraph(alt)
                        .setFontSize(9)
                        .setFontColor(ColorConstants.GRAY)
                        .setTextAlignment(TextAlignment.CENTER)
                        .setMarginTop(2)
                        .setMarginBottom(8));
            }
        } catch (Exception e) {
            log.warn("渲染图片失败: {} ({})", url, e.getMessage());
            addImageFallback(document, alt, url);
        }
    }

    /**
     * 图片无法下载或解析时的降级展示：显示 alt 文案，并链接到原图地址。
     */
    private void addImageFallback(Document document, String alt, String url) {
        String label = StrUtil.isBlank(alt) ? url : alt;
        Paragraph paragraph = new Paragraph()
                .add(new Text("图片加载失败：").setFontColor(ColorConstants.GRAY))
                .add(new Link(label, PdfAction.createURI(url)))
                .setMarginTop(4)
                .setMarginBottom(8);
        document.add(paragraph);
    }

    /**
     * 下载图片字节；失败返回 null（调用方降级为文字链接）。
     */
    private byte[] downloadImage(String url) {
        try (HttpResponse response = HttpUtil.createGet(url)
                .timeout(10_000)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "image/png,image/jpeg,image/*;q=0.8")
                .header("Accept-Encoding", "identity")
                .execute()) {
            if (!response.isOk()) {
                log.warn("下载图片失败，HTTP {}: {}", response.getStatus(), url);
                return null;
            }
            byte[] bytes = response.bodyBytes();
            if (bytes == null || bytes.length == 0) {
                log.warn("图片内容为空: {}", url);
                return null;
            }
            if (bytes.length > MAX_IMAGE_BYTES) {
                log.warn("图片过大，跳过: {} ({} bytes)", url, bytes.length);
                return null;
            }
            return bytes;
        } catch (Exception e) {
            log.warn("下载图片失败: {} ({})", url, e.getMessage());
            return null;
        }
    }

    /**
     * 模型有时会把 Markdown 图片拆成两行（![alt 与 ](url) 分行），
     * 这里先合并回一行，避免图片语法识别失败。
     */
    private String mergeWrappedImages(String content) {
        return content.replaceAll("(?s)(!\\[[^\\]]*?)\\s*\\]\\s*\\(", "$1](");
    }

    /** 按 **加粗** 语法拆分文本，生成粗体/常规混排的段落 */
    private void appendWithBold(Paragraph paragraph, PdfFont font, PdfFont boldFont, String text) {
        Matcher matcher = BOLD_PATTERN.matcher(text);
        int last = 0;
        while (matcher.find()) {
            if (matcher.start() > last) {
                paragraph.add(text.substring(last, matcher.start()));
            }
            paragraph.add(new Text(matcher.group(1)).setFont(boldFont));
            last = matcher.end();
        }
        if (last < text.length()) {
            paragraph.add(text.substring(last));
        }
    }

}
