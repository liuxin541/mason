package com.masonfire.output;

import com.masonfire.grid.Grid2D;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * FR-05 / AC-05-01 的 2D 离屏像素渲染与自动断言数据。
 *
 * <p>M1 不做 3D 视图（挂账 V0.2），仅用 JDK 自带的 Java2D 离屏 BufferedImage
 * 渲染一帧：火焰色与烟气灰两类像素数均 &gt; 0，且两类像素平均 RGB 的欧氏距离
 * ≥ 60，由 TC-IT-004 / OutputContractTest 自动断言。可视化不可用时核心仿真仍可运行（FR-05 规则 3）。
 *
 * <p>FR-20 可视化性能自适应：渲染分辨率由 {@link RenderConfig} 控制——质量档位决定基础像素尺度
 * （high=4 / medium=2 / low=1），再乘以像素比得到有效尺度；启用 {@code autoDowngrade} 时，
 * 大网格（cell 数超过阈值）会逐级自动降档。降档只改变渲染分辨率，不读取或写入任何仿真状态，
 * 因此核心仿真与全部指标在任意质量档位下完全一致。
 */
public final class FrameRenderer {

    /** 火焰色（橙红）与烟气灰，保证 RGB 欧氏距离远大于 60。 */
    private static final int[] FIRE = {255, 72, 0};
    private static final int[] SMOKE = {128, 128, 128};
    private static final int[] FLOOR = {238, 238, 230};
    private static final int[] WALL = {60, 60, 66};

    /** FR-20 渲染配置：质量档位 + 像素比 + 大场景自动降档。 */
    public static final class RenderConfig {
        /** 缺省配置：高档位（scale=4），关闭自动降档无关（始终 high），用于未启用可视化的普通运行。 */
        public static final RenderConfig DEFAULT = new RenderConfig("high", 1.0, false, true, 22500, 90000);

        public final String quality;       // high | medium | low
        public final double pixelRatio;     // 作用于基础 scale 的倍数
        public final boolean enabled;       // 是否由可视化配置驱动（仅用于信息记录）
        public final boolean autoDowngrade; // 大场景自动降档
        public final int highMaxCells;      // 超过则 high→medium
        public final int mediumMaxCells;    // 超过则 medium→low

        public RenderConfig(String quality, double pixelRatio, boolean enabled,
                            boolean autoDowngrade, int highMaxCells, int mediumMaxCells) {
            this.quality = quality;
            this.pixelRatio = pixelRatio;
            this.enabled = enabled;
            this.autoDowngrade = autoDowngrade;
            this.highMaxCells = highMaxCells;
            this.mediumMaxCells = mediumMaxCells;
        }

        /** FR-20 规则 1：质量档位 → 基础像素尺度。 */
        public static int baseScale(String quality) {
            if ("medium".equals(quality)) {
                return 2;
            }
            if ("low".equals(quality)) {
                return 1;
            }
            return 4; // high / 默认
        }

        /** FR-20 规则 2：大场景自动降档，仅影响渲染分辨率。 */
        public String appliedQuality(int nx, int ny) {
            if (!autoDowngrade) {
                return quality;
            }
            long cells = (long) nx * ny;
            if (cells > mediumMaxCells) {
                return "low";
            }
            if (cells > highMaxCells) {
                return "medium";
            }
            return quality;
        }

        /** FR-20 规则 1+2：有效尺度 = round(baseScale × pixelRatio)，最小 1。 */
        public int effectiveScale(int nx, int ny) {
            int base = baseScale(appliedQuality(nx, ny));
            int scaled = (int) Math.max(1, Math.round(base * Math.max(0.0, pixelRatio)));
            return Math.max(1, scaled);
        }
    }

    public static final class FrameStats {
        public final int firePixels;
        public final int smokePixels;
        public final double[] meanFireRgb;
        public final double[] meanSmokeRgb;
        public final double rgbDistance;

        FrameStats(int firePixels, int smokePixels, double[] fire, double[] smoke) {
            this.firePixels = firePixels;
            this.smokePixels = smokePixels;
            this.meanFireRgb = fire;
            this.meanSmokeRgb = smoke;
            double dr = fire[0] - smoke[0];
            double dg = fire[1] - smoke[1];
            double db = fire[2] - smoke[2];
            this.rgbDistance = Math.sqrt(dr * dr + dg * dg + db * db);
        }

        /** AC-05-01 判据。 */
        public boolean passesAc0501() {
            return firePixels > 0 && smokePixels > 0 && rgbDistance >= 60.0;
        }
    }

    /**
     * 渲染输入：只取逐 cell 标量场与阈值，不持有任何领域模型（V1.2 内核解耦）。
     *
     * <p>这里刻意用裸数组而不是抽象接口：渲染每帧要按 {@code iy*nx+ix} 顺序扫全场，
     * 数组顺序访问既是最中立的契约，也避免逐 cell 虚调用；再包一层 SPI 只会增加间接成本。
     */
    public static final class FieldInput {
        /** 逐 cell 火焰强度，长度 = {@code grid.size()}。 */
        public final float[] fireIntensity;
        /** 烟气构件是否启用（{@code none} 构件为 false，此时 {@link #smoke} 不参与判定）。 */
        public final boolean smokeEnabled;
        /** 逐 cell 烟气浓度，长度 = {@code grid.size()}；{@code smokeEnabled=false} 时可为 null。 */
        public final double[] smoke;
        /** 火焰可见阈值（沿用 {@code $.fire.fireBlockThreshold}，保持 AC-05-01 判据不变）。 */
        public final float fireVisibleThreshold;

        public FieldInput(float[] fireIntensity, boolean smokeEnabled, double[] smoke,
                          float fireVisibleThreshold) {
            this.fireIntensity = fireIntensity;
            this.smokeEnabled = smokeEnabled;
            this.smoke = smoke;
            this.fireVisibleThreshold = fireVisibleThreshold;
        }
    }

    private final Grid2D grid;
    private final RenderConfig renderCfg;
    private final int scale;
    private final String appliedQuality;
    private BufferedImage image;

    /** 旧构造器：保持 high（scale=4）行为，供既有测试与未启用可视化的运行使用。 */
    public FrameRenderer(Grid2D grid) {
        this(grid, RenderConfig.DEFAULT);
    }

    /** 显式指定尺度（旧接口，固定 high 档位语义）。 */
    public FrameRenderer(Grid2D grid, int scale) {
        this.grid = grid;
        this.renderCfg = RenderConfig.DEFAULT;
        this.scale = Math.max(1, scale);
        this.appliedQuality = "high";
    }

    /** FR-20：按可视化配置决定渲染分辨率与（自动）降档结果。 */
    public FrameRenderer(Grid2D grid, RenderConfig cfg) {
        this.grid = grid;
        this.renderCfg = (cfg == null) ? RenderConfig.DEFAULT : cfg;
        this.scale = this.renderCfg.effectiveScale(grid.nx(), grid.ny());
        this.appliedQuality = this.renderCfg.appliedQuality(grid.nx(), grid.ny());
    }

    /** FR-20：实际生效的质量档位（经自动降档后）。 */
    public String appliedQuality() {
        return appliedQuality;
    }

    /** FR-20：实际生效的像素尺度（基础档位 × 像素比，经自动降档）。 */
    public int scale() {
        return scale;
    }

    public RenderConfig renderConfig() {
        return renderCfg;
    }

    /**
     * 渲染一帧。分类优先级：火焰 &gt; 烟气 &gt; 地板/墙。
     * 这样即使火源 cell 同时有烟气浓度，两类像素也各自可数。
     *
     * @param in                逐 cell 标量场与火焰阈值（{@link FieldInput}）
     * @param smokeVisibleThreshold 烟气可见阈值（沿用既有调用口径，判据不变）
     */
    public FrameStats render(FieldInput in, double smokeVisibleThreshold) {
        int w = grid.nx() * scale;
        int h = grid.ny() * scale;
        image = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        int firePixels = 0;
        int smokePixels = 0;
        double[] fireSum = {0, 0, 0};
        double[] smokeSum = {0, 0, 0};

        for (int iy = 0; iy < grid.ny(); iy++) {
            for (int ix = 0; ix < grid.nx(); ix++) {
                int i = grid.index(ix, iy);
                int[] color;
                if (in.fireIntensity[i] >= in.fireVisibleThreshold) {
                    color = FIRE;
                    firePixels += scale * scale;
                    fireSum[0] += FIRE[0] * scale * scale;
                    fireSum[1] += FIRE[1] * scale * scale;
                    fireSum[2] += FIRE[2] * scale * scale;
                } else if (in.smokeEnabled && in.smoke[i] > smokeVisibleThreshold) {
                    color = SMOKE;
                    smokePixels += scale * scale;
                    smokeSum[0] += SMOKE[0] * scale * scale;
                    smokeSum[1] += SMOKE[1] * scale * scale;
                    smokeSum[2] += SMOKE[2] * scale * scale;
                } else {
                    color = grid.isStaticallyPassable(i) ? FLOOR : WALL;
                }
                int rgb = (color[0] << 16) | (color[1] << 8) | color[2];
                for (int py = 0; py < scale; py++) {
                    for (int px = 0; px < scale; px++) {
                        image.setRGB(ix * scale + px, iy * scale + py, rgb);
                    }
                }
            }
        }
        double[] meanFire = mean(fireSum, firePixels);
        double[] meanSmoke = mean(smokeSum, smokePixels);
        return new FrameStats(firePixels, smokePixels, meanFire, meanSmoke);
    }

    private static double[] mean(double[] sum, int count) {
        if (count == 0) {
            return new double[]{0, 0, 0};
        }
        return new double[]{sum[0] / count, sum[1] / count, sum[2] / count};
    }

    public BufferedImage image() {
        return image;
    }

    public void writePng(Path path) throws IOException {
        if (image == null) {
            throw new IllegalStateException("render() must be called first");
        }
        Files.createDirectories(path.getParent());
        ImageIO.write(image, "png", path.toFile());
    }
}
