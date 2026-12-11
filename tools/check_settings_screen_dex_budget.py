#!/usr/bin/env python3
"""SettingsScreen DEX 槽位守门检查。

SettingsScreen() 的 LazyColumn 内容 lambda（$55）invoke 构造参数已达 DEX 上限 255、
余量为 0：序言区（fun SettingsScreen( 到第一个 LazyColumn( 之间）新增任何被内容
lambda 捕获的本地状态都会让计数溢出回绕，触发 VerifyError、进设置页必闪退
（fast12 踩中、v0.4.9 迁状态入 ViewModel 修复）。

本脚本统计序言区的状态声明计数，任一高于基线即失败退出（净增 ≤ 0 规则）。
新增状态请先把等量旧状态迁入 SettingsViewModel 或子 composable，再跑本脚本确认。

基线 = 2026-12-11 实测（计数口径放宽后与当前 SettingsScreen.kt 逐项相同；
放宽前四项计数 278/281/274/278 与 2026-12-10 基线一致，基线未过期）。

计数口径必须覆盖所有状态声明形态，否则 fail-open：例如
`val x = remember(key) { mutableStateListOf() }` 或
`val x = rememberSaveable { mutableStateOf(...) }` 在旧口径下
（remember { / by remember / mutableStateOf / var）一个计数都不动。
"""
import re
import sys
from pathlib import Path

BASELINE = {
    "remember/rememberSaveable": 288,
    "by remember": 281,
    "mutable*State*Of": 278,
    "derivedStateOf": 4,
    "var": 278,
}

PATTERNS = {
    # remember {, remember(key) {, rememberSaveable {, rememberSaveable(key) {
    "remember/rememberSaveable": re.compile(r"remember(?:Saveable)?\s*(?:\(|\{)"),
    "by remember": re.compile(r"by remember"),
    # mutableStateOf / mutableStateListOf / mutableStateMapOf /
    # mutableIntStateOf / mutableLongStateOf / mutableFloatStateOf / ...
    "mutable*State*Of": re.compile(r"mutable\w*State\w*Of"),
    "derivedStateOf": re.compile(r"derivedStateOf"),
    # Word-boundary match (not line-anchored) so `a; var b` on one line counts.
    "var": re.compile(r"(?<!\w)var\s"),
}


def strip_line_comment(line: str) -> str:
    """Drop a // comment so comment text cannot inflate the baseline and
    mask a real addition (or vice versa). `://` inside a URL string is
    kept. Block comments / strings containing // remain a known blind
    spot, same as before; they err on the counting-more side."""
    idx = line.find("//")
    while idx != -1:
        if idx == 0 or line[idx - 1] != ":":
            return line[:idx]
        idx = line.find("//", idx + 1)
    return line


def main() -> int:
    repo_root = Path(__file__).resolve().parent.parent
    target = repo_root / "app/src/main/java/com/gameocr/app/ui/SettingsScreen.kt"
    lines = target.read_text(encoding="utf-8").splitlines()

    # Tolerate indentation / visibility modifiers / split signature head
    # so a harmless reformat does not break the guard (it failed closed
    # before, but with a misleading "not found").
    start = next(
        (
            i
            for i, line in enumerate(lines)
            if re.match(r"\s*(?:public\s+|internal\s+)?fun\s+SettingsScreen\s*\(", line)
        ),
        None,
    )
    if start is None:
        print("FAIL: SettingsScreen() not found")
        return 1
    # Anchor to a real call site: a comment/string mentioning LazyColumn(
    # earlier in the prologue must not truncate the region (fail-open).
    end = next(
        (i for i in range(start, len(lines)) if re.match(r"\s*LazyColumn\s*\(", lines[i])),
        None,
    )
    if end is None:
        print("FAIL: LazyColumn not found after SettingsScreen()")
        return 1

    region = [strip_line_comment(line) for line in lines[start:end]]
    failed = False
    for name, pattern in PATTERNS.items():
        # Count occurrences, not lines: two declarations on one line are two.
        count = sum(len(pattern.findall(line)) for line in region)
        limit = BASELINE[name]
        status = "OK " if count <= limit else "FAIL"
        if count > limit:
            failed = True
        print(f"{status} {name}: {count} (baseline {limit})")
    if failed:
        print(
            "SettingsScreen 序言区状态净增 > 0：先把等量状态迁入 SettingsViewModel "
            "或子 composable 再提交（见 CONTRIBUTING.md「SettingsScreen DEX 槽位红线」）。"
        )
        return 1
    print("SettingsScreen DEX budget OK")
    return 0


if __name__ == "__main__":
    sys.exit(main())
