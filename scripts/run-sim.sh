#!/usr/bin/env bash
# 启动单个 MASON 火疏散仿真（自动拼对 classpath，解决“无法启动 / NoClassDefFoundError”）
#
# 用法:
#   ./scripts/run-sim.sh <场景json> [outDir] [-- 额外Main参数...]
# 例:
#   ./scripts/run-sim.sh scenarios/m1/m1-rescue.json runs
#   ./scripts/run-sim.sh scenarios/m1/m1-no-fire.json out -- --tag debug
#
# 说明:
#   “无法启动”几乎都是 classpath 没带全依赖 jar 导致
#   (典型报错 NoClassDefFoundError: org/slf4j/LoggerFactory)。
#   本脚本自动确保 target/classes 已编译、target/dependency 已就位，
#   再用“target/classes + 全部 dependency jar”作为 classpath 启动。
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO="$(cd "$SCRIPT_DIR/.." && pwd)"
MASON="$REPO/mason"
CLASSES="$MASON/target/classes"
DEP="$MASON/target/dependency"

# 1) 确保类已编译
if [ ! -f "$CLASSES/com/masonfire/cli/Main.class" ]; then
  echo "[run-sim] 未找到编译产物，正在离线构建(跳过测试)…"
  (cd "$MASON" && mvn -o -q clean package -DskipTests)
fi

# 2) 确保依赖 jar 已就位
if [ -z "$(ls -A "$DEP" 2>/dev/null)" ]; then
  echo "[run-sim] 依赖目录为空，正在离线拷贝依赖 jar…"
  (cd "$MASON" && mvn -o -q dependency:copy-dependencies)
fi

# 3) 解析参数（支持 -- 之后的透传参数）
CONFIG="${1:?用法: run-sim.sh <场景json> [outDir] [-- 额外Main参数]}"
OUT="${2:-runs}"
shift 2 2>/dev/null || true
EXTRA=()
if [ "${1:-}" = "--" ]; then
  shift
  EXTRA=("$@")
fi

CP="$CLASSES:$(ls "$DEP"/*.jar | tr '\n' ':')"
echo "[run-sim] classpath 已就绪 (dependency jars: $(ls "$DEP"/*.jar | wc -l | tr -d ' '))"
exec java -Dfile.encoding=UTF-8 -cp "$CP" com.masonfire.cli.Main \
  --config "$CONFIG" --out "$OUT" "${EXTRA[@]}"
