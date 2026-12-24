package com.masonfire.server;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Locale;

/**
 * 前端外观模型静态资源处理器：{@code /models/<文件名>} → classpath {@code com/masonfire/server/models/<文件名>}。
 *
 * <p>为什么走 classpath 而不是工作目录：模型随 jar / target/classes 一起打包，测试与部署不依赖 cwd；
 * 旧入口 {@code sim.app.fireescape.FireEscapeHttpServer} 也复用同一个处理器，保证两个引擎都能提供
 * 同一份 Blender 导出的 glb。
 *
 * <p>安全：只接受单段文件名（禁止 {@code /}、{@code ..}、{@code \}），不做目录枚举。
 */
public final class ModelsHandler implements HttpHandler {

    private final String ctx;

    public ModelsHandler(String ctx) {
        this.ctx = ctx;
    }

    @Override
    public void handle(HttpExchange ex) throws IOException {
        String path = ex.getRequestURI().getPath();
        if (path.startsWith(ctx)) {
            path = path.substring(ctx.length());
        }
        if (path.startsWith("/")) {
            path = path.substring(1);
        }
        if (path.isEmpty() || path.contains("/") || path.contains("\\") || path.contains("..")) {
            ex.sendResponseHeaders(404, -1);
            ex.close();
            return;
        }
        byte[] data;
        try (InputStream is = WebAssets.open("models/" + path)) {
            if (is == null) {
                ex.sendResponseHeaders(404, -1);
                ex.close();
                return;
            }
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int len;
            while ((len = is.read(buf)) != -1) {
                out.write(buf, 0, len);
            }
            data = out.toByteArray();
        }
        ex.getResponseHeaders().set("Content-Type", contentType(path));
        ex.getResponseHeaders().set("Content-Length", String.valueOf(data.length));
        ex.sendResponseHeaders(200, data.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(data);
        }
    }

    private static String contentType(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".glb") || lower.endsWith(".gltf")) {
            return "model/gltf-binary";
        }
        if (lower.endsWith(".png")) {
            return "image/png";
        }
        return "application/octet-stream";
    }
}