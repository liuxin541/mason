package com.masonfire.llm;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Deque;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * V1.3 录制 + 回放的单测：同一组请求在回放时逐位还原（含失败调用），
 * 提示词变化时按 {@code kind|step} 退化匹配，缺失则 {@code LLM-005}。
 */
class LlmRecordingReplayTest {

    /** 内存桩：按队列依次返回内容或抛错。 */
    private static final class StubClient implements LlmClient {
        final Deque<Object> queue = new ArrayDeque<Object>();
        int calls = 0;

        @Override
        public boolean available() {
            return true;
        }

        @Override
        public LlmReply complete(LlmRequest req) throws LlmException {
            calls++;
            Object next = queue.isEmpty() ? "{}" : queue.pollFirst();
            if (next instanceof LlmException) {
                throw (LlmException) next;
            }
            return new LlmReply(String.valueOf(next), "stub-model", 5L, 3, 4);
        }
    }

    @Test
    @DisplayName("录制后回放：内容、失败码、消耗顺序一致")
    void recordThenReplay(@TempDir Path tmp) throws Exception {
        Path file = tmp.resolve("llm").resolve("calls.jsonl");
        StubClient stub = new StubClient();
        stub.queue.add("A");
        stub.queue.add(new LlmException("LLM-004", "timeout"));
        stub.queue.add("C");
        LlmClient recording = new RecordingLlmClient(stub, new LlmCallRecorder(file));

        assertEquals("A", recording.complete(LlmRequest.of("advice", 10, "s", "u1")).content);
        LlmException failed = assertThrows(LlmException.class,
                () -> recording.complete(LlmRequest.of("advice", 20, "s", "u2")));
        assertEquals("LLM-004", failed.code());
        assertEquals("C", recording.complete(LlmRequest.of("commander", 30, "s", "u3")).content);
        assertEquals(3, LlmCallRecorder.readAll(file).size());

        ReplayLlmClient replay = ReplayLlmClient.load(file);
        assertEquals(3, replay.recordedCount());
        assertEquals("A", replay.complete(LlmRequest.of("advice", 10, "s", "u1")).content);
        LlmException replayedFail = assertThrows(LlmException.class,
                () -> replay.complete(LlmRequest.of("advice", 20, "s", "u2")));
        assertEquals("LLM-004", replayedFail.code());
        assertEquals("C", replay.complete(LlmRequest.of("commander", 30, "s", "u3")).content);
        assertEquals(0, stub.calls - 3, "回放不得再调用被包装的客户端");
    }

    @Test
    @DisplayName("同一 kind|step 重复调用：按录制顺序逐条消费；超出后 LLM-005")
    void repeatedStepAndMissing(@TempDir Path tmp) throws Exception {
        Path file = tmp.resolve("calls.jsonl");
        StubClient stub = new StubClient();
        stub.queue.add("v1");
        stub.queue.add("v2");
        LlmClient recording = new RecordingLlmClient(stub, new LlmCallRecorder(file));
        assertEquals("v1", recording.complete(LlmRequest.of("advice", 5, "s", "u")).content);
        assertEquals("v2", recording.complete(LlmRequest.of("advice", 5, "s", "u")).content);

        ReplayLlmClient replay = ReplayLlmClient.load(file);
        assertEquals("v1", replay.complete(LlmRequest.of("advice", 5, "s", "u")).content);
        assertEquals("v2", replay.complete(LlmRequest.of("advice", 5, "s", "u")).content);
        LlmException e = assertThrows(LlmException.class,
                () -> replay.complete(LlmRequest.of("advice", 5, "s", "u")));
        assertEquals("LLM-005", e.code());
    }

    @Test
    @DisplayName("提示词有微小变化（hash 不同）：按 kind|step 退化命中")
    void fallbackByKindStep(@TempDir Path tmp) throws Exception {
        Path file = tmp.resolve("calls.jsonl");
        StubClient stub = new StubClient();
        stub.queue.add("recorded");
        new RecordingLlmClient(stub, new LlmCallRecorder(file)).complete(LlmRequest.of("advice", 8, "s", "u"));

        ReplayLlmClient replay = ReplayLlmClient.load(file);
        LlmReply r = replay.complete(LlmRequest.of("advice", 8, "s", "u-with-timestamp-1"));
        assertEquals("recorded", r.content);
        assertTrue(replay.describe().contains("replay"));
    }

    @Test
    @DisplayName("文件不存在：空回放，任何调用 LLM-005；录制器自动建目录")
    void emptyReplay(@TempDir Path tmp) throws Exception {
        ReplayLlmClient empty = ReplayLlmClient.load(tmp.resolve("nope.jsonl"));
        assertEquals(0, empty.recordedCount());
        assertEquals("LLM-005", assertThrows(LlmException.class,
                () -> empty.complete(LlmRequest.of("advice", 1, "s", "u"))).code());

        Path nested = tmp.resolve("a").resolve("b").resolve("calls.jsonl");
        new RecordingLlmClient(new StubClient(), new LlmCallRecorder(nested))
                .complete(LlmRequest.of("x", 1, "s", "u"));
        assertEquals(1, LlmCallRecorder.readAll(nested).size());
    }
}