package sim.app.fireescape;

import com.masonfire.llm.digest.DigestSource;
import com.masonfire.llm.digest.StateDigest;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 老引擎（MASON / {@code sim.app.fireescape}）的局面摘要适配器（V1.3 通用化）。
 *
 * <p>为什么需要它：前端 {@code fireescape.html} 是老引擎（8088）与新引擎 SimEngine（8089）共用的
 * **通用页面**；AI 能力只挂在新引擎会让默认 {@code start.bat}（老引擎）下的 AI 页签失效。
 * 老引擎没有 {@code SimContext}，这里把 3D 体素模型的真实状态即时快照成统一的
 * {@link StateDigest}（{@code moduleId="legacy-mason"} 标明来源），供同一个 {@code AnalystService}
 * 分析与展示。
 *
 * <p>口径边界（能取到的就是这些，取不到的**不编造**，填 0 / 空 / -1）：
 * <ul>
 *   <li>人口（总/在场/已撤离/失能）取模型计数，真实；</li>
 *   <li>烟气暴露用 {@code Person.getSmokeExposure()}（FED 毒性剂量）的分布，单位与新引擎的 ppm·s 不同，
 *       只作相对量级参考；</li>
 *   <li>出口：取 {@code model.exits} 的坐标并按最近边界给方位 id（{@code exit-north-1} 等）；
 *       老引擎不统计「指派人数 / 各出口通过流量 / 出口宽度」，对应字段填 0 / 1.0，不做估算；</li>
 *   <li>拥堵：按在场人员所在 (x,y) 格聚合，≥3 人记为拥挤格（与新引擎阈值一致）；</li>
 *   <li>干预相关字段（guidance/hold/rescue）老引擎没有，统一空值；趋势按历史快照 ≥10 步比较。</li>
 * </ul>
 */
public final class LegacyDigestSource implements DigestSource {

    public static final String MODULE_ID = "legacy-mason";

    private final FireEscape model;
    private final List<StateDigest> history = new ArrayList<StateDigest>();
    private volatile StateDigest lastGood;

    public LegacyDigestSource(FireEscape model) {
        this.model = model;
    }

    @Override
    public StateDigest latest() {
        try {
            StateDigest d = build();
            if (d != null) {
                lastGood = d;
            }
            return lastGood;
        } catch (RuntimeException e) {
            // 与步进线程并发读写极端情况下退回上一张好卡，分析旁路不得影响仿真
            return lastGood;
        }
    }

    private StateDigest build() {
        FireEscape m = model;
        if (m == null) {
            return null;
        }
        int step = (int) m.schedule.getSteps();
        double time = m.currentTime;
        int total = m.personCount;
        int active = m.getActivePersonCount();
        int escaped = m.getEscapedCount();
        int dead = m.getDeadByFire() + m.getDeadBySmoke();
        boolean terminated = total > 0 && active <= 0;

        // ---- 人员快照：暴露剂量 + 拥堵格（只读遍历，跳过失能与已撤离） ----
        List<Double> doses = new ArrayList<Double>();
        Map<Long, Integer> occ = new HashMap<Long, Integer>();
        Person[] persons = m.persons;
        if (persons != null) {
            for (Person p : persons) {
                if (p == null || !p.alive || p.escaped) {
                    continue;
                }
                doses.add(p.getSmokeExposure());
                long key = (((long) p.getX()) << 32) ^ (p.getY() & 0xffffffffL);
                Integer c = occ.get(key);
                occ.put(key, c == null ? 1 : c + 1);
            }
        }

        double mean = 0, p50 = 0, p90 = 0, max = 0;
        if (!doses.isEmpty()) {
            double[] arr = new double[doses.size()];
            double sum = 0;
            for (int i = 0; i < arr.length; i++) {
                arr[i] = doses.get(i);
                sum += arr[i];
            }
            Arrays.sort(arr);
            mean = sum / arr.length;
            p50 = arr[Math.min(arr.length - 1, (int) Math.floor((arr.length - 1) * 0.5))];
            p90 = arr[Math.min(arr.length - 1, (int) Math.floor((arr.length - 1) * 0.9))];
            max = arr[arr.length - 1];
        }

        int maxOcc = 0;
        int crowded = 0;
        List<StateDigest.HotCell> hot = new ArrayList<StateDigest.HotCell>();
        for (Map.Entry<Long, Integer> e : occ.entrySet()) {
            int c = e.getValue();
            if (c > maxOcc) {
                maxOcc = c;
            }
            if (c >= StateDigest.CROWDED_CELL_THRESHOLD) {
                crowded++;
            }
            int hx = (int) (e.getKey() >> 32);
            int hy = (int) (long) e.getKey();
            hot.add(new StateDigest.HotCell(hx, hy, c));
        }
        Collections.sort(hot, new java.util.Comparator<StateDigest.HotCell>() {
            @Override
            public int compare(StateDigest.HotCell a, StateDigest.HotCell b) {
                return b.count - a.count;
            }
        });
        if (hot.size() > 5) {
            hot = new ArrayList<StateDigest.HotCell>(hot.subList(0, 5));
        }

        // ---- 出口：只给 id 与方位（老引擎没有宽度/指派/流量统计，不估算） ----
        List<StateDigest.ExitStat> exits = new ArrayList<StateDigest.ExitStat>();
        List<int[]> rawExits = m.exits;
        if (rawExits != null) {
            for (int i = 0; i < rawExits.size(); i++) {
                int[] p = rawExits.get(i);
                if (p == null || p.length < 2) {
                    continue;
                }
                String side = sideName(p[0], p[1], m.gridWidth, m.gridHeight);
                exits.add(new StateDigest.ExitStat("exit-" + side + "-" + (i + 1), i, 1.0, 0, 0, 0.0));
            }
        }

        StateDigest.Interventions iv = new StateDigest.Interventions(
                -1, -1, 0.0, -1, 0, 0, 0, 0, -1, -1.0);

        StateDigest.Trends trends = StateDigest.Trends.NONE;
        StateDigest full;
        synchronized (history) {
            StateDigest base = null;
            for (int i = history.size() - 1; i >= 0; i--) {
                StateDigest h = history.get(i);
                if (h.step <= step - 10) {
                    base = h;
                    break;
                }
            }
            if (base != null) {
                trends = new StateDigest.Trends(step - base.step,
                        escaped - base.evacuated, dead - base.incapacitated, 0, 0);
            }
            full = new StateDigest(step, time, 0.5, terminated, MODULE_ID,
                    total, active, escaped, dead, 0, 0.0, 0,
                    mean, p50, p90, max,
                    exits, 10, exits.size(), exits.size(), 0,
                    maxOcc, crowded, hot, iv, trends,
                    Collections.<StateDigest.Event>emptyList());
            if (step > 0 && (history.isEmpty() || history.get(history.size() - 1).step != step)) {
                history.add(full);
                while (history.size() > 60) {
                    history.remove(0);
                }
            }
        }
        return full;
    }

    /** 与服务端出口方位标签同口径：取该格到四条边界的最短距离。 */
    static String sideName(int x, int y, int nx, int ny) {
        if (nx <= 0 || ny <= 0) {
            return "unknown";
        }
        int dl = x;
        int dr = nx - 1 - x;
        int dt = y;
        int db = ny - 1 - y;
        int m = Math.min(Math.min(dl, dr), Math.min(dt, db));
        if (m == dl) {
            return "west";
        }
        if (m == dr) {
            return "east";
        }
        if (m == dt) {
            return "north";
        }
        return "south";
    }
}