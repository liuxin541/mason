package com.masonfire.core;

/**
 * PRD-PROD v2.6 FR-04「发散判据（SIM-001 统一定义，火焰与烟气共用）」。
 *
 * <p>V1.2：本判据属内核级仿真约束（火焰与烟气共用、由 SimEngine 捕获并终止仿真），
 * 不属火灾领域知识，故 2026-12 从 com.masonfire.fire 迁入 com.masonfire.core。
 * 领域模型（DefaultFireModel / DefaultSmokeModel）调用它属于合法的「领域 → 内核」方向。
 *
 * <p>任一步出现下列任一情况即判定发散，由 SimEngine 终止仿真、保存现场、
 * 输出 manifest 与日志：
 * <ol>
 *   <li>浓度或 fireIntensity 出现 NaN / Inf / 负值；</li>
 *   <li>smoke(c) &gt; SMOKE_MAX 或 fireIntensity(c) &gt; 1.0；</li>
 *   <li>单步 |smoke_new − smoke| &gt; SMOKE_MAX / 10；</li>
 *   <li>全场有限值校验失败。</li>
 * </ol>
 */
public final class DivergenceGuard {

    private DivergenceGuard() {
    }

    /** 携带 SIM-001 的终止异常；SimEngine 捕获后写 aborted manifest。 */
    public static class DivergenceException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public DivergenceException(String message) {
            super("SIM-001 " + message);
        }
    }

    public static void checkFire(float[] intensity) {
        for (int i = 0; i < intensity.length; i++) {
            float v = intensity[i];
            if (Float.isNaN(v) || Float.isInfinite(v) || v < 0f) {
                throw new DivergenceException("fireIntensity non-finite/negative at cell " + i + ": " + v);
            }
            if (v > 1.0f) {
                throw new DivergenceException("fireIntensity > 1.0 at cell " + i + ": " + v);
            }
        }
    }

    /** 全场同步更新后调用：oldField 为更新前、newField 为更新后。 */
    public static void checkSmoke(double[] oldField, double[] newField, double smokeMax) {
        double maxDelta = smokeMax / 10.0;
        boolean allFinite = true;
        for (int i = 0; i < newField.length; i++) {
            double v = newField[i];
            // 判据 1：NaN / Inf / 负值
            if (Double.isNaN(v) || Double.isInfinite(v) || v < 0.0) {
                throw new DivergenceException("smoke non-finite/negative at cell " + i + ": " + v);
            }
            // 判据 2：超过 SMOKE_MAX
            if (v > smokeMax) {
                throw new DivergenceException("smoke > SMOKE_MAX at cell " + i + ": " + v);
            }
            // 判据 3：单步跃变过大
            if (oldField != null && Math.abs(v - oldField[i]) > maxDelta) {
                throw new DivergenceException("smoke single-step explosion at cell " + i
                        + ": " + oldField[i] + " -> " + v);
            }
            if (!(v <= Double.MAX_VALUE)) {
                allFinite = false;
            }
        }
        // 判据 4：全场有限值校验
        if (!allFinite) {
            throw new DivergenceException("field-wide finite check failed");
        }
    }
}
