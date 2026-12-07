#!/usr/bin/env python3
"""Diagnose whether SD-card playback streams are encrypted, and find the key.

Background: the exported MP4 for this NVR contained a uniformly random byte
stream (NAL-type histogram flat over 0..63), i.e. the OPPlayBack download is
scrambled. Xiongmai encrypts SD recordings; known candidate keys:
  - AES-128 key derived from the serial number (same derivation the factory
    app uses for GetRandomUser: SN[5:11]+SN[1:7]+SN[8:12]),
  - the "t:" token returned inside GetRandomUser's decrypted Info blob.
This probe downloads a small prefix of one clip, then tries raw + a matrix of
AES-128 modes/keys, scoring each candidate by Annex-B start-code density and
HEVC parameter-set presence (valid video has thousands of start codes per MB
with dominant types 32/33/34/0..21; random data has ~32 per MB, uniformly).

Usage (password prompted):
    python tools/live/probe_recording_encryption.py <host> [port] <user> [day]
        day defaults to today, e.g. 2026-12-07
"""
import getpass
import json
import socket
import struct
import sys
from datetime import date

sys.path.insert(0, __file__.rsplit("/", 1)[0] if "/" in __file__ else ".")
from probe_channels import (  # noqa: E402
    MSG_INFO_GET, MSG_INFO_GET_RESP,
    encode_frame, read_frame, sofia_hash,
)

MSG_INFO_GET_RESPONSE = MSG_INFO_GET_RESP
MSG_LOGIN = 1000
MSG_GET_RANDOM_USER = 1660

PB_CLAIM, PB_CTRL, PB_DATA = 1424, 1420, 1426
PREFIX_BYTES = 2 * 1024 * 1024

MSG_CONFIG_GET, MSG_CONFIG_GET_RESP = 1042, 1043
MSG_GET_RANDOM_USER = 1660


def send_and_read(sock, sid, seq, msg_id, obj):
    sock.sendall(encode_frame(sid, seq, msg_id, (json.dumps(obj) + "\n").encode()))
    seq += 1
    return seq, read_frame(sock)


def recv_media_frame(sock, timeout=15):
    """Binary media frame: (msgid, payload_bytes, payload_len) or None."""
    sock.settimeout(timeout)
    hdr = b""
    while len(hdr) < 20:
        ch = sock.recv(20 - len(hdr))
        if not ch:
            return None
        hdr += ch
    _h, _v, _sess, _sq, _tot, _cur, mid, ln = struct.unpack("<BB2xIIBBHI", hdr)
    body = b""
    while len(body) < ln:
        ch = sock.recv(min(65536, ln - len(body)))
        if not ch:
            break
        body += ch
    return mid, body, ln


def start_codes(buf):
    """List of (offset, nal_first_byte) for 3-byte Annex-B start codes."""
    out = []
    i = 0
    end = len(buf) - 3
    while i < end:
        if buf[i] == 0 and buf[i + 1] == 0 and buf[i + 2] == 1:
            out.append((i, buf[i + 3]))
            i += 3
        else:
            i += 1
    return out


def score(buf, label):
    codes = start_codes(buf[:512 * 1024])
    density = len(codes) / (len(buf[:512 * 1024]) / 1e6)
    types = {}
    for _, b0 in codes:
        t = (b0 >> 1) & 0x3F
        types[t] = types.get(t, 0) + 1
    param_hits = types.get(32, 0) + types.get(33, 0) + types.get(34, 0)
    vcl = sum(v for k, v in types.items() if k <= 31)
    print(f"  [{label}] start_codes={len(codes)} ({density:.0f}/MB) "
          f"param_set_hits={param_hits} vcl_hits={vcl}")
    return len(codes), param_hits


def main():
    if len(sys.argv) < 3:
        print(__doc__)
        return 2
    host = sys.argv[1]
    if sys.argv[2].isdigit():
        port, username, day = int(sys.argv[2]), sys.argv[3], (
            sys.argv[4] if len(sys.argv) > 4 else date.today().isoformat()
        )
    else:
        port, username, day = 34567, sys.argv[2], (
            sys.argv[3] if len(sys.argv) > 3 else date.today().isoformat()
        )
    password = getpass.getpass(f"Password for {username}@{host}: ")

    sock = socket.create_connection((host, port), timeout=10)
    sock.settimeout(15)

    seq, resp = send_and_read(sock, 0, 0, MSG_LOGIN, {
        "EncryptType": "MD5", "LoginType": "DVRIP-Web",
        "UserName": username, "PassWord": sofia_hash(password),
    })
    body = json.loads(resp[1])
    print(f"[login] Ret={body.get('Ret')}")
    if body.get("Ret") != 100:
        return 1
    sid_str = body["SessionID"]
    sid = int(sid_str, 16)

    seq, resp = send_and_read(sock, sid, seq, MSG_INFO_GET,
                              {"Name": "SystemInfo", "SessionID": sid_str})
    info = json.loads(resp[1]).get("SystemInfo", {})
    sn = info.get("SerialNo", "")
    print(f"[serial] {sn}  hw={info.get('HardWare')}  encrypt_version={info.get('EncryptVersion')}")

    # Dump encryption-related configs, if this firmware exposes them.
    for cfg in ("VideoEncrypt", "Encrypt", "NetWork.NetCommon"):
        seq, resp = send_and_read(sock, sid, seq, MSG_CONFIG_GET,
                                  {"Name": cfg, "SessionID": sid_str})
        body = json.loads(resp[1])
        ret = body.get("Ret")
        if ret == 100:
            print(f"[config {cfg}] {json.dumps(body.get(cfg, {}), ensure_ascii=False)[:600]}")
        else:
            print(f"[config {cfg}] Ret={ret}")

    seq, resp = send_and_read(sock, sid, seq, MSG_GET_RANDOM_USER,
                              {"Name": "GetRandomUser", "SessionID": sid_str})
    ru = json.loads(resp[1]).get("GetRandomUser", {})
    info_b64 = ru.get("Info") or ru.get("InfoUser") or ""
    token = ""
    if info_b64:
        import base64
        from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes
        key_sn = (sn[5:11] + sn[1:7] + sn[8:12]).encode()[:16]
        try:
            dec = Cipher(algorithms.AES(key_sn), modes.CBC(b"\x00" * 16))
            d = dec.decryptor()
            plain = d.update(base64.b64decode(info_b64)) + d.finalize()
            plain = plain.rstrip(b"\x00").decode("ascii", "replace")
            print(f"[GetRandomUser] decrypted: {plain!r}")
            for part in plain.split():
                if part.startswith("t:"):
                    token = part[2:]
        except Exception as e:
            print(f"[GetRandomUser] decrypt failed: {e}")

    # Find one clip for the day.
    seq, resp = send_and_read(sock, sid, seq, 1440, {
        "Name": "OPFileQuery",
        "OPFileQuery": {"BeginTime": f"{day} 00:00:00", "EndTime": f"{day} 23:59:59",
                        "Channel": 0, "DriverTypeMask": "0x0000FFFF", "Event": "*",
                        "Type": "h264", "StreamType": "0x00000000"},
        "SessionID": sid_str,
    })
    files = json.loads(resp[1]).get("OPFileQuery", [])
    if isinstance(files, dict):
        files = files.get("FileInfo", [])
    if not files:
        print(f"[OPFileQuery] no clips on {day}: {resp[1][:300]}")
        return 1
    clip = files[0]
    fname = clip.get("FileName", "")
    begin, end = clip.get("BeginTime"), clip.get("EndTime")
    print(f"[clip] {fname} {begin}..{end}")

    # Download a prefix.
    seq, _ = send_and_read(sock, sid, seq, PB_CLAIM, {
        "Name": "OPPlayBack",
        "OPPlayBack": {"Action": "Claim", "StartTime": begin, "EndTime": end,
                       "Parameter": {"PlayMode": "ByName", "FileName": fname,
                                     "StreamType": 0, "Value": 0, "TransMode": "TCP"}},
        "SessionID": sid_str,
    })
    seq, _ = send_and_read(sock, sid, seq, PB_CTRL, {
        "Name": "OPPlayBack",
        "OPPlayBack": {"Action": "DownloadStart", "StartTime": begin, "EndTime": end,
                       "Parameter": {"PlayMode": "ByName", "FileName": fname,
                                     "StreamType": 0, "Value": 0, "TransMode": "TCP"}},
        "SessionID": sid_str,
    })
    raw = bytearray()
    while len(raw) < PREFIX_BYTES:
        frame = recv_media_frame(sock)
        if frame is None:
            break
        mid, payload, ln = frame
        if ln == 0:
            break
        if mid == PB_DATA or (len(payload) >= 3 and payload[0:3] == b"\x00\x00\x01"):
            raw += payload
    sock.sendall(encode_frame(sid, seq, PB_CTRL, (
        json.dumps({"Name": "OPPlayBack",
                    "OPPlayBack": {"Action": "DownloadStop", "StartTime": begin, "EndTime": end,
                                   "Parameter": {"PlayMode": "ByName", "FileName": fname,
                                                 "StreamType": 0, "Value": 0, "TransMode": "TCP"}},
                    "SessionID": sid_str}) + "\n").encode()))
    sock.close()
    print(f"[download] got {len(raw)} bytes")
    open("recording_prefix.bin", "wb").write(raw)

    score(raw, "raw (no decrypt)")

    if not info_b64:
        print("[!] no GetRandomUser Info -- admin/blank may have expired; "
              "SN-key candidates below still tried.")
    from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes

    key_sn = (sn[5:11] + sn[1:7] + sn[8:12]).encode()[:16]
    key_full_sn = (sn + sn)[:16].encode()
    import hashlib

    # The XM video-encryption password is set by the user in the vendor app
    # (and may be a default). We can't know it -- probe the obvious ones and
    # derivatives of everything we have.
    enc_password = getpass.getpass(
        "Video encryption password (as set in iCSee; Enter = unknown/skip): "
    )
    pws = [enc_password, password, body.get("OPTimeQuery", ""), "admin", "123456", sn, token]
    keys = []  # (label, key_bytes)
    seen_keys = set()

    def add_key(label, kb):
        if len(kb) == 16 and kb not in seen_keys:
            seen_keys.add(kb)
            keys.append((label, kb))

    for pw in pws:
        if not pw:
            continue
        pb = pw.encode()
        add_key(f"ascii({pw[:8]})", pb[:16].ljust(16, b"\x00")[:16])
        add_key(f"md5({pw[:8]})", hashlib.md5(pb).digest()[:16])
        add_key(f"md5hex({pw[:8]})", hashlib.md5(pb).hexdigest()[:16].encode())
    add_key("SN-derive", key_sn)
    add_key("SN-full16", key_full_sn)

    candidates = [(label, kb, "ECB") for label, kb in keys]
    candidates += [(label + "/CBC0", kb, "CBC") for label, kb in keys]
    # Some XM code paths "encrypt" by running AES in decrypt mode.
    candidates += [(label + "/encdir", kb, "ENC") for label, kb in keys]

    best = (0, "")
    from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes
    for label, key, mode in candidates:
        try:
            if mode == "CBC":
                c = Cipher(algorithms.AES(key), modes.CBC(b"\x00" * 16))
            else:
                c = Cipher(algorithms.AES(key), modes.ECB())
            d = c.decryptor()
            out = d.update(bytes(raw[:256 * 1024])) + d.finalize()
            if mode == "ENC":
                e = c.encryptor()
                out = e.update(bytes(raw[:256 * 1024])) + e.finalize()
            codes, params = score(out, label)
            if codes > best[0]:
                best = (codes, label)
        except Exception as e:
            print(f"  [{label}] failed: {e}")
    print(f"\nBEST: {best[1] if best[0] else 'none of the candidates produced structured output'}")
    print("recording_prefix.bin saved next to the script for further analysis.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
