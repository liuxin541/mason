package com.masonfire.server;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * Web 静态资源的唯一查找入口。
 *
 * <p><b>为什么需要这个类：</b>同一个 {@code fireescape.html} 被两个服务端加载——
 * {@link SimHttpServer}（当前主入口）和历史原型 {@code sim.app.fireescape.FireEscapeHttpServer}。
 * 页面在 88348f0a 那次「收敛为 classpath 单一来源」时从根目录移到了
 * {@code com/masonfire/server/}，当时只改了主入口的查找路径，原型仍旧只认 classpath 根的
 * {@code /fireescape.html}，于是它从那以后每次启动都抛 {@code FileNotFoundException}。
 * 这类「同一种资源被几处各自按不同顺序查找」的问题不该逐个入口打补丁，所以统一收口到这里。
 *
 * <p><b>查找顺序（两个入口一致）：</b>
 * <ol>
 *   <li>{@code -Dfireescape.webpage=<路径>} 显式指定（调试用，目标不存在则告警并继续回退）；</li>
 *   <li>classpath {@code /com/masonfire/server/<名字>}——收敛后的规范位置；</li>
 *   <li>classpath {@code /<名字>}——历史位置，兼容旧打包产物；</li>
 *   <li>工作目录同名文件——最后兜底，并告警「内容可能已过期」。</li>
 * </ol>
 *
 * <p>顺序刻意是「classpath 优先、工作目录最后」：早期实现把工作目录副本排在前面，
 * 曾出现「改了 resources 里的页面但浏览器毫无变化」——因为仓库里同时存在多份同名副本。
 * 每次加载都会打印实际来源，便于定位到底读了哪一份。
 */
public final class WebAssets {

    /** 页面路径覆盖用的系统属性（两个入口共用同一个键）。 */
    public static final String PROP_PAGE = "fireescape.webpage";

    /** 资源的规范目录（classpath 内）。 */
    private static final String CANONICAL_DIR = "/com/masonfire/server/";

    private WebAssets() {
    }

    /** 按规范目录 → classpath 根的顺序打开资源；都找不到返回 null。 */
    public static InputStream open(String name) {
        InputStream is = WebAssets.class.getResourceAsStream(CANONICAL_DIR + name);
        if (is != null) {
            return is;
        }
        return WebAssets.class.getResourceAsStream("/" + name);
    }

    /** 读取资源为字节；找不到时抛带指引的 {@link FileNotFoundException}。 */
    public static byte[] load(String name) throws IOException {
        String custom = System.getProperty(PROP_PAGE);
        if (custom != null && !custom.isEmpty() && isPage(name)) {
            File f = new File(custom);
            if (f.exists()) {
                System.out.println("[web] " + name + " 来源: -D" + PROP_PAGE + " = " + f.getAbsolutePath());
                return Files.readAllBytes(f.toPath());
            }
            System.out.println("[web] 警告: -D" + PROP_PAGE + " 指向的文件不存在，回退 classpath: " + custom);
        }
        try (InputStream is = WebAssets.class.getResourceAsStream(CANONICAL_DIR + name)) {
            if (is != null) {
                System.out.println("[web] " + name + " 来源: classpath " + CANONICAL_DIR + name);
                return readAll(is);
            }
        }
        try (InputStream is = WebAssets.class.getResourceAsStream("/" + name)) {
            if (is != null) {
                System.out.println("[web] 警告: 规范目录缺失，回退 classpath 根 /" + name);
                return readAll(is);
            }
        }
        File local = new File(name);
        if (local.exists()) {
            System.out.println("[web] 警告: classpath 缺失，回退工作目录副本 " + local.getAbsolutePath()
                    + "（内容可能已过期）");
            return Files.readAllBytes(local.toPath());
        }
        throw new FileNotFoundException("未找到 " + name + "（classpath " + CANONICAL_DIR + name
                + " / classpath /" + name + " / 工作目录副本 / -D" + PROP_PAGE + "）");
    }

    /** 读取资源为 UTF-8 文本（页面类资源用它）。 */
    public static String loadText(String name) throws IOException {
        return new String(load(name), StandardCharsets.UTF_8);
    }

    /** 只有页面类资源（*.html）认 {@code -Dfireescape.webpage}，其它资源不受它影响。 */
    private static boolean isPage(String name) {
        return name != null && name.toLowerCase().endsWith(".html");
    }

    private static byte[] readAll(InputStream is) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int len;
        while ((len = is.read(buf)) != -1) {
            out.write(buf, 0, len);
        }
        return out.toByteArray();
    }
}
