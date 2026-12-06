"""Launch one bounded Claude Code (Opus 5.5) worker through Jimmy's OAuth bridge.

Usage: python run_worker.py <name> <project_dir> <brief_file> <max_turns> [--resume SESSION] [--bash PATTERN ...] [--readonly]
Writes evidence/<name>.argv.json, .out.json, .err.txt, .exit. Refuses to overwrite an existing <name>.
"""
import json
import subprocess
import sys
import uuid
from pathlib import Path

ROOT = Path("C:/Users/jimmy/field_visit_tracker")
EVID = ROOT / "evidence"
BRIDGE = "C:/Users/jimmy/AppData/Local/hermes/skills/autonomous-ai-agents/claude-code/scripts/jimmy_claude.py"


def main():
    a = sys.argv[1:]
    name, project, brief, max_turns = a[0], a[1], a[2], a[3]
    rest = a[4:]
    resume, bash, readonly = None, [], False
    i = 0
    while i < len(rest):
        if rest[i] == "--resume":
            resume = rest[i + 1]; i += 2
        elif rest[i] == "--bash":
            bash.append(rest[i + 1]); i += 2
        elif rest[i] == "--readonly":
            readonly = True; i += 1
        else:
            raise SystemExit(f"unknown arg {rest[i]}")
    out = EVID / f"{name}.out.json"
    if out.exists() or (EVID / f"{name}.argv.json").exists():
        raise SystemExit(f"evidence name {name} already used")
    session = resume or str(uuid.uuid4())
    if readonly:
        tools = ["Read", "Glob", "Grep"]
        allowed = ["Read(./**)", "Glob", "Grep"]
    else:
        tools = ["Read", "Glob", "Grep", "Edit", "Write"] + (["Bash"] if bash else [])
        allowed = ["Read(./**)", "Edit(./**)", "Write(./**)", "Glob", "Grep"] + [f"Bash({p})" for p in bash]
    cli = ["-p", "--model", "claude-opus-5-5", "--effort", "high",
           "--permission-mode", "dontAsk",
           "--tools", ",".join(tools), "--allowedTools", *allowed,
           "--max-turns", str(max_turns), "--output-format", "json",
           "--settings", json.dumps({"switchModelsOnFlag": False})]
    cli += ["--resume", session] if resume else ["--session-id", session]
    argv = [sys.executable, BRIDGE, "--project", project, "--", *cli]
    (EVID / f"{name}.argv.json").write_text(json.dumps({"argv": argv, "session": session, "project": project, "brief": brief}, indent=1))
    prompt = Path(brief).read_bytes()
    with open(out, "wb") as fo, open(EVID / f"{name}.err.txt", "wb") as fe:
        p = subprocess.run(argv, input=prompt, stdout=fo, stderr=fe)
    (EVID / f"{name}.exit").write_text(str(p.returncode))
    try:
        d = json.loads(out.read_text(encoding="utf-8"))
        print(json.dumps({k: d.get(k) for k in ("is_error", "subtype", "num_turns", "terminal_reason", "api_error_status", "safety_stops", "session_id")}))
        print("models", list((d.get("modelUsage") or {}).keys()))
        print("RESULT:\n" + str(d.get("result"))[-6000:])
    except Exception as e:  # noqa
        print("unparsed output", e, p.returncode)


if __name__ == "__main__":
    main()
