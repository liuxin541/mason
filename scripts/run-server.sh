#!/usr/bin/env bash
# 启动 M1 Web 可视化服务（复用原 fireescape.html 前端，驱动 com.masonfire 新引擎）
#
# 用法（从仓库根执行，相对路径均相对仓库根）:
#   ./scripts/run-server.sh [--port 8080] [--scenarios-dir scenarios/m1] \
#                          [--config scenarios/m1/m1-smoke-basic.json] [--out runs/server]
#
# 注意: 不切换工作目录，Java 进程的 cwd 保持为仓库根，否则
#       --config / --scenarios-dir / 默认 scenarios/m1 的相对路径会解析到模块目录而失败。
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO="$(cd "$SCRIPT_DIR/.." && pwd)"
MASON="$REPO/mason"
CLASSES="$MASON/target/classes"
DEP="$MASON/target/dependency"

if [ ! -f "$CLASSES/com/masonfire/server/SimHttpServer.class" ]; then
  echo "[run-server] 未找到编译产物，正在离线构建…"
  (cd "$MASON" && mvn -o -q compile)
fi
if [ -z "$(ls -A "$DEP" 2>/dev/null)" ]; then
  echo "[run-server] 依赖目录为空，正在离线拷贝依赖 jar…"
  (cd "$MASON" && mvn -o -q dependency:copy-dependencies -DincludeScope=runtime)
fi

CP="$CLASSES:$(ls "$DEP"/*.jar | tr '\n' ':')"
cd "$REPO"
exec java -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 \
  -cp "$CP" com.masonfire.server.SimHttpServer "$@"
