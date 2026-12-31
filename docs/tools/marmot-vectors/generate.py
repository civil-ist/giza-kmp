#!/usr/bin/env python3
"""Regenerate the upstream Marmot vectors Giza's tests run.

Fetches each file at the commit pinned below and checks it parses as JSON. The byte fixtures go
verbatim into one Kotlin object in giza-core's commonTest, with the SHA-256 of their bytes; MDK's
scenario vectors go verbatim into giza-core's jvmTest resources, with a SHA256SUMS beside them.
See README.md.

    python3 docs/tools/marmot-vectors/generate.py

Run from the repository root. Moving a pin is the whole of an update: change the commit, run
this, and read the diff -- a fixture whose expectations moved is a protocol change to look at,
not noise to accept.
"""

import hashlib
import json
import pathlib
import sys
import urllib.request

MDK = "marmot-protocol/mdk"
MDK_COMMIT = "6116c08a7b86fcf4a6efb01096529144136029de"
MDK_DIR = "crates/cgka-conformance-simulator/vectors/byte-fixtures"

MARMOT_TS = "marmot-protocol/marmot-ts"
MARMOT_TS_COMMIT = "1b24cb31192eacc456aebee4bb581755ba6edf52"
MARMOT_TS_DIR = "src/__tests__/fixtures"

# (Kotlin name, repository, commit, path)
FIXTURES = [
    ("ROUTING_VALID_STATE", MDK, MDK_COMMIT, f"{MDK_DIR}/nostr-routing-v1-valid-state.v1.json"),
    ("ROUTING_VALID_UPDATE", MDK, MDK_COMMIT, f"{MDK_DIR}/nostr-routing-v1-valid-update.v1.json"),
    ("ROUTING_DUPLICATE_RELAY", MDK, MDK_COMMIT, f"{MDK_DIR}/nostr-routing-v1-invalid-duplicate-relay.v1.json"),
    ("WELCOME_NIP44_EXTENDED_LENGTH", MDK, MDK_COMMIT, f"{MDK_DIR}/nostr-welcome-nip44-extended-length.v1.json"),
    ("KEY_PACKAGE_LIFETIME", MARMOT_TS, MARMOT_TS_COMMIT, f"{MARMOT_TS_DIR}/key-package-lifetime-rust.json"),
    ("KEY_PACKAGE_TAGS", MARMOT_TS, MARMOT_TS_COMMIT, f"{MARMOT_TS_DIR}/key-package-tags-rust.json"),
    ("SAFE_AAD", MARMOT_TS, MARMOT_TS_COMMIT, f"{MARMOT_TS_DIR}/safe-aad-rust.json"),
    ("MEDIA_V2", MARMOT_TS, MARMOT_TS_COMMIT, f"{MARMOT_TS_DIR}/media-v2-rust.json"),
]

# MDK's portable scenario vectors, for the jvmTest adapter (MarmotScenarioVectorJvmTest). The
# subject-pinned `*.generated-input.json` and the manifest are not scenario vectors.
SCENARIO_DIR = "crates/cgka-conformance-simulator/vectors"
SCENARIOS = [
    "account-devices-activation-loses-to-unsupported-invite.v1.json",
    "account-devices-activation-needs-support.v1.json",
    "account-devices-activation-wins-over-unsupported-invite.v1.json",
    "account-devices-activation.v1.json",
    "account-devices-founding.v1.json",
    "account-devices-leaf-limit-boundary.v1.json",
    "account-devices-own-device-removal-loses-to-admin-remove.v1.json",
    "account-devices-sibling-mutual-removal-race.v1.json",
    "admin-handover.v1.json",
    "admin-policy-update.v1.json",
    "concurrent-invite-fork-recovery.v1.json",
    "convergence-committer-selected.v1.json",
    "convergence-witness-selected.v1.json",
    "conversation.v1.json",
    "cross-route-own-commit-recovery.v1.json",
    "current-profile-required-set.v1.json",
    "deferred-tick-catchup.v1.json",
    "delayed-past-epoch-app-message.v1.json",
    "drop-queued.v1.json",
    "group-data-fork-recovery.v1.json",
    "group-data-update.v1.json",
    "group-profile-update.v1.json",
    "incidents/convergence-incident.v1.json",
    "incidents/fork-recovery-incident.v1.json",
    "incidents/membership-fork-recovery-incident.v1.json",
    "incremental-growth.v1.json",
    "invite-member.v1.json",
    "invite-publish-fail.v1.json",
    "late-welcome-backfill.v1.json",
    "latecomer-forward-secrecy.v1.json",
    "leaver-removal-secrecy.v1.json",
    "multigroup-isolation.v1.json",
    "partition-clear-leave.v1.json",
    "pq-native-founding-and-messaging.v1.json",
    "pq-reinit-0x0001-to-0x0020-convergence.v1.json",
    "publish-fail.v1.json",
    "queue-faults.v1.json",
    "readd-after-eviction.v1.json",
    "restart-delivery-faults.v1.json",
    "route-equivalence.v1.json",
    "three-client-message-exchange.v1.json",
]
SCENARIO_OUT = pathlib.Path("giza-core/src/jvmTest/resources/marmot-vectors/scenarios")

OUT = pathlib.Path("giza-core/src/commonTest/kotlin/mobi/giza/compose/nostr/vectors/MarmotVectorFixtures.kt")

# A JVM class-file string constant holds at most 65,535 bytes of modified UTF-8. The text is
# escaped to ASCII, so a chunk's length is its size; this leaves room for the escapes.
CHUNK = 16_000


def fetch(repo: str, commit: str, path: str) -> bytes:
    url = f"https://raw.githubusercontent.com/{repo}/{commit}/{path}"
    request = urllib.request.Request(url, headers={"User-Agent": "marmot-vectors-generator"})
    with urllib.request.urlopen(request, timeout=60) as response:
        return response.read()


def kotlin_string(text: str) -> str:
    out = []
    for ch in text:
        code = ord(ch)
        if ch == "\\":
            out.append("\\\\")
        elif ch == '"':
            out.append('\\"')
        elif ch == "$":
            out.append("\\$")
        elif ch == "\n":
            out.append("\\n")
        elif 0x20 <= code < 0x7F:
            out.append(ch)
        elif code <= 0xFFFF:
            out.append(f"\\u{code:04x}")
        else:
            code -= 0x10000
            out.append(f"\\u{0xD800 + (code >> 10):04x}\\u{0xDC00 + (code & 0x3FF):04x}")
    return '"' + "".join(out) + '"'


def chunks(text: str):
    piece = []
    size = 0
    for ch in text:
        literal = kotlin_string(ch)[1:-1]
        if size + len(literal) > CHUNK:
            yield "".join(piece)
            piece, size = [], 0
        piece.append(ch)
        size += len(literal)
    if piece:
        yield "".join(piece)


def main() -> int:
    entries = []
    for name, repo, commit, path in FIXTURES:
        raw = fetch(repo, commit, path)
        text = raw.decode("utf-8")
        json.loads(text)
        entries.append((name, repo, commit, path, text, hashlib.sha256(raw).hexdigest()))
        print(f"{name}: {len(raw)} bytes from {repo}@{commit[:12]}")

    lines = [
        "// Generated by docs/tools/marmot-vectors/generate.py. Do not edit: move a pin there and rerun it.",
        "package mobi.giza.compose.nostr.vectors",
        "",
        "/**",
        " * Marmot conformance vectors from other implementations, embedded byte for byte, because",
        " * commonTest has no resource loading that works on the JVM, Android and iOS alike.",
        " *",
        " * The MDK files are the reference engine's own portable byte fixtures; the marmot-ts files",
        " * are values marmot-ts recorded from MDK. [MarmotVectorFixturesTest] checks each [Fixture.json]",
        " * still hashes to its [Fixture.sha256], so a hand edit fails rather than passing quietly.",
        " *",
        " * docs/tools/marmot-vectors/README.md says what each one covers and how to move a pin.",
        " */",
        "internal object MarmotVectorFixtures {",
        "    class Fixture(val source: String, val sha256: String, val json: String)",
        "",
    ]
    for name, repo, commit, path, text, digest in entries:
        lines.append(f"    /** `{path}` in {repo} at `{commit}`. */")
        lines.append(f"    val {name} = Fixture(")
        lines.append(f"        source = {kotlin_string(f'{repo}@{commit}/{path}')},")
        lines.append(f"        sha256 = {kotlin_string(digest)},")
        parts = list(chunks(text))
        if len(parts) == 1:
            lines.append(f"        json = {kotlin_string(parts[0])},")
        else:
            lines.append("        json = listOf(")
            for part in parts:
                lines.append(f"            {kotlin_string(part)},")
            lines.append('        ).joinToString(""),')
        lines.append("    )")
        lines.append("")
    lines.append("    val ALL = listOf(" + ", ".join(e[0] for e in entries) + ")")
    lines.append("}")
    lines.append("")

    OUT.parent.mkdir(parents=True, exist_ok=True)
    OUT.write_text("\n".join(lines), encoding="utf-8")
    print(f"wrote {OUT}")

    write_scenarios()
    return 0


def write_scenarios() -> None:
    """MDK's scenario vectors, byte for byte, flattened: `incidents/x` becomes `x`."""
    SCENARIO_OUT.mkdir(parents=True, exist_ok=True)
    for stale in SCENARIO_OUT.glob("*.json"):
        stale.unlink()
    sums = []
    for path in SCENARIOS:
        raw = fetch(MDK, MDK_COMMIT, f"{SCENARIO_DIR}/{path}")
        if "scenario" not in json.loads(raw):
            raise SystemExit(f"{path} is not a scenario vector")
        name = pathlib.PurePosixPath(path).name
        (SCENARIO_OUT / name).write_bytes(raw)
        sums.append(f"{hashlib.sha256(raw).hexdigest()}  {name}")
    header = f"# {MDK}@{MDK_COMMIT}/{SCENARIO_DIR}, written by docs/tools/marmot-vectors/generate.py"
    (SCENARIO_OUT / "SHA256SUMS").write_text("\n".join([header] + sums) + "\n", encoding="utf-8")
    print(f"wrote {len(sums)} scenario vectors to {SCENARIO_OUT}")


if __name__ == "__main__":
    sys.exit(main())
