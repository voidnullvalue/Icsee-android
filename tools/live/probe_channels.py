#!/usr/bin/env python3
"""Probe which DVRIP catalogs a device exposes, to find the channel count.

Background: CONFIG_GET "ChannelTitle" / "Camera.Param" return Ret 607
(unknown config name) on some NVR firmware, so Detect in the app cannot
find the channel count there. This script walks a matrix of candidate
catalogs (CONFIG_GET 1042 / INFO_GET 1020 / ABILITY_GET 1360) and prints
every response, so the working catalog and its payload shape can be read
off directly and wired into the app's parser.

Usage (password is prompted, not passed on the command line):
    python tools/live/probe_channels.py <host> [port] <username>
"""
import getpass
import json
import socket
import sys

SOFIA_CHARS = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"
MSG_LOGIN, MSG_LOGIN_RESP = 1000, 1001
MSG_INFO_GET, MSG_INFO_GET_RESP = 1020, 1021
MSG_CONFIG_GET, MSG_CONFIG_GET_RESP = 1042, 1043
MSG_ABILITY_GET, MSG_ABILITY_GET_RESP = 1360, 1361

CONFIG_CANDIDATES = [
    "ChannelTitle", "Camera.Param", "Camera.ParamEx", "Camera.VideoEncoder",
    "Camera.Encode", "Camera.Base", "General.General", "SystemFunction",
    "ChannelTitle.Info", "VideoInOpts",
    # channel-name candidates for XVR/hybrid firmware (Ret 607 on the known
    # ones there -- sweep alternative catalog names):
    "ChannelTitleInfo", "VideoInTitle", "CameraTitle", "ChannelName",
    "MonitorTitle", "AVInfo", "VideoInChannel", "ChannelConfig",
]
INFO_CANDIDATES = ["SystemInfo", "ChannelTitle", "StorageInfo"]
ABILITY_CANDIDATES = ["AbilityGet"]


def sofia_hash(password: str) -> str:
    digest = __import__("hashlib").md5(password.encode()).digest()
    return "".join(
        SOFIA_CHARS[((digest[i * 2] & 0xFF) + (digest[i * 2 + 1] & 0xFF)) % 62]
        for i in range(8)
    )


def encode_frame(session_id: int, seq: int, msg_id: int, payload: bytes) -> bytes:
    import struct
    header = struct.pack(
        "<BBHIIHHI",
        0xFF, 0x01, 0, session_id, seq, 0, msg_id, len(payload),
    )
    return header + payload


def read_frame(sock):
    header = bytearray()
    while len(header) < 20:
        chunk = sock.recv(20 - len(header))
        if not chunk:
            return None
        header += chunk
    msg_id = int.from_bytes(header[14:16], "little")
    payload_len = int.from_bytes(header[16:20], "little")
    payload = bytearray()
    while len(payload) < payload_len:
        chunk = sock.recv(payload_len - len(payload))
        if not chunk:
            return None
        payload += chunk
    text = bytes(payload).rstrip(b"\x00").decode("utf-8", "replace")
    return msg_id, text


def send_and_read(sock, session_id: int, seq: int, msg_id: int, obj: dict):
    sock.sendall(encode_frame(session_id, seq, msg_id, (json.dumps(obj) + "\n").encode()))
    return read_frame(sock)


def main() -> int:
    if len(sys.argv) < 3:
        print(__doc__)
        return 2
    host = sys.argv[1]
    if ":" in sys.argv[2] and sys.argv[2].isdigit():
        port, username = int(sys.argv[2]), sys.argv[3]
    else:
        port, username = 34567, sys.argv[2]
    password = getpass.getpass(f"Password for {username}@{host}: ")

    sock = socket.create_connection((host, port), timeout=10)
    sock.settimeout(10)

    resp = send_and_read(sock, 0, 0, MSG_LOGIN, {
        "EncryptType": "MD5", "LoginType": "DVRIP-Web",
        "UserName": username, "PassWord": sofia_hash(password),
    })
    body = json.loads(resp[1])
    ret = body.get("Ret", -1)
    print(f"[login] msgId={resp[0]} Ret={ret}")
    if ret != 100:
        print("Login failed; nothing else to probe.")
        return 1
    sid_str = body.get("SessionID", "0x0")
    sid = int(sid_str, 16)
    seq = 1

    print(f"== SystemInfo payload (context) ==")
    resp = send_and_read(sock, sid, seq, MSG_INFO_GET, {"Name": "SystemInfo", "SessionID": sid_str})
    seq += 1
    print(f"  msgId={resp[0]}: {resp[1][:600]}")

    for name in CONFIG_CANDIDATES:
        resp = send_and_read(sock, sid, seq, MSG_CONFIG_GET, {"Name": name, "SessionID": sid_str})
        seq += 1
        ret = json.loads(resp[1]).get("Ret", -1)
        marker = "OK " if ret == 100 else "-- "
        print(f"[config 1042] {marker} {name}: Ret={ret} {resp[1][:400] if ret == 100 else ''}")

    for name in INFO_CANDIDATES:
        resp = send_and_read(sock, sid, seq, MSG_INFO_GET, {"Name": name, "SessionID": sid_str})
        seq += 1
        ret = json.loads(resp[1]).get("Ret", -1)
        marker = "OK " if ret == 100 else "-- "
        print(f"[info 1020] {marker} {name}: Ret={ret} {resp[1][:400] if ret == 100 else ''}")

    for name in ABILITY_CANDIDATES:
        resp = send_and_read(sock, sid, seq, MSG_ABILITY_GET, {"Name": name, "SessionID": sid_str})
        seq += 1
        ret = json.loads(resp[1]).get("Ret", -1)
        marker = "OK " if ret == 100 else "-- "
        payload = resp[1][:1200] if ret == 100 else ""
        print(f"[ability 1360] {marker} {name}: Ret={ret} {payload}")

    sock.close()
    print("\nSend the full output back -- the Ret=100 catalog names and payloads")
    print("are exactly what the app's channel-count parser needs.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
