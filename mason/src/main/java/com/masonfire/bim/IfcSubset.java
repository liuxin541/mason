package com.masonfire.bim;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * {@code ifc-subset-v1} 冻结白名单（docs/spec/ifc-subset-v1.md §2，B0）。
 *
 * <p>这是 spec 与实现的单一映射点：B2 用 {@link #WHITELIST} 构造 {@link SpfParser}，
 * 只有白名单实体保留参数树。修改本集合必须同步 spec 并重跑 §12.1 双文档对账。
 */
public final class IfcSubset {

    public static final String FORMAT = "ifc-subset-v1";
    public static final String SPEC_VERSION = "1.0";

    /** 实测样例的 IFC Schema；其它 Schema 尽力解析，不承诺。 */
    public static final String REFERENCE_SCHEMA = "IFC2X3";

    private static final List<String> TYPES = Arrays.asList(
            // 上下文 / 单位
            "IFCPROJECT", "IFCSITE", "IFCUNITASSIGNMENT", "IFCSIUNIT",
            "IFCCONVERSIONBASEDUNIT", "IFCMEASUREWITHUNIT", "IFCDIMENSIONALEXPONENTS",
            "IFCGEOMETRICREPRESENTATIONCONTEXT", "IFCGEOMETRICREPRESENTATIONSUBCONTEXT",
            // 空间
            "IFCBUILDINGSTOREY",
            // 构件
            "IFCWALL", "IFCWALLSTANDARDCASE", "IFCDOOR", "IFCSLAB",
            // 放置
            "IFCLOCALPLACEMENT", "IFCAXIS2PLACEMENT3D", "IFCAXIS2PLACEMENT2D",
            "IFCCARTESIANPOINT", "IFCDIRECTION", "IFCCARTESIANTRANSFORMATIONOPERATOR3D",
            // 几何
            "IFCPRODUCTDEFINITIONSHAPE", "IFCSHAPEREPRESENTATION", "IFCREPRESENTATIONMAP",
            "IFCMAPPEDITEM", "IFCFACETEDBREP", "IFCCLOSEDSHELL", "IFCFACE",
            "IFCFACEOUTERBOUND", "IFCPOLYLOOP", "IFCPOLYLINE", "IFCEXTRUDEDAREASOLID",
            "IFCRECTANGLEPROFILEDEF", "IFCARBITRARYCLOSEDPROFILEDEF",
            "IFCARBITRARYPROFILEDEFWITHVOIDS");

    /** 不可变、大写化的白名单集合。 */
    public static final Set<String> WHITELIST = Collections.unmodifiableSet(
            new LinkedHashSet<String>(TYPES));

    /** 错误码（docs/spec/ifc-subset-v1.md §6）。 */
    public static final String BIM_001 = "BIM-001";
    public static final String BIM_002 = "BIM-002";
    public static final String BIM_003 = "BIM-003";

    private IfcSubset() {
    }
}
