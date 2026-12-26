#!/usr/bin/env bash
#
# Where the name Bennu may still appear in Giza: docs/giza-rebrand.md, Phase 6.
#
#   docs/scripts/brand-audit.sh           lists the lines that break the rule
#   docs/scripts/brand-audit.sh --check   and exits 1 if there are any
#
# The rule, in the parts that build or ship (composeApp, giza-core, giza-ui, iosApp and the gradle
# scripts):
# Bennu may be named in a comment, and nowhere else. A comment can explain the fork.
# Anything else -- a string a person reads, a client tag, an identifier, a package, a
# derivation tag -- is a leftover.
#
# There used to be a second exception, for the twelve `bennu/` derivation tags, which are
# hash inputs Giza shared with Bennu. Every one of them was a wallet's, and they went with
# the wallets (docs/giza-wallet-removal.md). The tags that stay are `mantra/`. So a
# `bennu/` tag in the code now is a wallet coming back, and fails like any other leftover.
#
# Prose (README.md, CLAUDE.md and docs/) is not checked: it explains the fork, and docs/
# records decisions taken while the app was Bennu.
#
# Why it exists: a merge from Bennu (Phase 9) brings Bennu's new strings with it, and
# docs/scripts/giza-rename.sh renames code, not words. This is what fails the build when
# one of them would otherwise ship.
#
# Needs only bash and git, like m3-audit.sh, so the CI budgets job can run it.

set -uo pipefail

cd "$(dirname "${BASH_SOURCE[0]}")/../.." || exit 1

CHECK=0
[[ "${1:-}" == "--check" ]] && CHECK=1

REPO_DIRS=(composeApp giza-core giza-ui iosApp)
REPO_FILES=(settings.gradle.kts build.gradle.kts giza-ui/src/commonMain/composeResources/values/strings.xml)
LIBRARY_ROOTS=(
    giza-core/src/commonMain giza-core/src/androidMain giza-core/src/jvmMain giza-core/src/iosMain
    giza-ui/src/commonMain giza-ui/src/androidMain giza-ui/src/jvmMain giza-ui/src/iosMain
)
for p in "${REPO_DIRS[@]}" "${LIBRARY_ROOTS[@]}"; do
    if [[ ! -d "$p" ]]; then
        echo "brand-audit: missing expected path: $p" >&2
        exit 1
    fi
done
for p in "${REPO_FILES[@]}"; do
    if [[ ! -f "$p" ]]; then
        echo "brand-audit: missing expected path: $p" >&2
        exit 1
    fi
done

violations=$(
    git grep -niI 'bennu' -- \
        composeApp giza-core giza-ui iosApp settings.gradle.kts build.gradle.kts \
    | awk '
        {
            # path:line:text -- the text may itself contain colons.
            path = $0; sub(/:.*/, "", path)
            text = $0; sub(/^[^:]*:[^:]*:/, "", text)
            code = text; sub(/^[ \t]+/, "", code)
        }
        # Comments in Kotlin and Gradle scripts: //, /* and KDoc continuation lines.
        path ~ /\.(kt|kts)$/ && (code ~ /^\/\// || code ~ /^\/\*/ || code ~ /^\*/) { next }
        # Comments in YAML and shell.
        path ~ /\.(yml|yaml|sh)$/ && code ~ /^#/ { next }
        { print }
    '
)

count=0
[[ -n "$violations" ]] && count=$(printf '%s\n' "$violations" | wc -l)

echo "Bennu outside comments: $count"
if (( count > 0 )); then
    printf '%s\n' "$violations" | sed 's/^/  /'
fi

# The second rule, the other way round (docs/giza-library.md, Phase 3): the library names no app.
# civil.ist, Curare and Mantra draw the same screens and run the same engine, so a sentence or a
# display string that says Giza in library code says it in their apps too. The app's name comes
# from GizaHost: `appName()` in a composable, `host.appName` elsewhere.
#
# Checked: string literals in the library's Kotlin sources (giza-core, giza-ui), and the bodies of the
# string catalogue. Not checked: comments; composeApp, which is the Giza app and may say so; tests; identifiers such as `GizaDatabase`,
# where Giza is part of a longer word; and a line marked `brand-exempt`, for the protocol strings
# that must stay byte-identical across every host.
giza=$(
    {
        grep -rnP '"[^"]*\bGiza\b[^"]*"' --include='*.kt' "${LIBRARY_ROOTS[@]}" \
            | grep -v 'brand-exempt' \
            | awk '{ text = $0; sub(/^[^:]*:[^:]*:/, "", text); sub(/^[ \t]+/, "", text);
                     if (text ~ /^\/\// || text ~ /^\/\*/ || text ~ /^\*/) next; print }'
        perl -0777 -ne 's/<!--.*?-->//gs; while (/<string name="([^"]+)">([^<]*\bGiza\b[^<]*)<\/string>/g) { print "giza-ui/src/commonMain/composeResources/values/strings.xml: $1\n" }' \
            giza-ui/src/commonMain/composeResources/values/strings.xml
    }
)
giza_count=0
[[ -n "$giza" ]] && giza_count=$(printf '%s\n' "$giza" | wc -l)
echo "Giza in library strings: $giza_count"
if (( giza_count > 0 )); then
    printf '%s\n' "$giza" | sed 's/^/  /'
fi

if (( CHECK && count > 0 )); then
    echo "Name it Giza. A bennu/ derivation tag is a wallet coming back: see docs/giza-wallet-removal.md." >&2
    exit 1
fi
if (( CHECK && giza_count > 0 )); then
    echo "The library names no app: take the name from GizaHost (docs/giza-library.md, Phase 3)." >&2
    exit 1
fi
exit 0
