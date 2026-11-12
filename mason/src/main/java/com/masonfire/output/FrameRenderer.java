package com.masonfire.output;

import com.masonfire.fire.FireModel;
import com.masonfire.fire.SmokeModel;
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
 * ≥ 60，由 TC-IT-004 自动断言。可视化不可用时核心仿真仍可运行（FR-05 规则 3）。
 */
public final class FrameRenderer {

    /** 火焰色（橙红）与烟气灰，保证 RGB 欧氏距离远大于 60。 */
    private static final int[] FIRE = {255, 72, 0};
    private static final int[] SMOKE = {128, 128, 128};
    private static final int[] FLOOR = {238, 238, 230};
    private static final int[] WALL = {60, 60, 66};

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

    private final Grid2D grid;
    private final int scale;
    private BufferedImage image;

    public FrameRenderer(Grid2D grid) {
        this(grid, 4);
    }

    public FrameRenderer(Grid2D grid, int scale) {
        this.grid = grid;
        this.scale = Math.max(1, scale);
    }

    /**
     * 渲染一帧。分类优先级：火焰 &gt; 烟气 &gt; 地板/墙。
     * 这样即使火源 cell 同时有烟气浓度，两类像素也各自可数。
     */
    public FrameStats render(FireModel fire, SmokeModel smoke, double smokeVisibleThreshold,
                             float fireVisibleThreshold) {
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
                if (fire.intensityAt(i) >= fireVisibleThreshold) {
                    color = FIRE;
                    firePixels += scale * scale;
                    fireSum[0] += FIRE[0] * scale * scale;
                    fireSum[1] += FIRE[1] * scale * scale;
                    fireSum[2] += FIRE[2] * scale * scale;
                } else if (smoke.isEnabled() && smoke.concentrationAt(i) > smokeVisibleThreshold) {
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
