package com.masonfire.llm.digest;

/**
 * 局面摘要来源（V1.3）：实时分析师只要求「能拿到最近一张不可变摘要卡」，
 * 不关心它来自新引擎的 {@link DigestCollector}（按步采样）还是老引擎的即时快照。
 *
 * <p>为什么抽出这个接口：前端是两套引擎共用的通用页面，AI 能力不应只绑在
 * {@code SimHttpServer} 一个引擎上；老引擎（{@code sim.app.fireescape}）没有
 * {@code SimContext}，但同样能给出人口/出口/拥堵/烟气暴露的快照（字段口径更粗，
 * {@code moduleId=legacy-mason} 标明来源）。
 */
public interface DigestSource {
    /** 最近一张摘要卡；尚无数据时返回 {@code null}。实现必须线程安全（调用方在 LLM/HTTP 线程读取）。 */
    StateDigest latest();
}