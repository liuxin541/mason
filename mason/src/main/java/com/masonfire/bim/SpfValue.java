package com.masonfire.bim;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * STEP Physical File（ISO-10303-21）参数值语法树节点。
 *
 * <p>B1 只做「实体类型 + 参数树」的中间结构，不做任何 IFC 语义映射；
 * B2 再按 {@code ifc-subset-v1} 白名单把这里的值解释为墙、门、楼层等几何。
 * 支持：空值 {@code $}、派生省略 {@code *}、实体引用 {@code #id}、整数/实数、
 * 字符串（含 STEP 转义）、枚举 {@code .X.}、二进制、列表 {@code (...)}、
 * 带类型参数 {@code IFCLABEL('x')}。
 */
public final class SpfValue {

    public enum Kind {
        NULL, OMITTED, REFERENCE, INTEGER, REAL, STRING, ENUM, BINARY, TYPED, LIST
    }

    private final Kind kind;
    /** 数值原始文本 / 字符串（已解码）/ 枚举名 / 二进制 / 带类型参数的实体名。 */
    private final String text;
    /** REFERENCE 的目标实体号。 */
    private final long reference;
    /** LIST 的元素或 TYPED 的参数。 */
    private final List<SpfValue> items;

    private SpfValue(Kind kind, String text, long reference, List<SpfValue> items) {
        this.kind = kind;
        this.text = text;
        this.reference = reference;
        this.items = items == null
                ? Collections.<SpfValue>emptyList()
                : Collections.unmodifiableList(new ArrayList<SpfValue>(items));
    }

    public static SpfValue ofNull() {
        return new SpfValue(Kind.NULL, "$", 0, null);
    }

    public static SpfValue ofOmitted() {
        return new SpfValue(Kind.OMITTED, "*", 0, null);
    }

    public static SpfValue ofReference(long id) {
        return new SpfValue(Kind.REFERENCE, "#" + id, id, null);
    }

    public static SpfValue ofInteger(String raw) {
        return new SpfValue(Kind.INTEGER, raw, 0, null);
    }

    public static SpfValue ofReal(String raw) {
        return new SpfValue(Kind.REAL, raw, 0, null);
    }

    public static SpfValue ofString(String decoded) {
        return new SpfValue(Kind.STRING, decoded, 0, null);
    }

    public static SpfValue ofEnum(String name) {
        return new SpfValue(Kind.ENUM, name.toUpperCase(Locale.ROOT), 0, null);
    }

    public static SpfValue ofBinary(String raw) {
        return new SpfValue(Kind.BINARY, raw, 0, null);
    }

    public static SpfValue ofTyped(String name, List<SpfValue> args) {
        return new SpfValue(Kind.TYPED, name.toUpperCase(Locale.ROOT), 0, args);
    }

    public static SpfValue ofList(List<SpfValue> args) {
        return new SpfValue(Kind.LIST, null, 0, args);
    }

    public Kind kind() {
        return kind;
    }

    public String text() {
        return text;
    }

    public long reference() {
        return reference;
    }

    public List<SpfValue> items() {
        return items;
    }

    public int size() {
        return items.size();
    }

    public SpfValue item(int index) {
        return items.get(index);
    }

    public boolean isNull() {
        return kind == Kind.NULL || kind == Kind.OMITTED;
    }

    public boolean isReference() {
        return kind == Kind.REFERENCE;
    }

    public boolean isList() {
        return kind == Kind.LIST || kind == Kind.TYPED;
    }

    /** 数值转换；非数值返回 {@code NaN}（调用方按 B2 白名单决定是否报 BIM-002）。 */
    public double asDouble() {
        if (kind != Kind.INTEGER && kind != Kind.REAL) {
            return Double.NaN;
        }
        try {
            return Double.parseDouble(text);
        } catch (NumberFormatException e) {
            return Double.NaN;
        }
    }

    public long asLong() {
        if (kind != Kind.INTEGER) {
            return 0L;
        }
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    public String asString() {
        return text;
    }

    /** SPF 风格回显，仅用于日志与测试断言，不保证可原样序列化。 */
    @Override
    public String toString() {
        switch (kind) {
            case NULL:
            case OMITTED:
            case REFERENCE:
            case INTEGER:
            case REAL:
            case BINARY:
                return text;
            case STRING:
                return "'" + text + "'";
            case ENUM:
                return "." + text + ".";
            default:
                StringBuilder sb = new StringBuilder();
                if (kind == Kind.TYPED) {
                    sb.append(text);
                }
                sb.append('(');
                for (int i = 0; i < items.size(); i++) {
                    if (i > 0) {
                        sb.append(',');
                    }
                    sb.append(items.get(i));
                }
                return sb.append(')').toString();
        }
    }
}
