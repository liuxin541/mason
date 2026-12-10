package com.masonfire.util;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.OpenOption;
import java.nio.file.Path;

/**
 * 文本文件读写的 Java 8 等价实现。
 *
 * <p><b>为什么存在：</b>{@code Files.readString} / {@code Files.writeString} 是 Java 11 新增 API。
 * 本项目声明 {@code source/target 1.8}，Maven 命令行用旧的 {@code -source/-target} 语义编译，
 * 会拿运行 JDK（25）的完整 API 做符号解析，所以这两个方法一直"编译通过"；
 * 而 IDEA 与 {@code javac --release 8} 是按 8 的 API 面（ct.sym）检查，于是报"找不到符号"。
 * 同一份代码两种口径，出现"命令行绿、IDE 红"。
 *
 * <p>这两个包装只做等价的字节转换，行为与 Java 11 的同名方法一致（同样抛 IOException，
 * 同样不创建父目录），因此调用点可以一一替换；配合 pom 里新增的 {@code <release>8</release>}，
 * 两条路径从此同口径，这类偏差不会再悄悄溜进来。
 */
public final class TextFiles {

    private TextFiles() {
    }

    /** 等价于 Java 11 的 {@code Files.readString(path, charset)}。 */
    public static String read(Path path, Charset charset) throws IOException {
        return new String(Files.readAllBytes(path), charset);
    }

    /** 等价于 Java 11 的 {@code Files.writeString(path, text, charset, options)}。 */
    public static void write(Path path, String text, Charset charset, OpenOption... options) throws IOException {
        Files.write(path, text.getBytes(charset), options);
    }
}
