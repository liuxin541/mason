package com.masonfire;

import com.masonfire.config.ConfigLoader;
import com.masonfire.config.ScenarioConfig;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;

/** M1 测试公共夹具：构造符合 §7.1 默认值的配置，或读取冻结 spec / 场景文件。 */
public final class TestFixtures {

    private TestFixtures() {
    }

    /** 最小合法配置（不含火源/出口时由调用方自行补）。 */
    public static ScenarioConfig config(int nx, int ny, double spreadRate, String smokeModel) {
        ScenarioConfig c = new ScenarioConfig();
        c.scenarioId = "test-fixture";
        c.schemaVersion = "1.0.0";

        c.building = new ScenarioConfig.Building();
        c.building.bimFormat = "json-geometry-v1";
        c.building.origin = new double[]{0, 0, 0};
        c.building.gridMax = new int[]{500, 500};

        c.grid = new ScenarioConfig.Grid();
        c.grid.nx = nx;
        c.grid.ny = ny;
        c.grid.cellSizeM = 0.5;

        c.fireSources = new ArrayList<ScenarioConfig.FireSource>();
        c.fire = new ScenarioConfig.Fire();
        c.fire.spreadRate = spreadRate;
        c.fire.fireBlockThreshold = 0.5;

        c.smoke = new ScenarioConfig.Smoke();
        c.smoke.model = smokeModel;

        c.agents = new ScenarioConfig.Agents();
        c.agents.count = 0;
        c.agents.seed = 20261111;
        c.agents.moduleId = "mock";
        c.agents.moduleVersion = "0.1.0";
        c.agents.spawnMode = "random";

        c.exits = new ArrayList<ScenarioConfig.Exit>();
        c.facilities = new ArrayList<ScenarioConfig.Facility>();
        c.rescue = new ScenarioConfig.Rescue();
        c.simulation = new ScenarioConfig.Simulation();
        c.pathing = new ScenarioConfig.Pathing();
        c.behavior = new ScenarioConfig.Behavior();
        c.outputs = new ScenarioConfig.Outputs();

        c.configHash = "0000000000000000";
        c.inputHash = "1111111111111111";
        return c;
    }

    public static ScenarioConfig.FireSource fireSource(int ix, int iy, double hrr, double startTime) {
        ScenarioConfig.FireSource fs = new ScenarioConfig.FireSource();
        fs.cell = new int[]{ix, iy};
        fs.heatReleaseRate = hrr;
        fs.startTime = startTime;
        return fs;
    }

    /** 从 JSON 字符串加载（走完整 Schema 校验路径）。 */
    public static ScenarioConfig fromJson(String json) throws Exception {
        return new ConfigLoader().load(json.getBytes(StandardCharsets.UTF_8), "test");
    }

    /** 定位 scenarios/m1/ 下文件，兼容从 repo 根或 maven 模块目录运行。 */
    public static Path scenario(String name) {
        return scenarioDir("m1", name);
    }

    /** 定位 scenarios/{dir}/ 下文件（bim 等），兼容从 repo 根或 maven 模块目录运行。 */
    public static Path scenarioDir(String dir, String name) {
        Path a = Paths.get("scenarios", dir, name);
        if (Files.isRegularFile(a)) {
            return a;
        }
        Path b = Paths.get("..", "scenarios", dir, name);
        if (Files.isRegularFile(b)) {
            return b;
        }
        throw new IllegalStateException("scenario not found: " + name);
    }

    /** 最小合法 JSON，供 ConfigLoader 测试做字段删改。 */
    public static String minimalJson() {
        return "{\n"
                + "  \"scenarioId\": \"test\",\n"
                + "  \"schemaVersion\": \"1.0.0\",\n"
                + "  \"building\": {\"bimFormat\": \"json-geometry-v1\", \"origin\": [0,0,0], \"gridMax\": [500,500]},\n"
                + "  \"grid\": {\"nx\": 10, \"ny\": 10, \"cellSizeM\": 0.5},\n"
                + "  \"agents\": {\"count\": 5, \"seed\": 7, \"moduleId\": \"m\", \"spawnMode\": \"random\"},\n"
                + "  \"exits\": [{\"exitId\": \"e1\", \"width\": 1.0, \"cells\": [[9,5]]}],\n"
                + "  \"simulation\": {\"maxSteps\": 100, \"maxTime\": 1200.0, \"timeStep\": 0.1},\n"
                + "  \"outputs\": {\"metrics\": []}\n"
                + "}";
    }
}
