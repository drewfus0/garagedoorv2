#!/home/drewfus/.platformio/penv/bin/python
"""Capture ESP8266 serial output cleanly, with optional RTS reset and early-exit marker."""

import argparse
import glob
import os
import sys
import time
import serial


def resolve_port(requested: str) -> str:
    if os.path.exists(requested):
        return requested
    candidates = sorted(glob.glob("/dev/ttyUSB*"))
    if candidates:
        return candidates[0]
    raise FileNotFoundError(
        f"Serial port '{requested}' not found and no /dev/ttyUSB* devices detected."
    )


def main() -> int:
    parser = argparse.ArgumentParser(
        description="Capture serial logs from the WeMos D1 Mini Pro."
    )
    parser.add_argument(
        "--port",
        default="/dev/ttyUSB1",
        help="Serial device path (default: /dev/ttyUSB1, falls back to first /dev/ttyUSB*)",
    )
    parser.add_argument(
        "--baud",
        type=int,
        default=115200,
        help="Serial baud rate (default: 115200)",
    )
    parser.add_argument(
        "--duration",
        type=float,
        default=15.0,
        help="Maximum capture duration in seconds (default: 15.0)",
    )
    parser.add_argument(
        "--reset",
        action="store_true",
        help="Pulse RTS with DTR=False to reset the ESP8266 into normal boot",
    )
    parser.add_argument(
        "--until",
        default=None,
        help="Stop early and exit 0 once this substring appears in serial output",
    )
    args = parser.parse_args()

    try:
        port = resolve_port(args.port)
    except FileNotFoundError as exc:
        print(f"Error: {exc}", file=sys.stderr)
        return 1

    ser = serial.Serial(port, args.baud, timeout=0.2)
    try:
        if args.reset:
            ser.dtr = False
            ser.rts = True
            time.sleep(0.1)
            ser.rts = False

        deadline = time.time() + args.duration
        captured = []
        while time.time() < deadline:
            chunk = ser.read(512)
            if chunk:
                text = chunk.decode("utf-8", errors="replace")
                print(text, end="", flush=True)
                captured.append(text)
                if args.until and args.until in "".join(captured):
                    return 0
        return 0
    finally:
        ser.close()


if __name__ == "__main__":
    raise SystemExit(main())
