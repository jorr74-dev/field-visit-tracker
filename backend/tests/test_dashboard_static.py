"""Dashboard source guard (the dashboard has no JS test runner).

DOM `replaceChildren` / `append` / `prepend` take nodes or strings; an array argument is turned into the text
"[object HTMLOptionElement],..." instead of being inserted. That left the enrol-code Rep list empty, so no enrol
code could be created from the Devices page. Arrays must be spread (`...xs.map(...)`) or wrapped in `h()`/`table()`,
which flatten them. This test reads the JS source; it does not run it."""
from __future__ import annotations

from pathlib import Path

JS_DIR = Path(__file__).resolve().parents[1] / "app" / "static" / "js"
METHODS = (".replaceChildren(", ".append(", ".prepend(")
OPEN, CLOSE = "([{", ")]}"


def _skip_string(src: str, i: int) -> int:
    """`i` is at a quote; return the index just past the closing quote (template `${}` bodies are skipped whole)."""
    q = src[i]
    i += 1
    while i < len(src):
        c = src[i]
        if c == "\\":
            i += 2
            continue
        if q == "`" and c == "$" and src[i + 1:i + 2] == "{":
            depth, i = 1, i + 2
            while i < len(src) and depth:
                if src[i] in "'\"`":
                    i = _skip_string(src, i)
                    continue
                depth += {"{": 1, "}": -1}.get(src[i], 0)
                i += 1
            continue
        if c == q:
            return i + 1
        i += 1
    return i


def top_level_args(src: str, start: int) -> list[str]:
    """Arguments of the call whose `(` is at `start - 1`, split on top-level commas."""
    args, depth, i, begin = [], 0, start, start
    while i < len(src):
        c = src[i]
        if c in "'\"`":
            i = _skip_string(src, i)
            continue
        if c in OPEN:
            depth += 1
        elif c in CLOSE:
            if depth == 0:
                args.append(src[begin:i])
                return [a.strip() for a in args if a.strip()]
            depth -= 1
        elif c == "," and depth == 0:
            args.append(src[begin:i])
            begin = i + 1
        i += 1
    raise AssertionError("unbalanced call")


def _is_bare_array(arg: str) -> bool:
    if arg.startswith("..."):
        return False
    if arg.startswith("["):
        return True
    # `xs.filter(...).map(...)` as a whole argument: ends with a call whose callee is .map / .filter / .flatMap
    if not arg.endswith(")"):
        return False
    depth = 0
    for i in range(len(arg) - 1, -1, -1):
        depth += {")": 1, "(": -1}.get(arg[i], 0)
        if depth == 0:
            return arg[:i].endswith((".map", ".filter", ".flatMap"))
    return False


def bare_array_args(src: str) -> list[str]:
    found = []
    for m in METHODS:
        at = 0
        while (at := src.find(m, at)) != -1:
            at += len(m)
            for a in top_level_args(src, at):
                if _is_bare_array(a):
                    found.append(f"line {src.count(chr(10), 0, at) + 1}: {m}{a[:60]}")
    return found


def test_the_checker_sees_a_bare_array_and_accepts_spread_or_wrapped_ones():
    assert bare_array_args("sel.replaceChildren(h('option'), reps.filter((r) => r.a).map((r) => h('option', null, `${r.n} (x)`)));")
    assert bare_array_args("box.append([a, b]);")
    assert not bare_array_args("sel.replaceChildren(h('option'), ...reps.map((r) => h('option')));")
    assert not bare_array_args("host.replaceChildren(table(['A', 'B'], rows.map(row)), h('ul', null, xs.map(li)));")
    assert not bare_array_args("p.append(h('p', null, `a, ${xs.map((x) => `(${x})`).join(', ')} b`), 'x');")


def test_no_dashboard_view_passes_a_bare_array_to_a_dom_insert_method():
    bad = {}
    files = sorted(JS_DIR.rglob("*.js"))
    assert len(files) >= 10
    for f in files:
        hits = bare_array_args(f.read_text(encoding="utf-8"))
        if hits:
            bad[f.relative_to(JS_DIR).as_posix()] = hits
    assert bad == {}
