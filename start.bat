@echo off
cd /d %~dp0
REM ============================================================
REM  火灾逃生仿真系统 - 一键启动（BIM 办公楼模型）
REM  正确启动类: sim.app.fireescape.FireEscapeHttpServer
REM  （com.masonfire.server.SimHttpServer 不服务 /ifc_output，
REM    会导致前端加载 building.glb 失败、楼体出不来，勿用）
REM  classpath 三件套（缺一不可）:
REM    mason\target\classes        -> 应用类(sim.app.fireescape.*)
REM    mason\target\mason-20.jar   -> MASON 核心引擎(sim.engine.*)
REM    mason\target\dependency\*   -> 外部依赖(jackson/j3d/... )
REM  默认会加载 ./ifc_output/voxel_grid.voxel + building.glb (一号办公楼 BIM)
REM ============================================================
java -cp "mason\target\classes;mason\target\mason-20.jar;mason\target\dependency\*" sim.app.fireescape.FireEscapeHttpServer --no-browser --port 8088
pause
