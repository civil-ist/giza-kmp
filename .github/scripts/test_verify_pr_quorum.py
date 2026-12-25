"""Zero-dependency unit tests for verify_pr_quorum.py (BIP-340 vectors + DoS hardening)."""

from __future__ import annotations

import base64
import hashlib
import json
import socket
import struct
import sys
import tempfile
import threading
import time
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

from verify_pr_quorum import (
    PR_APPROVAL_KIND,
    PR_REVIEW_KIND,
    PR_REVIEW_SCHEMA_V1,
    _G,
    _MAX_HTTP_HEADER_BYTES,
    _N,
    _P,
    _WS_MAGIC_GUID,
    _encode_ws_frame,
    _point_mul,
    _read_http_upgrade_response,
    _read_ws_frame,
    _read_ws_message,
    _recv_exact,
    _tagged_hash,
    collect_verified_pr_reviews,
    compute_nostr_event_id,
    fetch_relay_approval_events,
    main,
    parse_relays,
    parse_reviewers,
    render_pr_review_summary_markdown,
    verify_bip340,
    verify_pr_approval_event,
    verify_pr_review_event,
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


def make_signed_review(
    privkey_int: int,
    *,
    reviewer: str = "pr-glm",
    panel_pubkey: str = "99" * 32,
    repo: str = "civil-ist/giza-kmp",
    pr: int = 32,
    commit: str = "d4ce1981677d6d10a48ffe77cc30f60f6f9d7650",
    verdict: str = "approve",
    summary: str = "Verified cleanly",
    blocking: list[dict] | None = None,
    non_blocking: list[dict] | None = None,
    checks: list[str] | None = None,
    created_at: int = 1796154100,
) -> tuple[str, dict]:
    p_pt = _point_mul(_G, privkey_int)
    assert p_pt is not None
    pubkey_hex = p_pt[0].to_bytes(32, "big").hex()
    content = json.dumps(
        {
            "schema": PR_REVIEW_SCHEMA_V1,
            "reviewer": reviewer,
            "repo": repo,
            "pr": pr,
            "commit": commit,
            "verdict": verdict,
            "summary": summary,
            "blocking": blocking or [],
            "non_blocking": non_blocking or [],
            "checks": checks or [],
        },
        separators=(",", ":"),
    )
    event = {
        "pubkey": pubkey_hex,
        "created_at": created_at,
        "kind": PR_REVIEW_KIND,
        "tags": [
            ["d", f"{repo}#{pr}:{commit}"],
            ["repo", repo],
            ["pr", str(pr)],
            ["commit", commit],
            ["verdict", verdict],
            ["panel", panel_pubkey],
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

    def test_extra_nip34_tags_are_accepted(self) -> None:
        pub, ev = make_signed_approval(privkey_int=31)
        ev_nip34 = dict(
            ev,
            tags=ev["tags"]
            + [
                ["a", f"30617:{pub}:giza-kmp"],
                ["e", "a" * 64],
            ],
        )
        ev_nip34["id"] = compute_nostr_event_id(ev_nip34)
        _, ev_nip34["sig"] = _sign_bip340_test_only(bytes.fromhex(ev_nip34["id"]), 31)
        ok, msg = verify_pr_approval_event(
            ev_nip34,
            expected_group_pubkey=pub,
            expected_repo="civil-ist/giza-kmp",
            expected_pr=5,
            expected_head_sha="d4ce1981677d6d10a48ffe77cc30f60f6f9d7650",
        )
        self.assertTrue(ok, msg)

    def test_parse_relays_trims_and_deduplicates(self) -> None:
        self.assertEqual(parse_relays(""), [])
        self.assertEqual(parse_relays(None), [])
        self.assertEqual(
            parse_relays(" wss://relay.twentyone.ist , , wss://relay.damus.io,wss://relay.twentyone.ist "),
            ["wss://relay.twentyone.ist", "wss://relay.damus.io"],
        )

    def test_rejects_non_loopback_plaintext_ws(self) -> None:
        pub, _ = make_signed_approval(privkey_int=37)
        with self.assertRaisesRegex(ValueError, "plaintext ws://"):
            fetch_relay_approval_events(
                "ws://relay.twentyone.ist",
                group_pubkey=pub,
                d_tags=["civil-ist/giza-kmp#5:deadbeef"],
                timeout_secs=1.0,
            )

    def test_ws_frame_roundtrip_and_oversize_rejection(self) -> None:
        s1, s2 = socket.socketpair()
        try:
            # 16-bit extended payload (> 125 bytes)
            payload = b"x" * 300
            s1.sendall(_encode_ws_frame(0x1, payload, mask_key=b"\x01\x02\x03\x04"))
            fin, opcode, decoded = _read_ws_frame(s2, bytearray(), time.monotonic() + 2.0)
            self.assertTrue(fin)
            self.assertEqual(opcode, 0x1)
            self.assertEqual(decoded, payload)

            # Oversized frame header (> 256 KiB) must be rejected immediately
            oversize_hdr = struct.pack("!BBQ", 0x81, 127, 300_000)
            s1.sendall(oversize_hdr)
            with self.assertRaisesRegex(ValueError, "exceeds"):
                _read_ws_frame(s2, bytearray(), time.monotonic() + 2.0)
        finally:
            s1.close()
            s2.close()

    def test_ws_fragmented_message_with_interleaved_ping(self) -> None:
        s1, s2 = socket.socketpair()
        try:
            def _server_send(fin: bool, opcode: int, data: bytes) -> bytes:
                b1 = (0x80 if fin else 0x00) | opcode
                return struct.pack("!BB", b1, len(data)) + data

            s1.sendall(_server_send(False, 0x1, b"hello "))
            s1.sendall(_server_send(True, 0x9, b"ping!"))
            s1.sendall(_server_send(True, 0x0, b"world"))

            msg = _read_ws_message(s2, bytearray(), time.monotonic() + 2.0)
            self.assertEqual(msg, (0x1, b"hello world"))

            # Verify client replied with a masked pong echoing "ping!"
            fin, opcode, pong_payload = _read_ws_frame(s1, bytearray(), time.monotonic() + 2.0)
            self.assertTrue(fin)
            self.assertEqual(opcode, 0xA)
            self.assertEqual(pong_payload, b"ping!")
        finally:
            s1.close()
            s2.close()

    def test_http_upgrade_header_size_limit_enforced_even_when_delimiter_arrives_in_final_chunk(self) -> None:
        # Case 1: header crosses 16 KiB in the same chunk containing \r\n\r\n -> must fail
        s1, s2 = socket.socketpair()
        try:
            prefix = b"HTTP/1.1 101 Switching Protocols\r\nX-Pad: "
            pad_len = _MAX_HTTP_HEADER_BYTES - len(prefix) - 4 + 1  # 1 byte over 16 KiB
            oversized = prefix + (b"a" * pad_len) + b"\r\n\r\n"
            self.assertEqual(len(oversized), _MAX_HTTP_HEADER_BYTES + 1)
            sender = threading.Thread(target=s1.sendall, args=(oversized,), daemon=True)
            sender.start()
            with self.assertRaisesRegex(ValueError, "exceed size limit"):
                _read_http_upgrade_response(s2, bytearray(), time.monotonic() + 2.0)
            sender.join(timeout=1.0)
        finally:
            s1.close()
            s2.close()

        # Case 2: exact 16 KiB header followed by trailing WS bytes -> must succeed and preserve trailing bytes
        s1, s2 = socket.socketpair()
        try:
            prefix = b"HTTP/1.1 101 Switching Protocols\r\nX-Pad: "
            pad_len = _MAX_HTTP_HEADER_BYTES - len(prefix) - 4  # exact 16 KiB
            exact = prefix + (b"b" * pad_len) + b"\r\n\r\n"
            self.assertEqual(len(exact), _MAX_HTTP_HEADER_BYTES)
            trailing = b"WS-TRAIL"
            sender = threading.Thread(target=s1.sendall, args=(exact + trailing,), daemon=True)
            sender.start()
            buf = bytearray()
            status, headers = _read_http_upgrade_response(s2, buf, time.monotonic() + 2.0)
            sender.join(timeout=1.0)
            self.assertEqual(status, "HTTP/1.1 101 Switching Protocols")
            self.assertEqual(len(headers["x-pad"]), pad_len)
            self.assertEqual(_recv_exact(s2, buf, len(trailing), time.monotonic() + 2.0), trailing)
        finally:
            s1.close()
            s2.close()

    def _run_mock_nostr_relay(
        self,
        events_to_send: list[dict],
        *,
        fragment_first_event: bool = False,
    ) -> tuple[str, list[list], threading.Thread]:
        """Spin up a minimal single-connection loopback RFC-6455 Nostr relay for tests."""
        server = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        server.bind(("127.0.0.1", 0))
        port = server.getsockname()[1]
        server.listen(1)
        captured_reqs: list[list] = []

        def _server_ws_frame(opcode: int, payload: bytes, *, fin: bool = True) -> bytes:
            b1 = (0x80 if fin else 0x00) | opcode
            n = len(payload)
            if n < 126:
                return struct.pack("!BB", b1, n) + payload
            if n < 65536:
                return struct.pack("!BBH", b1, 126, n) + payload
            return struct.pack("!BBQ", b1, 127, n) + payload

        def _serve() -> None:
            try:
                server.settimeout(5.0)
                conn, _ = server.accept()
                with conn:
                    conn.settimeout(5.0)
                    buf = bytearray()
                    while b"\r\n\r\n" not in buf:
                        chunk = conn.recv(4096)
                        if not chunk:
                            return
                        buf.extend(chunk)
                    end = buf.index(b"\r\n\r\n")
                    req_text = bytes(buf[:end]).decode("iso-8859-1")
                    del buf[: end + 4]
                    ws_key = ""
                    for line in req_text.split("\r\n")[1:]:
                        if line.lower().startswith("sec-websocket-key:"):
                            ws_key = line.split(":", 1)[1].strip()
                    accept = base64.b64encode(
                        hashlib.sha1((ws_key + _WS_MAGIC_GUID).encode("ascii")).digest()
                    ).decode("ascii")
                    conn.sendall(
                        (
                            "HTTP/1.1 101 Switching Protocols\r\n"
                            "Upgrade: websocket\r\n"
                            "Connection: Upgrade\r\n"
                            f"Sec-WebSocket-Accept: {accept}\r\n\r\n"
                        ).encode("ascii")
                    )

                    _, _, raw_req = _read_ws_frame(conn, buf, time.monotonic() + 5.0)
                    req_msg = json.loads(raw_req.decode("utf-8"))
                    captured_reqs.append(req_msg)
                    sub_id = req_msg[1]

                    # Send a ping first to exercise control-frame handling
                    conn.sendall(_server_ws_frame(0x9, b"hb"))

                    for idx, ev in enumerate(events_to_send):
                        payload = json.dumps(["EVENT", sub_id, ev], separators=(",", ":")).encode("utf-8")
                        if fragment_first_event and idx == 0 and len(payload) > 20:
                            mid = len(payload) // 2
                            conn.sendall(_server_ws_frame(0x1, payload[:mid], fin=False))
                            conn.sendall(_server_ws_frame(0x0, payload[mid:], fin=True))
                        else:
                            conn.sendall(_server_ws_frame(0x1, payload))

                    eose = json.dumps(["EOSE", sub_id], separators=(",", ":")).encode("utf-8")
                    conn.sendall(_server_ws_frame(0x1, eose))
                    # Read pong / close best-effort
                    try:
                        conn.settimeout(0.5)
                        conn.recv(4096)
                    except OSError:
                        pass
            finally:
                server.close()

        thread = threading.Thread(target=_serve, daemon=True)
        thread.start()
        return f"ws://127.0.0.1:{port}", captured_reqs, thread

    def test_cli_verifies_valid_event_from_nostr_relay_without_event_file(self) -> None:
        pub, ev = make_signed_approval(privkey_int=41)
        relay_url, reqs, thread = self._run_mock_nostr_relay([ev], fragment_first_event=True)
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
                "--relays",
                relay_url,
                "--relay-timeout",
                "5",
            ]
        )
        thread.join(timeout=3.0)
        self.assertEqual(rc, 0)
        self.assertEqual(len(reqs), 1)
        self.assertEqual(reqs[0][0], "REQ")
        self.assertEqual(reqs[0][2]["kinds"], [PR_APPROVAL_KIND])
        self.assertEqual(reqs[0][2]["authors"], [pub])
        self.assertEqual(reqs[0][2]["#d"], ["civil-ist/giza-kmp#5:d4ce1981677d6d10a48ffe77cc30f60f6f9d7650"])

    def test_cli_rejects_tampered_relay_event(self) -> None:
        pub, ev = make_signed_approval(privkey_int=43)
        tampered = dict(ev, sig=("0" if ev["sig"][0] != "0" else "1") + ev["sig"][1:])
        relay_url, _, thread = self._run_mock_nostr_relay([tampered])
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
                "--relays",
                relay_url,
                "--relay-timeout",
                "5",
            ]
        )
        thread.join(timeout=3.0)
        self.assertEqual(rc, 1)

    def test_cli_falls_back_to_event_file_when_relay_unreachable(self) -> None:
        pub, ev = make_signed_approval(privkey_int=47)
        # Pick an unused loopback port so connection fails immediately
        s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        s.bind(("127.0.0.1", 0))
        dead_port = s.getsockname()[1]
        s.close()

        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "comments.json"
            path.write_text(
                json.dumps([{"body": f"```civilist-pr-quorum\n{json.dumps(ev)}\n```"}]),
                encoding="utf-8",
            )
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
                    "--relays",
                    f"ws://127.0.0.1:{dead_port}",
                    "--relay-timeout",
                    "2",
                    "--event-file",
                    str(path),
                ]
            )
            self.assertEqual(rc, 0)

    def test_binding_checks_run_before_bip340_verification(self) -> None:
        import verify_pr_quorum

        pub, ev = make_signed_approval(privkey_int=53)
        calls = 0
        original = verify_pr_quorum.verify_bip340

        def counting_verify(msg32: bytes, pubkey_hex: str, sig_hex: str) -> bool:
            nonlocal calls
            calls += 1
            return original(msg32, pubkey_hex, sig_hex)

        verify_pr_quorum.verify_bip340 = counting_verify
        try:
            # Wrong commit SHA must fail before elliptic-curve verification.
            ok, reason = verify_pr_approval_event(
                ev,
                expected_group_pubkey=pub,
                expected_repo="civil-ist/giza-kmp",
                expected_pr=5,
                expected_head_sha="0" * 40,
            )
            self.assertFalse(ok)
            self.assertIn("tag mismatch", reason)
            self.assertEqual(calls, 0, "BIP-340 must not run when tag/content bindings do not match")

            # Valid binding runs BIP-340 exactly once.
            ok, _ = verify_pr_approval_event(
                ev,
                expected_group_pubkey=pub,
                expected_repo="civil-ist/giza-kmp",
                expected_pr=5,
                expected_head_sha="d4ce1981677d6d10a48ffe77cc30f60f6f9d7650",
            )
            self.assertTrue(ok)
            self.assertEqual(calls, 1)
        finally:
            verify_pr_quorum.verify_bip340 = original

    def test_candidate_extraction_and_bip340_budget_are_strictly_bounded(self) -> None:
        import verify_pr_quorum

        pub, valid_ev = make_signed_approval(privkey_int=59)

        # Single comment stuffed with 40 fenced JSON blocks is capped per comment.
        fenced_spam = "\n".join(
            f"```civilist-pr-quorum\n{json.dumps({'kind': 31980, 'idx': i})}\n```"
            for i in range(40)
        )
        extracted = verify_pr_quorum.extract_candidate_events_from_text(fenced_spam)
        self.assertEqual(len(extracted), verify_pr_quorum._MAX_CANDIDATES_PER_TEXT)

        # Flood of forged events that pass binding checks still stops at _MAX_BIP340_CHECKS.
        forged_comments = []
        for i in range(verify_pr_quorum._MAX_BIP340_CHECKS + 20):
            forged = dict(valid_ev, created_at=valid_ev["created_at"] + i + 1)
            forged["id"] = compute_nostr_event_id(forged)
            forged["sig"] = "1" * 128
            forged_comments.append({"body": f"```civilist-pr-quorum\n{json.dumps(forged)}\n```"})

        calls = 0
        original = verify_pr_quorum.verify_bip340

        def counting_verify(msg32: bytes, pubkey_hex: str, sig_hex: str) -> bool:
            nonlocal calls
            calls += 1
            return original(msg32, pubkey_hex, sig_hex)

        verify_pr_quorum.verify_bip340 = counting_verify
        try:
            with tempfile.TemporaryDirectory() as tmp:
                path = Path(tmp) / "flood.json"
                path.write_text(json.dumps(forged_comments), encoding="utf-8")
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
                self.assertEqual(rc, 1)
                self.assertEqual(calls, verify_pr_quorum._MAX_BIP340_CHECKS)
        finally:
            verify_pr_quorum.verify_bip340 = original

        # Newest-first scanning finds a recent valid approval even after 250 older spam comments.
        spam_then_valid = [{"body": "```civilist-pr-quorum\n{}\n```"} for _ in range(250)]
        spam_then_valid.append({"body": f"```civilist-pr-quorum\n{json.dumps(valid_ev)}\n```"})
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "recent-valid.json"
            path.write_text(json.dumps(spam_then_valid), encoding="utf-8")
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

    def test_poisoned_relay_cannot_exhaust_comment_fallback_or_second_relay_budget(self) -> None:
        import verify_pr_quorum

        pub, valid_ev = make_signed_approval(privkey_int=61)
        forged_relay_events = []
        for i in range(verify_pr_quorum._MAX_BIP340_CHECKS + 40):
            forged = dict(valid_ev, created_at=valid_ev["created_at"] + i + 1)
            forged["id"] = compute_nostr_event_id(forged)
            forged["sig"] = "2" * 128
            forged_relay_events.append(forged)

        original_fetch = verify_pr_quorum.fetch_relay_approval_events

        def fake_fetch(relay_url: str, *, group_pubkey: str, d_tags: list[str], timeout_secs: float):
            if relay_url == "wss://poisoned.example.com":
                return forged_relay_events
            if relay_url == "wss://healthy.example.com":
                return [valid_ev]
            return []

        verify_pr_quorum.fetch_relay_approval_events = fake_fetch
        try:
            # 1. Poisoned relay exhausting its 32-check budget must NOT block a valid PR comment fallback.
            with tempfile.TemporaryDirectory() as tmp:
                path = Path(tmp) / "valid-comment.json"
                path.write_text(
                    json.dumps([{"body": f"```civilist-pr-quorum\n{json.dumps(valid_ev)}\n```"}]),
                    encoding="utf-8",
                )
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
                        "--relays",
                        "wss://poisoned.example.com",
                        "--event-file",
                        str(path),
                    ]
                )
                self.assertEqual(rc, 0)

            # 2. Poisoned relay #1 must NOT block a valid attestation on relay #2.
            rc2 = main(
                [
                    "--group-pubkey",
                    pub,
                    "--repo",
                    "civil-ist/giza-kmp",
                    "--pr",
                    "5",
                    "--head-sha",
                    "d4ce1981677d6d10a48ffe77cc30f60f6f9d7650",
                    "--relays",
                    "wss://poisoned.example.com,wss://healthy.example.com",
                ]
            )
            self.assertEqual(rc2, 0)
        finally:
            verify_pr_quorum.fetch_relay_approval_events = original_fetch

    def test_parse_reviewers_validates_and_rejects_duplicates(self) -> None:
        p1, _ = make_signed_review(71)
        p2, _ = make_signed_review(73)
        parsed = parse_reviewers(f"pr-glm={p1}, pr-kimi={p2.upper()}")
        self.assertEqual(parsed, [("pr-glm", p1), ("pr-kimi", p2)])
        with self.assertRaises(ValueError):
            parse_reviewers(f"pr-glm={p1},pr-glm={p2}")
        with self.assertRaises(ValueError):
            parse_reviewers(f"pr-glm={p1},pr-kimi={p1}")
        with self.assertRaises(ValueError):
            parse_reviewers("bad-entry-without-equals")

    def test_kind_31981_review_verification_and_guardrails(self) -> None:
        panel_pub, _ = make_signed_approval(privkey_int=79)
        sha = "d4ce1981677d6d10a48ffe77cc30f60f6f9d7650"
        glm_pub, approve_ev = make_signed_review(
            83,
            reviewer="spoofed-self-label",
            panel_pubkey=panel_pub,
            verdict="approve",
            summary="Clean diff and 56/56 tests pass",
            checks=[":giza-agent-bridge:test: pass"],
        )
        kimi_pub, req_changes_ev = make_signed_review(
            89,
            reviewer="pr-kimi",
            panel_pubkey=panel_pub,
            verdict="request_changes",
            summary="1 P1 blocker",
            blocking=[
                {
                    "severity": "P1",
                    "location": "BridgeIpcServer.kt:42",
                    "issue": "Unbounded line size",
                    "fix": "Cap at 56 KiB",
                }
            ],
            non_blocking=[
                {
                    "severity": "P2",
                    "location": "BridgeIpcServer.kt:99",
                    "note": "Clarify docstring",
                }
            ],
        )
        unpinned_pub, unpinned_ev = make_signed_review(97, panel_pubkey=panel_pub)
        pinned = {glm_pub: "pr-glm", kimi_pub: "pr-kimi"}

        ok1, _, parsed1 = verify_pr_review_event(
            approve_ev,
            expected_reviewers_by_pubkey=pinned,
            expected_panel_pubkey=panel_pub,
            expected_repo="civil-ist/giza-kmp",
            expected_pr=32,
            expected_head_sha=sha,
        )
        self.assertTrue(ok1)
        assert parsed1 is not None
        # Must use pinned reviewer alias, never self-claimed body.reviewer.
        self.assertEqual(parsed1["reviewer"], "pr-glm")

        ok2, _, parsed2 = verify_pr_review_event(
            req_changes_ev,
            expected_reviewers_by_pubkey=pinned,
            expected_panel_pubkey=panel_pub,
            expected_repo="civil-ist/giza-kmp",
            expected_pr=32,
            expected_head_sha=sha,
        )
        self.assertTrue(ok2)
        assert parsed2 is not None
        self.assertEqual(len(parsed2["blocking"]), 1)

        # Unpinned author fails closed.
        ok_unpinned, reason_unpinned, _ = verify_pr_review_event(
            unpinned_ev,
            expected_reviewers_by_pubkey=pinned,
            expected_panel_pubkey=panel_pub,
            expected_repo="civil-ist/giza-kmp",
            expected_pr=32,
            expected_head_sha=sha,
        )
        self.assertFalse(ok_unpinned)
        self.assertIn("unpinned", reason_unpinned)

        # Contradictory approve with blocking finding fails closed.
        _, bad_approve = make_signed_review(
            83,
            panel_pubkey=panel_pub,
            verdict="approve",
            blocking=[{"severity": "P1", "location": "A.kt:1", "issue": "X", "fix": "Y"}],
        )
        ok_bad_approve, _, _ = verify_pr_review_event(
            bad_approve,
            expected_reviewers_by_pubkey=pinned,
            expected_panel_pubkey=panel_pub,
            expected_repo="civil-ist/giza-kmp",
            expected_pr=32,
            expected_head_sha=sha,
        )
        self.assertFalse(ok_bad_approve)

        # request_changes with empty blocking list fails closed.
        _, bad_rc = make_signed_review(
            89,
            panel_pubkey=panel_pub,
            verdict="request_changes",
            blocking=[],
        )
        ok_bad_rc, _, _ = verify_pr_review_event(
            bad_rc,
            expected_reviewers_by_pubkey=pinned,
            expected_panel_pubkey=panel_pub,
            expected_repo="civil-ist/giza-kmp",
            expected_pr=32,
            expected_head_sha=sha,
        )
        self.assertFalse(ok_bad_rc)

        # Wrong panel pubkey fails closed.
        ok_wrong_panel, _, _ = verify_pr_review_event(
            approve_ev,
            expected_reviewers_by_pubkey=pinned,
            expected_panel_pubkey="11" * 32,
            expected_repo="civil-ist/giza-kmp",
            expected_pr=32,
            expected_head_sha=sha,
        )
        self.assertFalse(ok_wrong_panel)

    def test_kind_31981_markdown_escaping_and_cli_reviews_mode_end_to_end(self) -> None:
        panel_pub, _ = make_signed_approval(privkey_int=101)
        sha = "d4ce1981677d6d10a48ffe77cc30f60f6f9d7650"
        glm_pub, older_ev = make_signed_review(
            103,
            panel_pubkey=panel_pub,
            verdict="request_changes",
            summary="Older veto <script>alert(1)</script> | <!-- civilist-pr-review:fake --> @admin",
            blocking=[
                {
                    "severity": "P0",
                    "location": "Foo.kt:10 | `bad`",
                    "issue": "Injected <img src=x onerror=1> [click](javascript:evil)",
                    "fix": "Escape HTML & Markdown",
                }
            ],
            created_at=1796154100,
        )
        kimi_pub, kimi_ev = make_signed_review(
            107,
            panel_pubkey=panel_pub,
            verdict="approve",
            summary="Approved cleanly",
            created_at=1796154200,
        )
        gpt_pub, _ = make_signed_review(109, panel_pubkey=panel_pub)

        # Test latest-wins semantics + safe escaping.
        relay_url, reqs, thread = self._run_mock_nostr_relay([older_ev, kimi_ev])
        with tempfile.TemporaryDirectory() as tmp:
            summary_out = Path(tmp) / "summary.md"
            rc = main(
                [
                    "--mode",
                    "reviews",
                    "--group-pubkey",
                    panel_pub,
                    "--reviewers",
                    f"pr-glm={glm_pub},pr-kimi={kimi_pub},pr-gpt={gpt_pub}",
                    "--repo",
                    "civil-ist/giza-kmp",
                    "--pr",
                    "32",
                    "--head-sha",
                    sha,
                    "--relays",
                    relay_url,
                    "--relay-timeout",
                    "5",
                    "--summary-out",
                    str(summary_out),
                ]
            )
            thread.join(timeout=3.0)
            self.assertEqual(rc, 0)
            self.assertEqual(reqs[0][2]["kinds"], [PR_REVIEW_KIND])
            self.assertTrue(summary_out.is_file())
            md = summary_out.read_text(encoding="utf-8")
            self.assertTrue(md.startswith(f"<!-- civilist-pr-review:{sha} -->\n"))
            self.assertIn("| `pr-glm` | **REQUEST_CHANGES** |", md)
            self.assertIn("| `pr-kimi` | **APPROVE** |", md)
            self.assertIn("| `pr-gpt` | Pending |", md)
            # Untrusted HTML/script/comment/mention payloads must be neutralized.
            self.assertNotIn("<script>", md)
            self.assertNotIn("<img ", md)
            self.assertNotIn("<!-- civilist-pr-review:fake -->", md)
            self.assertNotIn("@admin", md)
            self.assertIn("informational only", md)

        # Newer approve from pr-glm supersedes older request_changes.
        _, newer_ev = make_signed_review(
            103,
            panel_pubkey=panel_pub,
            verdict="approve",
            summary="Fixed in follow-up",
            created_at=1796154300,
        )
        collected = collect_verified_pr_reviews(
            [("relay", [older_ev, newer_ev])],
            reviewers=[("pr-glm", glm_pub), ("pr-kimi", kimi_pub)],
            expected_panel_pubkey=panel_pub,
            expected_repo="civil-ist/giza-kmp",
            expected_pr=32,
            expected_head_sha=sha,
        )
        self.assertEqual(collected["pr-glm"]["verdict"], "approve")
        self.assertEqual(collected["pr-glm"]["event_id"], newer_ev["id"])
        rendered = render_pr_review_summary_markdown(
            repo="civil-ist/giza-kmp",
            pr=32,
            head_sha=sha,
            panel_pubkey=panel_pub,
            reviewers=[("pr-glm", glm_pub), ("pr-kimi", kimi_pub)],
            verified_by_name=collected,
        )
        self.assertNotIn("Blocking Findings", rendered)

    def test_kind_31981_equal_timestamp_tiebreaker_prefers_lowest_event_id(self) -> None:
        panel_pub, _ = make_signed_approval(privkey_int=107)
        sha = "d4ce1981677d6d10a48ffe77cc30f60f6f9d7650"
        glm_pub, _ = make_signed_review(
            109,
            panel_pubkey=panel_pub,
            verdict="approve",
            summary="probe",
            created_at=1796155000,
        )
        pinned = {glm_pub: "pr-glm"}

        # Construct two opposite-verdict scenarios (one where `approve` has the lower event_id and
        # one where `request_changes` has the lower event_id), explicitly proving BOTH candidates
        # pass `verify_pr_review_event` before testing equal-timestamp NIP-01 tiebreaking.
        approve_lower_pair = None
        rc_lower_pair = None
        for idx in range(64):
            _, cand_approve = make_signed_review(
                109,
                panel_pubkey=panel_pub,
                verdict="approve",
                summary=f"candidate approve {idx}",
                created_at=1796155000,
            )
            _, cand_rc = make_signed_review(
                109,
                panel_pubkey=panel_pub,
                verdict="request_changes",
                summary=f"candidate request_changes {idx}",
                blocking=[
                    {
                        "severity": "P1",
                        "location": f"Foo.kt:{idx + 1}",
                        "issue": "Verified issue payload",
                        "fix": "Apply verified fix",
                    }
                ],
                created_at=1796155000,
            )
            ok_a, reason_a, _ = verify_pr_review_event(
                cand_approve,
                expected_reviewers_by_pubkey=pinned,
                expected_panel_pubkey=panel_pub,
                expected_repo="civil-ist/giza-kmp",
                expected_pr=32,
                expected_head_sha=sha,
            )
            ok_b, reason_b, _ = verify_pr_review_event(
                cand_rc,
                expected_reviewers_by_pubkey=pinned,
                expected_panel_pubkey=panel_pub,
                expected_repo="civil-ist/giza-kmp",
                expected_pr=32,
                expected_head_sha=sha,
            )
            self.assertTrue(ok_a, f"approve candidate must pass verification: {reason_a}")
            self.assertTrue(ok_b, f"request_changes candidate must pass verification: {reason_b}")
            self.assertNotEqual(cand_approve["id"], cand_rc["id"])
            if cand_approve["id"] < cand_rc["id"] and approve_lower_pair is None:
                approve_lower_pair = (cand_approve, cand_rc, "approve")
            elif cand_rc["id"] < cand_approve["id"] and rc_lower_pair is None:
                rc_lower_pair = (cand_rc, cand_approve, "request_changes")
            if approve_lower_pair is not None and rc_lower_pair is not None:
                break

        self.assertIsNotNone(approve_lower_pair)
        self.assertIsNotNone(rc_lower_pair)
        for low_ev, high_ev, expected_verdict in (approve_lower_pair, rc_lower_pair):  # type: ignore[misc]
            for order in ([low_ev, high_ev], [high_ev, low_ev]):
                collected = collect_verified_pr_reviews(
                    [("relay", order)],
                    reviewers=[("pr-glm", glm_pub)],
                    expected_panel_pubkey=panel_pub,
                    expected_repo="civil-ist/giza-kmp",
                    expected_pr=32,
                    expected_head_sha=sha,
                )
                self.assertEqual(collected["pr-glm"]["event_id"], low_ev["id"])
                self.assertEqual(collected["pr-glm"]["verdict"], expected_verdict)

    def test_kind_31981_summary_preserves_long_text_and_respects_size_cap(self) -> None:
        panel_pub, _ = make_signed_approval(privkey_int=113)
        sha = "d4ce1981677d6d10a48ffe77cc30f60f6f9d7650"
        long_summary = ("Detailed finding summary without mid-word truncation. " * 10).strip()
        self.assertGreater(len(long_summary), 400)
        glm_pub, ev = make_signed_review(
            127,
            panel_pubkey=panel_pub,
            verdict="request_changes",
            summary=long_summary,
            blocking=[
                {
                    "severity": "P1",
                    "location": "File.kt:42",
                    "issue": "Issue detail " * 35,
                    "fix": "Fix detail " * 35,
                }
            ],
            non_blocking=[
                {
                    "severity": "P2",
                    "location": "File.kt:99",
                    "note": "Non-blocking detail " * 22,
                }
            ],
        )
        kimi_pub, _ = make_signed_review(131, panel_pubkey=panel_pub)
        gpt_pub, _ = make_signed_review(137, panel_pubkey=panel_pub)
        collected = collect_verified_pr_reviews(
            [("relay", [ev])],
            reviewers=[("pr-glm", glm_pub), ("pr-kimi", kimi_pub), ("pr-gpt", gpt_pub)],
            expected_panel_pubkey=panel_pub,
            expected_repo="civil-ist/giza-kmp",
            expected_pr=32,
            expected_head_sha=sha,
        )
        rendered = render_pr_review_summary_markdown(
            repo="civil-ist/giza-kmp",
            pr=32,
            head_sha=sha,
            panel_pubkey=panel_pub,
            reviewers=[("pr-glm", glm_pub), ("pr-kimi", kimi_pub), ("pr-gpt", gpt_pub)],
            verified_by_name=collected,
        )
        self.assertIn(long_summary, rendered)
        self.assertIn(("Issue detail " * 35).strip(), rendered)
        self.assertIn(("Fix detail " * 35).strip(), rendered)
        self.assertIn(("Non-blocking detail " * 22).strip(), rendered)
        self.assertIn("| `pr-kimi` | Pending | — | — |", rendered)
        self.assertIn("| `pr-gpt` | Pending | — | — |", rendered)
        self.assertLessEqual(len(rendered.encode("utf-8")), 32 * 1024)

        # Verify > 32 KiB multibyte UTF-8 truncation preserves valid UTF-8 and the commit marker.
        mb_issue = ("Multibyte issue text " * 18 + "café — ✓").strip()
        mb_fix = ("Multibyte fix text " * 18 + "résumé — ✓").strip()
        many_blocking = [
            {
                "severity": "P1",
                "location": f"Module{i}.kt:{i + 1}",
                "issue": mb_issue,
                "fix": mb_fix,
            }
            for i in range(16)
        ]
        _, ev_glm_big = make_signed_review(
            127,
            panel_pubkey=panel_pub,
            repo="civil-ist/giza-kmp",
            pr=32,
            commit=sha,
            verdict="request_changes",
            summary="Large multibyte review 1",
            blocking=many_blocking,
        )
        _, ev_kimi_big = make_signed_review(
            131,
            panel_pubkey=panel_pub,
            repo="civil-ist/giza-kmp",
            pr=32,
            commit=sha,
            verdict="request_changes",
            summary="Large multibyte review 2",
            blocking=many_blocking,
        )
        _, ev_gpt_big = make_signed_review(
            137,
            panel_pubkey=panel_pub,
            repo="civil-ist/giza-kmp",
            pr=32,
            commit=sha,
            verdict="request_changes",
            summary="Large multibyte review 3",
            blocking=many_blocking,
        )
        collected_big = collect_verified_pr_reviews(
            [("relay", [ev_glm_big, ev_kimi_big, ev_gpt_big])],
            reviewers=[("pr-glm", glm_pub), ("pr-kimi", kimi_pub), ("pr-gpt", gpt_pub)],
            expected_panel_pubkey=panel_pub,
            expected_repo="civil-ist/giza-kmp",
            expected_pr=32,
            expected_head_sha=sha,
        )
        self.assertEqual(len(collected_big), 3)
        rendered_big = render_pr_review_summary_markdown(
            repo="civil-ist/giza-kmp",
            pr=32,
            head_sha=sha,
            panel_pubkey=panel_pub,
            reviewers=[("pr-glm", glm_pub), ("pr-kimi", kimi_pub), ("pr-gpt", gpt_pub)],
            verified_by_name=collected_big,
        )
        self.assertTrue(rendered_big.startswith(f"<!-- civilist-pr-review:{sha} -->\n"))
        self.assertIn("Summary truncated to 32 KiB limit.", rendered_big)
        encoded_big = rendered_big.encode("utf-8")
        self.assertLessEqual(len(encoded_big), 32 * 1024)
        self.assertEqual(encoded_big.decode("utf-8"), rendered_big)

    def test_ws_interleaved_pong_invokes_callback_and_rejects_invalid_pong(self) -> None:
        s1, s2 = socket.socketpair()
        try:
            def _server_send(fin: bool, opcode: int, data: bytes) -> bytes:
                b1 = (0x80 if fin else 0x00) | opcode
                if len(data) < 126:
                    return struct.pack("!BB", b1, len(data)) + data
                return struct.pack("!BBH", b1, 126, len(data)) + data

            pongs: list[bytes] = []
            s1.sendall(_server_send(True, 0xA, b"keepalive"))
            s1.sendall(_server_send(True, 0x1, b"after-pong"))
            msg = _read_ws_message(s2, bytearray(), time.monotonic() + 2.0, on_pong=pongs.append)
            self.assertEqual(msg, (0x1, b"after-pong"))
            self.assertEqual(pongs, [b"keepalive"])

            s1.sendall(_server_send(False, 0xA, b"bad"))
            with self.assertRaisesRegex(ValueError, "invalid WebSocket pong"):
                _read_ws_message(s2, bytearray(), time.monotonic() + 2.0, on_pong=pongs.append)
            self.assertEqual(pongs, [b"keepalive"])

            s1.sendall(_server_send(True, 0xA, b"x" * 126))
            with self.assertRaisesRegex(ValueError, "invalid WebSocket pong"):
                _read_ws_message(s2, bytearray(), time.monotonic() + 2.0, on_pong=pongs.append)
            self.assertEqual(pongs, [b"keepalive"])
        finally:
            s1.close()
            s2.close()

    def test_ws_mid_frame_timeout_preserves_header_for_next_read(self) -> None:
        s1, s2 = socket.socketpair()
        try:
            payload = b"hello-mid-frame"
            frame = struct.pack("!BB", 0x81, len(payload)) + payload
            buf = bytearray()
            # Send only the 2-byte header + first 5 bytes of payload, then let deadline expire.
            s1.sendall(frame[:7])
            with self.assertRaises(TimeoutError):
                _read_ws_message(s2, buf, time.monotonic() + 0.03)
            # Send the remaining bytes; the next read must recover the intact frame.
            s1.sendall(frame[7:])
            msg = _read_ws_message(s2, buf, time.monotonic() + 2.0)
            self.assertEqual(msg, (0x1, payload))
        finally:
            s1.close()
            s2.close()

    def test_ws_fragmented_message_enforces_caller_deadline_across_control_and_continuation_frames(self) -> None:
        s1, s2 = socket.socketpair()
        try:
            def _server_send(fin: bool, opcode: int, data: bytes) -> bytes:
                b1 = (0x80 if fin else 0x00) | opcode
                return struct.pack("!BB", b1, len(data)) + data

            s1.sendall(_server_send(False, 0x1, b"part1-"))
            s1.sendall(_server_send(True, 0x9, b"ping"))
            s1.sendall(_server_send(True, 0xA, b"pong"))
            start = time.monotonic()
            with self.assertRaises(TimeoutError):
                _read_ws_message(s2, bytearray(), start + 0.1)
            elapsed = time.monotonic() - start
            self.assertLess(elapsed, 1.0)
        finally:
            s1.close()
            s2.close()


if __name__ == "__main__":
    unittest.main()
