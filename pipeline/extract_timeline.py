"""Extract a bounded set of frames and ASR-ready audio from an unpacked phone capture."""

import argparse
import json
import re
import subprocess
import tempfile
from pathlib import Path

from map_session import load, validate


def extract(session, output, every=2.0, limit=36):
    root, target = Path(session).resolve(), Path(output).resolve()
    if target.exists() or target.is_relative_to(root):
        raise ValueError("Use a fresh output directory outside the original capture")
    if not .1 <= every <= 3600 or not 1 <= limit <= 1000:
        raise ValueError("Invalid selection interval or frame cap")
    validate(root)
    sync = load(root / "sync.json")
    if "video_path" not in sync:
        raise ValueError("No readable MP4 timeline. Check sync.json warnings")
    base = sync["origin_boot_ns"]
    command = ["ffmpeg", "-nostdin", "-hide_banner", "-loglevel", "info",
               "-protocol_whitelist", "file,pipe", "-copyts", "-i", str(root / "video.mp4")]
    target.parent.mkdir(exist_ok=True, parents=True)
    with tempfile.TemporaryDirectory(dir=target.parent) as tmp:
        out = Path(tmp) / "prepared"
        out.mkdir()
        # Preserve decoded presentation timestamps, including VFR and delayed first frames.
        select = f"select='isnan(prev_selected_t)+gte(t-prev_selected_t,{every})',settb=AVTB,showinfo"
        frames = []
        with tempfile.TemporaryFile(mode="w+t", encoding="utf-8") as log:
            subprocess.run(command + ["-map", "0:v:0", "-an", "-vf", select,
                           "-vsync", "0", "-frames:v", str(limit), "-q:v", "3",
                           str(out / "frame-%04d.jpg")], stderr=log, check=True)
            log.seek(0)
            for line in log:
                match = re.search(r"Parsed_showinfo_.*?\bn:\s*(\d+)\s+pts:\s*(-?\d+)", line)
                if not match:
                    continue
                i, pts_us = map(int, match.groups())
                name = f"frame-{i+1:04d}.jpg"
                if (out / name).is_file():
                    frames.append(dict(path=name, pts_us=pts_us, estimated_boot_ns=base+1000*pts_us))
        if not frames or len(frames) != len(list(out.glob("frame-*.jpg"))):
            raise ValueError("Cannot account for each output frame timestamp")
        result = dict(schema="field-twin-extract/1", alignment=sync["alignment"],
                      origin_boot_ns=base, warnings=sync["warnings"], frames=frames, audio=None)
        if "audio" in sync["tracks"]:
            # Align WAV sample zero to media time zero. Fill timestamp gaps with silence.
            subprocess.run(command + ["-loglevel", "error", "-map", "0:a:0", "-vn",
                           "-af", "aresample=16000:async=1:first_pts=0",
                           "-ac", "1", "-c:a", "pcm_s16le", str(out / "speech.wav")], check=True)
            result["audio"] = {"path": "speech.wav", "sample_rate_hz": 16000,
                               "first_pts_us": 0, "estimated_boot_ns": base,
                               "source_first_packet_pts_us": sync["tracks"]["audio"]["first_pts_us"]}
        (out / "timeline.json").write_text(json.dumps(result, indent=2), encoding="utf-8")
        out.rename(target)
    return result


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("session", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--every", type=float, default=2.0, help="Minimum spacing in seconds")
    parser.add_argument("--limit", type=int, default=36)
    args = parser.parse_args()
    result = extract(args.session, args.output, args.every, args.limit)
    print(json.dumps(dict(frames=len(result["frames"]), audio=bool(result["audio"]),
                          alignment=result["alignment"], warnings=result["warnings"])))
