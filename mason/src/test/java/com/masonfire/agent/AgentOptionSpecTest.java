package com.masonfire.agent;

import com.masonfire.config.ConfigException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 面板参数自描述（AC-M1-34）：模块声明 → /components 渲染 → /reconfigure 校验，单源真源。
 */
class AgentOptionSpecTest {

    @Test
    @DisplayName("AC-M1-34a: perception 自述覆盖代码里读的全部参数，且键名都在 mason. 命名空间")
    void perceptionDeclaresAllKeysItReads() {
        List<AgentOptionSpec> specs = new PerceptionAgentModule().optionSpecs();
        assertEquals(24, specs.size(), "perception 十六项 + 父类策略零件 + 从众容忍度 + 承诺期/解除/信任/就地避险/拥挤减速/参数化停都应自述");
        java.util.Set<String> keys = new java.util.HashSet<String>();
        for (AgentOptionSpec s : specs) {
            assertTrue(s.key().startsWith("mason.perception.") || s.key().startsWith("mason.behavior."),
                    "键名越界：" + s.key());
            assertTrue(keys.add(s.key()), "重复声明：" + s.key());
            assertNotNull(s.type());
            assertNotNull(s.dflt());
            assertNotNull(s.label());
            assertFalse(s.label().isEmpty(), "面板没有标签就渲染不出控件：" + s.key());
        }
        // perception 自己读的属性 + 父类的策略零件，一个都不能漏
        assertTrue(keys.contains("mason.perception.smokeAware"));
        assertTrue(keys.contains("mason.perception.radiusCells"));
        assertTrue(keys.contains("mason.perception.smokeBlock"));
        assertTrue(keys.contains("mason.perception.occlusion"));
        assertTrue(keys.contains("mason.perception.perAgentSmoke"), "个体认知开关必须能在面板上勾");
        assertTrue(keys.contains("mason.perception.smokeMemoryDecay"));
        assertTrue(keys.contains("mason.perception.fallback"), "摸黑策略是枚举参数，必须能选");
        assertTrue(keys.contains("mason.perception.revealPolicy"), "信息投放节奏必须能在面板上切");
        assertTrue(keys.contains("mason.perception.revealMaxCells"));
        assertTrue(keys.contains("mason.perception.revealStepCells"));
        assertTrue(keys.contains("mason.perception.revealLockRatio"));
        assertTrue(keys.contains("mason.perception.revealStableSteps"));
        assertTrue(keys.contains("mason.perception.fovDeg"));
        assertTrue(keys.contains("mason.perception.queueAware"));
        assertTrue(keys.contains("mason.perception.queueRadiusCells"));
        assertTrue(keys.contains("mason.perception.queueMargin"));
        assertTrue(keys.contains("mason.behavior.commitSteps"));
        assertTrue(keys.contains("mason.behavior.layers"), "策略零件多选必须能在面板上组合");
    }

    @Test
    @DisplayName("AC-M1-34g: 枚举型只认候选值，面板可据 values 渲染下拉框")
    void enumSpecRestrictsValues() {
        AgentOptionSpec fb = findByKey("mason.perception.fallback");
        assertEquals(AgentOptionSpec.ENUM, fb.type());
        assertEquals("global", fb.dflt(), "默认必须保持既有行为");
        assertEquals(2, fb.optionValues().size());
        assertTrue(fb.optionValues().contains("global"));
        assertTrue(fb.optionValues().contains("nearest"));
        assertDoesNotThrowConfig(fb, "global");
        assertDoesNotThrowConfig(fb, "nearest");
        assertDoesNotThrowConfig(fb, "GLOBAL");   // 大小写不敏感
        assertRejects(fb, "stay", "未声明的候选值");
        assertRejects(fb, "", "空值不属于候选");
    }

    @Test
    @DisplayName("AC-M1-42a: 信息投放节奏是枚举参数，ramp 曲线是纯函数、可单测")
    void revealPolicyAndRampCurve() {
        AgentOptionSpec rp = findByKey("mason.perception.revealPolicy");
        assertEquals(AgentOptionSpec.ENUM, rp.type());
        assertEquals("fixed", rp.dflt(), "默认必须是固定半径，否则所有既有基线都会动");
        assertEquals(3, rp.optionValues().size());
        assertTrue(rp.hot(), "换节奏只改一个标量，下一步就生效");
        assertDoesNotThrowConfig(rp, "ramp");
        assertDoesNotThrowConfig(rp, "adaptive");
        assertRejects(rp, "smooth", "未声明的候选值");

        assertEquals(8, PerceptionAgentModule.rampRadius(8, 64, 0.5, 0), "第 0 步等于基数");
        assertEquals(13, PerceptionAgentModule.rampRadius(8, 64, 0.5, 10), "线性增长");
        assertEquals(64, PerceptionAgentModule.rampRadius(8, 64, 0.5, 1000), "必须封顶在 revealMaxCells");
        assertEquals(8, PerceptionAgentModule.rampRadius(8, 64, 0.0, 100), "perStep=0 = 不放宽");
        assertEquals(1, PerceptionAgentModule.rampRadius(0, 64, 0.5, 0), "半径下界是 1");
    }

    @Test
    @DisplayName("AC-M1-42b: 视野角是纯几何判据，0=全向不改变任何既有行为")
    void fovConeGeometry() {
        AgentOptionSpec fov = findByKey("mason.perception.fovDeg");
        assertEquals(AgentOptionSpec.INT, fov.type());
        assertEquals("0", fov.dflt(), "默认必须全向，否则既有基线全部漂移");
        assertTrue(fov.hot(), "视野角是标量，改了下一步就生效");
        assertRejects(fov, "400", "上界 360");

        // 0 与 360 都是全向：任何方向都放行（默认零漂移的唯一保证）
        assertTrue(PerceptionAgentModule.inCone(2, 0, 1, 0), "全向时背对也放行");
        assertTrue(PerceptionAgentModule.inCone(2, 0, 1, 360), "360° 等价于全向");

        // facing=2 是正东。90° 锥：正东放行，正南/正北都刚好在边界上
        assertTrue(PerceptionAgentModule.inCone(2, 10, 0, 90), "正前方");
        assertTrue(PerceptionAgentModule.inCone(2, 1, 1, 90), "45° 恰好是边界（含）");
        assertFalse(PerceptionAgentModule.inCone(2, 0, 5, 90), "正侧方在 90° 锥外");
        assertFalse(PerceptionAgentModule.inCone(2, -10, 0, 90), "正后方看不见");

        // 180° 锥：整个前半平面，侧方与后方分开
        assertTrue(PerceptionAgentModule.inCone(2, 5, 0, 180), "正前方");
        assertTrue(PerceptionAgentModule.inCone(2, 5, 5, 180), "斜前 45°");
        assertTrue(PerceptionAgentModule.inCone(2, 2, 5, 180), "侧前方（角度 < 90°）");
        assertFalse(PerceptionAgentModule.inCone(2, -1, 0, 180), "正后方仍在锥外");

        // 对角朝向也按真实单位向量算，不是按分量比
        assertTrue(PerceptionAgentModule.inCone(3, 1, 1, 60), "facing=3 是东南，目标同向");
        assertFalse(PerceptionAgentModule.inCone(3, 1, -1, 60), "东北与东南差 90°");
    }

    @Test
    @DisplayName("AC-M1-42c: 排队改选只在「明显更空」且「看得见」时发生")
    void queuePickRule() {
        AgentOptionSpec qa = findByKey("mason.perception.queueAware");
        assertEquals(AgentOptionSpec.BOOLEAN, qa.type());
        assertEquals("false", qa.dflt(), "默认必须关，否则所有既有基线都会动");
        assertTrue(qa.hot(), "开关是标量，下一步就生效");
        assertEquals("0.15", findByKey("mason.perception.queueMargin").dflt());
        assertEquals("16", findByKey("mason.perception.queueRadiusCells").dflt());

        int[] q = {5, 1, 4};
        int all = 7;   // 三个口都看得见
        assertEquals(1, PerceptionAgentModule.queuePick(0, 5, q, all), "别处只排 1 人：换过去");
        assertEquals(-1, PerceptionAgentModule.queuePick(1, 1, q, all), "自己已经最空：不动");
        assertEquals(-1, PerceptionAgentModule.queuePick(0, 5, q, 1), "看不见 1 号口就不能拿它的排队当理由");
        assertEquals(-1, PerceptionAgentModule.queuePick(0, 2, q, all), "自己只排 2 人：不值得折腾");

        int[] close = {4, 3};
        assertEquals(-1, PerceptionAgentModule.queuePick(0, 4, close, 3), "只少 1 人是噪声，不换");
        assertEquals(-1, PerceptionAgentModule.queuePick(-1, 0, q, all), "还没选口时不动");
        assertEquals(-1, PerceptionAgentModule.queuePick(0, 5, null, all), "没有队列数据时不动");
    }

    @Test
    @DisplayName("AC-M1-46a: 承诺解除阈值的默认值必须是「永不提前解除」")
    void commitReleaseDefaultsToDisabled() {
        AgentOptionSpec rel = findByKey("mason.behavior.commitRelease");
        assertEquals(AgentOptionSpec.DOUBLE, rel.type());
        assertEquals("0", rel.dflt(), "默认 0，否则纯承诺期的既有结论全部失效");
        assertTrue(rel.hot(), "阈值是标量，改了下一步就生效");
        assertRejects(rel, "1.5", "上界 1：评分是 α·F+β·S+γ·C 的归一化和");
        assertRejects(rel, "-0.1", "负阈值等于无条件解除，语义会退化成关掉承诺期");
        assertEquals("0", findByKey("mason.behavior.commitSteps").dflt(),
                "承诺期本身默认仍为 0（随时可改），与解除阈值互不影响");
    }

    @Test
    @DisplayName("AC-M1-46b: 单口评分算不出来时必须返回 NaN，不能被当成「很好」")
    void scoreOfRejectsUnscorable() {
        ExitChooser chooser = new ExitChooser(0.5, 0.5, 0.0, 1e-9, 100.0, 1.0);
        assertTrue(Double.isNaN(chooser.scoreOf(null, 0, 0)), "没有流场就没有评分");
        assertTrue(Double.isNaN(chooser.scoreOf(null, 0, -1)), "负下标不是出口");
    }

    @Test
    @DisplayName("AC-M1-49: 拥挤减速默认必须关闭，否则三场景既有基线都会漂移")
    void crowdSlowdownDefaultsToOff() {
        AgentOptionSpec c = findByKey("mason.behavior.crowdSlowdown");
        assertEquals(AgentOptionSpec.DOUBLE, c.type());
        assertEquals("0", c.dflt(), "默认 0 = 容量仍是硬台阶，逐位等于既有行为");
        assertTrue(c.hot(), "强度是标量，改了下一步就生效");
        assertRejects(c, "1.01", "上界 1：越过就是全速归零，需要下限兜底");
        assertRejects(c, "-0.1", "负值没有语义");
    }

    @Test
    @DisplayName("AC-M1-48: 就地避险默认必须关闭，否则所有既有基线都会漂移")
    void holdStepsDefaultsToOff() {
        AgentOptionSpec h = findByKey("mason.behavior.holdSteps");
        assertEquals(AgentOptionSpec.INT, h.type());
        assertEquals("0", h.dflt(), "默认 0 = 不等待，此时 resolve 里的分支整段跳过");
        assertTrue(h.hot(), "步数是标量，改了下一步就生效");
        assertRejects(h, "31", "上界 30：再长就不是「暂避」而是「住下」");
        assertRejects(h, "-1", "负值没有语义");
    }

    @Test
    @DisplayName("AC-M1-36a: 多选型接受任意子集（含空=全关），拒绝未知零件")
    void layerSpecAcceptsSubsets() {
        AgentOptionSpec layers = findByKey("mason.behavior.layers");
        assertEquals(AgentOptionSpec.LAYER, layers.type(), "策略零件必须是多选型，不能退化成单选");
        assertEquals(3, layers.optionValues().size());
        assertEquals(3, layers.optionLabels().size());
        assertEquals("herding", layers.optionValues().get(0));
        assertEquals("从众跟随", layers.optionLabels().get(0), "面板要显示中文名而不是 id");
        assertDoesNotThrowConfig(layers, "herding,lateral,rescue");
        assertDoesNotThrowConfig(layers, "lateral");
        assertDoesNotThrowConfig(layers, "lateral,rescue");
        assertDoesNotThrowConfig(layers, "");   // 全关是合法状态：只剩 F/S/C 评分
        assertDoesNotThrowConfig(layers, " HERDING ");   // 大小写与空白不敏感
        assertRejects(layers, "herding,stay", "未声明的零件");

        // 从众容忍度：默认 0（不改变结论），只有正数才允许"为随大流走更差的口"
        AgentOptionSpec margin = findByKey("mason.behavior.herdingMargin");
        assertEquals(AgentOptionSpec.DOUBLE, margin.type());
        assertEquals("0", margin.dflt(), "默认必须是 0，否则从众会改变所有既有基线");
        assertTrue(margin.hot(), "容忍度是标量，改了下一步就生效");
        assertDoesNotThrowConfig(margin, "0");
        assertDoesNotThrowConfig(margin, "0.5");
        assertDoesNotThrowConfig(margin, "2");
        assertRejects(margin, "-0.1", "负容忍度无意义");
        assertRejects(margin, "2.5", "上限 2");
        assertRejects(margin, "abc", "非数值");
    }

    @Test
    @DisplayName("AC-M1-34b: 布尔/枚举不带范围，数值型必须给闭区间")
    void numericSpecsCarryRange() {
        for (AgentOptionSpec s : new PerceptionAgentModule().optionSpecs()) {
            boolean noRange = AgentOptionSpec.BOOLEAN.equals(s.type())
                    || AgentOptionSpec.ENUM.equals(s.type())
                    || AgentOptionSpec.LAYER.equals(s.type());
            if (noRange) {
                assertTrue(s.min().isEmpty() && s.max().isEmpty(), "非数值型不该有范围：" + s.key());
            } else {
                assertFalse(s.min().isEmpty(), "数值型缺下界：" + s.key());
                assertFalse(s.max().isEmpty(), "数值型缺上界：" + s.key());
                assertTrue(Double.parseDouble(s.min()) < Double.parseDouble(s.max()), "区间反了：" + s.key());
            }
        }
    }

    @Test
    @DisplayName("AC-M1-34c: 越界/类型错直接拒绝，不静默截断")
    void checkRejectsOutOfRange() {
        AgentOptionSpec radius = findByKey("mason.perception.radiusCells");
        assertEquals(AgentOptionSpec.INT, radius.type());
        assertDoesNotThrowConfig(radius, "8");
        assertDoesNotThrowConfig(radius, "1");
        assertDoesNotThrowConfig(radius, "256");
        assertRejects(radius, "0", "低于下界");
        assertRejects(radius, "257", "高于上界");
        assertRejects(radius, "8.5", "整数参数不接受小数");
        assertRejects(radius, "abc", "非数值");

        AgentOptionSpec block = findByKey("mason.perception.smokeBlock");
        assertEquals(AgentOptionSpec.DOUBLE, block.type());
        assertDoesNotThrowConfig(block, "500");
        assertDoesNotThrowConfig(block, "0");
        assertRejects(block, "1000001", "超过 1e6");

        AgentOptionSpec perAgent = findByKey("mason.perception.perAgentSmoke");
        assertDoesNotThrowConfig(perAgent, "true");
        assertDoesNotThrowConfig(perAgent, "0");
        assertRejects(perAgent, "yes", "布尔只认 true/false/1/0");
    }

    @Test
    @DisplayName("AC-M1-35a: hot 只标在「不需要重分配内部结构」的标量上")
    void hotFlagOnlyOnScalarOptions() {
        java.util.Set<String> hotKeys = new java.util.HashSet<String>();
        for (AgentOptionSpec s : new PerceptionAgentModule().optionSpecs()) {
            if (s.hot()) {
                hotKeys.add(s.key());
            }
        }
        assertTrue(hotKeys.contains("mason.perception.radiusCells"));
        assertTrue(hotKeys.contains("mason.perception.smokeBlock"));
        assertTrue(hotKeys.contains("mason.perception.occlusion"));
        assertTrue(hotKeys.contains("mason.perception.smokeMemoryDecay"));
        assertTrue(hotKeys.contains("mason.perception.fallback"));
        // 这两个要重建 knownSmoke / agentSmoke 数组，不能热改
        assertFalse(hotKeys.contains("mason.perception.smokeAware"),
                "smokeAware 要重建认知烟场数组，必须走重建");
        assertFalse(hotKeys.contains("mason.perception.perAgentSmoke"),
                "perAgentSmoke 要重建 per-agent 流场数组，必须走重建");
        assertEquals(22, hotKeys.size(), "九项感知标量 + 五项投放节奏 + 零件组合 + 从众容忍度 + 承诺期/解除/信任/就地避险/拥挤减速/参数化停可热改");
        assertTrue(hotKeys.contains("mason.behavior.layers"), "零件组合改了下一步就生效，可热改");
    }

    @Test
    @DisplayName("AC-M1-34d: 注册表按模块建索引；未声明的模块得到空表")
    void registryIndexesSpecsPerModule() {
        Map<String, AgentOptionSpec> perception = AgentModuleRegistry.optionSpecIndex("perception");
        assertEquals(24, perception.size());
        assertTrue(perception.containsKey("mason.perception.perAgentSmoke"));
        assertTrue(AgentModuleRegistry.optionSpecIndex("mock").isEmpty(), "mock 不声明参数");
        assertTrue(AgentModuleRegistry.optionSpecsOf("no-such-module").isEmpty(), "未注册返回空表");
    }

    private static AgentOptionSpec findByKey(String key) {
        for (AgentOptionSpec s : new PerceptionAgentModule().optionSpecs()) {
            if (s.key().equals(key)) {
                return s;
            }
        }
        throw new AssertionError("未声明的参数：" + key);
    }

    private static void assertDoesNotThrowConfig(AgentOptionSpec s, String v) {
        try {
            s.check(v);
        } catch (ConfigException e) {
            throw new AssertionError(s.key() + "=" + v + " 不该被拒：" + e.getMessage());
        }
    }

    private static void assertRejects(AgentOptionSpec s, String v, String why) {
        ConfigException e = assertThrows(ConfigException.class, () -> s.check(v), why);
        assertEquals(AgentOptionSpec.CODE_BAD_OPTION, e.code());
    }
}






