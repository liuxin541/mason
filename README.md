
# MASON Layout
This GitHub Repository for MASON contains the core MASON project in the mason/ directory and also contains various extensions to MASON in the contrib/ directory. Each extension in contrib/ is a project on its own. More details about MASON and its extensions can be found at the MASON website.

## Website
https://people.cs.gmu.edu/~eclab/projects/mason/



# Build MASON Toolkit

## Build Core MASON Only

Inside the folder mason/mason:

```bash
mvn clean install
```

The output should say:

```[INFO] BUILD SUCCESS```


## Import in Eclipse

1. Clone the project on your local machine, and import the Maven project.

```
File-> Import -> Existing Maven Projects -> Root Directory
```

2. Build and Install on the mason-build project.

```
Run as -> Maven install
```


## Build MASON with 3d

To use MASON in 3D, you must install Java3D. Unfortunately, installing Java3D is not as easy as it once was. You can try [Oracle's older distribution](http://www.oracle.com/technetwork/java/javase/tech/index-jsp-138252.html), but you may have more luck, particularly recent OS X version users, in installing Java3D and JOGL directly from the [jogamp website](http://jogamp.org/). To do this, you'll need to install three [Java3D libraries](http://jogamp.org/deployment/java3d/) (j3dcore.jar, j3dutils.jar, and vecmath.jar), and a few [JOGL libraries](http://jogamp.org/deployment/) (gluegen-rt.jar gluegen-rt-natives-your-platform.jar, joal.jar, joal-all-natives-your-platform.jar, jogl-all.jar, and jogl-natives-your-platform.jar — look in a recent version directory like v2.1.4/jar; the jogamp-current/jar directory often has broken files).

Often the Java3D libraries are buggy and in flux for OS X users, so I've made a collection [here](https://people.cs.gmu.edu/~eclab/projects/mason/j3dlibs.zip) for OS X which seems to work okay. Install these in your system-wide Java library location (on the Mac, it's /Library/Java/Extensions/). For more instructions, see [this posting](http://gouessej.wordpress.com/2012/08/01/java-3d-est-de-retour-java-3d-is-back/). 

---

# 火灾疏散仿真前端（Vue 3 + Vite）

网页前端 `mason/src/main/resources/com/masonfire/server/fireescape.html` 是单文件构建产物，由老引擎
（`sim.app.fireescape.FireEscapeHttpServer`，默认 8088）与新引擎（`com.masonfire.server.SimHttpServer`，
默认 8089）共用。**源码在 `web/src`，不要直接改这个 HTML。**

- 目录：`web/src/`（`components/` Vue 组件、`stores/` 状态与接口、`render2d/` 平面图绘制、`render3d/` three 渲染层、
  `core/MasonDose.ts` 剂量纯计算块）；构建脚本 `web/scripts/emit.mjs`、`web/scripts/cdp-smoke.mjs`、`web/scripts/smoke.ps1`。
- 改前端后：`cd web && npm install`（仅首次）→ `npm run build`。它会先做 `vue-tsc --noEmit` 严格类型检查、Vite 打包并
  内联成单个 `web/dist/fireescape.html`，最后**覆盖** `mason/src/main/resources/com/masonfire/server/fireescape.html`。
  产物要一起提交入库，Maven 离线构建（`mvn -o`）不需要 node。
- 只灰度不覆盖正式页：`npm run build:stage`（产物仅留 `web/dist/fireescape.html`）；调试时用
  `-Dfireescape.webpage=<路径>` 让两引擎加载指定页面（`WebAssets` 已支持）。
- 本地开发：`npm run dev`（5173，代理 `/state` `/command` `/llm` `/components` 等接口到 8089；
  `VITE_ENGINE_URL=http://127.0.0.1:8088` 切老引擎验降级路径）。
- 冒烟（headless Edge + CDP，三引擎）：`pwsh -File web/scripts/smoke.ps1 -Engine new -Port 18201 -CdpPort 9231`
  （`legacy` 18202/9232、`noai` 18203/9233）。
- 契约约定：元素 id/class 与中文文案与迁移前旧页保持一致（e2e 依赖）；`MasonDose` 纯计算块以带 `@license` 的注释
  起止并由 `DoseMathTest` 从产物截出到 node 求值（块的终点锚定在 `globalThis.__masonDoseEnd` 语句），块内不得引用
  DOM / 页面全局变量；`MasonDose` 同时挂到 `globalThis`（压缩不改属性名）。

详细设计见 `docs/spec/llm-layer.md` §3.1（AI 三面板与引擎自适应）与 `docs/spec/runtime-control.md`（指挥干预运行时契约）。