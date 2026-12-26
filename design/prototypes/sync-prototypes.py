#!/usr/bin/env python3
"""将 shared-data.js 同步内联至全端原型 HTML，并支持 --check 零漂移校验。"""
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent
SHARED = ROOT / "shared-data.js"
TARGETS = ["index.html", "android-tv.html", "android-mobile.html", "macos-app.html", "ios-app.html"]
START_MARK = "/* @inline:shared-data.js:start */"
END_MARK = "/* @inline:shared-data.js:end */"


def build_block(shared_src: str) -> str:
    return f"{START_MARK}\n{shared_src.strip()}\n{END_MARK}"


def sync_file(path: Path, block: str, check_only: bool) -> bool:
    html = path.read_text(encoding="utf-8")
    pattern = re.compile(
        re.escape(START_MARK) + r".*?" + re.escape(END_MARK),
        re.DOTALL,
    )
    if pattern.search(html):
        updated = pattern.sub(lambda _: block, html, count=1)
    elif '<script src="./shared-data.js"></script>' in html:
        updated = html.replace(
            '<script src="./shared-data.js"></script>',
            f"<script>\n{block}\n</script>",
            1,
        )
    else:
        raise RuntimeError(f"{path.name}: 未找到 @inline:shared-data.js 标记或外部脚本引用")

    if check_only:
        return updated == html
    if updated != html:
        path.write_text(updated, encoding="utf-8")
    return True


def main() -> int:
    check_only = "--check" in sys.argv[1:]
    block = build_block(SHARED.read_text(encoding="utf-8"))
    drifted = []
    for name in TARGETS:
        ok = sync_file(ROOT / name, block, check_only=check_only)
        if not ok:
            drifted.append(name)
    if drifted:
        print(f"DRIFT DETECTED: {', '.join(drifted)} 与 shared-data.js 不同步，请运行 python3 design/prototypes/sync-prototypes.py")
        return 1
    mode = "CHECK PASSED" if check_only else "SYNCED"
    print(f"{mode}: {', '.join(TARGETS)}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
