package com.masonfire.bim;

import java.io.IOException;
import java.io.Reader;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * ISO-10303-21 STEP Physical File（IFC SPF）子集解析器骨架（阶段 B / B1）。
 *
 * <p>纯 Java 8、零新增依赖、不 import {@code sim.app.fireescape.*}。能力：
 * 头/数据区切分、{@code /* ... *}{@code /} 注释、{@code #id=IFCXXX(...);} 实体行（可跨行）、
 * STEP 字符串转义（{@code ''}、{@code \X2\}、{@code \X0\}、{@code \S\}、{@code \X\}）、
 * {@code #id} 引用、枚举、整数/实数、嵌套列表、带类型参数。
 *
 * <p>本阶段**不做 IFC 语义映射**：输出「实体类型 + 参数树」中间结构 {@link SpfModel}。
 * 白名单映射 {@code BuildingGeometry} 属 B2，须在 {@code ifc-subset-v1} 裁决冻结后进行。
 * 空文件 / 结构损坏 / 括号或引号不闭合 / 非法实体行统一抛 {@code BIM-001}。
 *
 * <p>内存策略：构造时传入 {@code includeTypes} 白名单，解析器仍会遍历并统计全部实体类型，
 * 但只为白名单实体保留参数树，便于在 6.4 MB / 10 万实体级真实样例上做低内存解析。
 */
public final class SpfParser {

    public static final String BIM_001 = "BIM-001";

    private static final int MAX_DEPTH = 64;
    private static final Pattern NUMBER = Pattern.compile(
            "[+-]?(?:[0-9]+\\.?[0-9]*|\\.[0-9]+)(?:[Ee][+-]?[0-9]+)?");

    /** null 表示保留全部实体；否则只保留大写后的白名单类型。 */
    private final Set<String> includeTypes;

    public SpfParser() {
        this(null);
    }

    public SpfParser(Collection<String> includeTypes) {
        this.includeTypes = includeTypes == null ? null : normalize(includeTypes);
    }

    /** 便捷构造：大写化白名单实体名。 */
    public static Set<String> whitelist(String... types) {
        Set<String> set = new LinkedHashSet<String>();
        for (String t : types) {
            if (t != null) {
                set.add(t.toUpperCase(Locale.ROOT));
            }
        }
        return set;
    }

    private static Set<String> normalize(Collection<String> types) {
        Set<String> set = new LinkedHashSet<String>();
        for (String t : types) {
            if (t != null) {
                set.add(t.toUpperCase(Locale.ROOT));
            }
        }
        return set;
    }

    // ------------------------------------------------------------------ 入口

    public SpfModel parse(Path path) throws BimException {
        if (path == null) {
            throw fail("IFC path is null");
        }
        if (!Files.isRegularFile(path)) {
            throw fail("IFC file not found: " + path);
        }
        byte[] bytes;
        try {
            bytes = Files.readAllBytes(path);
        } catch (IOException e) {
            throw new BimException(BIM_001, "cannot read IFC file: " + path, e);
        }
        if (bytes.length == 0) {
            throw fail("empty IFC file: " + path);
        }
        String content;
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            content = decoder.decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException e) {
            // 老式 IFC 导出器可能直接写本地字节；ISO-8859-1 逐字节保真，不丢信息。
            content = new String(bytes, StandardCharsets.ISO_8859_1);
        }
        return parse(content);
    }

    public SpfModel parse(Reader reader) throws BimException {
        if (reader == null) {
            throw fail("reader is null");
        }
        StringBuilder sb = new StringBuilder();
        char[] buf = new char[8192];
        try {
            int n;
            while ((n = reader.read(buf)) != -1) {
                sb.append(buf, 0, n);
            }
        } catch (IOException e) {
            throw new BimException(BIM_001, "cannot read IFC stream", e);
        }
        return parse(sb.toString());
    }

    public SpfModel parse(String content) throws BimException {
        String src = stripComments(content);
        String trimmed = src.trim();
        if (trimmed.isEmpty()) {
            throw fail("empty IFC/SPF input");
        }
        if (!trimmed.toUpperCase(Locale.ROOT).startsWith("ISO-10303-21;")) {
            throw fail("missing ISO-10303-21; header marker");
        }
        int dataMark = findSection(src, "DATA;", 0);
        if (dataMark < 0) {
            throw fail("missing DATA; section");
        }
        int dataEnd = findSection(src, "ENDSEC;", dataMark + 5);
        if (dataEnd < 0) {
            throw fail("DATA; section is not closed by ENDSEC;");
        }
        String schema = extractSchema(src.substring(0, dataMark));

        List<String> warnings = new ArrayList<String>();
        Map<String, Long> typeCounts = new LinkedHashMap<String, Long>();
        Map<Long, SpfEntity> kept = new LinkedHashMap<Long, SpfEntity>();
        Scanner sc = new Scanner(src, dataMark + 5, dataEnd, warnings);

        long parsed = 0L;
        while (true) {
            sc.ws();
            if (sc.eof()) {
                break;
            }
            parseEntity(sc, typeCounts, kept);
            parsed++;
        }
        if (parsed == 0L) {
            throw fail("DATA; section contains no entities");
        }
        return new SpfModel(schema, kept, typeCounts, warnings);
    }

    // ------------------------------------------------------------- 实体/参数

    private void parseEntity(Scanner sc, Map<String, Long> typeCounts,
                             Map<Long, SpfEntity> kept) throws BimException {
        if (!sc.eat('#')) {
            throw fail(sc, "expected '#' at entity start");
        }
        long id = sc.digits("entity id");
        sc.ws();
        if (!sc.eat('=')) {
            throw fail(sc, "expected '=' after #" + id);
        }
        sc.ws();
        String type = sc.identifier().toUpperCase(Locale.ROOT);
        if (type.isEmpty()) {
            throw fail(sc, "missing entity type after #" + id + "=");
        }
        sc.ws();
        if (!sc.eat('(')) {
            throw fail(sc, "expected '(' after entity type " + type);
        }
        List<SpfValue> params = parseListBody(sc, 1);
        sc.ws();
        if (!sc.eat(';')) {
            throw fail(sc, "expected ';' after entity #" + id);
        }

        Long prev = typeCounts.get(type);
        typeCounts.put(type, prev == null ? 1L : prev.longValue() + 1L);
        if (includeTypes == null || includeTypes.contains(type)) {
            if (kept.put(Long.valueOf(id), new SpfEntity(id, type, params)) != null) {
                sc.warnings.add("duplicate entity id #" + id + " (last wins)");
            }
        }
    }

    /** 已消费开括号，读取到配对闭括号为止。 */
    private List<SpfValue> parseListBody(Scanner sc, int depth) throws BimException {
        if (depth > MAX_DEPTH) {
            throw fail(sc, "parameter nesting exceeds " + MAX_DEPTH);
        }
        List<SpfValue> out = new ArrayList<SpfValue>();
        sc.ws();
        if (sc.eat(')')) {
            return out;
        }
        while (true) {
            if (sc.eof()) {
                throw fail(sc, "unclosed parameter list");
            }
            out.add(parseValue(sc, depth));
            sc.ws();
            if (sc.eat(',')) {
                sc.ws();
                continue;
            }
            if (sc.eat(')')) {
                return out;
            }
            throw fail(sc, "expected ',' or ')' in parameter list");
        }
    }

    private SpfValue parseValue(Scanner sc, int depth) throws BimException {
        sc.ws();
        if (sc.eof()) {
            throw fail(sc, "missing parameter value");
        }
        char c = sc.peek();
        switch (c) {
            case '$':
                sc.take();
                return SpfValue.ofNull();
            case '*':
                sc.take();
                return SpfValue.ofOmitted();
            case '#':
                sc.take();
                return SpfValue.ofReference(sc.digits("reference id"));
            case '\'':
                return parseString(sc);
            case '"':
                return parseBinary(sc);
            case '(':
                sc.take();
                return SpfValue.ofList(parseListBody(sc, depth + 1));
            case '.':
                if (Character.isDigit(sc.peek(1))) {
                    return parseNumber(sc);
                }
                return parseEnum(sc);
            default:
                if (c == '-' || c == '+' || Character.isDigit(c)) {
                    return parseNumber(sc);
                }
                if (Character.isLetter(c) || c == '_') {
                    String name = sc.identifier();
                    sc.ws();
                    if (sc.eat('(')) {
                        return SpfValue.ofTyped(name, parseListBody(sc, depth + 1));
                    }
                    // 裸标识符在 SPF 数据区极少见；按枚举保存而不误判为损坏。
                    return SpfValue.ofEnum(name);
                }
                throw fail(sc, "unexpected character '" + c + "' in parameter list");
        }
    }

    private SpfValue parseNumber(Scanner sc) throws BimException {
        int start = sc.p;
        boolean real = false;
        while (!sc.eof()) {
            char c = sc.peek();
            if (Character.isDigit(c)) {
                sc.take();
            } else if (c == '.' || c == 'E' || c == 'e') {
                real = true;
                sc.take();
            } else if (c == '+' || c == '-') {
                char prev = sc.p > start ? sc.s.charAt(sc.p - 1) : ' ';
                if (sc.p == start || prev == 'E' || prev == 'e') {
                    sc.take();
                } else {
                    break;
                }
            } else {
                break;
            }
        }
        String raw = sc.s.substring(start, sc.p);
        if (!NUMBER.matcher(raw).matches()) {
            throw fail(sc, "malformed number '" + raw + "'");
        }
        return real ? SpfValue.ofReal(raw) : SpfValue.ofInteger(raw);
    }

    private SpfValue parseEnum(Scanner sc) throws BimException {
        sc.take(); // 开头的 '.'
        int start = sc.p;
        while (!sc.eof() && sc.peek() != '.') {
            sc.take();
        }
        if (sc.eof()) {
            throw fail(sc, "unterminated enumeration");
        }
        String name = sc.s.substring(start, sc.p);
        sc.take(); // 结尾的 '.'
        if (name.isEmpty()) {
            throw fail(sc, "empty enumeration");
        }
        return SpfValue.ofEnum(name);
    }

    private SpfValue parseString(Scanner sc) throws BimException {
        sc.take(); // 开引号
        StringBuilder out = new StringBuilder();
        while (!sc.eof()) {
            char c = sc.take();
            if (c == '\'') {
                if (sc.peek() == '\'') {
                    sc.take();
                    out.append('\'');
                    continue;
                }
                return SpfValue.ofString(out.toString());
            }
            if (c == '\\') {
                appendEscape(sc, out);
            } else {
                out.append(c);
            }
        }
        throw fail(sc, "unterminated string literal");
    }

    private SpfValue parseBinary(Scanner sc) throws BimException {
        sc.take(); // 开引号
        int start = sc.p;
        while (!sc.eof() && sc.peek() != '"') {
            sc.take();
        }
        if (sc.eof()) {
            throw fail(sc, "unterminated binary literal");
        }
        String raw = sc.s.substring(start, sc.p);
        sc.take();
        return SpfValue.ofBinary(raw);
    }

    /** 解析一个反斜杠转义序列；起始反斜杠已被消费。 */
    private void appendEscape(Scanner sc, StringBuilder out) {
        if (sc.eof()) {
            out.append('\\');
            return;
        }
        String control = readControl(sc);
        if (control.length() == 0) {
            out.append('\\');                       // \\ -> 字面反斜杠
        } else if ("X2".equalsIgnoreCase(control) || "X4".equalsIgnoreCase(control)) {
            int width = "X2".equalsIgnoreCase(control) ? 4 : 8;
            while (true) {
                if (sc.eof()) {
                    sc.warnings.add("STEP string missing \\X0\\ terminator");
                    break;
                }
                if (sc.peek() == '\\') {
                    sc.take();
                    if ("X0".equalsIgnoreCase(readControl(sc))) {
                        break;
                    }
                    sc.warnings.add("unknown control inside STEP \\X2\\ block");
                    continue;
                }
                String hex = readHex(sc, width);
                if (hex.length() != width) {
                    sc.warnings.add("truncated STEP hex escape");
                    break;
                }
                int cp = Integer.parseInt(hex, 16);
                if (width == 4) {
                    out.append((char) cp);
                } else {
                    out.appendCodePoint(cp);
                }
            }
        } else if ("X".equalsIgnoreCase(control)) {
            String hex = readHex(sc, 2);
            if (hex.length() == 2) {
                out.append((char) Integer.parseInt(hex, 16));
            } else {
                sc.warnings.add("truncated STEP \\X\\ escape");
            }
        } else if ("S".equalsIgnoreCase(control)) {
            if (!sc.eof()) {
                out.append((char) (0x80 + (sc.take() & 0xFF)));
            }
        } else if ("N".equalsIgnoreCase(control)) {
            out.append('\n');
        } else {
            out.append('\\').append(control).append('\\');
            sc.warnings.add("unsupported STEP escape \\" + control + "\\");
        }
    }

    /** 读到下一个反斜杠（并消费它），返回中间文本。 */
    private String readControl(Scanner sc) {
        StringBuilder sb = new StringBuilder();
        while (!sc.eof()) {
            char c = sc.take();
            if (c == '\\') {
                return sb.toString();
            }
            sb.append(c);
        }
        return sb.toString();
    }

    private String readHex(Scanner sc, int count) {
        StringBuilder sb = new StringBuilder();
        while (sb.length() < count && !sc.eof()) {
            char c = sc.peek();
            if (!Character.isDigit(c) && !(c >= 'A' && c <= 'F') && !(c >= 'a' && c <= 'f')) {
                break;
            }
            sb.append(sc.take());
        }
        return sb.toString();
    }

    // ------------------------------------------------------------- 头/预处理

    /** 去掉 SPF 块注释，保留换行以维持行号；字符串内的 {@code /*} 不误判。 */
    private static String stripComments(String raw) {
        StringBuilder out = new StringBuilder(raw.length());
        boolean inString = false;
        int i = raw.length() > 0 && raw.charAt(0) == '\uFEFF' ? 1 : 0;
        int n = raw.length();
        while (i < n) {
            char c = raw.charAt(i);
            if (inString) {
                out.append(c);
                if (c == '\'') {
                    if (i + 1 < n && raw.charAt(i + 1) == '\'') {
                        out.append('\'');
                        i += 2;
                        continue;
                    }
                    inString = false;
                }
                i++;
            } else if (c == '\'') {
                inString = true;
                out.append(c);
                i++;
            } else if (c == '/' && i + 1 < n && raw.charAt(i + 1) == '*') {
                i += 2;
                while (i + 1 < n && !(raw.charAt(i) == '*' && raw.charAt(i + 1) == '/')) {
                    if (raw.charAt(i) == '\n' || raw.charAt(i) == '\r') {
                        out.append(raw.charAt(i));
                    }
                    i++;
                }
                i = i + 1 < n ? i + 2 : n;
            } else {
                out.append(c);
                i++;
            }
        }
        return out.toString();
    }

    /** 查找区段标记（大小写不敏感、跳过字符串、要求前一字符非标识符字符）。 */
    private static int findSection(String s, String token, int from) {
        boolean inString = false;
        int n = s.length();
        int m = token.length();
        for (int i = Math.max(0, from); i < n; i++) {
            char c = s.charAt(i);
            if (inString) {
                if (c == '\'') {
                    if (i + 1 < n && s.charAt(i + 1) == '\'') {
                        i++;
                    } else {
                        inString = false;
                    }
                }
                continue;
            }
            if (c == '\'') {
                inString = true;
                continue;
            }
            if (i + m <= n && s.regionMatches(true, i, token, 0, m)) {
                char prev = i > 0 ? s.charAt(i - 1) : ' ';
                if (!Character.isLetterOrDigit(prev) && prev != '_') {
                    return i;
                }
            }
        }
        return -1;
    }

    private static String extractSchema(String header) {
        int i = findSection(header, "FILE_SCHEMA", 0);
        if (i < 0) {
            return "UNKNOWN";
        }
        int q = header.indexOf('\'', i);
        if (q < 0) {
            return "UNKNOWN";
        }
        int e = q + 1;
        while (e < header.length() && header.charAt(e) != '\'') {
            e++;
        }
        return e < header.length() ? header.substring(q + 1, e) : "UNKNOWN";
    }

    private static BimException fail(String message) {
        return new BimException(BIM_001, message);
    }

    private static BimException fail(Scanner sc, String message) {
        return new BimException(BIM_001, "line " + sc.line() + ": " + message);
    }

    // ------------------------------------------------------------------ 游标

    private static final class Scanner {
        final String s;
        final int end;
        final List<String> warnings;
        int p;

        Scanner(String s, int from, int end, List<String> warnings) {
            this.s = s;
            this.p = from;
            this.end = Math.min(end, s.length());
            this.warnings = warnings;
        }

        boolean eof() {
            return p >= end;
        }

        char peek() {
            return p < end ? s.charAt(p) : '\0';
        }

        char peek(int offset) {
            int q = p + offset;
            return q < end ? s.charAt(q) : '\0';
        }

        char take() {
            return s.charAt(p++);
        }

        boolean eat(char c) {
            if (peek() == c) {
                p++;
                return true;
            }
            return false;
        }

        void ws() {
            while (p < end && Character.isWhitespace(s.charAt(p))) {
                p++;
            }
        }

        String identifier() {
            int start = p;
            while (p < end) {
                char c = s.charAt(p);
                if (!Character.isLetterOrDigit(c) && c != '_') {
                    break;
                }
                p++;
            }
            return s.substring(start, p);
        }

        long digits(String what) throws BimException {
            int start = p;
            while (p < end && Character.isDigit(s.charAt(p))) {
                p++;
            }
            if (p == start) {
                throw fail(this, "expected " + what + " digits");
            }
            try {
                return Long.parseLong(s.substring(start, p));
            } catch (NumberFormatException e) {
                throw fail(this, what + " out of range: " + s.substring(start, p));
            }
        }

        int line() {
            int n = 1;
            for (int i = 0; i < p && i < s.length(); i++) {
                if (s.charAt(i) == '\n') {
                    n++;
                }
            }
            return n;
        }
    }
}
