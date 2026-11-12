package com.masonfire.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.masonfire.TestFixtures;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** FR-06 / §7.1，TC-CT-007~010、TC-CT-035、TC-CT-038/039 等。 */
class ConfigLoaderTest {

    private final ObjectMapper mapper = new ObjectMapper();

    private ObjectNode tree() throws Exception {
        return (ObjectNode) mapper.readTree(TestFixtures.minimalJson());
    }

    private ScenarioConfig load(ObjectNode node) throws Exception {
        return new ConfigLoader().load(mapper.writeValueAsBytes(node), "test");
    }

    private ConfigException expectFailure(ObjectNode node, String code) throws Exception {
        ConfigException e = assertThrows(ConfigException.class, () -> load(node));
        assertEquals(code, e.code());
        return e;
    }

    @Test
    @DisplayName("TC-CT-007 / AC-06-01 最小配置可启动，缺省值按 §7.1 补齐")
    void minimalConfigLoads() throws Exception {
        ScenarioConfig c = load(tree());
        assertEquals("test", c.scenarioId);
        assertEquals(10, c.grid.nx.intValue());
        assertEquals(0.5, c.grid.cellSizeM);
        assertEquals("simplified-v1", c.smoke.model);
        assertEquals(0.2, c.smoke.diffusionCoeff);
        assertEquals(0.001, c.smoke.decayRate);
        assertEquals(0.5, c.fire.fireBlockThreshold);
        assertEquals(100, c.simulation.maxSteps);
        assertEquals(1200.0, c.simulation.maxTime);
        assertNotNull(c.configHash);
        assertNotNull(c.inputHash);
        assertEquals(64, c.configHash.length());
    }

    @Test
    @DisplayName("TC-CT-008 / AC-06-02 缺必填字段返回 CFG-001 并给出字段路径")
    void missingRequiredFieldReportsPath() throws Exception {
        ObjectNode root = tree();
        root.remove("outputs");
        ConfigException e = expectFailure(root, "CFG-001");
        assertTrue(e.path().contains("outputs"), "path=" + e.path());
        assertTrue(e.render().contains("CFG-001"));
    }

    @Test
    @DisplayName("TC-CT-008 嵌套缺字段给出全限定路径 $.simulation.maxSteps")
    void missingNestedFieldReportsFullPath() throws Exception {
        ObjectNode root = tree();
        ((ObjectNode) root.get("simulation")).remove("maxSteps");
        ConfigException e = expectFailure(root, "CFG-001");
        assertTrue(e.path().contains("simulation"), "path=" + e.path());
        assertTrue(e.getMessage().contains("maxSteps"), e.getMessage());
    }

    @Test
    @DisplayName("TC-CT-009 / AC-06-03 同配置哈希一致，键顺序/缩进不影响哈希")
    void sameConfigSameHash() throws Exception {
        ScenarioConfig a = new ConfigLoader().load(TestFixtures.minimalJson().getBytes(StandardCharsets.UTF_8), "a");
        String reordered = "{\"outputs\":{\"metrics\":[]},\"simulation\":{\"timeStep\":0.1,\"maxTime\":1200.0,\"maxSteps\":100},"
                + "\"exits\":[{\"cells\":[[9,5]],\"width\":1.0,\"exitId\":\"e1\"}],"
                + "\"agents\":{\"spawnMode\":\"random\",\"moduleId\":\"m\",\"seed\":7,\"count\":5},"
                + "\"grid\":{\"cellSizeM\":0.5,\"ny\":10,\"nx\":10},"
                + "\"building\":{\"gridMax\":[500,500],\"origin\":[0,0,0],\"bimFormat\":\"json-geometry-v1\"},"
                + "\"schemaVersion\":\"1.0.0\",\"scenarioId\":\"test\"}";
        ScenarioConfig b = new ConfigLoader().load(reordered.getBytes(StandardCharsets.UTF_8), "b");
        assertEquals(a.configHash, b.configHash);
        assertEquals(a.inputHash, b.inputHash);
    }

    @Test
    @DisplayName("TC-CT-010 / AC-06-04 schemaVersion 主版本不兼容返回 CFG-003")
    void incompatibleMajorVersion() throws Exception {
        ObjectNode root = tree();
        root.put("schemaVersion", "2.0.0");
        ConfigException e = expectFailure(root, "CFG-003");
        assertTrue(e.path().contains("schemaVersion"));
    }

    @Test
    @DisplayName("FR-06 次版本差异只警告、不拒绝启动")
    void minorVersionWarning() throws Exception {
        ObjectNode root = tree();
        root.put("schemaVersion", "1.2.0");
        ConfigLoader loader = new ConfigLoader();
        loader.load(mapper.writeValueAsBytes(root), "test");
        assertTrue(loader.warnings().size() > 0);
        assertTrue(loader.warnings().get(0).contains("minor"));
    }

    @Test
    @DisplayName("TC-CT-035 / AC-07-39 耦合双阈值非法返回 CFG-008")
    void coupledThresholds() throws Exception {
        ObjectNode root = tree();
        ObjectNode behavior = mapper.createObjectNode();
        behavior.put("smokeAvoidThreshold", 900);
        behavior.put("smokeBlockThreshold", 800);
        root.set("behavior", behavior);
        ConfigException e = expectFailure(root, "CFG-008");
        assertTrue(e.path().contains("smokeBlockThreshold"));
    }

    @Test
    @DisplayName("TC-CT-038 未知字段被 additionalProperties:false 拒绝（CFG-001）")
    void unknownFieldRejected() throws Exception {
        ObjectNode root = tree();
        root.put("unexpectedField", 1);
        expectFailure(root, "CFG-001");
    }

    @Test
    @DisplayName("TC-CT-039 非法枚举返回 CFG-001")
    void illegalEnumRejected() throws Exception {
        ObjectNode root = tree();
        ((ObjectNode) root.get("building")).put("bimFormat", "revit-native");
        expectFailure(root, "CFG-001");
    }

    @Test
    @DisplayName("CFG-002 配置文件不存在/不可读")
    void missingFile() {
        ConfigException e = assertThrows(ConfigException.class,
                () -> new ConfigLoader().load(Paths.get("no-such-config-xyz.json")));
        assertEquals("CFG-002", e.code());
    }

    @Test
    @DisplayName("CFG-008 dt > 1/(4D+λ) 拒绝启动（FR-04 稳定性）")
    void unstableTimeStep() throws Exception {
        ObjectNode root = tree();
        ((ObjectNode) root.get("simulation")).put("timeStep", 1.0);
        ((ObjectNode) root.get("simulation")).put("maxTime", 3600.0);
        ObjectNode smoke = mapper.createObjectNode();
        smoke.put("model", "simplified-v1");
        smoke.put("diffusionCoeff", 1.0); // bound = 1/(4+0.001) ≈ 0.25
        root.set("smoke", smoke);
        ConfigException e = expectFailure(root, "CFG-008");
        assertTrue(e.getMessage().contains("stability"));
    }

    @Test
    @DisplayName("AC-01-06 / CFG-008 gridMax 超 500×500 硬上限")
    void gridMaxHardLimit() throws Exception {
        ObjectNode root = tree();
        ((ObjectNode) root.get("building")).set("gridMax", mapper.readTree("[501, 100]"));
        expectFailure(root, "CFG-008");
    }

    @Test
    @DisplayName("CFG-011 出口数超过 simulation.maxExits")
    void tooManyExits() throws Exception {
        ObjectNode root = tree();
        ((ObjectNode) root.get("simulation")).put("maxExits", 1);
        JsonNode exits = mapper.readTree("[{\"exitId\":\"e1\",\"width\":1,\"cells\":[[9,5]]},"
                + "{\"exitId\":\"e2\",\"width\":1,\"cells\":[[0,5]]}]");
        root.set("exits", exits);
        expectFailure(root, "CFG-011");
    }

    @Test
    @DisplayName("AC-07-32 / CFG-001 explicit 模式 spawnCells 长度必须等于 count")
    void explicitSpawnCellsMismatch() throws Exception {
        ObjectNode root = tree();
        ((ObjectNode) root.get("agents")).put("spawnMode", "explicit");
        ((ObjectNode) root.get("agents")).set("spawnCells", mapper.readTree("[[1,1]]"));
        expectFailure(root, "CFG-001");
    }

    @Test
    @DisplayName("AC-06-05 非法 JSON 返回 CFG-001")
    void malformedJson() {
        ConfigException e = assertThrows(ConfigException.class,
                () -> new ConfigLoader().load("{not json".getBytes(StandardCharsets.UTF_8), "x"));
        assertEquals("CFG-001", e.code());
    }

    @Test
    @DisplayName("§15 三个 M1 场景配置全部通过 Schema + 语义校验")
    void allM1ScenariosValid() throws Exception {
        ConfigLoader loader = new ConfigLoader();
        for (String name : new String[]{"m1-smoke-basic.json", "m1-no-fire.json", "m1-edge.json"}) {
            Path p = TestFixtures.scenario(name);
            ScenarioConfig c = loader.load(p);
            assertEquals(name.replace(".json", ""), c.scenarioId);
            assertTrue(c.grid.nx > 0 && c.grid.ny > 0);
        }
    }
}
