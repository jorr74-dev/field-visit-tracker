"""Acceptance: the built site list loads into the real backend and each tablet gets only its own book.

Throwaway SQLite in a temp dir; nothing persistent is touched. For output_reviewed_v4/sites.json:
  1. import_sites accepts all rows with zero errors
  2. a tablet enrolled for each rep receives exactly that rep's rows, and no other rep's
  3. every row comes back with the same pin, footprint, quality and source that was built
  4. a second import of the same file changes nothing (idempotent)

    cd backend && .venv python ../data_pipeline/open_import_check.py [out_dir]
"""
import json
import sys
import tempfile
from pathlib import Path

from fastapi.testclient import TestClient

from app.main import create_app
from app.services import accounts
from app.services.sites import import_sites
from app.settings import Settings

HERE = Path(__file__).parent


def main():
    out = sys.argv[1] if len(sys.argv) > 1 else "output_reviewed_v4"
    sites = json.loads((HERE / out / "sites.json").read_text(encoding="utf-8"))
    reps = sorted({s["rep_id"] for s in sites})
    now = 1795500000000
    fail = []
    with tempfile.TemporaryDirectory() as td:
        settings = Settings(database_url=f"sqlite:///{(Path(td) / 'check.sqlite').as_posix()}",
                            secret_key="acceptance-check-key", clock=lambda: now)
        app = create_app(settings)
        try:
            with app.state.sessionmaker() as db:
                for r in reps:
                    accounts.create_rep(db, r, r.title(), now)
                res = import_sites(db, sites, now)
                db.commit()
            print("import:", {k: (v if k != "errors" else len(v)) for k, v in res.items()})
            for e in res["errors"][:20]:
                print("   ERR", e)
            if res["errors"] or res["inserted"] != len(sites):
                fail.append("import errors")
            built = {s["site_id"]: s for s in sites}
            seen = set()
            for r in reps:
                with app.state.sessionmaker() as db:
                    code, _ = accounts.create_enroll_code(db, r, "check", now)
                    db.commit()
                c = TestClient(app)
                tok = c.post("/api/v1/device/enroll", json={"enroll_code": code, "device_label": "Galaxy Tab A9",
                                                            "app_version": "0.1.0"}).json()["token"]
                body = c.get("/api/v1/sites", headers={"Authorization": f"Bearer {tok}"}).json()
                got = body["sites"]
                want = {sid for sid, s in built.items() if s["rep_id"] == r}
                ids = {s["site_id"] for s in got}
                wrong_rep = [s["site_id"] for s in got if s["rep_id"] != r]
                diff = [s["site_id"] for s in got if any(
                    s.get(k) != built[s["site_id"]].get(k)
                    for k in ("lat", "lon", "footprint", "footprint_quality", "footprint_source",
                              "lot_radius_m", "inside_radius_m", "name", "tier"))]
                with_fp = sum(1 for s in got if s["footprint"])
                print(f"  tablet {r:14s} got {len(got):3d} (want {len(want):3d}) outline {with_fp:3d} "
                      f"radius-only {len(got) - with_fp} other-rep rows {len(wrong_rep)} field diffs {len(diff)}")
                if ids != want or wrong_rep or diff:
                    fail.append(f"tablet {r}")
                seen |= ids
            if seen != set(built):
                fail.append("some rows reach no tablet")
            with app.state.sessionmaker() as db:
                res2 = import_sites(db, sites, now + 1000)
                db.commit()
            print("re-import:", {k: (v if k != "errors" else len(v)) for k, v in res2.items()})
            if res2["updated"] or res2["inserted"] or res2["errors"]:
                fail.append("re-import not idempotent")
        finally:
            app.state.engine.dispose()
    print("RESULT", "FAIL " + "; ".join(fail) if fail else "PASS")
    return 1 if fail else 0


if __name__ == "__main__":
    sys.exit(main())
