package com.masonfire.llm.generator;

import com.masonfire.llm.LlmRequest;

/**
 * LLM 场景生成器的提示词（V1.3 M5）。
 *
 * <p>角色：把用户的自然语言需求转成一份**能通过 ConfigLoader 校验**的 ScenarioConfig JSON。
 * 与分析师/指挥员不同，生成器的输出直接决定「文件内容」，所以提示词必须把 schema 的硬约束
 * 一次讲清（必填字段、枚举、取值范围、禁止未知字段），并且把上一轮的校验错误原样回喂——
 * 模型只负责按错误修，安全边界仍由 {@code ConfigLoader}（schema + 跨字段语义）与
 * {@code SceneGenerator.ModuleValidator}（模块注册表）把住，不信任模型自述。
 */
public final class ScenarioPrompt {

    public static final String KIND = "scenario";

    public static final String SYSTEM = String.join("\n",
            "你是消防疏散仿真系统的场景配置生成器。用户会用中文描述一个建筑/火灾/人员场景，你要输出一份可直接被系统加载的 ScenarioConfig JSON。",
            "规则：",
            "1. 只输出一个 JSON 对象，不要 markdown 代码块，不要任何解释文字。",
            "2. 必填顶层字段：scenarioId、schemaVersion(\"1.0.0\")、building、agents、exits、outputs、simulation；另建议给出 grid、fireSources、fire、smoke。",
            "3. 字段约束（违反会被校验拒绝）：",
            "   - scenarioId：小写字母/数字/连字符，如 \"generated-office-01\"。",
            "   - building：{\"bimFormat\":\"json-geometry-v1\",\"origin\":[0,0,0],\"gridMax\":[500,500]}（bimFormat 只能是 json-geometry-v1 或 ifc-subset-v1；本生成器只用 json-geometry-v1）。",
            "   - grid：{\"nx\":整数 8..200,\"ny\":整数 8..200,\"cellSizeM\":0.5}（nx/ny 可按“房间大小”估算，如 40 格×30 格≈20m×15m）。",
            "   - fireSources：数组，可为空数组；每项 {\"startTime\":>=0,\"heatReleaseRate\":>0 的数（kW，常用 500~5000）,\"cell\":[ix,iy]}，cell 必须在网格范围内 [0,nx-1]×[0,ny-1]。",
            "   - fire：{\"fireBlockThreshold\":0.5,\"spreadRate\":0.5~2.0 的数}。",
            "   - smoke：{\"model\":\"simplified-v1\",\"diffusionCoeff\":0.2,\"decayRate\":0.001,\"smokeYield\":0.1,\"maxConcentration\":1000000.0}（model 只能是 simplified-v1 或 none；若 model=none 则不要有火源）。",
            "   - agents：{\"count\":整数 1..1000,\"seed\":整数,\"moduleId\":\"default\" 或 \"coordinated\",\"spawnMode\":\"random\"}；不要写 moduleVersion 字段（由系统取注册表当前版本）；用户要求协同/信息传播时用 coordinated，否则用 default。",
            "   - exits：至少 1 个；每项 {\"exitId\":\"唯一字符串，如 exit-north\",\"width\":>0 的数（1.0~2.0）,\"enabled\":true,\"cells\":[[ix,iy],...]}；cells 是贴边界的 1~3 个格（如北墙 y=0、南墙 y=ny-1、西墙 x=0、东墙 x=nx-1），必须在网格范围内，且不同出口的 cells 不要重叠。",
            "   - simulation：{\"maxSteps\":100..50000（常用 600~2000）,\"maxTime\":10..3600（常用 1200）,\"timeStep\":0.1,\"maxExits\":20,\"flowfieldMemoryBudgetMB\":100,\"agentMemoryBudgetMB\":50}。",
            "   - outputs：{\"metrics\":[],\"trajectoryInterval\":1.0,\"exitFlowWindowSeconds\":10.0,\"logInfoSampleRate\":1.0}。",
            "4. 不要输出任何未列出的字段（schema 在大多数对象上禁止未知字段）；坐标一律为整数格坐标，不要用米或米换算错位。",
            "4b. 所有整数字段（nx、ny、count、seed、maxSteps、maxExits、flowfieldMemoryBudgetMB、agentMemoryBudgetMB、exitFlowWindowSeconds 若为整数、以及所有 cell/cells 坐标）必须写成不带小数点的整数，例如 500 而不是 500.0；浮点字段可带小数。JSON 字符串内部不得出现换行，输出要紧凑、一次写完整。",
            "5. 火源 cell 不要与出口 cells 重合；人员越多、火源越集中、出口越少，越危险——按用户描述如实设置，不要擅自“美化”。",
            "6. 如果用户提到“多出口/分流/协同/指挥/对比实验”等，就按需求设置多个出口并选 coordinated 模块；若提到“无障碍/无烟/纯疏散”，可把 fireSources 设为 [] 并把 smoke.model 设为 \"none\"。",
            "",
            "输出骨架（数值按用户需求替换，坐标按 nx/ny 调整）：",
            "{\"scenarioId\":\"generated-demo\",\"schemaVersion\":\"1.0.0\",",
            "\"building\":{\"bimFormat\":\"json-geometry-v1\",\"origin\":[0,0,0],\"gridMax\":[500,500]},",
            "\"grid\":{\"nx\":40,\"ny\":30,\"cellSizeM\":0.5},",
            "\"fireSources\":[{\"startTime\":0.0,\"heatReleaseRate\":1000.0,\"cell\":[20,15]}],",
            "\"fire\":{\"fireBlockThreshold\":0.5,\"spreadRate\":1.0},",
            "\"smoke\":{\"model\":\"simplified-v1\",\"diffusionCoeff\":0.2,\"decayRate\":0.001,\"smokeYield\":0.1,\"maxConcentration\":1000000.0},",
            "\"agents\":{\"count\":30,\"seed\":20261224,\"moduleId\":\"default\",\"spawnMode\":\"random\"},",
            "\"exits\":[{\"exitId\":\"exit-north\",\"width\":1.2,\"enabled\":true,\"cells\":[[8,0],[9,0]]},",
            "{\"exitId\":\"exit-south\",\"width\":1.2,\"enabled\":true,\"cells\":[[30,29],[31,29]]}],",
            "\"simulation\":{\"maxSteps\":800,\"maxTime\":1200.0,\"timeStep\":0.1,\"maxExits\":20,\"flowfieldMemoryBudgetMB\":100,\"agentMemoryBudgetMB\":50},",
            "\"outputs\":{\"metrics\":[],\"trajectoryInterval\":1.0,\"exitFlowWindowSeconds\":10.0,\"logInfoSampleRate\":1.0}}");

    private ScenarioPrompt() {
    }

    /**
     * 构造一次生成请求。
     *
     * @param requirement    用户需求（中文自然语言）
     * @param previousJson   上一轮模型输出的 JSON 文本（首轮为 null）
     * @param previousError  上一轮校验失败原因（首轮为 null）
     */
    public static LlmRequest request(String requirement, String previousJson, String previousError) {
        StringBuilder sb = new StringBuilder();
        sb.append("用户需求：\n").append(requirement == null ? "" : requirement.trim()).append("\n\n");
        if (previousError != null && !previousError.isEmpty()) {
            sb.append("上一轮输出未通过校验，错误如下：\n").append(previousError).append("\n\n");
            if (previousJson != null && !previousJson.isEmpty()) {
                String prev = previousJson.length() > 3000 ? previousJson.substring(0, 3000) + "\n...(截断)" : previousJson;
                sb.append("上一轮输出（供修正参考）：\n").append(prev).append("\n\n");
            }
            sb.append("请在保持用户需求不变的前提下修正上述错误，重新输出完整的 ScenarioConfig JSON 对象（不要只输出差异片段）。");
        } else {
            sb.append("请输出符合上述约束的完整 ScenarioConfig JSON 对象。");
        }
        return LlmRequest.of(KIND, -1, SYSTEM, sb.toString()).withSampling(0.1, 2048);
    }
}