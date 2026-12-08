package com.masonfire.env;

import com.masonfire.config.ConfigException;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 阶段 4「可通行 cell 集合 diff」门禁。
 *
 * <p>三套环境后端（IFC / 体素 / 程序化）各自独立生成拓扑，时间一长必然漂移：
 * Python 管线改了 voxel_size、IFC 提取换了楼层、程序化改了墙合并规则，
 * 都会让前端画出与仿真不一致的楼。本类把各 provider 的可通行集合归一化到同一张
 * {@code nx × ny} 仿真网格后求差，供 JUnit 测试与 CI 报告消费。
 *
 * <p>口径固定：{@code mismatchRate = (|A\\B| + |B\\A|) / |A∪B|}，{@code jaccard = |A∩B| / |A∪B|}。
 * 相同网格派生的后端必须严格为 0；跨分辨率（0.25 体素 ↔ 0.5 cell）允许按阈值报告。
 */
public final class PassabilityDiff {

    private static final int SAMPLE_LIMIT = 20;

    private PassabilityDiff() {
    }

    public static final class Report {
        public final String nameA;
        public final String nameB;
        public final int nx;
        public final int ny;
        public final int onlyA;
        public final int onlyB;
        public final int both;
        public final int union;
        public final double mismatchRate;
        public final double jaccard;
        public final int[] sampleOnlyA;
        public final int[] sampleOnlyB;

        Report(String nameA, String nameB, int nx, int ny,
               int onlyA, int onlyB, int both, int union,
               int[] sampleOnlyA, int[] sampleOnlyB) {
            this.nameA = nameA;
            this.nameB = nameB;
            this.nx = nx;
            this.ny = ny;
            this.onlyA = onlyA;
            this.onlyB = onlyB;
            this.both = both;
            this.union = union;
            this.mismatchRate = union == 0 ? 0.0 : (double) (onlyA + onlyB) / union;
            this.jaccard = union == 0 ? 1.0 : (double) both / union;
            this.sampleOnlyA = sampleOnlyA;
            this.sampleOnlyB = sampleOnlyB;
        }

        /** 可直接写进 CI 产物的文本报告。 */
        public String text() {
            StringBuilder sb = new StringBuilder();
            sb.append("environment passability diff\n");
            sb.append("  grid       : ").append(nx).append("x").append(ny).append('\n');
            sb.append("  A          : ").append(nameA).append('\n');
            sb.append("  B          : ").append(nameB).append('\n');
            sb.append("  common     : ").append(both).append('\n');
            sb.append("  onlyA      : ").append(onlyA).append('\n');
            sb.append("  onlyB      : ").append(onlyB).append('\n');
            sb.append("  union      : ").append(union).append('\n');
            sb.append(String.format(java.util.Locale.ROOT,
                    "  mismatch   : %.6f%n  jaccard    : %.6f%n", mismatchRate, jaccard));
            sb.append("  sampleOnlyA: ").append(Arrays.toString(sampleOnlyA)).append('\n');
            sb.append("  sampleOnlyB: ").append(Arrays.toString(sampleOnlyB)).append('\n');
            return sb.toString();
        }

        @Override public String toString() {
            return text();
        }
    }

    /** 比较两个已排序、已去重的 cell 索引数组。 */
    public static Report compare(String nameA, int[] cellsA, String nameB, int[] cellsB, int nx, int ny) {
        boolean[] setA = toSet(cellsA, nx, ny);
        boolean[] setB = toSet(cellsB, nx, ny);
        int onlyA = 0, onlyB = 0, both = 0;
        List<Integer> sampleA = new ArrayList<Integer>();
        List<Integer> sampleB = new ArrayList<Integer>();
        for (int i = 0; i < setA.length; i++) {
            if (setA[i] && setB[i]) {
                both++;
            } else if (setA[i]) {
                onlyA++;
                if (sampleA.size() < SAMPLE_LIMIT) sampleA.add(i);
            } else if (setB[i]) {
                onlyB++;
                if (sampleB.size() < SAMPLE_LIMIT) sampleB.add(i);
            }
        }
        return new Report(nameA, nameB, nx, ny, onlyA, onlyB, both, both + onlyA + onlyB,
                toArray(sampleA), toArray(sampleB));
    }

    /** 一步比较两个环境构件（CLI / JUnit / CI 入口）。 */
    public static Report compareProviders(EnvironmentInput in, String idA, String idB) throws ConfigException {
        int nx = Math.max(1, in.nx());
        int ny = Math.max(1, in.ny());
        return compare(idA, EnvironmentRegistry.passableCells(idA, in),
                idB, EnvironmentRegistry.passableCells(idB, in), nx, ny);
    }

    private static boolean[] toSet(int[] cells, int nx, int ny) {
        boolean[] out = new boolean[Math.max(1, nx * ny)];
        if (cells == null) return out;
        for (int idx : cells) {
            if (idx >= 0 && idx < out.length) out[idx] = true;
        }
        return out;
    }

    private static int[] toArray(List<Integer> xs) {
        int[] out = new int[xs.size()];
        for (int i = 0; i < out.length; i++) out[i] = xs.get(i).intValue();
        return out;
    }
}
