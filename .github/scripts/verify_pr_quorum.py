#!/usr/bin/env python3
"""Zero-dependency BIP-340 verifier for Civilist FROST-signed PR approval events (kind:31980).

Designed to run inside GitHub Actions (or any CI/CD gate) with ZERO private keys and ZERO
third-party Python packages. Verifies that a Nostr event signed by a Giza governed group's
threshold public key (`group_pubkey`) cryptographically approves an exact `(repo, pr, head_sha)`.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import re
import sys
from pathlib import Path
from typing import Any

PR_APPROVAL_KIND = 31980

_P = 0xFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFEFFFFFC2F
_N = 0xFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFEBAAEDCE6AF48A03BBFD25E8CD0364141
_G = (
    0x79BE667EF9DCBBAC55A06295CE870B07029BFCDB2DCE28D959F2815B16F81798,
    0x483ADA7726A3C4655DA4FBFC0E1108A8FD17B448A68554199C47D08FFB10D4B8,
)
_HEX64 = re.compile(r"^[0-9a-fA-F]{64}$")
_HEX128 = re.compile(r"^[0-9a-fA-F]{128}$")
_FENCE_RE = re.compile(r"```(?:civilist-pr-quorum|json)\s*(\{.*?\})\s*```", re.DOTALL)


def _point_add(p1: tuple[int, int] | None, p2: tuple[int, int] | None) -> tuple[int, int] | None:
    if p1 is None:
        return p2
    if p2 is None:
        return p1
    x1, y1 = p1
    x2, y2 = p2
    if x1 == x2 and y1 != y2:
        return None
    if x1 == x2:
        lam = (3 * x1 * x1 * pow(2 * y1, _P - 2, _P)) % _P
    else:
        lam = ((y2 - y1) * pow(x2 - x1, _P - 2, _P)) % _P
    x3 = (lam * lam - x1 - x2) % _P
    y3 = (lam * (x1 - x3) - y1) % _P
    return (x3, y3)


def _point_mul(point: tuple[int, int] | None, scalar: int) -> tuple[int, int] | None:
    result: tuple[int, int] | None = None
    addend = point
    k = scalar
    while k:
        if k & 1:
            result = _point_add(result, addend)
        addend = _point_add(addend, addend)
        k >>= 1
    return result


def _lift_x(x: int) -> tuple[int, int] | None:
    if x >= _P:
        return None
    y_sq = (pow(x, 3, _P) + 7) % _P
    y = pow(y_sq, (_P + 1) // 4, _P)
    if pow(y, 2, _P) != y_sq:
        return None
    return (x, y if y % 2 == 0 else _P - y)


def _tagged_hash(tag: str, msg: bytes) -> bytes:
    tag_hash = hashlib.sha256(tag.encode("utf-8")).digest()
    return hashlib.sha256(tag_hash + tag_hash + msg).digest()


def verify_bip340(msg32: bytes, pubkey_hex: str, sig_hex: str) -> bool:
    if len(msg32) != 32 or not _HEX64.fullmatch(pubkey_hex) or not _HEX128.fullmatch(sig_hex):
        return False
    pub_bytes = bytes.fromhex(pubkey_hex)
    sig_bytes = bytes.fromhex(sig_hex)
    p = _lift_x(int.from_bytes(pub_bytes, "big"))
    if p is None:
        return False
    r = int.from_bytes(sig_bytes[:32], "big")
    s = int.from_bytes(sig_bytes[32:], "big")
    if r >= _P or s >= _N:
        return False
    e = int.from_bytes(_tagged_hash("BIP0340/challenge", sig_bytes[:32] + pub_bytes + msg32), "big") % _N
    r_point = _point_add(_point_mul(_G, s), _point_mul(p, _N - e))
    return r_point is not None and r_point[1] % 2 == 0 and r_point[0] == r


def _is_strict_int(value: Any) -> bool:
    return isinstance(value, int) and not isinstance(value, bool)


def compute_nostr_event_id(event: dict[str, Any]) -> str:
    if not _is_strict_int(event.get("created_at")) or not _is_strict_int(event.get("kind")):
        raise ValueError("created_at and kind must be integers")
    if not isinstance(event.get("pubkey"), str) or not isinstance(event.get("content"), str):
        raise ValueError("pubkey and content must be strings")
    serialized = json.dumps(
        [
            0,
            event["pubkey"].lower(),
            event["created_at"],
            event["kind"],
            event["tags"],
            event["content"],
        ],
        separators=(",", ":"),
        ensure_ascii=False,
    ).encode("utf-8")
    return hashlib.sha256(serialized).hexdigest()


def _tag_value(tags: list[Any], name: str) -> str | None:
    for tag in tags:
        if isinstance(tag, list) and len(tag) >= 2 and tag[0] == name and isinstance(tag[1], str):
            return tag[1]
    return None


def verify_pr_approval_event(
    event: dict[str, Any],
    *,
    expected_group_pubkey: str,
    expected_repo: str,
    expected_pr: int,
    expected_head_sha: str,
) -> tuple[bool, str]:
    """Verify a signed Nostr kind:31980 PR approval attestation against exact PR coordinates."""
    if not _HEX64.fullmatch(expected_group_pubkey):
        return False, "expected_group_pubkey must be 64-char hex"
    expected_pub = expected_group_pubkey.lower()
    expected_sha = expected_head_sha.strip().lower()

    if not isinstance(event, dict):
        return False, "event must be a JSON object"
    for field in ("id", "pubkey", "created_at", "kind", "tags", "content", "sig"):
        if field not in event:
            return False, f"missing required Nostr field: {field}"

    if not _is_strict_int(event["kind"]):
        return False, "kind must be an integer"
    if event["kind"] != PR_APPROVAL_KIND:
        return False, f"unexpected kind {event['kind']} (expected {PR_APPROVAL_KIND})"
    if not _is_strict_int(event["created_at"]):
        return False, "created_at must be an integer"

    if not isinstance(event["pubkey"], str):
        return False, "pubkey must be a string"
    pubkey = event["pubkey"].lower()
    if pubkey != expected_pub:
        return False, f"pubkey mismatch: got {pubkey[:12]}…, expected {expected_pub[:12]}…"

    if not isinstance(event["id"], str) or not isinstance(event["sig"], str) or not isinstance(event["content"], str):
        return False, "id, sig, and content must be strings"

    tags = event["tags"]
    if not isinstance(tags, list) or not all(
        isinstance(t, list) and all(isinstance(elem, str) for elem in t) for t in tags
    ):
        return False, "tags must be a JSON array of string arrays"

    computed_id = compute_nostr_event_id(event)
    if event["id"].lower() != computed_id:
        return False, "event id does not match canonical NIP-01 hash"

    sig = event["sig"].lower()
    if not verify_bip340(bytes.fromhex(computed_id), pubkey, sig):
        return False, "BIP-340 Schnorr signature verification failed"

    # Verify canonical tag bindings
    expected_d_tag = f"{expected_repo}#{expected_pr}:{expected_sha}"
    d_tag = (_tag_value(tags, "d") or "").lower()
    if d_tag != expected_d_tag.lower():
        return False, f"d tag mismatch: {d_tag!r} != {expected_d_tag.lower()!r}"
    if _tag_value(tags, "repo") != expected_repo:
        return False, f"repo tag mismatch: {_tag_value(tags, 'repo')!r} != {expected_repo!r}"
    if _tag_value(tags, "pr") != str(expected_pr):
        return False, f"pr tag mismatch: {_tag_value(tags, 'pr')!r} != {str(expected_pr)!r}"
    commit_tag = (_tag_value(tags, "commit") or "").lower()
    if commit_tag != expected_sha:
        return False, f"commit tag mismatch: {commit_tag!r} != {expected_sha!r}"
    if _tag_value(tags, "verdict") != "approve":
        return False, f"verdict tag is not 'approve' ({_tag_value(tags, 'verdict')!r})"

    # Verify JSON content agrees with tags
    try:
        body = json.loads(event["content"])
    except (json.JSONDecodeError, RecursionError) as exc:
        return False, f"event content is not valid JSON: {exc}"
    if not isinstance(body, dict):
        return False, "event content must be a JSON object"
    if body.get("repo") != expected_repo:
        return False, "content.repo mismatch"
    body_pr = body.get("pr")
    if not _is_strict_int(body_pr) or body_pr != int(expected_pr):
        return False, "content.pr mismatch"
    body_sha = body.get("head_sha")
    if not isinstance(body_sha, str) or body_sha.lower() != expected_sha:
        return False, "content.head_sha mismatch"
    if body.get("verdict") != "approve":
        return False, "content.verdict is not 'approve'"

    return True, f"VERIFIED FROST PR quorum approval {computed_id[:12]}… for {expected_repo}#{expected_pr}@{expected_sha[:12]}"


def extract_candidate_events_from_text(text: str) -> list[dict[str, Any]]:
    candidates: list[dict[str, Any]] = []
    stripped = text.strip()
    if stripped.startswith("{") and stripped.endswith("}"):
        try:
            obj = json.loads(stripped)
            if isinstance(obj, dict):
                candidates.append(obj)
        except (json.JSONDecodeError, RecursionError):
            pass
    for match in _FENCE_RE.finditer(text):
        try:
            obj = json.loads(match.group(1))
            if isinstance(obj, dict):
                candidates.append(obj)
        except (json.JSONDecodeError, RecursionError):
            continue
    return candidates


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Verify a Civilist FROST-signed PR approval attestation.")
    parser.add_argument("--group-pubkey", required=True, help="Pinned 64-hex derived Giza group public key")
    parser.add_argument("--repo", required=True, help="GitHub repo (owner/name)")
    parser.add_argument("--pr", required=True, type=int, help="Pull request number")
    parser.add_argument("--head-sha", required=True, help="Exact PR head commit SHA")
    parser.add_argument(
        "--event-file",
        help="Path to a JSON event file OR a JSON array of GitHub PR comment bodies (reads stdin if omitted)",
    )
    args = parser.parse_args(argv)

    raw = Path(args.event_file).read_text(encoding="utf-8") if args.event_file else sys.stdin.read()
    candidates: list[dict[str, Any]] = []
    try:
        parsed = json.loads(raw)
        if isinstance(parsed, dict) and "kind" in parsed:
            candidates.append(parsed)
        elif isinstance(parsed, list):
            for entry in parsed:
                if isinstance(entry, dict) and "kind" in entry:
                    candidates.append(entry)
                elif isinstance(entry, dict) and isinstance(entry.get("body"), str):
                    candidates.extend(extract_candidate_events_from_text(entry["body"]))
                elif isinstance(entry, str):
                    candidates.extend(extract_candidate_events_from_text(entry))
    except (json.JSONDecodeError, RecursionError):
        candidates.extend(extract_candidate_events_from_text(raw))

    if not candidates:
        print("FAIL: No Civilist kind:31980 PR quorum approval event found.", file=sys.stderr)
        return 1

    last_reason = "no valid approval matched"
    for candidate in candidates:
        try:
            ok, detail = verify_pr_approval_event(
                candidate,
                expected_group_pubkey=args.group_pubkey,
                expected_repo=args.repo,
                expected_pr=args.pr,
                expected_head_sha=args.head_sha,
            )
        except Exception as exc:  # noqa: BLE001 - fail closed per candidate, never crash before valid comments
            ok, detail = False, f"malformed candidate event: {exc}"
        if ok:
            print(detail)
            return 0
        last_reason = detail

    print(f"FAIL: {last_reason}", file=sys.stderr)
    return 1


if __name__ == "__main__":
    raise SystemExit(main())
