#!/usr/bin/env python3
"""Capture ESP32 serial output cleanly, with optional reset and early-exit marker.

Works on Windows (COMx) and Linux/macOS (/dev/ttyUSB*, /dev/cu.*). Needs pyserial, which
PlatformIO already installs alongside `pio`.

Examples:
  python capture-serial.py --list
  python capture-serial.py --duration 20 --reset --until "Opened device SSE stream"
  python capture-serial.py --port COM5
"""

import argparse
import sys
import time

import serial
from serial.tools import list_ports

# USB-serial bridges used on LOLIN/WeMos/NodeMCU boards: WCH CH340/CH9102, Silicon Labs CP210x, FTDI.
ESP_BRIDGE_VIDS = {0x1A86, 0x10C4, 0x0403}


def esp_candidates():
    ports = sorted(list_ports.comports(), key=lambda p: p.device)
    return [p for p in ports if p.vid in ESP_BRIDGE_VIDS]


def resolve_port(requested):
    if requested:
        return requested
    candidates = esp_candidates()
    if len(candidates) == 1:
        return candidates[0].device
    if not candidates:
        raise LookupError("No CH340/CP210x/FTDI serial port found. Is the board plugged in? (try --list)")
    names = ", ".join(p.device for p in candidates)
    raise LookupError(f"Several possible boards found ({names}); pick one with --port.")


def main() -> int:
    # Boot ROM output at 74880 baud decodes to junk at 115200; a Windows console (cp1252)
    # cannot print the replacement characters, so never let stdout encoding crash the capture.
    for stream in (sys.stdout, sys.stderr):
        try:
            stream.reconfigure(errors="replace")
        except AttributeError:
            pass
    parser = argparse.ArgumentParser(description="Capture serial logs from the LOLIN D32 PRO.")
    parser.add_argument("--port", default=None,
                        help="Serial port (e.g. COM5 or /dev/ttyUSB0). Default: auto-detect the single ESP board.")
    parser.add_argument("--baud", type=int, default=115200, help="Baud rate (default: 115200)")
    parser.add_argument("--duration", type=float, default=15.0,
                        help="Maximum capture time in seconds (default: 15)")
    parser.add_argument("--reset", action="store_true",
                        help="Pulse RTS (with DTR released) to reboot the ESP32 into normal boot")
    parser.add_argument("--until", default=None,
                        help="Stop early and exit 0 once this text appears in the output")
    parser.add_argument("--list", action="store_true", help="List serial ports and exit")
    args = parser.parse_args()

    if args.list:
        for p in sorted(list_ports.comports(), key=lambda p: p.device):
            tag = "  <- likely ESP board" if p.vid in ESP_BRIDGE_VIDS else ""
            print(f"{p.device}\t{p.description}{tag}")
        return 0

    try:
        port = resolve_port(args.port)
    except LookupError as exc:
        print(f"Error: {exc}", file=sys.stderr)
        return 1

    # Open with DTR/RTS released so merely attaching does not reset the board
    # (the NodeMCU-style auto-reset circuit reacts to these lines).
    ser = serial.Serial()
    ser.port = port
    ser.baudrate = args.baud
    ser.timeout = 0.2
    ser.dtr = False
    ser.rts = False
    try:
        ser.open()
    except serial.SerialException as exc:
        print(f"Error: cannot open {port}: {exc} (is a monitor or upload already using it?)", file=sys.stderr)
        return 1

    try:
        if args.reset:
            ser.rts = True   # pull EN low
            time.sleep(0.1)
            ser.rts = False  # release; DTR released keeps GPIO0 high -> normal boot

        deadline = time.time() + args.duration
        tail = ""
        while time.time() < deadline:
            chunk = ser.read(512)
            if not chunk:
                continue
            text = chunk.decode("utf-8", errors="replace")
            print(text, end="", flush=True)
            if args.until:
                # Keep only enough history to catch a marker split across reads.
                tail = (tail + text)[-(len(args.until) + 512):]
                if args.until in tail:
                    return 0
        if args.until:
            print(f"\n[capture-serial] marker not seen within {args.duration:g}s: {args.until!r}", file=sys.stderr)
            return 2
        return 0
    finally:
        ser.close()


if __name__ == "__main__":
    raise SystemExit(main())
