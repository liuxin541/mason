package com.masonfire.agent;

import com.masonfire.config.ConfigException;

/**
 * 智能体模块的可调参数描述（单源真源）。
 *
 * <p>模块通过 {@link AgentModule#optionSpecs()} 自述自己接受哪些 {@code mason.*} 参数、
 * 类型、默认值、取值范围与单位。{@code /components} 直接把它序列化成面板表单描述，
 * 前端据此动态渲染控件，不再在 HTML 里硬编码参数清单——新增参数只需改模块一侧。
 *
 * <p>{@code type} 取值：{@code boolean} / {@code int} / {@code double}。
 * {@code min} / {@code max} 对布尔型为空串；{@code unit} 为展示用单位（如 {@code ppm}、
 * {@code cell}），无非空约束。
 *
 * <p>校验口径与模块 {@code init} 里的 {@code clamp()} 一致但更严格：越界直接拒绝，
 * 不在面板侧静默截断，避免"看着改了其实是另一个值"。
 *
 * <p>不可变值对象（项目基线是 Java 8，不使用 record）。
 */
public final class AgentOptionSpec {

    public static final String BOOLEAN = "boolean";
    public static final String INT = "int";
    public static final String DOUBLE = "double";
    /** 枚举型：候选值放 {@link #options()}，面板渲染成下拉框。 */
    public static final String ENUM = "enum";
    /**
     * 多选型（插件/策略零件的组合开关）：候选值同样放 {@link #options()}，
     * 取值是逗号分隔的子集（可空 = 全关），面板渲染成一组复选框。
     *
     * <p>候选值可写成 {@code id=显示名}，未写显示名时用 id 本身，例如
     * {@code "herding=从众,lateral=侧向避让"}。
     */
    public static final String LAYER = "layer";

    /** 参数越界的稳定错误码（面板侧可据 code 高亮对应行）。 */
    public static final String CODE_BAD_OPTION = "CFG-009";

    private final String key;
    private final String type;
    private final String dflt;
    private final String label;
    private final String min;
    private final String max;
    private final String unit;
    private final String help;
    /** 仅 {@link #ENUM} 使用：逗号分隔的候选值，第一个通常作默认。 */
    private final String options;
    /**
     * 是否允许运行中热改（不重建、不清零）。
     *
     * <p>只标"改了之后立刻生效且不需要重新分配内部结构"的参数：半径、阈值、衰减率、枚举策略这类；
     * 需要重建数组的开关（{@code smokeAware}、{@code perAgentSmoke}）必须走重建。
     */
    private final boolean hot;

    public AgentOptionSpec(String key, String type, String dflt, String label,
                           String min, String max, String unit, String help) {
        this(key, type, dflt, label, min, max, unit, help, "", false);
    }

    public AgentOptionSpec(String key, String type, String dflt, String label,
                           String min, String max, String unit, String help, String options) {
        this(key, type, dflt, label, min, max, unit, help, options, false);
    }

    public AgentOptionSpec(String key, String type, String dflt, String label,
                           String min, String max, String unit, String help,
                           String options, boolean hot) {
        this.key = key;
        this.type = type;
        this.dflt = dflt;
        this.label = label;
        this.min = min == null ? "" : min;
        this.max = max == null ? "" : max;
        this.unit = unit == null ? "" : unit;
        this.help = help == null ? "" : help;
        this.options = options == null ? "" : options;
        this.hot = hot;
    }

    public static AgentOptionSpec ofBool(String key, String dflt, String label, String help) {
        return new AgentOptionSpec(key, BOOLEAN, dflt, label, "", "", "", help);
    }

    public static AgentOptionSpec ofBoolHot(String key, String dflt, String label, String help) {
        return new AgentOptionSpec(key, BOOLEAN, dflt, label, "", "", "", help, "", true);
    }

    public static AgentOptionSpec ofInt(String key, String dflt, String min, String max,
                                        String unit, String label, String help) {
        return new AgentOptionSpec(key, INT, dflt, label, min, max, unit, help);
    }

    public static AgentOptionSpec ofIntHot(String key, String dflt, String min, String max,
                                           String unit, String label, String help) {
        return new AgentOptionSpec(key, INT, dflt, label, min, max, unit, help, "", true);
    }

    public static AgentOptionSpec ofDouble(String key, String dflt, String min, String max,
                                           String unit, String label, String help) {
        return new AgentOptionSpec(key, DOUBLE, dflt, label, min, max, unit, help);
    }

    public static AgentOptionSpec ofDoubleHot(String key, String dflt, String min, String max,
                                              String unit, String label, String help) {
        return new AgentOptionSpec(key, DOUBLE, dflt, label, min, max, unit, help, "", true);
    }

    /** 枚举参数：{@code options} 用逗号分隔，例如 {@code "global,nearest"}。 */
    public static AgentOptionSpec ofEnum(String key, String dflt, String options,
                                         String label, String help) {
        return new AgentOptionSpec(key, ENUM, dflt, label, "", "", "", help, options);
    }

    public static AgentOptionSpec ofEnumHot(String key, String dflt, String options,
                                            String label, String help) {
        return new AgentOptionSpec(key, ENUM, dflt, label, "", "", "", help, options, true);
    }

    /**
     * 多选参数（策略零件组合）：{@code options} 用逗号分隔，可写 {@code id=显示名}；
     * {@code dflt} 同样是逗号分隔的子集。
     */
    public static AgentOptionSpec ofLayer(String key, String dflt, String options,
                                          String label, String help) {
        return new AgentOptionSpec(key, LAYER, dflt, label, "", "", "", help, options);
    }

    public static AgentOptionSpec ofLayerHot(String key, String dflt, String options,
                                             String label, String help) {
        return new AgentOptionSpec(key, LAYER, dflt, label, "", "", "", help, options, true);
    }

    public String key() {
        return key;
    }

    public String type() {
        return type;
    }

    public String dflt() {
        return dflt;
    }

    public String label() {
        return label;
    }

    public String min() {
        return min;
    }

    public String max() {
        return max;
    }

    public String unit() {
        return unit;
    }

    public String help() {
        return help;
    }

    /** 枚举候选值（逗号分隔）；非枚举型为空串。 */
    public String options() {
        return options;
    }

    /** 是否允许运行中热改（不重建、不清零）。 */
    public boolean hot() {
        return hot;
    }

    /** 候选值 id 数组（{@code id=显示名} 取等号前）；非枚举/多选型返回空数组。 */
    public java.util.List<String> optionValues() {
        if (options.isEmpty()) {
            return java.util.Collections.emptyList();
        }
        java.util.List<String> out = new java.util.ArrayList<String>();
        for (String s : options.split(",")) {
            String t = s.trim();
            if (!t.isEmpty()) {
                int eq = t.indexOf('=');
                out.add(eq > 0 ? t.substring(0, eq).trim() : t);
            }
        }
        return out;
    }

    /** 候选值显示名数组，与 {@link #optionValues()} 一一对应；未写显示名时等于 id。 */
    public java.util.List<String> optionLabels() {
        if (options.isEmpty()) {
            return java.util.Collections.emptyList();
        }
        java.util.List<String> out = new java.util.ArrayList<String>();
        for (String s : options.split(",")) {
            String t = s.trim();
            if (!t.isEmpty()) {
                int eq = t.indexOf('=');
                out.add(eq > 0 ? t.substring(eq + 1).trim() : t);
            }
        }
        return out;
    }

    /**
     * 校验一次取值；不合法抛 {@link ConfigException}（{@link #CODE_BAD_OPTION}）。
     *
     * <p>布尔型接受 {@code true/false}（忽略大小写）与 {@code 1/0}；数值型按 {@code min}/
     * {@code max} 闭区间判定，越界报出具体边界，便于面板显示"应在 [a, b]"。
     */
    public void check(String raw) throws ConfigException {
        if (raw == null) {
            throw new ConfigException(CODE_BAD_OPTION, key, key + " 不能为空");
        }
        String v = raw.trim();
        if (LAYER.equals(type)) {
            // 多选：逗号分隔的子集，允许空串（= 全关），但每个 id 必须在候选表里
            java.util.List<String> allowed = optionValues();
            for (String s : v.split(",")) {
                String t = s.trim();
                if (t.isEmpty()) {
                    continue;
                }
                boolean ok = false;
                for (String a : allowed) {
                    if (a.equalsIgnoreCase(t)) {
                        ok = true;
                        break;
                    }
                }
                if (!ok) {
                    throw new ConfigException(CODE_BAD_OPTION, key,
                            key + " 只能从 [" + String.join(", ", allowed) + "] 里多选，收到 " + t);
                }
            }
            return;
        }
        if (ENUM.equals(type)) {
            for (String o : optionValues()) {
                if (o.equalsIgnoreCase(v)) {
                    return;
                }
            }
            throw new ConfigException(CODE_BAD_OPTION, key,
                    key + " 只能是 [" + options + "]，收到 " + v);
        }
        if (BOOLEAN.equals(type)) {
            String low = v.toLowerCase(java.util.Locale.ROOT);
            if (!"true".equals(low) && !"false".equals(low) && !"1".equals(low) && !"0".equals(low)) {
                throw new ConfigException(CODE_BAD_OPTION, key,
                        key + " 应为布尔值（true/false），收到 " + v);
            }
            return;
        }
        double d;
        try {
            d = Double.parseDouble(v);
        } catch (NumberFormatException e) {
            throw new ConfigException(CODE_BAD_OPTION, key, key + " 应为数值，收到 " + v);
        }
        if (INT.equals(type) && d != Math.rint(d)) {
            throw new ConfigException(CODE_BAD_OPTION, key, key + " 应为整数，收到 " + v);
        }
        double lo = parseBound(min, Double.NEGATIVE_INFINITY);
        double hi = parseBound(max, Double.POSITIVE_INFINITY);
        if (d < lo || d > hi) {
            throw new ConfigException(CODE_BAD_OPTION, key,
                    key + " 超出范围 [" + fmt(lo) + ", " + fmt(hi) + "]，收到 " + v);
        }
    }

    /** 默认值的安全解析；默认值写错时回退到 {@code fallback}，不让面板启动失败。 */
    public double defaultNumber(double fallback) {
        try {
            return Double.parseDouble(dflt);
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    private static double parseBound(String s, double dflt) {
        if (s == null || s.trim().isEmpty()) {
            return dflt;
        }
        try {
            return Double.parseDouble(s.trim());
        } catch (NumberFormatException e) {
            return dflt;
        }
    }

    private static String fmt(double d) {
        if (d == Double.NEGATIVE_INFINITY || d == Double.POSITIVE_INFINITY) {
            return d > 0 ? "+Inf" : "-Inf";
        }
        return d == Math.rint(d) ? String.valueOf((long) d) : String.valueOf(d);
    }
}
