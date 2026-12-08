package com.masonfire.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.masonfire.TestFixtures;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 阶段 B / B4：3D 几何增强层端点与 2D 降级（FR-05 降级路径）。 */
class BimGeometryEndpointTest {

    private static final ObjectMapper M = new ObjectMapper();

    @TempDir
    Path tmp;

    private SimHttpServer srv;
    private String base;

    private static Path bimScenario() {
        Path cur = Paths.get(".").toAbsolutePath().normalize();
        for (int i = 0; i <= 3 && cur != null; i++, cur = cur.getParent()) {
            Path p = cur.resolve("scenarios").resolve("bim").resolve("bim-minimal.json");
            if (Files.isRegularFile(p)) {
                return p;
            }
        }
        throw new IllegalStateException("scenarios/bim/bim-minimal.json not found");
    }

    private void startWith(Path config) throws Exception {
        srv = new SimHttpServer();
        srv.port = 0;
        srv.scenariosDir = config.getParent();
        srv.outRoot = tmp.resolve("runs");
        srv.defaultConfig = config;
        srv.start();
        base = "http://127.0.0.1:" + srv.actualPort();
    }

    private JsonNode get(String path) throws Exception {
        HttpClient client = HttpClient.newHttpClient();
        HttpResponse<String> r = client.send(
                HttpRequest.newBuilder(URI.create(base + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, r.statusCode(), path);
        return M.readTree(r.body());
    }

    @AfterEach
    void tearDown() {
        if (srv != null) {
            srv.stop();
        }
    }

    @Test
    @DisplayName("BIM 场景：/bimGeometry 输出 3D 表，/state 仍为单层 2D")
    void bimScenarioExposes3dWithoutChangingSimulationState() throws Exception {
        startWith(bimScenario());

        JsonNode geo = get("/bimGeometry");
        assertTrue(geo.path("available").asBoolean());
        assertEquals("grid2d", geo.path("spatialModel").asText());
        assertEquals("1F", geo.path("storey").asText());
        assertTrue(geo.path("solidCount").asInt() > 0);
        assertTrue(geo.path("solids").size() > 0);
        JsonNode solid = geo.path("solids").get(0);
        assertNotNull(solid);
        assertTrue(solid.path("polygonXY").size() >= 6);
        assertTrue(solid.path("heightM").asDouble() > 0);
        assertTrue(geo.path("fallback").isNull());

        JsonNode state = get("/state");
        assertEquals(1, state.path("depth").asInt(), "仿真状态始终是单层");
        assertNotNull(state.path("fire"));
        assertFalse(state.path("fire").isNull());
    }

    @Test
    @DisplayName("FR-05 降级：内联几何无 3D 表时返回 available:false + fallback 2D，页面照常")
    void inlineScenarioDegradesTo2d() throws Exception {
        startWith(TestFixtures.scenario("m1-smoke-basic.json"));

        JsonNode geo = get("/bimGeometry");
        assertFalse(geo.path("available").asBoolean());
        assertEquals(0, geo.path("solidCount").asInt());
        assertEquals("2D", geo.path("fallback").asText());
        assertTrue(geo.path("solids").isEmpty());
        assertTrue(geo.path("warnings").toString().contains("2D"));

        JsonNode state = get("/state");
        assertEquals(1, state.path("depth").asInt());
        assertNotNull(state.path("persons"));
    }
}
