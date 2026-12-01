"""Zero-dependency unit tests for verify_pr_quorum.py (BIP-340 vectors + DoS hardening)."""

from __future__ import annotations

import hashlib
import json
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

from verify_pr_quorum import (
    PR_APPROVAL_KIND,
    _G,
    _N,
    _P,
    _point_mul,
    _tagged_hash,
    compute_nostr_event_id,
    main,
    verify_bip340,
    verify_pr_approval_event,
)


def _sign_bip340_test_only(msg32: bytes, privkey_int: int, aux32: bytes = b"\x00" * 32) -> tuple[str, str]:
    """Reference BIP-340 signer strictly for unit test fixture generation."""
    p_pt = _point_mul(_G, privkey_int)
    assert p_pt is not None
    d = privkey_int if p_pt[1] % 2 == 0 else _N - privkey_int
    pub_bytes = p_pt[0].to_bytes(32, "big")
    t = bytes(a ^ b for a, b in zip(d.to_bytes(32, "big"), _tagged_hash("BIP0340/aux", aux32)))
    k0 = int.from_bytes(_tagged_hash("BIP0340/nonce", t + pub_bytes + msg32), "big") % _N
    assert k0 != 0
    r_pt = _point_mul(_G, k0)
    assert r_pt is not None
    k = k0 if r_pt[1] % 2 == 0 else _N - k0
    r_bytes = r_pt[0].to_bytes(32, "big")
    e = int.from_bytes(_tagged_hash("BIP0340/challenge", r_bytes + pub_bytes + msg32), "big") % _N
    s = (k + e * d) % _N
    sig_hex = (r_bytes + s.to_bytes(32, "big")).hex()
    return pub_bytes.hex(), sig_hex


def make_signed_approval(
    privkey_int: int = 3,
    *,
    repo: str = "civil-ist/giza-kmp",
    pr: int = 5,
    head_sha: str = "d4ce1981677d6d10a48ffe77cc30f60f6f9d7650",
    verdict: str = "approve",
    summary: str = "2-of-3 panel verified tests and diff",
) -> tuple[str, dict]:
    p_pt = _point_mul(_G, privkey_int)
    assert p_pt is not None
    pubkey_hex = p_pt[0].to_bytes(32, "big").hex()
    content = json.dumps(
        {
            "repo": repo,
            "pr": pr,
            "head_sha": head_sha,
            "verdict": verdict,
            "summary": summary,
        },
        sort_keys=True,
        separators=(",", ":"),
    )
    event = {
        "pubkey": pubkey_hex,
        "created_at": 1796154000,
        "kind": PR_APPROVAL_KIND,
        "tags": [
            ["d", f"{repo}#{pr}:{head_sha}"],
            ["repo", repo],
            ["pr", str(pr)],
            ["commit", head_sha],
            ["verdict", verdict],
        ],
        "content": content,
    }
    event["id"] = compute_nostr_event_id(event)
    _, event["sig"] = _sign_bip340_test_only(bytes.fromhex(event["id"]), privkey_int)
    return pubkey_hex, event


class PrQuorumVerifierTests(unittest.TestCase):
    def test_official_bip340_vector_0_and_invalid_bounds(self) -> None:
        # BIP-340 test vector 0 (d=3, msg=00..00, aux=00..00)
        pubkey_hex = "f9308a019258c31049344f85f89d5229b531c845836f99b08601f113bce036f9"
        msg = bytes.fromhex("0000000000000000000000000000000000000000000000000000000000000000")
        sig_hex = (
            "e907831f80848d1069a5371b402410364bdf1c5f8307b0084c55f1ce2dca8215"
            "25f66a4a85ea8b71e482a74f382d2ce5ebeee8fdb2172f477df4900d310536c0"
        )
        self.assertTrue(verify_bip340(msg, pubkey_hex, sig_hex))
        # Wrong message fails
        self.assertFalse(verify_bip340(hashlib.sha256(b"other").digest(), pubkey_hex, sig_hex))
        # r >= P fails
        self.assertFalse(verify_bip340(msg, pubkey_hex, _P.to_bytes(32, "big").hex() + sig_hex[64:]))
        # s >= N fails
        self.assertFalse(verify_bip340(msg, pubkey_hex, sig_hex[:64] + _N.to_bytes(32, "big").hex()))
        # Non-hex fails
        self.assertFalse(verify_bip340(msg, "z" * 64, sig_hex))

    def test_valid_group_signed_approval_passes(self) -> None:
        pub, ev = make_signed_approval(privkey_int=7)
        ok, msg = verify_pr_approval_event(
            ev,
            expected_group_pubkey=pub,
            expected_repo="civil-ist/giza-kmp",
            expected_pr=5,
            expected_head_sha="d4ce1981677d6d10a48ffe77cc30f60f6f9d7650",
        )
        self.assertTrue(ok, msg)

    def test_wrong_commit_sha_or_pr_or_group_pubkey_fails_closed(self) -> None:
        pub, ev = make_signed_approval(privkey_int=11)
        other_pub, _ = make_signed_approval(privkey_int=13)

        ok, _ = verify_pr_approval_event(
            ev,
            expected_group_pubkey=pub,
            expected_repo="civil-ist/giza-kmp",
            expected_pr=5,
            expected_head_sha="deadbeef1234567890abcdef1234567890abcdef",
        )
        self.assertFalse(ok)

        ok, _ = verify_pr_approval_event(
            ev,
            expected_group_pubkey=pub,
            expected_repo="civil-ist/giza-kmp",
            expected_pr=6,
            expected_head_sha="d4ce1981677d6d10a48ffe77cc30f60f6f9d7650",
        )
        self.assertFalse(ok)

        ok, _ = verify_pr_approval_event(
            ev,
            expected_group_pubkey=other_pub,
            expected_repo="civil-ist/giza-kmp",
            expected_pr=5,
            expected_head_sha="d4ce1981677d6d10a48ffe77cc30f60f6f9d7650",
        )
        self.assertFalse(ok)

    def test_tampered_content_or_signature_fails_closed(self) -> None:
        pub, ev = make_signed_approval(privkey_int=17)
        tampered = dict(ev, content=ev["content"].replace("verified", "bypassed"))
        ok, _ = verify_pr_approval_event(
            tampered,
            expected_group_pubkey=pub,
            expected_repo="civil-ist/giza-kmp",
            expected_pr=5,
            expected_head_sha="d4ce1981677d6d10a48ffe77cc30f60f6f9d7650",
        )
        self.assertFalse(ok)

        bad_sig = dict(ev, sig=("0" if ev["sig"][0] != "0" else "1") + ev["sig"][1:])
        ok, _ = verify_pr_approval_event(
            bad_sig,
            expected_group_pubkey=pub,
            expected_repo="civil-ist/giza-kmp",
            expected_pr=5,
            expected_head_sha="d4ce1981677d6d10a48ffe77cc30f60f6f9d7650",
        )
        self.assertFalse(ok)

    def test_malformed_attacker_comments_do_not_dos_valid_approval(self) -> None:
        pub, ev = make_signed_approval(privkey_int=19)
        attacker_bad_created_at = {
            "id": "0" * 64,
            "pubkey": pub,
            "created_at": "not-an-int",
            "kind": PR_APPROVAL_KIND,
            "tags": [],
            "content": "{}",
            "sig": "0" * 128,
        }
        attacker_bad_kind = {
            "id": "0" * 64,
            "pubkey": pub,
            "created_at": 1796154000,
            "kind": None,
            "tags": "bad",
            "content": "{\"pr\": \"oops\"}",
            "sig": "0" * 128,
        }
        attacker_bool_fields = {
            "id": "0" * 64,
            "pubkey": pub,
            "created_at": True,
            "kind": PR_APPROVAL_KIND,
            "tags": [["repo", 123]],
            "content": "{}",
            "sig": "0" * 128,
        }
        comments = [
            {"body": f"```civilist-pr-quorum\n{json.dumps(attacker_bad_created_at)}\n```"},
            {"body": f"```civilist-pr-quorum\n{json.dumps(attacker_bad_kind)}\n```"},
            {"body": f"```civilist-pr-quorum\n{json.dumps(attacker_bool_fields)}\n```"},
            {"body": "```civilist-pr-quorum\n" + '{"a":' * 1500 + '0' + '}' * 1500 + "\n```"},
            {"body": f"Panel quorum reached:\n\n```civilist-pr-quorum\n{json.dumps(ev)}\n```\n"},
        ]
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "comments.json"
            path.write_text(json.dumps(comments), encoding="utf-8")
            rc = main(
                [
                    "--group-pubkey",
                    pub,
                    "--repo",
                    "civil-ist/giza-kmp",
                    "--pr",
                    "5",
                    "--head-sha",
                    "d4ce1981677d6d10a48ffe77cc30f60f6f9d7650",
                    "--event-file",
                    str(path),
                ]
            )
            self.assertEqual(rc, 0)

    def test_mismatched_d_tag_fails_closed(self) -> None:
        pub, ev = make_signed_approval(privkey_int=29)
        bad_tags = [["d", "civil-ist/giza-kmp#999:deadbeef"]] + [t for t in ev["tags"] if t[0] != "d"]
        ev_bad = dict(ev, tags=bad_tags)
        ev_bad["id"] = compute_nostr_event_id(ev_bad)
        _, ev_bad["sig"] = _sign_bip340_test_only(bytes.fromhex(ev_bad["id"]), 29)
        ok, reason = verify_pr_approval_event(
            ev_bad,
            expected_group_pubkey=pub,
            expected_repo="civil-ist/giza-kmp",
            expected_pr=5,
            expected_head_sha="d4ce1981677d6d10a48ffe77cc30f60f6f9d7650",
        )
        self.assertFalse(ok)
        self.assertIn("d tag mismatch", reason)


if __name__ == "__main__":
    unittest.main()
