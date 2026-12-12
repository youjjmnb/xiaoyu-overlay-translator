#!/usr/bin/env python3
"""SettingsScreen DEX 槽位守门检查。

SettingsScreen() 的 LazyColumn 内容 lambda（$55）invoke 构造参数已达 DEX 上限 255、
余量为 0：序言区（fun SettingsScreen( 到第一个 LazyColumn( 之间）新增任何被内容
lambda 捕获的本地状态都会让计数溢出回绕，触发 VerifyError、进设置页必闪退
（fast12 踩中、v0.4.9 迁状态入 ViewModel 修复）。

本脚本统计序言区的本地声明计数，任一高于基线即失败退出（净增 ≤ 0 规则）。
新增状态请先把等量旧状态迁入 SettingsViewModel 或子 composable，再跑本脚本确认。

基线 = 2026-12-12 迁出20个瞬态状态后实测（原2026-12-11基线各-20）（注释/字符串抹除后口径），与当前 SettingsScreen.kt 逐项相同。

计数口径必须覆盖所有会被内容 lambda 捕获的本地声明形态，否则 fail-open：
捕获名额不只被状态声明占用，序言区顶层（4 空格缩进、即 SettingsScreen
函数体直属）的任何 `val` / 本地 `fun` 被内容 lambda 引用时同样占一个名额；
自定义 remember 包装（`rememberCoroutineScope()`、`rememberScrollState()`、
`rememberXxx(...)`）、`collectAsState()` 委托、`produceState` 同理。例如
`val x = remember(key) { mutableStateListOf() }`、
`val s by flow.collectAsState()`、普通 `val foo = ...` 在只数
remember / mutableStateOf / var 的旧口径下一个计数都不动。
嵌套在 remember{} / LaunchedEffect{} / 本地 fun 内部的 val 不会被内容
lambda 直接捕获，故 val/fun 只数顶层，避免噪声误报。顶层缩进由函数体
首行实测推导（不写死 4 空格，格式化改缩进不 fail-open）；注释与字符串
字面量经扫描器整体抹除后再计数（字符串内 // 不再截断其后真实代码，
块注释/字符串里的模式词也不再形成幻影基线）。
"""
import re
import sys
from pathlib import Path

BASELINE = {
    "remember/rememberSaveable": 268,
    "by remember": 261,
    "mutable*State*Of": 258,
    "derivedStateOf": 4,
    "var": 258,
    "top-level val": 59,
    "top-level fun": 26,  # incl. suspend/inline local fun (missed before 2026-12-11)
    "rememberXxx": 14,
    "collectAsState*": 3,
    "produceState": 0,
}

def build_patterns(body_indent: str) -> dict:
    """Counting patterns; top-level val/fun anchor to the measured
    body indent instead of a hardcoded 4 spaces, so a reformat to
    2 spaces/tabs cannot silently zero those counters (fail-open)."""
    indent = re.escape(body_indent)
    annotation = r"(?:@\w+(?:\([^()]*\))?\s+)*"
    return {
        # remember {, remember(key) {, rememberSaveable {, rememberSaveable(key) {
        "remember/rememberSaveable": re.compile(r"(?<!\w)remember(?:Saveable)?\s*(?:\(|\{)"),
        # by remember / by rememberSaveable, any spacing: both delegate
        # to a remembered state slot.
        "by remember": re.compile(r"\bby\s+remember(?:Saveable)?\b"),
        # mutableStateOf / mutableStateListOf / mutableStateMapOf /
        # mutableIntStateOf / mutableLongStateOf / mutableFloatStateOf / ...
        "mutable*State*Of": re.compile(r"(?<!\w)mutable\w*State\w*Of\b"),
        "derivedStateOf": re.compile(r"(?<!\w)derivedStateOf\b"),
        # Word-boundary match (not line-anchored) so `a; var b` on one
        # line counts; destructuring `var (a, b) = ...` counts too.
        "var": re.compile(r"(?<!\w)var(?=[\s(])"),
        # Declarations directly in the SettingsScreen body are what the
        # LazyColumn content lambda can capture; nested ones cannot.
        # Annotations/modifiers/destructuring forms count as well.
        "top-level val": re.compile(
            rf"^{indent}{annotation}(?:private\s+|internal\s+|protected\s+|lateinit\s+)?val(?=[\s(])"
        ),
        "top-level fun": re.compile(
            rf"^{indent}{annotation}(?:private\s+|internal\s+|protected\s+|suspend\s+|inline\s+|operator\s+|infix\s+)*fun\s*(?:<[^>]+>\s*)?[\w.]"
        ),
        # Custom remember wrappers: rememberCoroutineScope(), rememberScrollState(),
        # rememberLauncherForActivityResult(...), rememberMlKit...(...) etc.
        # rememberSaveable is already counted above; exclude it to avoid double-count.
        "rememberXxx": re.compile(r"(?<!\w)remember(?!Saveable\b)[A-Z]\w*\s*(?:\(|\{)"),
        # collectAsState() / collectAsStateWithLifecycle() delegates.
        "collectAsState*": re.compile(r"(?<!\w)collectAsState\w*\s*\("),
        "produceState": re.compile(r"(?<!\w)produceState\s*(?:\(|\{)"),
    }


def strip_comments_and_strings(lines: list[str]) -> list[str]:
    """Blank out comments and string/char literal contents, preserving
    line count, columns and indentation.

    The old per-line `//` truncation cut real code after a string
    containing `//` (fail-open undercount) and let block comments /
    strings inflate the baseline with phantom pattern words (deleting
    such a comment could then mask a real addition). Kotlin block
    comments nest; string templates `${ ... }` contain real code, so
    interpolation is scanned as code, not blanked.
    """
    text = "\n".join(lines)
    out = list(text)
    i, n = 0, len(text)
    # Stack frames: ("code", brace_depth_at_entry or None for top level),
    # ("string", raw_bool). Comments/chars are consumed inline.
    stack: list[tuple[str, object]] = [("code", None)]
    while i < n:
        kind, info = stack[-1]
        ch = text[i]
        nxt = text[i + 1] if i + 1 < n else ""
        if kind == "string":
            if info:  # raw string: ends at """
                if text.startswith('\"""', i):
                    for j in range(i, i + 3):
                        out[j] = " "
                    i += 3
                    stack.pop()
                    continue
            else:
                if ch == "\\":
                    out[i] = " "
                    if i + 1 < n and text[i + 1] != "\n":
                        out[i + 1] = " "
                    i += 2
                    continue
                if ch == '"' or ch == "\n":
                    if ch == '"':
                        out[i] = " "
                    i += 1
                    stack.pop()
                    continue
            if ch == "$" and nxt == "{":
                # Template interpolation: real code until matching }.
                out[i] = out[i + 1] = " "
                stack.append(("code", 1))
                i += 2
                continue
            if ch != "\n":
                out[i] = " "
            i += 1
            continue
        # code frame
        if ch == "/" and nxt == "/":
            while i < n and text[i] != "\n":
                out[i] = " "
                i += 1
            continue
        if ch == "/" and nxt == "*":
            depth = 0
            while i < n:
                if text.startswith("/*", i):
                    depth += 1
                    out[i] = out[i + 1] = " "
                    i += 2
                elif text.startswith("*/", i):
                    depth -= 1
                    out[i] = out[i + 1] = " "
                    i += 2
                    if depth == 0:
                        break
                else:
                    if text[i] != "\n":
                        out[i] = " "
                    i += 1
            continue
        if text.startswith('\"""', i):
            out[i] = out[i + 1] = out[i + 2] = " "
            stack.append(("string", True))
            i += 3
            continue
        if ch == '"':
            out[i] = " "
            stack.append(("string", False))
            i += 1
            continue
        if ch == "'":
            # Char literal ('a', '\\'', '\\u0041'); a lone apostrophe
            # that does not close on this line is left as code.
            j = i + 1
            if j < n and text[j] == "\\":
                j += 2
                while j < n and text[j] not in "'\n" and j - i <= 8:
                    j += 1
            elif j < n and text[j] != "\n":
                j += 1
            if j < n and text[j] == "'" and j > i + 1:
                for k in range(i, j + 1):
                    out[k] = " "
                i = j + 1
                continue
            i += 1
            continue
        if info is not None:  # interpolation code frame: track braces
            if ch == "{":
                stack[-1] = ("code", info + 1)
            elif ch == "}":
                if info == 1:
                    out[i] = " "
                    stack.pop()
                    i += 1
                    continue
                stack[-1] = ("code", info - 1)
        i += 1
    return "".join(out).split("\n")


def strip_line_comment(line: str) -> str:
    """Single-line convenience wrapper (kept for compatibility)."""
    return strip_comments_and_strings([line])[0].rstrip()


def _body_indent(lines: list[str], start: int) -> str | None:
    """Indentation of the first statement in the SettingsScreen body."""
    start_indent = re.match(r"\s*", lines[start]).group(0)
    opening = None
    for i in range(start, len(lines)):
        stripped = lines[i].strip()
        if i == start and stripped.endswith("{"):
            opening = i
            break
        if re.fullmatch(r"\)\s*\{", stripped) and lines[i][: len(start_indent)] == start_indent:
            opening = i
            break
        if i > start and stripped and re.match(r"[ \t]*", lines[i]).group(0) == start_indent:
            break  # dedented past the signature without finding ") {"
    if opening is None:
        return None
    for line in lines[opening + 1:]:
        if line.strip():
            indent = re.match(r"[ \t]*", line).group(0)
            return indent if indent != start_indent else None
    return None


def main() -> int:
    repo_root = Path(__file__).resolve().parent.parent
    target = repo_root / "app/src/main/java/com/gameocr/app/ui/SettingsScreen.kt"
    try:
        raw_lines = target.read_text(encoding="utf-8").splitlines()
    except (OSError, UnicodeDecodeError) as e:
        # Fail closed with a readable message, not a traceback.
        print(f"FAIL: cannot read {target}: {e}")
        return 1
    # Scan first so a comment/string mentioning SettingsScreen( or
    # LazyColumn( cannot anchor/truncate the region.
    lines = strip_comments_and_strings(raw_lines)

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
    body_indent = _body_indent(lines, start)
    if body_indent is None:
        print("FAIL: cannot determine SettingsScreen body indentation")
        return 1

    region = lines[start:end]
    failed = False
    for name, pattern in build_patterns(body_indent).items():
        # Count occurrences, not lines: two declarations on one line are two.
        count = sum(len(pattern.findall(line)) for line in region)
        limit = BASELINE[name]
        status = "OK " if count <= limit else "FAIL"
        if count > limit:
            failed = True
        print(f"{status} {name}: {count} (baseline {limit})")
    if failed:
        print(
            "SettingsScreen 序言区本地声明净增 > 0：先把等量状态迁入 SettingsViewModel "
            "或子 composable 再提交（见 CONTRIBUTING.md「SettingsScreen DEX 槽位红线」）。"
        )
        return 1
    print("SettingsScreen DEX budget OK")
    return 0


if __name__ == "__main__":
    sys.exit(main())
