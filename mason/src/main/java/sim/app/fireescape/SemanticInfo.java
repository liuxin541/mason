package sim.app.fireescape;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class SemanticInfo {
    public int floorCount;
    public List<Integer> floorSlabs = new ArrayList<>();
    public List<int[]> stairPositions = new ArrayList<>();

    // Metadata fields aligned with Python semantic_info.json (authoritative BIM source).
    public boolean hasVoxelSize = false;
    public double voxelSize = 0.5;
    public boolean hasOriginOffset = false;
    public double[] originOffset = {0.0, 0.0, 0.0};
    public boolean hasGridDims = false;
    public int[] gridDims = {0, 0, 0};

    public static SemanticInfo loadFromJson(String filePath) throws IOException {
        String content = new String(Files.readAllBytes(Paths.get(filePath)));
        SemanticInfo info = new SemanticInfo();

        // floors
        Pattern floorPattern = Pattern.compile("\"floors\"\\s*:\\s*(\\d+)");
        Matcher fm = floorPattern.matcher(content);
        if (fm.find()) {
            info.floorCount = Integer.parseInt(fm.group(1));
        }

        // floor_slabs (z indices). Used directly if emitted by run.py; otherwise auto-detected in Java.
        Pattern slabPattern = Pattern.compile("\"floor_slabs\"\\s*:\\s*\\[([^\\]]*)\\]");
        Matcher sm = slabPattern.matcher(content);
        if (sm.find()) {
            String[] nums = sm.group(1).split(",");
            for (String num : nums) {
                num = num.trim();
                if (!num.isEmpty()) {
                    info.floorSlabs.add(Integer.parseInt(num));
                }
            }
        }

        // stair_positions as [x,y]. Note floor_slabs arrays like [a,b,c] are NOT matched because
        // inner substrings like [a,b] are not contiguous (comma after b, not ']'); origin_offset /
        // grid_dims / building_bbox_world contain negatives or decimals and do not match \\d+ either.
        Pattern stairPattern = Pattern.compile("\\[(\\d+),(\\d+)\\]");
        Matcher stm = stairPattern.matcher(content);
        while (stm.find()) {
            int x = Integer.parseInt(stm.group(1));
            int y = Integer.parseInt(stm.group(2));
            info.stairPositions.add(new int[]{x, y});
        }

        // voxel_size (physical voxel size; grid_dims * voxel_size == building bbox).
        Pattern vsPattern = Pattern.compile("\"voxel_size\"\\s*:\\s*([0-9.]+)");
        Matcher vsm = vsPattern.matcher(content);
        if (vsm.find()) {
            info.hasVoxelSize = true;
            info.voxelSize = Double.parseDouble(vsm.group(1));
        }

        // origin_offset (building min world coord; used to align glTF in frontend).
        Pattern offPattern = Pattern.compile("\"origin_offset\"\\s*:\\s*\\[([^\\]]*)\\]");
        Matcher om = offPattern.matcher(content);
        if (om.find()) {
            String[] nums = om.group(1).split(",");
            if (nums.length >= 3) {
                info.hasOriginOffset = true;
                info.originOffset[0] = Double.parseDouble(nums[0].trim());
                info.originOffset[1] = Double.parseDouble(nums[1].trim());
                info.originOffset[2] = Double.parseDouble(nums[2].trim());
            }
        }

        // grid_dims [width, height, depth].
        Pattern gdPattern = Pattern.compile("\"grid_dims\"\\s*:\\s*\\[([^\\]]*)\\]");
        Matcher gdm = gdPattern.matcher(content);
        if (gdm.find()) {
            String[] nums = gdm.group(1).split(",");
            if (nums.length >= 3) {
                info.hasGridDims = true;
                info.gridDims[0] = Integer.parseInt(nums[0].trim());
                info.gridDims[1] = Integer.parseInt(nums[1].trim());
                info.gridDims[2] = Integer.parseInt(nums[2].trim());
            }
        }

        return info;
    }
}
