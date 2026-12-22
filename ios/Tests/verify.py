"""Check actual simulator output using the Android capture reader."""
import csv
import json
import sys
import tempfile
import zipfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "pipeline"))
from map_session import validate, prepare_agent

archives = list(Path(sys.argv[1]).glob("*.zip"))
assert len(archives) == 2, archives
modes = set()
for archive in archives:
    with tempfile.TemporaryDirectory() as tmp, zipfile.ZipFile(archive) as z:
        root = Path(tmp) / "capture"
        assert z.testzip() is None
        assert z.infolist()[0].compress_type == zipfile.ZIP_STORED
        z.extractall(root)
        result = validate(root)
        assert result["synthetic"] and result["samples"]["accelerometer"] > 0
        prepare_agent(root, Path(tmp) / "agent")
        manifest = json.loads(z.read("manifest.json"))
        assert manifest["schema_version"] == "1.2" and manifest["status"] == "complete"
        mode = manifest["mode"]
        modes.add(mode)
        sync = json.loads(z.read("sync.json"))
        assert len(sync["photos"]) == 1
        assert z.read(sync["photos"][0]["path"]).startswith(b"\xff\xd8")
        if mode == "video":
            print(sync["tracks"], manifest["warnings"], flush=True)
            assert sync["tracks"]["video"]["samples"] == 60, sync["tracks"]["video"]
            assert sync["tracks"]["audio"]["samples"] >= 86  # two seconds of 44.1 kHz AAC
            for name, track in sync["tracks"].items():
                rows = list(csv.DictReader(z.read(track["table"]).decode().splitlines()))
                pts = [int(row["pts_us"]) for row in rows]
                assert len(rows) == track["samples"] and all(a < b for a, b in zip(pts, pts[1:])), (name, pts)
                if name == "video":
                    assert all(abs(t - i * 1_000_000 / 30) < 2 for i, t in enumerate(pts)), pts
                else:
                    # The final AAC packet must cover the last sample of the two-second tone.
                    assert pts[0] <= 0 and pts[-1] < 2_000_000 <= pts[-1] + 23_221, pts
            assert result["landmarks"] == 1 and len(json.loads(z.read("loop_closures.json"))) == 1
            assert abs(sync["photos"][0]["time_ns"] - 400_000_000) < 2000
        print(mode, result)
assert modes == {"photo", "video"}
