"""Tiny UI driver for the emulator test: finds text on screen with uiautomator
and taps it. Usage:
  ui.py tap LABEL [TIMEOUT]      tap the first node whose text is LABEL
  ui.py wait TEXT [TIMEOUT]      wait until some node's text starts with TEXT
  ui.py gone TEXT [TIMEOUT]      wait until no node's text starts with TEXT
  ui.py texts                    print every text on screen
"""
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET


def adb(*args, capture=True):
    return subprocess.run(["adb", *args], check=True, capture_output=capture, text=True).stdout


def nodes():
    for _ in range(5):
        try:
            adb("shell", "uiautomator", "dump", "/sdcard/ui.xml")
            xml = adb("exec-out", "cat", "/sdcard/ui.xml")
            root = ET.fromstring(xml)
            return [n for n in root.iter("node")]
        except (subprocess.CalledProcessError, ET.ParseError):
            time.sleep(1)
    return []


def texts():
    return [n.get("text") or n.get("content-desc") or "" for n in nodes() if (n.get("text") or n.get("content-desc"))]


def find(pred, timeout):
    end = time.time() + timeout
    while True:
        for n in nodes():
            t = n.get("text") or n.get("content-desc") or ""
            if pred(t):
                return n
        if time.time() > end:
            return None
        time.sleep(1)


def center(node):
    x1, y1, x2, y2 = map(int, re.findall(r"\d+", node.get("bounds")))
    return (x1 + x2) // 2, (y1 + y2) // 2


def main():
    cmd = sys.argv[1]
    if cmd == "texts":
        print("\n".join(texts()))
        return
    arg = sys.argv[2]
    timeout = float(sys.argv[3]) if len(sys.argv) > 3 else 30
    if cmd == "tap":
        n = find(lambda t: t == arg, timeout)
        if n is None:
            print(f"not on screen: {arg!r}. Screen has: {texts()}")
            sys.exit(1)
        x, y = center(n)
        adb("shell", "input", "tap", str(x), str(y))
        time.sleep(1)
    elif cmd == "wait":
        n = find(lambda t: t.startswith(arg), timeout)
        if n is None:
            print(f"never appeared: {arg!r}. Screen has: {texts()}")
            sys.exit(1)
        print(n.get("text"))
    elif cmd == "gone":
        end = time.time() + timeout
        while any(t.startswith(arg) for t in texts()):
            if time.time() > end:
                print(f"still on screen: {arg!r}")
                sys.exit(1)
            time.sleep(1)
    else:
        sys.exit(f"unknown command {cmd}")


if __name__ == "__main__":
    main()
