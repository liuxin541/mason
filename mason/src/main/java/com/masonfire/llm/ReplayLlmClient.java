package com.masonfire.llm;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 回放客户端（V1.3）：只读 {@link LlmCallRecorder} 写的 jsonl，**不联网**，逐位还原当时的返回。
 *
 * <p>匹配规则：优先按 {@code kind|step|requestHash} 精确命中；若提示词有微小变化（例如时间戳），
 * 退化为按 {@code kind|step} 取该步的下一条未消费记录。成功记录还原为 {@link LlmReply}；
 * 失败记录还原为同码 {@link LlmException}。找不到则抛 {@code LLM-005}。
 *
 * <p>由此仿真回放（digest/manifest）完全不受模型非确定性影响：确定性来源从「模型」变成「录制文件」。
 */
public final class ReplayLlmClient implements LlmClient {

    private final List<JsonNode> rows = new ArrayList<JsonNode>();
    private final boolean[] used;
    private final Map<String, List<Integer>> byHash = new HashMap<String, List<Integer>>();
    private final Map<String, List<Integer>> byKindStep = new HashMap<String, List<Integer>>();

    private ReplayLlmClient(int capacity) {
        this.used = new boolean[capacity];
    }

    public static ReplayLlmClient load(Path file) throws IOException {
        List<JsonNode> read = LlmCallRecorder.readAll(file);
        ReplayLlmClient c = new ReplayLlmClient(read.size());
        for (JsonNode n : read) {
            int idx = c.rows.size();
            c.rows.add(n);
            String kind = n.path("kind").asText("generic");
            int step = n.path("step").asInt(-1);
            String hash = n.path("requestHash").asText("");
            index(c.byHash, kind + "|" + step + "|" + hash, idx);
            index(c.byKindStep, kind + "|" + step, idx);
        }
        return c;
    }

    private static void index(Map<String, List<Integer>> map, String key, int idx) {
        List<Integer> list = map.get(key);
        if (list == null) {
            list = new ArrayList<Integer>();
            map.put(key, list);
        }
        list.add(idx);
    }

    public int recordedCount() {
        return rows.size();
    }

    @Override
    public boolean available() {
        return true;
    }

    @Override
    public String describe() {
        return "replay(" + rows.size() + " calls)";
    }

    @Override
    public LlmReply complete(LlmRequest req) throws LlmException {
        int idx = take(byHash.get(req.kind + "|" + req.step + "|" + req.fingerprint()));
        if (idx < 0) {
            idx = take(byKindStep.get(req.kind + "|" + req.step));
        }
        if (idx < 0) {
            throw new LlmException("LLM-005", "回放缺失: " + req.kind + "@step" + req.step);
        }
        JsonNode hit = rows.get(idx);
        if (!hit.path("ok").asBoolean(false)) {
            throw new LlmException(hit.path("errorCode").asText("LLM-002"),
                    hit.path("error").asText("回放的失败调用"));
        }
        return new LlmReply(
                hit.path("content").asText(""),
                hit.path("model").asText("replay"),
                hit.path("latencyMs").asLong(0L),
                hit.path("promptTokens").asInt(-1),
                hit.path("completionTokens").asInt(-1));
    }

    /** 取该索引下列表里第一条未消费的记录并标记已消费；没有返回 -1。 */
    private int take(List<Integer> bucket) {
        if (bucket == null) {
            return -1;
        }
        for (int idx : bucket) {
            if (!used[idx]) {
                used[idx] = true;
                return idx;
            }
        }
        return -1;
    }
}