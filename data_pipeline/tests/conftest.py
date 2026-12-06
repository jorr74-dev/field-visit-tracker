import sys
from pathlib import Path

import pytest

HERE = Path(__file__).resolve().parent
for p in (HERE.parent, HERE):
    if str(p) not in sys.path:
        sys.path.insert(0, str(p))


@pytest.fixture(autouse=True)
def _no_network(monkeypatch):
    """Any accidental use of the real urllib transport fails the test."""
    import footprints

    def _blocked(*args, **kwargs):
        raise AssertionError("live network used in a test")

    import ms_footprints

    monkeypatch.setattr(footprints, "urllib_transport", _blocked)
    monkeypatch.setattr(ms_footprints, "urllib_stream_transport", _blocked)
    monkeypatch.setattr(footprints.urllib.request, "urlopen", _blocked)
