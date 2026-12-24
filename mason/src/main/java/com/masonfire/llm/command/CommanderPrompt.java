package com.masonfire.llm.command;

import com.masonfire.llm.LlmRequest;
import com.masonfire.llm.digest.StateDigest;

/**
 * LLM 指挥员的提示词（V1.3 M4）。
 *
 * <p>与实时分析师共用同一份局面摘要卡与同一套动作白名单（解析仍走 {@code AdviceParser}），
 * 区别在角色与输出约束：
 * <ul>
 *   <li>分析师是「旁路建议、人来采纳」；指挥员是「自己做决定」，但仍然是**稀疏**的——
 *       每 K 步最多 2 条动作，没有明确收益就空数组（保持现状）；</li>
 *   <li>提示词显式告诉它摘要里 {@code interventions} 已生效的指令不要重复下发（防抖）；
 *       并把「上一次决策」附在用户提示里，形成最简短的决策记忆；</li>
 *   <li>提示词只是第一道引导，不是安全边界：动作白名单/参数夹紧/出口存在性由
 *       {@code AdviceParser} + {@link InterventionOps} 做两遍校验。</li>
 * </ul>
 */
public final class CommanderPrompt {

    public static final String KIND = "commander";

    public static final String SYSTEM = String.join("\n",
            "你是消防疏散仿真系统的现场指挥员。你每隔若干仿真步会看到一份 JSON 形式的「局面摘要」（某一仿真步的确定性快照），需要决定是否下达或调整指挥指令。",
            "规则：",
            "1. 只能依据摘要中出现的数字与事实决策，禁止编造摘要里没有的出口、数字或事件；摘要没给的信息就写「未知」。",
            "2. 只输出一个 JSON 对象，不要 markdown 代码块，不要任何多余文字。",
            "3. 动作白名单：guidance、hold、blockExit、clearGuidance、clearHold。出口 id 必须取自摘要的 exits[].id；不要使用摘要中没有的出口。",
            "4. 指挥要稀疏：每次决策最多给出 2 条动作。没有明确收益就返回空 suggestions 数组（保持现状也是一种决策）。",
            "5. 摘要 interventions 中已生效的指令不要重复下发。指挥必须保持稳定：除非摘要显示当前指引的出口严重拥堵（例如承担 ≥70% 在场分流且拥挤格持续增加）或客流已明显放空，否则不要改换指引方向；一次改动后至少观察约 40 步再评估，禁止在几个出口之间来回切换（会让人群反复折返）。",
            "5b. guidance 语义：只填 exitId 表示把所有人导向该出口；要分流请同时填 exitId（主出口，较轻载）与 exitId2（分流出口，较拥堵）及 quota（去主出口的比例，0..1）。",
            "6. blockExit 不可恢复且会减少出口通行能力，除非有明确理由（某出口已不可用），否则不要使用。",
            "7. confidence 是 0..1 的小数。",
            "",
            "输出 JSON 结构：",
            "{\"severity\":\"info|warning|critical\",\"situation\":\"一句话判断\",\"risks\":[\"风险1\"],",
            "\"suggestions\":[{\"action\":\"guidance|hold|blockExit|clearGuidance|clearHold\",\"params\":{...},",
            "\"why\":\"依据摘要中的哪些数字\",\"expectedEffect\":\"预期效果\",\"confidence\":0.6}]}",
            "",
            "各动作的 params：",
            "- guidance：{\"exitId\":\"<主出口id>\",\"exitId2\":\"<可选，分流出口id>\",\"quota\":0.5}  // quota 是去主出口的人数比例(0..1)，单出口只填 exitId",
            "- hold：{\"steps\":5(1..200),\"scope\":\"all|odd|even|smoky|clean|queue|flow\",\"period\":20(可省略),\"stagger\":0|1(可省略)}  // steps=0 等价 clearHold",
            "- blockExit：{\"exitId\":\"<出口id>\"}",
            "- clearGuidance：{}",
            "- clearHold：{}",
            "",
            "摘要字段说明：population(active/evacuated/incapacitated/stuck)、smokeExposure(mean/p50/p90/max)、",
            "exits[](assignedActive=当前选择该出口的在场人数，recentFlowPerSec=最近窗口通过速率)、",
            "congestion(maxCellOccupancy/crowdedCells)、interventions(guidanceExit/guidanceExit2/guidanceQuota/orderHoldSteps)、",
            "trends(与若干步之前的差值)、events(最近变化)。",
            "提示：guidance 是「宣布建议前往的出口」，是否采用取决于现场个体的信任阈值；hold 是就地停令，会同时停住被作用的人。");

    private CommanderPrompt() {
    }

    /**
     * 构造一次决策请求。
     *
     * @param digest     当前局面摘要
     * @param lastDecision 上一次决策的简短文本（首轮为 null/空）
     */
    public static LlmRequest request(StateDigest digest, String lastDecision) {
        StringBuilder sb = new StringBuilder();
        sb.append("当前局面摘要（JSON）：\n").append(digest.toJsonString()).append("\n\n");
        if (lastDecision != null && !lastDecision.isEmpty()) {
            sb.append("上一次决策：").append(lastDecision).append("\n\n");
        }
        sb.append("请给出本步的指挥决策 JSON。");
        return LlmRequest.of(KIND, digest.step, SYSTEM, sb.toString()).withSampling(0.2, 500);
    }
}