#!/usr/bin/python3
"""List the windows the window server has on screen, without capturing any pixels.

This is the one piece of evidence about a window that does not need Screen
Recording permission: the window server will say which windows exist, which
process owns them and where they are, even though it refuses to hand over their
contents (`screencapture` fails with "could not create image from display" from
a process that has not been granted that permission).

It is used to answer "is the SDL window actually on screen?", which nothing
inside the JVM can answer: `SDL_ShowWindow` and a stream of successful swapchain
acquires look just as healthy with the window hidden, minimised or on another
Space.

The window bounds come back in points and include the title bar, so an SDL
window asked for 854x480 with `SDL_PROP_WINDOW_CREATE_HIGH_PIXEL_DENSITY` is
854x508 points while its swapchain is 1708x960 pixels.

Usage:
    /usr/bin/python3 tools/window-list.py                     # every window
    /usr/bin/python3 tools/window-list.py --owner java        # one application
    /usr/bin/python3 tools/window-list.py --owner java --size 854x508 --min 2

Exit status is 0 when at least `--min` windows matched the filters, 1 otherwise,
so a check can fail for the reason it is checking.
"""

import argparse
import sys

import Quartz


def windows():
    info = Quartz.CGWindowListCopyWindowInfo(
        Quartz.kCGWindowListOptionOnScreenOnly, Quartz.kCGNullWindowID
    )
    for window in info:
        bounds = window.get("kCGWindowBounds") or {}
        yield {
            "owner": window.get("kCGWindowOwnerName", "?"),
            "pid": window.get("kCGWindowOwnerPID"),
            "number": window.get("kCGWindowNumber"),
            "name": window.get("kCGWindowName", ""),
            "layer": window.get("kCGWindowLayer"),
            "x": int(bounds.get("X", 0)),
            "y": int(bounds.get("Y", 0)),
            "width": int(bounds.get("Width", 0)),
            "height": int(bounds.get("Height", 0)),
        }


def main(argv):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--owner", help="only windows whose owner contains this text")
    parser.add_argument("--pid", type=int, help="only windows owned by this process")
    parser.add_argument("--size", help="only windows of this size in points, WxH")
    parser.add_argument("--min", type=int, default=1, help="how many must match (default 1)")
    args = parser.parse_args(argv)

    size = None
    if args.size:
        width, height = args.size.lower().split("x")
        size = (int(width), int(height))

    matched = 0
    for window in windows():
        if args.owner and args.owner.lower() not in window["owner"].lower():
            continue
        if args.pid is not None and window["pid"] != args.pid:
            continue
        if size and (window["width"], window["height"]) != size:
            continue
        matched += 1
        print(
            "{owner} pid={pid} window={number} {width}x{height}+{x}+{y} "
            "layer={layer} name={name!r}".format(**window)
        )

    print(f"{matched} matching window(s) on screen; {args.min} required")
    return 0 if matched >= args.min else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
