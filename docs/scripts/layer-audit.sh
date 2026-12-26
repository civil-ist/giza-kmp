#!/usr/bin/env bash
# The engine/screen line, checked (docs/giza-library.md, Phase 2).
#
# Everything outside `ui/` is the engine: it is what `giza-core` will be, and what Curare, Mantra
# and the agent bridge will run without Giza's screens. So nothing outside `ui/` may name
#
#   mobi.giza.compose.ui.*          the screens, view models and theme
#   mobi.giza.compose.resources.*   the string catalogue
#   androidx.compose.* / org.jetbrains.compose.*   Compose itself
#
# whether by import or written out in full. The app -- `mobi/giza/app`, `mobi/giza/desktop`, Android's
# `MainActivity` and `GizaApplication`, and iOS's `MainViewController.kt` -- is not the engine, and is
# left out. Android's background worker and service, beside them in `mobi/giza/android/background`,
# are the engine's: a host runs them too.
#
#   docs/scripts/layer-audit.sh           report
#   docs/scripts/layer-audit.sh --list    every offending line
#   docs/scripts/layer-audit.sh --check   exit 1 if the count is over the budget
set -euo pipefail

BUDGET=0
cd "$(dirname "$0")/../.."

roots=()
for set in commonMain androidMain jvmMain iosMain; do
  for root in composeApp/src/$set/kotlin giza-core/src/$set/kotlin; do
    # giza-ui is the screens, and may name all of these; it is checked from the other side by
    # the build itself, since giza-core cannot depend on it.
    if [[ ! -d $root ]]; then
      echo "layer-audit: missing expected source directory: $root" >&2
      exit 1
    fi
    roots+=("$root")
  done
done

pattern='mobi\.giza\.compose\.ui\.|mobi\.giza\.compose\.resources|androidx\.compose\.|org\.jetbrains\.compose\.'

hits=$(
  for root in "${roots[@]}"; do
    grep -rnE "$pattern" --include='*.kt' "$root" \
      | grep -vE "^$root/mobi/giza/compose/ui/" \
      | grep -vE "^$root/mobi/giza/(desktop|app)/" \
      | grep -vE "^$root/mobi/giza/android/(MainActivity|GizaApplication)\.kt:" \
      | grep -vE "^$root/mobi/giza/compose/MainViewController\.kt:" \
      || true
  done
)
count=$(printf '%s' "$hits" | grep -c . || true)

case "${1:-}" in
  --list) printf '%s\n' "$hits" ;;
  *)
    echo "== Engine/screen line  (docs/giza-library.md, Phase 2)"
    printf '   engine lines naming ui, the catalogue or Compose   %d   (budget %d)\n' "$count" "$BUDGET"
    echo "   run docs/scripts/layer-audit.sh --list to see them"
    ;;
esac

if [[ "${1:-}" == "--check" && $count -gt $BUDGET ]]; then
  echo "layer-audit: $count lines over a budget of $BUDGET" >&2
  exit 1
fi
