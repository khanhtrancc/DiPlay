"""Prints the decoded AirPlay requests and responses from a test logcat (binary plists as dicts).

    .venv/Scripts/python.exe -I decode_airplay.py results/raw/<time>-logcat.log
"""
import plistlib
import re
import sys

REQUEST = re.compile(r"DongleBridge: airplay: airplay rx (.*?) cseq=(\d+) body=(\d+)")
RESPONSE = re.compile(r"DongleBridge: airplay: airplay tx status=(\d+) cseq=(\d+) body=(\d+)")


def decode(hex_text):
    try:
        data = bytes.fromhex(hex_text[: len(hex_text) // 2 * 2])
    except ValueError:
        return None
    start = data.find(b"bplist00")
    if start < 0:
        return None
    try:
        return plistlib.loads(data[start:])
    except Exception:  # logcat cuts long lines, so a large plist is incomplete
        return "<bplist truncated in logcat>"


def short(value):
    if isinstance(value, bytes):
        return f"<{len(value)} bytes {value[:16].hex()}{'...' if len(value) > 16 else ''}>"
    if isinstance(value, dict):
        return {k: short(v) for k, v in value.items()}
    if isinstance(value, list):
        return [short(v) for v in value]
    return value


def main(path):
    for line in open(path, encoding="utf-8", errors="replace"):
        time = line[6:18]
        if match := REQUEST.search(line):
            print(f"{time} --> {match[1].strip()} cseq={match[2]} body={match[3]}")
        elif match := RESPONSE.search(line):
            print(f"{time} <-- {match[1]} cseq={match[2]} body={match[3]}")
        elif "TRACE airplay control rx headers=" in line or "TRACE airplay control tx wireHex=" in line:
            headers = re.search(r"rx headers=\{(.*?)\}", line)
            if headers:
                print(f"{time}     headers: {headers[1]}")
            if body := re.search(r"(?:bodyHex|wireHex)=([0-9a-f]+)", line):
                value = decode(body[1])
                if value is not None:
                    print(f"{time}     body: {short(value)}")


if __name__ == "__main__":
    main(sys.argv[1])
