package com.masonfire.bim;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/** 阶段 B 测试夹具：手写最小 IFC（单楼层 / 两面墙 / 一门 / 一板，单位 mm）。 */
public final class IfcFixtures {

    private static final String HEADER =
            "ISO-10303-21;\n"
                    + "HEADER;\n"
                    + "FILE_DESCRIPTION(('masonfire test'),'2;1');\n"
                    + "FILE_NAME('minimal.ifc','2026-11-13T00:00:00',(''),(''),'masonfire','test','');\n"
                    + "FILE_SCHEMA(('IFC2X3'));\n"
                    + "ENDSEC;\n"
                    + "DATA;\n";

    static final String BODY =
            "#1= IFCPROJECT('g',$,'proj',$,$,$,$,(#2),#10);\n"
                    + "#10= IFCUNITASSIGNMENT((#11));\n"
                    + "#11= IFCSIUNIT(*,.LENGTHUNIT.,.MILLI.,.METRE.);\n"
                    + "#20= IFCBUILDINGSTOREY('g',$,'1F',$,$,#21,$,'1F',.ELEMENT.,0.);\n"
                    + "#21= IFCLOCALPLACEMENT($,#22);\n"
                    + "#22= IFCAXIS2PLACEMENT3D(#23,$,$);\n"
                    + "#23= IFCCARTESIANPOINT((0.,0.,0.));\n"
                    + "#30= IFCLOCALPLACEMENT(#21,#31);\n"
                    + "#31= IFCAXIS2PLACEMENT3D(#32,#33,#34);\n"
                    + "#32= IFCCARTESIANPOINT((1000.,2000.,0.));\n"
                    + "#33= IFCDIRECTION((0.,0.,1.));\n"
                    + "#34= IFCDIRECTION((0.,1.,0.));\n"
                    + "#40= IFCPRODUCTDEFINITIONSHAPE($,$,(#41,#45));\n"
                    + "#41= IFCSHAPEREPRESENTATION($,'Axis','Curve2D',(#42));\n"
                    + "#42= IFCPOLYLINE((#43,#44));\n"
                    + "#43= IFCCARTESIANPOINT((0.,0.));\n"
                    + "#44= IFCCARTESIANPOINT((5000.,0.));\n"
                    + "#45= IFCSHAPEREPRESENTATION($,'Body','SweptSolid',(#46));\n"
                    + "#46= IFCEXTRUDEDAREASOLID(#47,#48,$,3000.);\n"
                    + "#47= IFCRECTANGLEPROFILEDEF(.AREA.,$,#49,5000.,250.);\n"
                    + "#49= IFCAXIS2PLACEMENT2D(#50,#51);\n"
                    + "#50= IFCCARTESIANPOINT((0.,0.));\n"
                    + "#51= IFCDIRECTION((1.,0.));\n"
                    + "#48= IFCAXIS2PLACEMENT3D(#52,$,$);\n"
                    + "#52= IFCCARTESIANPOINT((0.,0.,0.));\n"
                    + "#60= IFCWALL('g',$,'wall',$,$,#30,#40,'tag');\n"
                    + "#70= IFCDOOR('g',$,'door',$,$,#71,$,'tag',2100.,900.);\n"
                    + "#71= IFCLOCALPLACEMENT(#21,#72);\n"
                    + "#72= IFCAXIS2PLACEMENT3D(#73,$,$);\n"
                    + "#73= IFCCARTESIANPOINT((6000.,2000.,0.));\n"
                    + "#80= IFCSLAB('g',$,'slab',$,$,#81,#82,'tag',.FLOOR.);\n"
                    + "#81= IFCLOCALPLACEMENT(#21,#22);\n"
                    + "#82= IFCPRODUCTDEFINITIONSHAPE($,$,(#83));\n"
                    + "#83= IFCSHAPEREPRESENTATION($,'Body','SweptSolid',(#84));\n"
                    + "#84= IFCEXTRUDEDAREASOLID(#85,#48,$,200.);\n"
                    + "#85= IFCARBITRARYCLOSEDPROFILEDEF(.AREA.,$,#86);\n"
                    + "#86= IFCPOLYLINE((#87,#88,#89,#90,#87));\n"
                    + "#87= IFCCARTESIANPOINT((0.,0.));\n"
                    + "#88= IFCCARTESIANPOINT((10000.,0.));\n"
                    + "#89= IFCCARTESIANPOINT((10000.,8000.));\n"
                    + "#90= IFCCARTESIANPOINT((0.,8000.));";

    private IfcFixtures() {
    }

    public static String spf() {
        return spf(BODY);
    }

    public static String spf(String body) {
        return HEADER + body + "\nENDSEC;\nEND-ISO-10303-21;\n";
    }

    /** 按「旧片段 → 新片段」替换最小夹具中的若干行，用于构造错误路径。 */
    public static String replace(String... pairs) {
        String body = BODY;
        for (int i = 0; i + 1 < pairs.length; i += 2) {
            body = body.replace(pairs[i], pairs[i + 1]);
        }
        return spf(body);
    }

    /** 在临时目录写出最小 IFC，返回路径。 */
    static Path write(Path dir, String content) throws IOException {
        Path p = dir.resolve("minimal.ifc");
        Files.write(p, content.getBytes(StandardCharsets.UTF_8));
        return p;
    }

    /**
     * 定位仓库内随版本入库的真实 IFC 样例（文件名含中文，避免源码里硬编码中文）。
     * 从当前工作目录向上最多 3 级，取最大的 .ifc 文件。
     */
    static Path realIfc() {
        Path cur = Paths.get(".").toAbsolutePath().normalize();
        for (int level = 0; level <= 3 && cur != null; level++, cur = cur.getParent()) {
            try (java.util.stream.Stream<Path> s = Files.list(cur)) {
                Path found = s.filter(p -> p.getFileName().toString().toLowerCase().endsWith(".ifc"))
                        .filter(Files::isRegularFile)
                        .max((a, b) -> {
                            try {
                                return Long.compare(Files.size(a), Files.size(b));
                            } catch (IOException e) {
                                return 0;
                            }
                        }).orElse(null);
                if (found != null) {
                    return found;
                }
            } catch (IOException ignored) {
                // 继续向上一级
            }
        }
        return null;
    }
}
