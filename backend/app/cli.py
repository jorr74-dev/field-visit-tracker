"""Admin CLI.

python -m app.cli init-db
python -m app.cli create-user <username> <manager|admin>     (password from ECVT_NEW_PASSWORD or prompt)
python -m app.cli create-rep <rep_id> <name>
python -m app.cli import-sites <sites.json>
python -m app.cli create-enroll-code <rep_id>
python -m app.cli close-stale-visits     (OPEN visits with no event for > 24 h -> TRACKING_GAP, auto_closed)
python -m app.cli purge-tracking <rep_id> --yes   (delete a rep's device tracking data; keeps manual visits)
"""
from __future__ import annotations

import argparse
import getpass
import json
import os
import sys
from datetime import datetime, timezone
from typing import Optional

from .db import init_db, make_engine, make_sessionmaker
from .services import accounts
from .services.purge import purge_rep_tracking
from .services.sites import import_sites
from .services.visits import close_stale_open
from .settings import Settings


def _session(settings: Settings):
    engine = make_engine(settings.database_url)
    init_db(engine)
    return engine, make_sessionmaker(engine)()


def _read_password() -> str:
    pw = os.environ.get("ECVT_NEW_PASSWORD")
    if pw:
        return pw
    pw = getpass.getpass("Password: ")
    if pw != getpass.getpass("Repeat password: "):
        raise SystemExit("passwords do not match")
    return pw


def main(argv: Optional[list[str]] = None) -> int:
    parser = argparse.ArgumentParser(prog="python -m app.cli")
    sub = parser.add_subparsers(dest="cmd", required=True)
    sub.add_parser("init-db")
    p = sub.add_parser("create-user")
    p.add_argument("username")
    p.add_argument("role", choices=["manager", "admin"])
    p = sub.add_parser("create-rep")
    p.add_argument("rep_id")
    p.add_argument("name")
    p = sub.add_parser("import-sites")
    p.add_argument("path")
    p = sub.add_parser("create-enroll-code")
    p.add_argument("rep_id")
    sub.add_parser("close-stale-visits")
    p = sub.add_parser("purge-tracking", help="delete a rep's device tracking data (keeps manual visits)")
    p.add_argument("rep_id")
    p.add_argument("--yes", action="store_true", help="required: confirm the deletion")
    p.add_argument("--clear-blacklist", action="store_true",
                   help="also drop Wi-Fi blacklist entries created only by this rep's data")
    args = parser.parse_args(argv)

    if args.cmd == "purge-tracking" and not args.yes:
        print("refusing to purge without --yes", file=sys.stderr)
        return 2
    settings = Settings.from_env()
    now = settings.clock()
    engine, db = _session(settings)
    try:
        if args.cmd == "purge-tracking":
            try:
                counts = purge_rep_tracking(db, args.rep_id, "cli", now,
                                            clear_blacklist_from_rep=args.clear_blacklist)
            except LookupError:
                print(f"error: rep {args.rep_id!r} not found", file=sys.stderr)
                return 2
            db.commit()
            print(f"purged tracking data for {args.rep_id}: " + " ".join(f"{k}={v}" for k, v in counts.items()))
            return 0
        if args.cmd == "close-stale-visits":
            n = close_stale_open(db, now)
            db.commit()
            print(f"closed {n} stale OPEN visit(s) as TRACKING_GAP (auto_closed)")
            return 0
        if args.cmd == "init-db":
            print(f"database initialised: {engine.url.render_as_string(hide_password=True)}")
        elif args.cmd == "create-user":
            user = accounts.create_user(db, args.username, _read_password(), args.role, now)
            db.commit()
            print(f"created user {user.username} ({user.role})")
        elif args.cmd == "create-rep":
            rep = accounts.create_rep(db, args.rep_id, args.name, now)
            db.commit()
            print(f"created rep {rep.rep_id} ({rep.name})")
        elif args.cmd == "import-sites":
            with open(args.path, encoding="utf-8") as f:
                data = json.load(f)
            raw = data.get("sites") if isinstance(data, dict) else data
            if not isinstance(raw, list):
                raise SystemExit("expected a JSON list of sites or an object with a 'sites' list")
            res = import_sites(db, raw, now)
            db.commit()
            print(f"inserted={res['inserted']} updated={res['updated']} unchanged={res['unchanged']} "
                  f"errors={len(res['errors'])} sites_version={res['version']}")
            for e in res["errors"][:20]:
                print(f"  error: {e}", file=sys.stderr)
        elif args.cmd == "create-enroll-code":
            code, row = accounts.create_enroll_code(db, args.rep_id, "cli", now)
            db.commit()
            exp = datetime.fromtimestamp(row.expires_at_ms / 1000, tz=timezone.utc).isoformat()
            print(f"enroll code for {row.rep_id}: {code} (single use, expires {exp})")
    except accounts.AccountError as e:
        db.rollback()
        print(f"error: {e}", file=sys.stderr)
        return 2
    finally:
        db.close()
        engine.dispose()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
