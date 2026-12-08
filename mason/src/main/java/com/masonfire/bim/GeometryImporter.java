package com.masonfire.bim;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * BIM 导入门面（B2/B3）：文件路径 → {@link BuildingGeometry}。
 *
 * <p>当前只绑定 {@code ifc-subset-v1}；{@code json-geometry-v1} 仍走既有内联矩形路径，
 * 不经过这里。{@code inputHash} 为 BIM 文件字节的 SHA-256（AC-01-04 重复导入哈希一致）。
 */
public final class GeometryImporter {

    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private GeometryImporter() {
    }

    public static BuildingGeometry importIfc(Path path) throws BimException {
        if (path == null || !Files.isRegularFile(path) || !Files.isReadable(path)) {
            throw new BimException(IfcSubset.BIM_001, "IFC file not found or unreadable: " + path);
        }
        final byte[] bytes;
        try {
            bytes = Files.readAllBytes(path);
        } catch (IOException e) {
            throw new BimException(IfcSubset.BIM_001, "cannot read IFC file: " + path, e);
        }
        String hash = sha256(bytes);
        SpfModel model = new SpfParser(IfcSubset.WHITELIST).parse(path);
        return new IfcSubsetImporter(model, hash).build();
    }

    /** 文件内容 SHA-256 十六进制；BIM 场景的 {@code inputHash}（AC-01-04）。 */
    public static String sha256(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(HEX[(b >>> 4) & 0xF]).append(HEX[b & 0xF]);
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required by the JDK", e);
        }
    }

    /** 便于测试：从字符串内容导入（hash 按 UTF-8 字节计算）。 */
    public static BuildingGeometry importIfc(String content) throws BimException {
        if (content == null) {
            throw new BimException(IfcSubset.BIM_001, "IFC content is null");
        }
        String hash = sha256(content.getBytes(StandardCharsets.UTF_8));
        SpfModel model = new SpfParser(IfcSubset.WHITELIST).parse(content);
        return new IfcSubsetImporter(model, hash).build();
    }
}
