package com.masonfire.server;

import java.io.FileNotFoundException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * AC-M1-53：Web 资源查找收口后的护栏。
 *
 * <p>背景：页面在 88348f0a 收敛到 {@code com/masonfire/server/} 后，历史原型入口仍只按 classpath 根查找，
 * 于是每次启动都失败。这些用例锁住三件事——规范目录能找到、顺序是「显式指定 → classpath → 工作目录」、
 * 找不到时报错要带指引。两个入口共用同一实现，所以这里守住一处即守住两处。
 */
class WebAssetsTest {

    @Test
    @DisplayName("AC-M1-53: 页面能从 classpath 规范目录取到，且是完整页面")
    void pageLoadsFromCanonicalClasspath() throws Exception {
        byte[] bytes = WebAssets.load("fireescape.html");
        assertTrue(bytes.length > 100_000, "页面应远大于 100KB，实际 " + bytes.length);
        String text = new String(bytes, StandardCharsets.UTF_8);
        assertTrue(text.toLowerCase().contains("html"), "取到的内容不像 HTML 页面");
    }

    @Test
    @DisplayName("AC-M1-53: open() 能找到规范目录里的资源，缺失时返回 null")
    void openFindsCanonicalAndReturnsNullWhenMissing() throws Exception {
        try (InputStream is = WebAssets.open("fireescape.html")) {
            assertNotNull(is, "规范目录 /com/masonfire/server/fireescape.html 必须可打开");
        }
        assertNull(WebAssets.open("no-such-resource.html"), "不存在的资源应返回 null 而不是抛异常");
    }

    @Test
    @DisplayName("AC-M1-53: -Dfireescape.webpage 优先级最高（显式指定覆盖 classpath）")
    void explicitOverrideWins() throws Exception {
        Path tmp = Files.createTempFile("page-override-", ".html");
        Files.write(tmp, "<html>override</html>".getBytes(StandardCharsets.UTF_8));
        String old = System.getProperty(WebAssets.PROP_PAGE);
        try {
            System.setProperty(WebAssets.PROP_PAGE, tmp.toAbsolutePath().toString());
            assertEquals("<html>override</html>", WebAssets.loadText("fireescape.html"));
        } finally {
            if (old == null) {
                System.clearProperty(WebAssets.PROP_PAGE);
            } else {
                System.setProperty(WebAssets.PROP_PAGE, old);
            }
            Files.deleteIfExists(tmp);
        }
    }

    @Test
    @DisplayName("AC-M1-53: 找不到资源时报错要带查找路径与 -D 指引")
    void missingResourceErrorIsActionable() {
        FileNotFoundException e = assertThrows(FileNotFoundException.class,
                () -> WebAssets.load("definitely-missing-asset.html"));
        String msg = e.getMessage();
        assertTrue(msg.contains("definitely-missing-asset.html"), "报错要带上资源名");
        assertTrue(msg.contains("/com/masonfire/server/"), "报错要带上规范查找路径");
        assertTrue(msg.contains("-D" + WebAssets.PROP_PAGE), "报错要提示覆盖手段");
    }
}
