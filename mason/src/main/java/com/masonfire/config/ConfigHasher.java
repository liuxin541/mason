package com.masonfire.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * PRD-PROD v2.6 FR-06 规则 4 / §7.2：配置哈希与输入哈希。
 *
 * <p>算法：把 JSON 树按「对象键字典序、数组保序、数字用 Jackson 原始文本、
 * 去空白」规范化为字符串，再做 SHA-256，取小写十六进制。
 * 这样同一份配置只要键顺序/缩进不同，哈希仍完全一致（AC-06-03 / TC-CT-009）。
 */
public final class ConfigHasher {

    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private ConfigHasher() {
    }

    public static String sha256(String canonical) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] bytes = md.digest(canonical.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(bytes.length * 2);
            for (byte b : bytes) {
                sb.append(HEX[(b >>> 4) & 0xF]).append(HEX[b & 0xF]);
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required by the JDK", e);
        }
    }

    /** 规范化 JSON 字符串（对象键排序、去空白）。 */
    public static String canonicalize(String json) throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        return canonicalize(mapper.readTree(json));
    }

    public static String canonicalize(JsonNode node) {
        StringBuilder sb = new StringBuilder();
        append(node, sb);
        return sb.toString();
    }

    public static String hashJson(String json) throws Exception {
        return sha256(canonicalize(json));
    }

    public static String hashNode(JsonNode node) {
        return sha256(canonicalize(node));
    }

    private static void append(JsonNode node, StringBuilder sb) {
        if (node == null || node.isNull()) {
            sb.append("null");
        } else if (node.isObject()) {
            List<String> keys = new ArrayList<String>();
            Iterator<Map.Entry<String, JsonNode>> it = node.fields();
            while (it.hasNext()) {
                keys.add(it.next().getKey());
            }
            Collections.sort(keys);
            sb.append('{');
            for (int i = 0; i < keys.size(); i++) {
                if (i > 0) {
                    sb.append(',');
                }
                sb.append('"').append(escape(keys.get(i))).append("\":");
                append(node.get(keys.get(i)), sb);
            }
            sb.append('}');
        } else if (node.isArray()) {
            sb.append('[');
            for (int i = 0; i < node.size(); i++) {
                if (i > 0) {
                    sb.append(',');
                }
                append(node.get(i), sb);
            }
            sb.append(']');
        } else if (node.isTextual()) {
            sb.append('"').append(escape(node.textValue())).append('"');
        } else if (node.isBoolean()) {
            sb.append(node.booleanValue());
        } else {
            // 数字用原始 token，避免 double 往返造成精度漂移
            sb.append(node.asText());
        }
    }

    private static String escape(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
            }
        }
        return sb.toString();
    }
}
