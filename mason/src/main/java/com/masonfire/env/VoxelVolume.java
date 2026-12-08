package com.masonfire.env;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Python BIM 管线产物 {@code voxel_grid.voxel} 的<b>唯一</b>读取器（environment-v1）。
 *
 * <p>此前只有 {@code sim.app.fireescape.FireEscape#loadFromVoxel} 用 RandomAccessFile 解析，
 * 前端与新引擎都拿不到 3D 占据信息。阶段 2 把体素做成独立环境构件后，解析逻辑收敛到本类，
 * Voxel / Procedural 两个 provider 与阶段 4 的可通行性 diff 都复用同一份数据。
 *
 * <p>格式（小端，与 Python run.py 一致）：
 * <pre>
 *   magic[5]="VOXEL" | version:int16 | width:int32 | height:int32 | depth:int32
 *   voxel_size:float32 | reserved[9] | data[width*height*depth]:uint8
 *   index = (z * height + y) * width + x
 * </pre>
 * 类型常量与 {@code sim.app.fireescape.FireEscape} 保持一致；隔离在 env 包内，
 * 避免新引擎反向依赖老的 MASON SimState 类。
 */
public final class VoxelVolume {

    public static final int TYPE_EMPTY = 0;
    public static final int TYPE_WALL = 1;
    public static final int TYPE_FUEL = 2;
    public static final int TYPE_DOOR = 3;
    public static final int TYPE_EXIT = 4;
    public static final int TYPE_STAIR = 5;
    public static final int TYPE_COLUMN = 6;
    public static final int TYPE_WINDOW = 7;

    private static final int HEADER_BYTES = 32;

    public final int width;
    public final int height;
    public final int depth;
    public final double voxelSize;
    public final byte[] data;

    private VoxelVolume(int width, int height, int depth, double voxelSize, byte[] data) {
        this.width = width;
        this.height = height;
        this.depth = depth;
        this.voxelSize = voxelSize;
        this.data = data;
    }

    /** 文件不存在 / 头不合法时返回 null，让调用方走降级路径（服务不因此崩溃）。 */
    public static VoxelVolume read(Path file) throws IOException {
        if (file == null || !Files.isRegularFile(file)) {
            return null;
        }
        byte[] raw = Files.readAllBytes(file);
        if (raw.length < HEADER_BYTES) {
            return null;
        }
        ByteBuffer bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
        byte[] magic = new byte[5];
        bb.get(magic);
        if (!"VOXEL".equals(new String(magic, java.nio.charset.StandardCharsets.US_ASCII))) {
            return null;
        }
        bb.getShort();                       // version
        int w = bb.getInt();
        int h = bb.getInt();
        int d = bb.getInt();
        double vs = bb.getFloat();
        bb.position(HEADER_BYTES);           // 跳过 reserved[9]
        long need = (long) w * h * d;
        if (w <= 0 || h <= 0 || d <= 0 || need > Integer.MAX_VALUE
                || raw.length - HEADER_BYTES < need) {
            return null;
        }
        byte[] data = new byte[(int) need];
        System.arraycopy(raw, HEADER_BYTES, data, 0, data.length);
        return new VoxelVolume(w, h, d, vs > 0.0 ? vs : 0.25, data);
    }

    /** 测试与程序化环境生成用的写入器（与 read 严格对称）。 */
    public static void write(Path file, int w, int h, int d, double voxelSize, byte[] cells) throws IOException {
        if (cells.length != w * h * d) {
            throw new IllegalArgumentException("voxel data size mismatch");
        }
        ByteBuffer bb = ByteBuffer.allocate(HEADER_BYTES + cells.length).order(ByteOrder.LITTLE_ENDIAN);
        bb.put("VOXEL".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        bb.putShort((short) 1);
        bb.putInt(w).putInt(h).putInt(d);
        bb.putFloat((float) voxelSize);
        bb.position(HEADER_BYTES);
        bb.put(cells);
        Files.write(file, bb.array());
    }

    public int index(int x, int y, int z) {
        return (z * height + y) * width + x;
    }

    public int typeAt(int x, int y, int z) {
        if (x < 0 || y < 0 || z < 0 || x >= width || y >= height || z >= depth) {
            return TYPE_WALL;  // 越界视作实体，避免边界外被当成可通行
        }
        return data[index(x, y, z)] & 0xFF;
    }

    /** 人员不可通行的体素类型（与 FireEscape#isEnclosureBarrier 口径一致）。 */
    public static boolean isBlocking(int type) {
        return type == TYPE_WALL || type == TYPE_COLUMN || type == TYPE_WINDOW;
    }

    /** 取某一 z 层的 2D 可通行位图，索引 {@code y * width + x}。 */
    public boolean[] passableSlice(int z) {
        boolean[] out = new boolean[width * height];
        int zz = Math.max(0, Math.min(depth - 1, z));
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                out[y * width + x] = !isBlocking(typeAt(x, y, zz));
            }
        }
        return out;
    }

    /**
     * 人员脚层 z 索引：优先第一块楼板上方 2 个体素（楼板通常 2 体素厚），
     * 没有楼板信息时取 depth/4，保证纯体素文件也能给出一个稳定的平面切片。
     */
    public int groundSlice(java.util.List<Integer> floorSlabs) {
        if (floorSlabs != null && !floorSlabs.isEmpty()) {
            return Math.min(depth - 1, Math.max(0, floorSlabs.get(0).intValue() + 2));
        }
        return Math.min(depth - 1, depth / 4);
    }
}
