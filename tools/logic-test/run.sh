#!/usr/bin/env bash
# Compiles and runs AURA's desktop logic tests. Requires kotlinc on PATH.
set -euo pipefail
cd "$(dirname "$0")/../.."
OUT="tools/logic-test/out"
mkdir -p "$OUT"
kotlinc \
  tools/logic-test/Prelude.kt \
  tools/logic-test/LogicTest.kt \
  app/src/main/java/dev/aura/assistant/Json.kt \
  app/src/main/java/dev/aura/assistant/Calc.kt \
  app/src/main/java/dev/aura/assistant/Models.kt \
  app/src/main/java/dev/aura/assistant/Streaming.kt \
  app/src/main/java/dev/aura/assistant/LocalBrain.kt \
  -include-runtime -d "$OUT/logic-test.jar" 2> "$OUT/compile.log" || {
    cat "$OUT/compile.log"
    exit 1
  }
java -cp "$OUT/logic-test.jar" LogicTestKt
