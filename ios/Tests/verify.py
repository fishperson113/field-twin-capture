"""Check actual simulator output using the Android capture reader."""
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
            assert sync["tracks"]["audio"]["samples"] > 0
            assert result["landmarks"] == 1 and len(json.loads(z.read("loop_closures.json"))) == 1
            assert abs(sync["photos"][0]["time_ns"] - 400_000_000) < 2000
        print(mode, result)
assert modes == {"photo", "video"}
