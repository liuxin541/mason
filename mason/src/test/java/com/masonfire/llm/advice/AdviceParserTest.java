package com.masonfire.llm.advice;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * V1.3 {@link AdviceParser} 单测：LLM 输出规范化的所有闸门（白名单、出口校验、参数夹紧、容错）。
 */
class AdviceParserTest {

    private static final java.util.List<String> EXITS = Arrays.asList("E1", "E2");

    @Test
    @DisplayName("正常 JSON：字段完整、动作/参数保留")
    void happyPath() {
        String content = "{\"severity\":\"warning\",\"situation\":\"E1 出口拥挤\",\"risks\":[\"E1 排队\",\"烟暴露上升\"],"
                + "\"suggestions\":["
                + "{\"action\":\"guidance\",\"params\":{\"exitId\":\"E2\"},\"why\":\"E1 assignedActive 高\",\"expectedEffect\":\"分流\",\"confidence\":0.72},"
                + "{\"action\":\"hold\",\"params\":{\"steps\":5,\"scope\":\"even\"},\"why\":\"错峰\",\"expectedEffect\":\"降低密度\",\"confidence\":0.5}]}";
        AdviceParser.Result r = AdviceParser.parse(content, EXITS);
        assertTrue(r.ok(), r.error);
        assertEquals(0, r.dropped);
        assertEquals(Advice.SEVERITY_WARNING, r.advice.severity);
        assertEquals("E1 出口拥挤", r.advice.situation);
        assertEquals(2, r.advice.risks.size());
        assertEquals(2, r.advice.suggestions.size());
        Advice.Suggestion g = r.advice.suggestions.get(0);
        assertEquals("guidance", g.action);
        assertEquals("E2", g.param("exitId"));
        assertEquals(0.72, g.confidence, 1e-9);
        Advice.Suggestion h = r.advice.suggestions.get(1);
        assertEquals("hold", h.action);
        assertEquals("5", h.param("steps"));
        assertEquals("even", h.param("scope"));
        assertNull(h.param("period"), "period 省略时不应凭空补出");
        assertNull(h.param("stagger"), "无占空比时不应带 stagger");
    }

    @Test
    @DisplayName("容错：markdown 围栏与前后废话都能剥掉")
    void fencedJson() {
        String content = "分析如下：\n```json\n{\"severity\":\"critical\",\"situation\":\"s\",\"risks\":[],\"suggestions\":[]}\n```\n完毕";
        AdviceParser.Result r = AdviceParser.parse(content, EXITS);
        assertTrue(r.ok(), r.error);
        assertEquals(Advice.SEVERITY_CRITICAL, r.advice.severity);
        assertTrue(r.advice.suggestions.isEmpty());
    }

    @Test
    @DisplayName("闸门：未知动作、编造出口、缺必填参数 → 丢弃并计数")
    void whitelistAndExitGate() {
        String content = "{\"severity\":\"warning\",\"situation\":\"s\",\"risks\":[],\"suggestions\":["
                + "{\"action\":\"teleport\",\"params\":{},\"why\":\"w\"},"
                + "{\"action\":\"guidance\",\"params\":{\"exitId\":\"E9\"},\"why\":\"w\"},"
                + "{\"action\":\"blockExit\",\"params\":{},\"why\":\"w\"},"
                + "{\"action\":\"blockExit\",\"params\":{\"exitId\":\"E2\"},\"why\":\"w\"}]}";
        AdviceParser.Result r = AdviceParser.parse(content, EXITS);
        assertTrue(r.ok(), r.error);
        assertEquals(3, r.dropped, "teleport / 编造出口 E9 / 缺 exitId 三条应被丢弃");
        assertEquals(1, r.advice.suggestions.size());
        assertEquals("blockExit", r.advice.suggestions.get(0).action);
        assertEquals("E2", r.advice.suggestions.get(0).param("exitId"));
    }

    @Test
    @DisplayName("夹紧：hold steps 上限 200、step>period 时抬 period、scope 非法回落 all；quota 夹到 0..1")
    void clamping() {
        String content = "{\"severity\":\"warn\",\"situation\":\"s\",\"risks\":[],\"suggestions\":["
                + "{\"action\":\"hold\",\"params\":{\"steps\":500,\"scope\":\"bogus\",\"period\":20,\"stagger\":3},\"why\":\"w\"},"
                + "{\"action\":\"guidance\",\"params\":{\"exitId\":\"E1\",\"exitId2\":\"E2\",\"quota\":1.7},\"why\":\"w\"},"
                + "{\"action\":\"guidance\",\"params\":{\"exitId\":\"E1\",\"exitId2\":\"E-none\",\"quota\":0.5},\"why\":\"w\"}]}";
        AdviceParser.Result r = AdviceParser.parse(content, EXITS);
        assertTrue(r.ok(), r.error);
        Advice.Suggestion h = r.advice.suggestions.get(0);
        assertEquals("200", h.param("steps"));
        assertEquals("all", h.param("scope"));
        assertEquals("200", h.param("period"), "steps 超过 period 时把 period 抬到 steps");
        assertEquals("0", h.param("stagger"), "stagger 只接受 1");
        Advice.Suggestion g = r.advice.suggestions.get(1);
        assertEquals("E2", g.param("exitId2"));
        assertEquals("1", g.param("quota"), "quota 夹到上界 1");
        Advice.Suggestion g2 = r.advice.suggestions.get(2);
        assertEquals("E1", g2.param("exitId"));
        assertNull(g2.param("exitId2"), "编造的第二出口被静默忽略，退化为单出口指令");
        assertNull(g2.param("quota"));
        assertEquals("warning", r.advice.severity, "warn 归一化为 warning");
    }

    @Test
    @DisplayName("退化写法：hold steps=0 / guidance exitId=clear → 归一化为 clear 动作")
    void clearForms() {
        String content = "{\"severity\":\"info\",\"situation\":\"s\",\"risks\":[],\"suggestions\":["
                + "{\"action\":\"hold\",\"params\":{\"steps\":0},\"why\":\"w\"},"
                + "{\"action\":\"guidance\",\"params\":{\"exitId\":\"clear\"},\"why\":\"w\"}]}";
        AdviceParser.Result r = AdviceParser.parse(content, EXITS);
        assertTrue(r.ok(), r.error);
        assertEquals(2, r.advice.suggestions.size());
        assertEquals("clearHold", r.advice.suggestions.get(0).action);
        assertEquals("clearGuidance", r.advice.suggestions.get(1).action);
    }

    @Test
    @DisplayName("上限：建议最多 4 条、风险最多 6 条")
    void caps() {
        StringBuilder sb = new StringBuilder("{\"severity\":\"info\",\"situation\":\"s\",\"risks\":[\"a\",\"b\",\"c\",\"d\",\"e\",\"f\",\"g\"],\"suggestions\":[");
        for (int i = 0; i < 6; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append("{\"action\":\"clearHold\",\"params\":{},\"why\":\"w\"}");
        }
        sb.append("]}");
        AdviceParser.Result r = AdviceParser.parse(sb.toString(), EXITS);
        assertTrue(r.ok(), r.error);
        assertEquals(6, r.advice.risks.size());
        assertEquals(4, r.advice.suggestions.size());
    }

    @Test
    @DisplayName("容错：空响应 / 无 JSON / 非法 JSON / 顶层非对象 → error 且不抛异常")
    void malformed() {
        assertFalse(AdviceParser.parse(null, EXITS).ok());
        assertFalse(AdviceParser.parse("   ", EXITS).ok());
        AdviceParser.Result noJson = AdviceParser.parse("我觉得还行，没有问题", EXITS);
        assertFalse(noJson.ok());
        assertNotNull(noJson.error);
        assertTrue(noJson.error.startsWith("LLM-006"));
        AdviceParser.Result bad = AdviceParser.parse("{\"severity\":", EXITS);
        assertFalse(bad.ok());
        assertTrue(bad.error.startsWith("LLM-006"));
        AdviceParser.Result arr = AdviceParser.parse("[1,2,3]", EXITS);
        assertFalse(arr.ok());
        AdviceParser.Result emptyExits = AdviceParser.parse(
                "{\"severity\":\"info\",\"situation\":\"s\",\"risks\":[],\"suggestions\":[{\"action\":\"blockExit\",\"params\":{\"exitId\":\"E1\"}}]}",
                Collections.<String>emptyList());
        assertTrue(emptyExits.ok());
        assertEquals(1, emptyExits.dropped, "没有可用出口时 blockExit 应被丢弃");
    }
}