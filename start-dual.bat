@echo off
chcp 65001 >nul
cd /d %~dp0

echo ============================================
echo   FireEscape 双引擎启动
echo     老引擎 MASON      http://localhost:8088
echo     新引擎 SimEngine  http://localhost:8089
echo   前端顶部「引擎」按钮可实时切换
echo ============================================

start "MASON-8088" java -cp "mason\target\classes;mason\target\dependency\*" sim.app.fireescape.FireEscapeHttpServer --no-browser --port 8088
start "SimEngine-8089" java -cp "mason\target\classes;mason\target\dependency\*" com.masonfire.server.SimHttpServer --scenarios-dir scenarios\bim --config scenarios\bim\bim-office-1f.json --port 8089

echo 两个服务已分别在新窗口启动。
echo 等待约 10 秒（老引擎要加载 BIM 体素），然后访问 http://localhost:8088
pause
