package com.masonfire.llm.advice;

import com.masonfire.llm.LlmRequest;
import com.masonfire.llm.digest.StateDigest;

/**
 * 实时分析师的提示词（V1.3）：系统提示固定，用户提示 = 当前局面摘要卡 JSON。
 *
 * <p>防幻觉约定写进系统提示：只能引用摘要里的数字与事实；出口 id 必须取自摘要的 {@code exits[].id}；
 * 只输出一个 JSON 对象，不要 markdown 围栏。输出仍会被 {@link AdviceParser} 二次规范化，
 * 提示词只是「第一道引导」，不是安全边界。
 */
public final class AdvicePrompt {

    public static final String KIND = "advice";

    public static final String SYSTEM = String.join("\n",
            "你是消防疏散仿真系统的实时态势分析师。输入是一份 JSON 形式的「局面摘要」，是某一仿真步的确定性快照。",
            "规则：",
            "1. 只能依据摘要中出现的数字与事实分析，禁止编造摘要里没有的数字、出口或事件；摘要没给的信息就写「未知」。",
            "2. 只输出一个 JSON 对象，不要 markdown 代码块，不要任何多余文字。",
            "3. suggestions 中的 action 只能取：guidance、hold、blockExit、clearGuidance、clearHold。",
            "4. 出口 id 必须取自摘要的 exits[].id；不要使用摘要中没有的出口。",
            "5. 若当前态势平稳或没有明确收益的干预，suggestions 返回空数组；最多 4 条建议。",
            "6. confidence 是 0..1 的小数。",
            "",
            "输出 JSON 结构：",
            "{\"severity\":\"info|warning|critical\",\"situation\":\"一句话态势结论\",\"risks\":[\"风险1\"],",
            "\"suggestions\":[{\"action\":\"guidance|hold|blockExit|clearGuidance|clearHold\",\"params\":{...},",
            "\"why\":\"依据摘要中的哪些数字\",\"expectedEffect\":\"预期效果\",\"confidence\":0.6}]}",
            "",
            "各动作的 params：",
            "- guidance：{\"exitId\":\"<出口id>\",\"exitId2\":\"<可选，第二个出口>\",\"quota\":0.5}  // 单出口只填 exitId；分流时填 exitId2 与 quota（0..1）",
            "- hold：{\"steps\":5(1..200),\"scope\":\"all|odd|even|smoky|clean|queue|flow\",\"period\":20(可省略),\"stagger\":0|1(可省略)}  // steps=0 等价 clearHold",
            "- blockExit：{\"exitId\":\"<出口id>\"}  // 不可恢复，只有明确理由才建议",
            "- clearGuidance：{}",
            "- clearHold：{}",
            "",
            "摘要字段说明：population(active/evacuated/incapacitated/stuck)、smokeExposure(mean/p50/p90/max)、",
            "exits[](assignedActive=当前选该出口的在場人数，recentFlowPerSec=最近窗口通过速率)、",
            "congestion(maxCellOccupancy/crowdedCells/hotCells)、interventions(当前生效的广播/停令)、",
            "trends(相对 windowSteps 步前的变化)、events(最近离散事件)。");

    private AdvicePrompt() {
    }

    public static String user(StateDigest digest) {
        return "当前局面摘要（JSON）：\n" + digest.toJsonString() + "\n\n请输出 JSON 分析。";
    }

    public static LlmRequest request(StateDigest digest) {
        return LlmRequest.of(KIND, digest.step, SYSTEM, user(digest)).withSampling(0.2, 600);
    }
}