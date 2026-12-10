#!/usr/bin/env python3
"""SettingsScreen DEX 槽位守门检查。

SettingsScreen() 的 LazyColumn 内容 lambda（$55）invoke 构造参数已达 DEX 上限 255、
余量为 0：序言区（fun SettingsScreen( 到第一个 LazyColumn( 之间）新增任何被内容
lambda 捕获的本地状态都会让计数溢出回绕，触发 VerifyError、进设置页必闪退
（fast12 踩中、v0.4.9 迁状态入 ViewModel 修复）。

本脚本统计序言区的状态声明计数，任一高于基线即失败退出（净增 ≤ 0 规则）。
新增状态请先把等量旧状态迁入 SettingsViewModel 或子 composable，再跑本脚本确认。

基线 = 2026-12-10 HEAD 实测（与 v0.4.9 修复后、fast22 的计数逐项相同）。
"""
import re
import sys
from pathlib import Path

BASELINE = {
    "remember {": 278,
    "by remember": 281,
    "mutableStateOf": 274,
    "var": 278,
}

PATTERNS = {
    "remember {": re.compile(r"remember\s*\{"),
    "by remember": re.compile(r"by remember"),
    "mutableStateOf": re.compile(r"mutableStateOf"),
    "var": re.compile(r"^\s*var\s"),
}


def main() -> int:
    repo_root = Path(__file__).resolve().parent.parent
    target = repo_root / "app/src/main/java/com/gameocr/app/ui/SettingsScreen.kt"
    lines = target.read_text(encoding="utf-8").splitlines()

    start = next(
        (i for i, line in enumerate(lines) if line.startswith("fun SettingsScreen(")),
        None,
    )
    if start is None:
        print("FAIL: SettingsScreen() not found")
        return 1
    end = next(
        (i for i in range(start, len(lines)) if "LazyColumn(" in lines[i]),
        None,
    )
    if end is None:
        print("FAIL: LazyColumn not found after SettingsScreen()")
        return 1

    region = lines[start:end]
    failed = False
    for name, pattern in PATTERNS.items():
        count = sum(1 for line in region if pattern.search(line))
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
