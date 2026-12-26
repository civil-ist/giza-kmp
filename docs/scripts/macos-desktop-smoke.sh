#!/usr/bin/env bash
# Run the macOS arm64 JVM, live-relay, native-JNI, and DMG validation lane.
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$root"

[[ "$(uname -s)" == "Darwin" ]] || { echo "This smoke requires macOS." >&2; exit 2; }
[[ "$(uname -m)" == "arm64" ]] || { echo "This smoke currently validates macOS arm64 only." >&2; exit 2; }
for tool in java cmake python3; do
    command -v "$tool" >/dev/null || { echo "Missing required tool: $tool" >&2; exit 2; }
done
[[ -n "${GIZA_E2E_WOK_BIN:-}" && -x "$GIZA_E2E_WOK_BIN" ]] || {
    echo "Set GIZA_E2E_WOK_BIN to an executable wok 0.7.x macOS arm64 binary." >&2
    exit 2
}
# Live scenarios must use disposable wok, never an inherited external relay.
unset GIZA_E2E_RELAY

./gradlew :giza-marmot-core:jvmTest :giza-core:jvmTest :giza-ui:jvmTest :composeApp:jvmTest --console=plain
./gradlew :giza-agent-bridge:cleanTest :giza-agent-bridge:test \
    --tests 'mobi.giza.bridge.e2e.*' --console=plain
./gradlew :composeApp:createDistributable :composeApp:packageDmg --console=plain

python3 -E - <<'PY'
import glob
import xml.etree.ElementTree as ET


def totals(pattern):
    paths = glob.glob(pattern)
    assert paths, f"No test reports matched {pattern}"
    result = {key: 0 for key in ("tests", "skipped", "failures", "errors")}
    for path in paths:
        suite = ET.parse(path).getroot()
        for key in result:
            result[key] += int(suite.attrib.get(key, 0))
    return result


for module in ("giza-marmot-core", "giza-core", "giza-ui", "composeApp"):
    jvm = totals(f"{module}/build/test-results/jvmTest/TEST-*.xml")
    assert jvm["tests"] > 0 and jvm["skipped"] == 0, (module, jvm)
    assert jvm["failures"] == 0 and jvm["errors"] == 0, (module, jvm)
    print(f"macOS JVM ({module}): {jvm}")

e2e = totals("giza-agent-bridge/build/test-results/test/TEST-mobi.giza.bridge.e2e.*.xml")
assert e2e["tests"] >= 21 and e2e["skipped"] == 0, e2e
assert e2e["failures"] == 0 and e2e["errors"] == 0, e2e

live = totals("giza-agent-bridge/build/test-results/test/TEST-mobi.giza.bridge.e2e.LiveRelayScenariosTest.xml")
assert live == {"tests": 9, "skipped": 0, "failures": 0, "errors": 0}, live

print(f"macOS e2e: {e2e}")
print(f"macOS live relay: {live}")
PY

shopt -s nullglob
dmgs=(composeApp/build/compose/binaries/main/dmg/*.dmg)
[[ ${#dmgs[@]} -eq 1 ]] || { echo "Expected exactly one DMG, found ${#dmgs[@]}" >&2; exit 1; }
shasum -a 256 "${dmgs[0]}"
echo "macOS arm64 desktop smoke passed: ${dmgs[0]}"
