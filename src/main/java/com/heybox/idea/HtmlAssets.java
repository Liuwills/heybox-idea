package com.heybox.idea;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/** 读取并内联 web 资源，生成交给 JCEF 的单页 HTML。 */
final class HtmlAssets {

    /** 虚拟基地址：仅用于 JCEF 文档 URL 与标题，不会发起真实网络请求。 */
    static final String BASE_URL = "http://heybox.local/";

    private HtmlAssets() {
    }

    static String buildIndexHtml(String ideTheme) {
        String html = read("/web/index.html");
        String css = read("/web/app.css");
        String js = read("/web/app.js");
        return html
                .replace("/*__HEYBOX_CSS__*/", css)
                .replace("/*__HEYBOX_JS__*/", js)
                .replace("__HEYBOX_IDE_THEME__", "light".equals(ideTheme) ? "light" : "dark");
    }

    private static String read(String path) {
        try (InputStream in = HtmlAssets.class.getResourceAsStream(path)) {
            if (in == null) return "/* missing resource: " + path + " */";
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "/* failed to read " + path + ": " + e.getMessage() + " */";
        }
    }
}
