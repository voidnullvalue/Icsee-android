#!/usr/bin/env python3
"""TCP proxy that logs the raw byte exchange between a vendor client and an XM NVR.

Purpose: find how the Partizan Windows client (Qt + RSNet/SENet DLLs) obtains
channel names, since CONFIG_GET sweep over DVRIP catalogs returned Ret=607 for
every known name on this firmware (NBD88X16S-KL-V3, V4.03.R11).

Point the vendor client at 127.0.0.1:<LISTEN>; every byte flowing both ways is
appended to per-connection log files under --log-dir, with direction markers.

Usage:
    python proxy_capture.py --listen 34567 --target 172.16.200.230:34567 --log-dir ./cap
"""
import argparse
import datetime
import pathlib
import socket
import threading


def pump(src: socket.socket, dst: socket.socket, log, tag: str) -> None:
    try:
        while True:
            data = src.recv(65536)
            if not data:
                break
            ts = datetime.datetime.now().strftime("%H:%M:%S.%f")[:-3]
            log.write(f"---- {ts} {tag} {len(data)} bytes ----\n")
            log.write(data.hex(" ") + "\n")
            try:
                text = data.decode("utf-8")
                log.write("TEXT: " + text.replace("\n", "\\n") + "\n")
            except UnicodeDecodeError:
                pass
            log.flush()
            dst.sendall(data)
    except OSError:
        pass
    finally:
        try:
            dst.shutdown(socket.SHUT_WR)
        except OSError:
            pass


def handle(client: socket.socket, target: str, log_dir: pathlib.Path) -> None:
    host, port = target.rsplit(":", 1)
    upstream = socket.create_connection((host, int(port)), timeout=10)
    upstream.settimeout(None)
    n = len(list(log_dir.glob("conn*.log")))
    log_path = log_dir / f"conn{n:03d}_{datetime.datetime.now():%H%M%S}.log"
    with open(log_path, "w", encoding="utf-8", buffering=1) as log:
        peer = client.getpeername()
        log.write(f"# client={peer[0]}:{peer[1]} -> target={host}:{port}\n")
        t1 = threading.Thread(target=pump, args=(client, upstream, log, "C->N"))
        t2 = threading.Thread(target=pump, args=(upstream, client, log, "N->C"))
        t1.start(); t2.start(); t1.join(); t2.join()
    client.close(); upstream.close()


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--listen", default="34567")
    ap.add_argument("--target", default="172.16.200.230:34567")
    ap.add_argument("--log-dir", default="./cap")
    args = ap.parse_args()
    log_dir = pathlib.Path(args.log_dir)
    log_dir.mkdir(parents=True, exist_ok=True)

    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(("127.0.0.1", int(args.listen)))
    srv.listen(4)
    print(f"proxy 127.0.0.1:{args.listen} -> {args.target}, logs in {log_dir.resolve()}")
    while True:
        client, _ = srv.accept()
        threading.Thread(target=handle, args=(client, args.target, log_dir), daemon=True).start()


if __name__ == "__main__":
    raise SystemExit(main())
