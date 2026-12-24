package com.masonfire.llm;

/**
 * 录制装饰器（V1.3）：把每次真实调用（成功/失败）追加写入 jsonl，再原样返回/抛出。
 *
 * <p>写法上把录制放在最外层：只要经过它，就一定有对应记录，回放才有据可依。
 */
public final class RecordingLlmClient implements LlmClient {

    private final LlmClient delegate;
    private final LlmCallRecorder recorder;

    public RecordingLlmClient(LlmClient delegate, LlmCallRecorder recorder) {
        this.delegate = delegate;
        this.recorder = recorder;
    }

    @Override
    public boolean available() {
        return delegate.available();
    }

    @Override
    public String describe() {
        return delegate.describe() + " +record";
    }

    @Override
    public LlmReply complete(LlmRequest req) throws LlmException {
        long t0 = System.nanoTime();
        try {
            LlmReply reply = delegate.complete(req);
            recorder.recordSuccess(req, reply);
            return reply;
        } catch (LlmException e) {
            recorder.recordFailure(req, e, (System.nanoTime() - t0) / 1_000_000L);
            throw e;
        }
    }
}