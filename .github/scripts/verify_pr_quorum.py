#!/usr/bin/env python3
"""Zero-dependency BIP-340 verifier for Civilist FROST-signed PR approval events (kind:31980).

Designed to run inside GitHub Actions (or any CI/CD gate) with ZERO private keys and ZERO
third-party Python packages. Verifies that a Nostr event signed by a Giza governed group's
threshold public key (`group_pubkey`) cryptographically approves an exact `(repo, pr, head_sha)`.
"""

from __future__ import annotations

import argparse
import base64
import hashlib
import json
import os
import re
import socket
import ssl
import struct
import sys
import time
import urllib.parse
from pathlib import Path
from typing import Any, Callable

PR_APPROVAL_KIND = 31980
PR_REVIEW_KIND = 31981
PR_REVIEW_SCHEMA_V1 = "civilist.pr-review.v1"
_WS_MAGIC_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
_MAX_HTTP_HEADER_BYTES = 16 * 1024
_MAX_WS_FRAME_BYTES = 256 * 1024
_MAX_WS_FRAGMENTS = 1024
_MAX_RELAY_EVENTS = 50
_MAX_COMMENT_TEXT_BYTES = 64 * 1024
_MAX_CANDIDATES_PER_TEXT = 16
_MAX_COMMENTS_SCANNED = 200
_MAX_TOTAL_CANDIDATES = 128
_MAX_BIP340_CHECKS = 32
_MAX_EVENT_CONTENT_BYTES = 64 * 1024
_MAX_PR_REVIEW_CONTENT_BYTES = 16 * 1024
_MAX_PR_REVIEW_SUMMARY_CHARS = 2_000
_MAX_PR_REVIEW_LOCATION_CHARS = 256
_MAX_PR_REVIEW_ITEM_TEXT_CHARS = 1_000
_MAX_PR_REVIEW_CHECK_CHARS = 256
_MAX_PR_REVIEW_ITEMS = 32
_MAX_REVIEW_SUMMARY_BYTES = 32 * 1024
_MAX_EVENT_TAGS = 64
_LOOPBACK_HOSTS = {"localhost", "127.0.0.1", "::1"}
_VALID_REVIEW_VERDICTS = ("approve", "request_changes")
_VALID_BLOCKING_SEVERITIES = ("P0", "P1")
_VALID_NON_BLOCKING_SEVERITIES = ("P2", "P3")

_P = 0xFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFEFFFFFC2F
_N = 0xFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFEBAAEDCE6AF48A03BBFD25E8CD0364141
_G = (
    0x79BE667EF9DCBBAC55A06295CE870B07029BFCDB2DCE28D959F2815B16F81798,
    0x483ADA7726A3C4655DA4FBFC0E1108A8FD17B448A68554199C47D08FFB10D4B8,
)
_HEX40 = re.compile(r"^[0-9a-fA-F]{40}$")
_HEX64 = re.compile(r"^[0-9a-fA-F]{64}$")
_HEX128 = re.compile(r"^[0-9a-fA-F]{128}$")
_REVIEWER_NAME_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$")
_CTRL_CHARS_RE = re.compile(r"[\x00-\x08\x0b\x0c\x0e-\x1f\x7f]")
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


def _verify_pr_approval_event_detailed(
    event: dict[str, Any],
    *,
    expected_group_pubkey: str,
    expected_repo: str,
    expected_pr: int,
    expected_head_sha: str,
) -> tuple[bool, str, bool]:
    """Verify a signed Nostr kind:31980 PR approval attestation and report whether BIP-340 ran."""
    if not _HEX64.fullmatch(expected_group_pubkey):
        return False, "expected_group_pubkey must be 64-char hex", False
    expected_pub = expected_group_pubkey.lower()
    expected_sha = expected_head_sha.strip().lower()

    if not isinstance(event, dict):
        return False, "event must be a JSON object", False
    for field in ("id", "pubkey", "created_at", "kind", "tags", "content", "sig"):
        if field not in event:
            return False, f"missing required Nostr field: {field}", False

    if not _is_strict_int(event["kind"]):
        return False, "kind must be an integer", False
    if event["kind"] != PR_APPROVAL_KIND:
        return False, f"unexpected kind {event['kind']} (expected {PR_APPROVAL_KIND})", False
    if not _is_strict_int(event["created_at"]):
        return False, "created_at must be an integer", False

    if not isinstance(event["pubkey"], str):
        return False, "pubkey must be a string", False
    pubkey = event["pubkey"].lower()
    if pubkey != expected_pub:
        return False, f"pubkey mismatch: got {pubkey[:12]}…, expected {expected_pub[:12]}…", False

    if not isinstance(event["id"], str) or not isinstance(event["sig"], str) or not isinstance(event["content"], str):
        return False, "id, sig, and content must be strings", False
    if not _HEX64.fullmatch(event["id"]):
        return False, "event id must be 64-char hex", False
    if not _HEX128.fullmatch(event["sig"]):
        return False, "event sig must be 128-char hex", False
    if len(event["content"].encode("utf-8")) > _MAX_EVENT_CONTENT_BYTES:
        return False, f"event content exceeds {_MAX_EVENT_CONTENT_BYTES} byte limit", False

    tags = event["tags"]
    if not isinstance(tags, list) or len(tags) > _MAX_EVENT_TAGS or not all(
        isinstance(t, list) and len(t) <= 16 and all(isinstance(elem, str) for elem in t) for t in tags
    ):
        return False, "tags must be a bounded JSON array of string arrays", False

    # Perform all cheap tag and JSON content binding checks BEFORE canonical hashing
    # and pure-Python BIP-340 elliptic-curve signature verification.
    expected_d_tag = f"{expected_repo}#{expected_pr}:{expected_sha}"
    d_tag = (_tag_value(tags, "d") or "").lower()
    if d_tag != expected_d_tag.lower():
        return False, f"d tag mismatch: {d_tag!r} != {expected_d_tag.lower()!r}", False
    if _tag_value(tags, "repo") != expected_repo:
        return False, f"repo tag mismatch: {_tag_value(tags, 'repo')!r} != {expected_repo!r}", False
    if _tag_value(tags, "pr") != str(expected_pr):
        return False, f"pr tag mismatch: {_tag_value(tags, 'pr')!r} != {str(expected_pr)!r}", False
    commit_tag = (_tag_value(tags, "commit") or "").lower()
    if commit_tag != expected_sha:
        return False, f"commit tag mismatch: {commit_tag!r} != {expected_sha!r}", False
    if _tag_value(tags, "verdict") != "approve":
        return False, f"verdict tag is not 'approve' ({_tag_value(tags, 'verdict')!r})", False

    # Verify JSON content agrees with tags
    try:
        body = json.loads(event["content"])
    except (json.JSONDecodeError, RecursionError) as exc:
        return False, f"event content is not valid JSON: {exc}", False
    if not isinstance(body, dict):
        return False, "event content must be a JSON object", False
    if body.get("repo") != expected_repo:
        return False, "content.repo mismatch", False
    body_pr = body.get("pr")
    if not _is_strict_int(body_pr) or body_pr != int(expected_pr):
        return False, "content.pr mismatch", False
    body_sha = body.get("head_sha")
    if not isinstance(body_sha, str) or body_sha.lower() != expected_sha:
        return False, "content.head_sha mismatch", False
    if body.get("verdict") != "approve":
        return False, "content.verdict is not 'approve'", False

    computed_id = compute_nostr_event_id(event)
    if event["id"].lower() != computed_id:
        return False, "event id does not match canonical NIP-01 hash", False

    sig = event["sig"].lower()
    if not verify_bip340(bytes.fromhex(computed_id), pubkey, sig):
        return False, "BIP-340 Schnorr signature verification failed", True

    return True, f"VERIFIED FROST PR quorum approval {computed_id[:12]}… for {expected_repo}#{expected_pr}@{expected_sha[:12]}", True


def verify_pr_approval_event(
    event: dict[str, Any],
    *,
    expected_group_pubkey: str,
    expected_repo: str,
    expected_pr: int,
    expected_head_sha: str,
) -> tuple[bool, str]:
    """Verify a signed Nostr kind:31980 PR approval attestation against exact PR coordinates."""
    ok, detail, _ = _verify_pr_approval_event_detailed(
        event,
        expected_group_pubkey=expected_group_pubkey,
        expected_repo=expected_repo,
        expected_pr=expected_pr,
        expected_head_sha=expected_head_sha,
    )
    return ok, detail


def extract_candidate_events_from_text(
    text: str,
    *,
    max_candidates: int = _MAX_CANDIDATES_PER_TEXT,
    max_text_bytes: int = _MAX_COMMENT_TEXT_BYTES,
) -> list[dict[str, Any]]:
    if max_candidates <= 0:
        return []
    raw_bytes = text.encode("utf-8")
    bounded_text = (
        raw_bytes[:max_text_bytes].decode("utf-8", errors="ignore")
        if len(raw_bytes) > max_text_bytes
        else text
    )
    candidates: list[dict[str, Any]] = []
    stripped = bounded_text.strip()
    if stripped.startswith("{") and stripped.endswith("}"):
        try:
            obj = json.loads(stripped)
            if isinstance(obj, dict):
                candidates.append(obj)
                if len(candidates) >= max_candidates:
                    return candidates
        except (json.JSONDecodeError, RecursionError):
            pass
    for match in _FENCE_RE.finditer(bounded_text):
        try:
            obj = json.loads(match.group(1))
            if isinstance(obj, dict):
                candidates.append(obj)
                if len(candidates) >= max_candidates:
                    break
        except (json.JSONDecodeError, RecursionError):
            continue
    return candidates


def parse_reviewers(raw: str | None) -> list[tuple[str, str]]:
    """Parse comma-separated `name=64hex` reviewer pins (e.g. `pr-glm=<hex>,pr-kimi=<hex>`)."""
    if not raw or not raw.strip():
        return []
    seen_names: set[str] = set()
    seen_pubkeys: set[str] = set()
    out: list[tuple[str, str]] = []
    for entry in raw.split(","):
        token = entry.strip()
        if not token:
            continue
        if "=" not in token:
            raise ValueError(f"invalid reviewer entry {token!r} (expected name=<64-hex-pubkey>)")
        name_raw, pub_raw = token.split("=", 1)
        name = name_raw.strip()
        pub = pub_raw.strip().lower()
        if not _REVIEWER_NAME_RE.fullmatch(name):
            raise ValueError(f"invalid reviewer name {name!r}")
        if not _HEX64.fullmatch(pub):
            raise ValueError(f"invalid 64-hex pubkey for reviewer {name!r}")
        if name.lower() in seen_names:
            raise ValueError(f"duplicate reviewer name {name!r}")
        if pub in seen_pubkeys:
            raise ValueError(f"duplicate reviewer pubkey for {name!r}")
        seen_names.add(name.lower())
        seen_pubkeys.add(pub)
        out.append((name, pub))
    if len(out) > 16:
        raise ValueError("at most 16 pinned reviewers are supported")
    return out


def _verify_pr_review_event_detailed(
    event: dict[str, Any],
    *,
    expected_reviewers_by_pubkey: dict[str, str],
    expected_panel_pubkey: str,
    expected_repo: str,
    expected_pr: int,
    expected_head_sha: str,
) -> tuple[bool, str, bool, dict[str, Any] | None]:
    """Verify a signed individual Nostr kind:31981 PR review attestation (`civilist.pr-review.v1`)."""
    if not _HEX64.fullmatch(expected_panel_pubkey):
        return False, "expected_panel_pubkey must be 64-char hex", False, None
    expected_panel = expected_panel_pubkey.lower()
    expected_sha = expected_head_sha.strip().lower()
    if not _HEX40.fullmatch(expected_sha):
        return False, "expected_head_sha must be 40-char hex", False, None
    if not expected_reviewers_by_pubkey:
        return False, "expected_reviewers_by_pubkey must not be empty", False, None

    if not isinstance(event, dict):
        return False, "event must be a JSON object", False, None
    for field in ("id", "pubkey", "created_at", "kind", "tags", "content", "sig"):
        if field not in event:
            return False, f"missing required Nostr field: {field}", False, None

    if not _is_strict_int(event["kind"]) or event["kind"] != PR_REVIEW_KIND:
        return False, f"unexpected kind {event.get('kind')} (expected {PR_REVIEW_KIND})", False, None
    if not _is_strict_int(event["created_at"]) or event["created_at"] <= 0:
        return False, "created_at must be a positive integer", False, None

    if not isinstance(event["pubkey"], str) or not _HEX64.fullmatch(event["pubkey"]):
        return False, "pubkey must be 64-char hex", False, None
    pubkey = event["pubkey"].lower()
    pinned_reviewer = expected_reviewers_by_pubkey.get(pubkey)
    if pinned_reviewer is None:
        return False, f"unpinned reviewer pubkey {pubkey[:12]}…", False, None

    if not isinstance(event["id"], str) or not isinstance(event["sig"], str) or not isinstance(event["content"], str):
        return False, "id, sig, and content must be strings", False, None
    if not _HEX64.fullmatch(event["id"]):
        return False, "event id must be 64-char hex", False, None
    if not _HEX128.fullmatch(event["sig"]):
        return False, "event sig must be 128-char hex", False, None
    if len(event["content"].encode("utf-8")) > _MAX_PR_REVIEW_CONTENT_BYTES:
        return False, f"review content exceeds {_MAX_PR_REVIEW_CONTENT_BYTES} byte limit", False, None

    tags = event["tags"]
    if not isinstance(tags, list) or len(tags) > _MAX_EVENT_TAGS or not all(
        isinstance(t, list) and len(t) <= 16 and all(isinstance(elem, str) for elem in t) for t in tags
    ):
        return False, "tags must be a bounded JSON array of string arrays", False, None

    expected_d_tag = f"{expected_repo}#{expected_pr}:{expected_sha}"
    d_tag = (_tag_value(tags, "d") or "").lower()
    if d_tag != expected_d_tag.lower():
        return False, f"d tag mismatch: {d_tag!r} != {expected_d_tag.lower()!r}", False, None
    if _tag_value(tags, "repo") != expected_repo:
        return False, "repo tag mismatch", False, None
    if _tag_value(tags, "pr") != str(expected_pr):
        return False, "pr tag mismatch", False, None
    if (_tag_value(tags, "commit") or "").lower() != expected_sha:
        return False, "commit tag mismatch", False, None
    tag_verdict = (_tag_value(tags, "verdict") or "").strip().lower()
    if tag_verdict not in _VALID_REVIEW_VERDICTS:
        return False, f"invalid verdict tag {tag_verdict!r}", False, None
    if (_tag_value(tags, "panel") or "").lower() != expected_panel:
        return False, "panel tag mismatch", False, None

    try:
        body = json.loads(event["content"])
    except (json.JSONDecodeError, RecursionError) as exc:
        return False, f"review content is not valid JSON: {exc}", False, None
    if not isinstance(body, dict):
        return False, "review content must be a JSON object", False, None
    if body.get("schema") != PR_REVIEW_SCHEMA_V1:
        return False, f"unsupported review schema {body.get('schema')!r}", False, None
    if body.get("repo") != expected_repo:
        return False, "content.repo mismatch", False, None
    body_pr = body.get("pr")
    if not _is_strict_int(body_pr) or body_pr != int(expected_pr):
        return False, "content.pr mismatch", False, None
    body_commit = body.get("commit")
    if not isinstance(body_commit, str) or body_commit.lower() != expected_sha:
        return False, "content.commit mismatch", False, None
    body_verdict = body.get("verdict")
    if not isinstance(body_verdict, str) or body_verdict.strip().lower() != tag_verdict:
        return False, "content.verdict mismatch", False, None

    summary = body.get("summary")
    if not isinstance(summary, str) or not summary.strip() or len(summary) > _MAX_PR_REVIEW_SUMMARY_CHARS:
        return False, "content.summary must be a non-empty bounded string", False, None

    raw_blocking = body.get("blocking", [])
    if not isinstance(raw_blocking, list) or len(raw_blocking) > _MAX_PR_REVIEW_ITEMS:
        return False, "content.blocking must be a bounded array", False, None
    blocking: list[dict[str, str]] = []
    for item in raw_blocking:
        if not isinstance(item, dict):
            return False, "blocking entry must be an object", False, None
        sev = item.get("severity")
        loc = item.get("location")
        issue = item.get("issue")
        fix = item.get("fix")
        if not isinstance(sev, str) or sev.strip().upper() not in _VALID_BLOCKING_SEVERITIES:
            return False, "blocking.severity must be P0 or P1", False, None
        if not isinstance(loc, str) or not loc.strip() or len(loc) > _MAX_PR_REVIEW_LOCATION_CHARS:
            return False, "blocking.location must be a non-empty bounded string", False, None
        if not isinstance(issue, str) or not issue.strip() or len(issue) > _MAX_PR_REVIEW_ITEM_TEXT_CHARS:
            return False, "blocking.issue must be a non-empty bounded string", False, None
        if not isinstance(fix, str) or not fix.strip() or len(fix) > _MAX_PR_REVIEW_ITEM_TEXT_CHARS:
            return False, "blocking.fix must be a non-empty bounded string", False, None
        blocking.append(
            {
                "severity": sev.strip().upper(),
                "location": loc.strip(),
                "issue": issue.strip(),
                "fix": fix.strip(),
            }
        )
    if tag_verdict == "approve" and blocking:
        return False, "approve verdict must not contain blocking findings", False, None
    if tag_verdict == "request_changes" and not blocking:
        return False, "request_changes verdict must include at least one P0/P1 blocking finding", False, None

    raw_non_blocking = body.get("non_blocking", [])
    if not isinstance(raw_non_blocking, list) or len(raw_non_blocking) > _MAX_PR_REVIEW_ITEMS:
        return False, "content.non_blocking must be a bounded array", False, None
    non_blocking: list[dict[str, str]] = []
    for item in raw_non_blocking:
        if not isinstance(item, dict):
            return False, "non_blocking entry must be an object", False, None
        sev = item.get("severity")
        loc = item.get("location")
        note = item.get("note")
        if not isinstance(sev, str) or sev.strip().upper() not in _VALID_NON_BLOCKING_SEVERITIES:
            return False, "non_blocking.severity must be P2 or P3", False, None
        if not isinstance(loc, str) or not loc.strip() or len(loc) > _MAX_PR_REVIEW_LOCATION_CHARS:
            return False, "non_blocking.location must be a non-empty bounded string", False, None
        if not isinstance(note, str) or not note.strip() or len(note) > _MAX_PR_REVIEW_ITEM_TEXT_CHARS:
            return False, "non_blocking.note must be a non-empty bounded string", False, None
        non_blocking.append(
            {
                "severity": sev.strip().upper(),
                "location": loc.strip(),
                "note": note.strip(),
            }
        )

    raw_checks = body.get("checks", [])
    if not isinstance(raw_checks, list) or len(raw_checks) > _MAX_PR_REVIEW_ITEMS:
        return False, "content.checks must be a bounded array", False, None
    checks: list[str] = []
    for item in raw_checks:
        if not isinstance(item, str) or not item.strip() or len(item) > _MAX_PR_REVIEW_CHECK_CHARS:
            return False, "checks entries must be non-empty bounded strings", False, None
        checks.append(item.strip())

    computed_id = compute_nostr_event_id(event)
    if event["id"].lower() != computed_id:
        return False, "event id does not match canonical NIP-01 hash", False, None
    sig = event["sig"].lower()
    if not verify_bip340(bytes.fromhex(computed_id), pubkey, sig):
        return False, "BIP-340 Schnorr signature verification failed", True, None

    normalized = {
        "reviewer": pinned_reviewer,
        "pubkey": pubkey,
        "event_id": computed_id,
        "created_at": int(event["created_at"]),
        "verdict": tag_verdict,
        "summary": summary.strip(),
        "blocking": blocking,
        "non_blocking": non_blocking,
        "checks": checks,
    }
    return (
        True,
        f"VERIFIED kind:31981 review {computed_id[:12]}… by {pinned_reviewer} ({tag_verdict})",
        True,
        normalized,
    )


def verify_pr_review_event(
    event: dict[str, Any],
    *,
    expected_reviewers_by_pubkey: dict[str, str],
    expected_panel_pubkey: str,
    expected_repo: str,
    expected_pr: int,
    expected_head_sha: str,
) -> tuple[bool, str, dict[str, Any] | None]:
    ok, detail, _, normalized = _verify_pr_review_event_detailed(
        event,
        expected_reviewers_by_pubkey=expected_reviewers_by_pubkey,
        expected_panel_pubkey=expected_panel_pubkey,
        expected_repo=expected_repo,
        expected_pr=expected_pr,
        expected_head_sha=expected_head_sha,
    )
    return ok, detail, normalized


def collect_verified_pr_reviews(
    source_batches: list[tuple[str, list[dict[str, Any]]]],
    *,
    reviewers: list[tuple[str, str]],
    expected_panel_pubkey: str,
    expected_repo: str,
    expected_pr: int,
    expected_head_sha: str,
) -> dict[str, dict[str, Any]]:
    """Collect the newest BIP-340-verified kind:31981 review per pinned reviewer across sources."""
    by_pubkey = {pub.lower(): name for name, pub in reviewers}
    latest_by_name: dict[str, dict[str, Any]] = {}
    for source, candidates in source_batches:
        bip340_checks = 0
        for candidate in candidates:
            try:
                ok, _, bip340_performed, parsed = _verify_pr_review_event_detailed(
                    candidate,
                    expected_reviewers_by_pubkey=by_pubkey,
                    expected_panel_pubkey=expected_panel_pubkey,
                    expected_repo=expected_repo,
                    expected_pr=expected_pr,
                    expected_head_sha=expected_head_sha,
                )
                if bip340_performed:
                    bip340_checks += 1
            except Exception:  # noqa: BLE001 - fail closed per candidate
                ok, parsed = False, None
            if ok and parsed is not None:
                name = parsed["reviewer"]
                prev = latest_by_name.get(name)
                if (
                    prev is None
                    or parsed["created_at"] > prev["created_at"]
                    or (
                        parsed["created_at"] == prev["created_at"]
                        and parsed["event_id"] < prev["event_id"]
                    )
                ):
                    parsed["source"] = source
                    latest_by_name[name] = parsed
            if bip340_checks >= _MAX_BIP340_CHECKS:
                break
    return latest_by_name


def _escape_md_inline(text: str, *, max_chars: int = 400) -> str:
    """Strictly neutralize HTML, Markdown tables, links, mentions, and control chars in untrusted text."""
    cleaned = _CTRL_CHARS_RE.sub("", text)
    cleaned = " ".join(cleaned.replace("\r", " ").replace("\n", " ").split())
    if len(cleaned) > max_chars:
        cleaned = cleaned[: max_chars - 1] + "…"
    cleaned = (
        cleaned.replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace('"', "&quot;")
        .replace("'", "&#39;")
        .replace("|", "\\|")
        .replace("`", "\\`")
        .replace("[", "\\[")
        .replace("]", "\\]")
        .replace("@", "@\u200b")
    )
    return cleaned


def _escape_code_span(text: str, *, max_chars: int = 256) -> str:
    cleaned = _CTRL_CHARS_RE.sub("", text)
    cleaned = " ".join(cleaned.replace("\r", " ").replace("\n", " ").split())
    if len(cleaned) > max_chars:
        cleaned = cleaned[: max_chars - 1] + "…"
    cleaned = cleaned.replace("`", "'").replace("|", "\\|").replace("<", "&lt;").replace(">", "&gt;")
    return f"`{cleaned}`"


def render_pr_review_summary_markdown(
    *,
    repo: str,
    pr: int,
    head_sha: str,
    panel_pubkey: str,
    reviewers: list[tuple[str, str]],
    verified_by_name: dict[str, dict[str, Any]],
) -> str:
    """Render a strictly escaped GitHub PR comment summarizing verified kind:31981 reviews."""
    sha_lower = head_sha.strip().lower()
    marker = f"<!-- civilist-pr-review:{sha_lower} -->"
    lines: list[str] = [
        marker,
        f"### Civilist Signed PR Review Trail (`{sha_lower[:12]}`)",
        "",
        "| Reviewer | Verdict | Summary | Attestation |",
        "| --- | --- | --- | --- |",
    ]
    blocking_rows: list[str] = []
    detail_rows: list[str] = []

    for name, pub in reviewers:
        rev = verified_by_name.get(name)
        if rev is None:
            lines.append(f"| `{name}` | Pending | — | — |")
            continue
        verdict_label = "APPROVE" if rev["verdict"] == "approve" else "REQUEST_CHANGES"
        summary_safe = _escape_md_inline(rev["summary"], max_chars=_MAX_PR_REVIEW_SUMMARY_CHARS)
        lines.append(f"| `{name}` | **{verdict_label}** | {summary_safe} | `{rev['event_id'][:12]}…` |")

        for finding in rev["blocking"]:
            blocking_rows.append(
                f"- **{finding['severity']}** (`{name}`) {_escape_code_span(finding['location'])}: "
                f"{_escape_md_inline(finding['issue'], max_chars=600)} "
                f"— *Fix:* {_escape_md_inline(finding['fix'], max_chars=600)}"
            )

        detail_rows.append(
            f"- **`{name}`** (`{pub[:12]}…`, event `{rev['event_id']}`): **{verdict_label}**"
        )
        for nb in rev["non_blocking"]:
            detail_rows.append(
                f"  - {nb['severity']} {_escape_code_span(nb['location'])}: "
                f"{_escape_md_inline(nb['note'], max_chars=500)}"
            )
        if rev["checks"]:
            safe_checks = ", ".join(_escape_code_span(c, max_chars=120) for c in rev["checks"])
            detail_rows.append(f"  - Checks: {safe_checks}")

    if blocking_rows:
        lines.extend(["", "#### Blocking Findings (`P0`/`P1`)", ""])
        lines.extend(blocking_rows)

    if detail_rows:
        lines.extend(
            [
                "",
                "<details>",
                "<summary>Non-blocking notes, checks, and Nostr kind:31981 event IDs</summary>",
                "",
            ]
        )
        lines.extend(detail_rows)
        lines.extend(["", "</details>"])

    lines.extend(
        [
            "",
            (
                f"_Verified BIP-340 `kind:31981` reviews for `{repo}#{pr}@{sha_lower[:12]}` "
                f"(panel `{panel_pubkey.lower()[:12]}…`). Individual reviews are informational only; "
                "formal GitHub PR approval remains strictly gated by a threshold-signed `kind:31980` FROST attestation._"
            ),
        ]
    )
    rendered = "\n".join(lines) + "\n"
    encoded = rendered.encode("utf-8")
    if len(encoded) > _MAX_REVIEW_SUMMARY_BYTES:
        suffix = "\n\n_(Summary truncated to 32 KiB limit.)_\n"
        budget = _MAX_REVIEW_SUMMARY_BYTES - len(suffix.encode("utf-8"))
        rendered = encoded[:budget].decode("utf-8", errors="ignore") + suffix
    return rendered


def parse_relays(relays_arg: str | None) -> list[str]:
    if not relays_arg:
        return []
    seen: set[str] = set()
    relays: list[str] = []
    for raw in relays_arg.split(","):
        url = raw.strip()
        if url and url not in seen:
            seen.add(url)
            relays.append(url)
    return relays


def _encode_ws_frame(opcode: int, payload: bytes, *, mask_key: bytes | None = None) -> bytes:
    """Encode a single FIN=1 client-masked RFC-6455 WebSocket frame."""
    key = os.urandom(4) if mask_key is None else mask_key
    if len(key) != 4:
        raise ValueError("WebSocket mask_key must be exactly 4 bytes")
    fin_opcode = 0x80 | (opcode & 0x0F)
    length = len(payload)
    if length < 126:
        header = struct.pack("!BB", fin_opcode, 0x80 | length)
    elif length < 65536:
        header = struct.pack("!BBH", fin_opcode, 0x80 | 126, length)
    else:
        header = struct.pack("!BBQ", fin_opcode, 0x80 | 127, length)
    masked = bytes(b ^ key[i & 3] for i, b in enumerate(payload))
    return header + key + masked


def _ensure_buffered(sock: socket.socket, buf: bytearray, n: int, deadline: float) -> None:
    while len(buf) < n:
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            raise TimeoutError("WebSocket read timed out")
        sock.settimeout(remaining)
        chunk = sock.recv(max(4096, n - len(buf)))
        if not chunk:
            raise EOFError("WebSocket connection closed unexpectedly")
        buf.extend(chunk)


def _recv_exact(sock: socket.socket, buf: bytearray, n: int, deadline: float) -> bytes:
    _ensure_buffered(sock, buf, n, deadline)
    out = bytes(buf[:n])
    del buf[:n]
    return out


def _read_ws_frame(sock: socket.socket, buf: bytearray, deadline: float) -> tuple[bool, int, bytes]:
    # Wait for the full frame before deleting from `buf` so a TimeoutError mid-frame
    # leaves the frame boundary intact for the caller's next read.
    _ensure_buffered(sock, buf, 2, deadline)
    b1, b2 = buf[0], buf[1]
    if b1 & 0x70:
        raise ValueError("unsupported WebSocket RSV bits set")
    fin = bool(b1 & 0x80)
    opcode = b1 & 0x0F
    masked = bool(b2 & 0x80)
    length = b2 & 0x7F
    offset = 2
    if length == 126:
        _ensure_buffered(sock, buf, offset + 2, deadline)
        length = struct.unpack_from("!H", buf, offset)[0]
        offset += 2
    elif length == 127:
        _ensure_buffered(sock, buf, offset + 8, deadline)
        length = struct.unpack_from("!Q", buf, offset)[0]
        offset += 8
    if length > _MAX_WS_FRAME_BYTES:
        raise ValueError(f"WebSocket frame exceeds {_MAX_WS_FRAME_BYTES} byte limit ({length} bytes)")
    mask_key: bytes | None = None
    if masked:
        _ensure_buffered(sock, buf, offset + 4, deadline)
        mask_key = bytes(buf[offset : offset + 4])
        offset += 4
    total_len = offset + length
    _ensure_buffered(sock, buf, total_len, deadline)
    payload = bytes(buf[offset:total_len])
    del buf[:total_len]
    if mask_key is not None:
        payload = bytes(b ^ mask_key[i & 3] for i, b in enumerate(payload))
    return fin, opcode, payload


def _read_ws_message(
    sock: socket.socket,
    buf: bytearray,
    deadline: float,
    *,
    on_pong: Callable[[bytes], None] | None = None,
) -> tuple[int, bytes] | None:
    """Read one complete (possibly fragmented) data message, handling interleaved control frames."""
    data_opcode: int | None = None
    fragments: list[bytes] = []
    total_bytes = 0
    while True:
        frame_deadline = deadline if data_opcode is None else max(deadline, time.monotonic() + 5.0)
        fin, opcode, payload = _read_ws_frame(sock, buf, frame_deadline)
        if opcode == 0x8:  # Close
            return None
        if opcode == 0x9:  # Ping
            if not fin or len(payload) > 125:
                raise ValueError("invalid WebSocket ping control frame")
            sock.sendall(_encode_ws_frame(0xA, payload))
            continue
        if opcode == 0xA:  # Pong
            if not fin or len(payload) > 125:
                raise ValueError("invalid WebSocket pong control frame")
            if on_pong is not None:
                on_pong(payload)
            continue
        if opcode == 0x0:  # Continuation
            if data_opcode is None:
                raise ValueError("unexpected WebSocket continuation frame")
        elif opcode in (0x1, 0x2):  # Text or Binary
            if data_opcode is not None:
                raise ValueError("nested WebSocket data frame before previous message completed")
            data_opcode = opcode
        else:
            raise ValueError(f"unsupported WebSocket opcode: 0x{opcode:x}")

        total_bytes += len(payload)
        if total_bytes > _MAX_WS_FRAME_BYTES:
            raise ValueError(f"WebSocket message exceeds {_MAX_WS_FRAME_BYTES} byte limit")
        fragments.append(payload)
        if len(fragments) > _MAX_WS_FRAGMENTS:
            raise ValueError(f"WebSocket message exceeds {_MAX_WS_FRAGMENTS} fragment limit")
        if fin:
            assert data_opcode is not None
            return data_opcode, b"".join(fragments)


def _read_http_upgrade_response(sock: socket.socket, buf: bytearray, deadline: float) -> tuple[str, dict[str, str]]:
    while True:
        header_end = buf.find(b"\r\n\r\n")
        if header_end != -1:
            if header_end + 4 > _MAX_HTTP_HEADER_BYTES:
                raise ValueError("HTTP upgrade response headers exceed size limit")
            break
        if len(buf) >= _MAX_HTTP_HEADER_BYTES:
            raise ValueError("HTTP upgrade response headers exceed size limit")
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            raise TimeoutError("WebSocket handshake timed out")
        sock.settimeout(remaining)
        to_read = min(4096, _MAX_HTTP_HEADER_BYTES - len(buf) + 4)
        chunk = sock.recv(to_read)
        if not chunk:
            raise EOFError("relay closed connection during WebSocket handshake")
        buf.extend(chunk)
    raw_headers = bytes(buf[:header_end]).decode("iso-8859-1")
    del buf[: header_end + 4]
    lines = raw_headers.split("\r\n")
    status_line = lines[0] if lines else ""
    headers: dict[str, str] = {}
    for line in lines[1:]:
        if ":" in line:
            k, v = line.split(":", 1)
            headers[k.strip().lower()] = v.strip()
    return status_line, headers


def fetch_relay_events(
    relay_url: str,
    *,
    kinds: list[int],
    authors: list[str],
    d_tags: list[str],
    timeout_secs: float = 10.0,
    limit: int = 10,
) -> list[dict[str, Any]]:
    """Query a Nostr relay over RFC-6455 WebSocket for parameterized replaceable events."""
    if not kinds or not all(_is_strict_int(k) and k >= 0 for k in kinds):
        raise ValueError("kinds must be a non-empty list of non-negative integers")
    if not authors or not all(isinstance(a, str) and _HEX64.fullmatch(a) for a in authors):
        raise ValueError("authors must be a non-empty list of 64-char hex pubkeys")
    if timeout_secs <= 0:
        raise ValueError("timeout_secs must be positive")
    bounded_limit = max(1, min(int(limit), _MAX_RELAY_EVENTS))

    parsed = urllib.parse.urlparse(relay_url)
    scheme = parsed.scheme.lower()
    if scheme not in ("wss", "ws"):
        raise ValueError(f"unsupported relay scheme {parsed.scheme!r} (expected wss://)")
    host = parsed.hostname
    if not host:
        raise ValueError(f"relay URL missing hostname: {relay_url!r}")
    if scheme == "ws" and host.lower() not in _LOOPBACK_HOSTS:
        raise ValueError(f"plaintext ws:// is only allowed for loopback hosts, refusing {relay_url!r}")

    default_port = 443 if scheme == "wss" else 80
    port = parsed.port or default_port
    path = parsed.path or "/"
    if parsed.query:
        path = f"{path}?{parsed.query}"
    if "\r" in path or "\n" in path or "\r" in host or "\n" in host:
        raise ValueError("relay URL must not contain CR or LF characters")
    host_header = f"[{host}]" if ":" in host else host
    if port != default_port:
        host_header = f"{host_header}:{port}"

    deadline = time.monotonic() + timeout_secs
    raw_sock = socket.create_connection((host, port), timeout=timeout_secs)
    sock: socket.socket = raw_sock
    try:
        if scheme == "wss":
            ctx = ssl.create_default_context()
            sock = ctx.wrap_socket(raw_sock, server_hostname=host)
        sock.settimeout(max(0.1, deadline - time.monotonic()))

        ws_key = base64.b64encode(os.urandom(16)).decode("ascii")
        expected_accept = base64.b64encode(
            hashlib.sha1((ws_key + _WS_MAGIC_GUID).encode("ascii")).digest()
        ).decode("ascii")
        request = (
            f"GET {path} HTTP/1.1\r\n"
            f"Host: {host_header}\r\n"
            "Upgrade: websocket\r\n"
            "Connection: Upgrade\r\n"
            f"Sec-WebSocket-Key: {ws_key}\r\n"
            "Sec-WebSocket-Version: 13\r\n"
            "User-Agent: civilist-pr-quorum-verifier/1.0\r\n"
            "\r\n"
        ).encode("ascii")
        sock.sendall(request)

        buf = bytearray()
        status_line, headers = _read_http_upgrade_response(sock, buf, deadline)
        status_parts = status_line.split()
        if len(status_parts) < 2 or status_parts[1] != "101":
            raise ValueError(f"WebSocket upgrade rejected: {status_line!r}")
        if headers.get("sec-websocket-accept") != expected_accept:
            raise ValueError("WebSocket Sec-WebSocket-Accept mismatch")

        sub_id = f"civilist-pr-{os.urandom(6).hex()}"
        req_payload = json.dumps(
            [
                "REQ",
                sub_id,
                {
                    "kinds": kinds,
                    "authors": [a.lower() for a in authors],
                    "#d": d_tags,
                    "limit": bounded_limit,
                },
            ],
            separators=(",", ":"),
        ).encode("utf-8")
        sock.sendall(_encode_ws_frame(0x1, req_payload))

        events: list[dict[str, Any]] = []
        while len(events) < _MAX_RELAY_EVENTS:
            msg = _read_ws_message(sock, buf, deadline)
            if msg is None:
                break
            opcode, payload = msg
            if opcode != 0x1:
                continue
            try:
                frame = json.loads(payload.decode("utf-8"))
            except (UnicodeDecodeError, json.JSONDecodeError, RecursionError):
                continue
            if not isinstance(frame, list) or not frame:
                continue
            msg_type = frame[0]
            if msg_type == "EVENT" and len(frame) >= 3 and frame[1] == sub_id and isinstance(frame[2], dict):
                events.append(frame[2])
            elif msg_type in ("EOSE", "CLOSED") and len(frame) >= 2 and frame[1] == sub_id:
                break

        try:
            close_req = json.dumps(["CLOSE", sub_id], separators=(",", ":")).encode("utf-8")
            sock.sendall(_encode_ws_frame(0x1, close_req))
            sock.sendall(_encode_ws_frame(0x8, b""))
        except OSError:
            pass
        return events
    finally:
        try:
            sock.close()
        except OSError:
            pass


def fetch_relay_approval_events(
    relay_url: str,
    *,
    group_pubkey: str,
    d_tags: list[str],
    timeout_secs: float = 10.0,
) -> list[dict[str, Any]]:
    """Query a Nostr relay over RFC-6455 WebSocket for kind:31980 events by group_pubkey & #d."""
    if not _HEX64.fullmatch(group_pubkey):
        raise ValueError("group_pubkey must be 64-char hex")
    return fetch_relay_events(
        relay_url,
        kinds=[PR_APPROVAL_KIND],
        authors=[group_pubkey.lower()],
        d_tags=d_tags,
        timeout_secs=timeout_secs,
        limit=10,
    )


def _load_candidates_from_text(
    raw: str,
    *,
    max_comments: int = _MAX_COMMENTS_SCANNED,
    max_candidates: int = _MAX_TOTAL_CANDIDATES,
) -> list[dict[str, Any]]:
    candidates: list[dict[str, Any]] = []
    try:
        parsed = json.loads(raw)
        if isinstance(parsed, dict) and "kind" in parsed:
            candidates.append(parsed)
        elif isinstance(parsed, list):
            # Scan newest entries first so recent valid approvals are not crowded out by older comments.
            for entry in reversed(parsed[-max_comments:] if max_comments > 0 else []):
                if len(candidates) >= max_candidates:
                    break
                remaining = max_candidates - len(candidates)
                if isinstance(entry, dict) and "kind" in entry:
                    candidates.append(entry)
                elif isinstance(entry, dict) and isinstance(entry.get("body"), str):
                    candidates.extend(
                        extract_candidate_events_from_text(
                            entry["body"],
                            max_candidates=min(_MAX_CANDIDATES_PER_TEXT, remaining),
                        )
                    )
                elif isinstance(entry, str):
                    candidates.extend(
                        extract_candidate_events_from_text(
                            entry,
                            max_candidates=min(_MAX_CANDIDATES_PER_TEXT, remaining),
                        )
                    )
    except (json.JSONDecodeError, RecursionError):
        candidates.extend(extract_candidate_events_from_text(raw, max_candidates=max_candidates))
    return candidates[:max_candidates]


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Verify Civilist FROST PR quorum (kind:31980) or individual reviews (kind:31981).")
    parser.add_argument(
        "--mode",
        choices=["quorum", "reviews"],
        default="quorum",
        help="Verification mode: 'quorum' (3-of-3 kind:31980 gate, default) or 'reviews' (individual kind:31981 trail)",
    )
    parser.add_argument("--group-pubkey", required=True, help="Pinned 64-hex derived Giza group public key")
    parser.add_argument("--repo", required=True, help="GitHub repo (owner/name)")
    parser.add_argument("--pr", required=True, type=int, help="Pull request number")
    parser.add_argument("--head-sha", required=True, help="Exact PR head commit SHA")
    parser.add_argument(
        "--relays",
        default="",
        help="Optional comma-separated Nostr relay URLs (e.g. wss://relay.twentyone.ist)",
    )
    parser.add_argument(
        "--relay-timeout",
        type=float,
        default=10.0,
        help="Per-relay WebSocket timeout in seconds (default: 10.0)",
    )
    parser.add_argument(
        "--event-file",
        help="Optional path to a JSON event file OR JSON array of GitHub PR comment bodies",
    )
    parser.add_argument(
        "--reviewers",
        default="",
        help="Comma-separated name=64hex reviewer pins for --mode reviews",
    )
    parser.add_argument(
        "--summary-out",
        default="",
        help="Optional output path for rendered Markdown PR review summary (--mode reviews)",
    )
    args = parser.parse_args(argv)

    relays = parse_relays(args.relays)
    sha_lower = args.head_sha.strip().lower()
    exact_d = f"{args.repo}#{args.pr}:{sha_lower}"
    d_tags = [exact_d] if exact_d == exact_d.lower() else [exact_d, exact_d.lower()]

    if args.mode == "reviews":
        reviewers = parse_reviewers(args.reviewers)
        if not reviewers:
            print("FAIL: --reviewers is required in --mode reviews", file=sys.stderr)
            return 2
        source_batches: list[tuple[str, list[dict[str, Any]]]] = []
        author_pubkeys = [pub for _, pub in reviewers]
        for relay_url in relays:
            try:
                relay_events = fetch_relay_events(
                    relay_url,
                    kinds=[PR_REVIEW_KIND],
                    authors=author_pubkeys,
                    d_tags=d_tags,
                    timeout_secs=args.relay_timeout,
                    limit=_MAX_RELAY_EVENTS,
                )
                if relay_events:
                    source_batches.append((relay_url, relay_events[:_MAX_TOTAL_CANDIDATES]))
            except Exception as exc:  # noqa: BLE001 - fail soft per relay
                print(f"WARN: relay {relay_url} review query failed: {exc}", file=sys.stderr)
        if args.event_file:
            raw = Path(args.event_file).read_text(encoding="utf-8")
            file_candidates = _load_candidates_from_text(raw, max_candidates=_MAX_TOTAL_CANDIDATES)
            if file_candidates:
                source_batches.append(("event-file", file_candidates))

        verified_by_name = collect_verified_pr_reviews(
            source_batches,
            reviewers=reviewers,
            expected_panel_pubkey=args.group_pubkey,
            expected_repo=args.repo,
            expected_pr=args.pr,
            expected_head_sha=args.head_sha,
        )
        if verified_by_name and args.summary_out:
            md = render_pr_review_summary_markdown(
                repo=args.repo,
                pr=args.pr,
                head_sha=args.head_sha,
                panel_pubkey=args.group_pubkey,
                reviewers=reviewers,
                verified_by_name=verified_by_name,
            )
            Path(args.summary_out).write_text(md, encoding="utf-8")
        print(
            json.dumps(
                {
                    "verified_count": len(verified_by_name),
                    "reviewers": {name: rev["verdict"] for name, rev in verified_by_name.items()},
                },
                sort_keys=True,
            )
        )
        return 0

    # Keep candidate lists and BIP-340 verification budgets strictly independent per source so
    # forged/bad-signature events from one relay (or from comments) can never starve another
    # relay or the PR comment fallback.
    source_batches = []

    if relays:
        for relay_url in relays:
            try:
                relay_events = fetch_relay_approval_events(
                    relay_url,
                    group_pubkey=args.group_pubkey,
                    d_tags=d_tags,
                    timeout_secs=args.relay_timeout,
                )
                if relay_events:
                    source_batches.append((relay_url, relay_events[:_MAX_TOTAL_CANDIDATES]))
            except Exception as exc:  # noqa: BLE001 - fail soft per relay so fallback relay/comments still work
                print(f"WARN: relay {relay_url} query failed: {exc}", file=sys.stderr)

    if args.event_file:
        raw = Path(args.event_file).read_text(encoding="utf-8")
        file_candidates = _load_candidates_from_text(raw, max_candidates=_MAX_TOTAL_CANDIDATES)
        if file_candidates:
            source_batches.append(("event-file", file_candidates))
    elif not relays:
        raw = sys.stdin.read()
        stdin_candidates = _load_candidates_from_text(raw, max_candidates=_MAX_TOTAL_CANDIDATES)
        if stdin_candidates:
            source_batches.append(("stdin", stdin_candidates))

    if not source_batches:
        print("FAIL: No Civilist kind:31980 PR quorum approval event found.", file=sys.stderr)
        return 1

    last_reason = "no valid approval matched"
    for source, source_candidates in source_batches:
        bip340_checks = 0
        for candidate in source_candidates:
            try:
                ok, detail, bip340_performed = _verify_pr_approval_event_detailed(
                    candidate,
                    expected_group_pubkey=args.group_pubkey,
                    expected_repo=args.repo,
                    expected_pr=args.pr,
                    expected_head_sha=args.head_sha,
                )
                if bip340_performed:
                    bip340_checks += 1
            except Exception as exc:  # noqa: BLE001 - fail closed per candidate, never crash before valid entries
                ok, detail = False, f"malformed candidate event: {exc}"
            if ok:
                print(f"{detail} (source: {source})")
                return 0
            last_reason = detail
            if bip340_checks >= _MAX_BIP340_CHECKS:
                last_reason = f"exceeded maximum BIP-340 verification budget ({_MAX_BIP340_CHECKS}) for source {source}"
                break

    print(f"FAIL: {last_reason}", file=sys.stderr)
    return 1


if __name__ == "__main__":
    raise SystemExit(main())
