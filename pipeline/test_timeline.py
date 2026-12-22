import json
import shutil
import subprocess
import tempfile
import unittest
import wave
from pathlib import Path

from map_session import validate, prepare_agent
from extract_timeline import extract


class VideoSessionTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.base = Path(tmp.name)
        self.root = self.base / 'test capture'
        self.root.mkdir()
        self.manifest = dict(schema_version='1.2', clock="elapsedRealtimeNanos", mode='video',
                             session_id="sample", synthetic=True, coordinate_frame="android_device",
                             device="test", start_boot_ns=90_000_000)
        self.sync = dict(schema='field-twin-time/1', origin_boot_ns=100_000_000,
                         start_boot_ns=90_000_000, alignment='callback_estimate',
                         clock='elapsedRealtimeNanos', warnings=['offset approximate'],
                         sensor_files=['sensors/pressure.csv'], video_path="video.mp4",
                         tracks={'video': dict(table='frames.csv', first_pts_us=0,
                                               last_pts_us=1_900_000, samples=20)})
        self.write("manifest.json", self.manifest)
        self.write("sync.json", self.sync)
        for name in ('audio', 'landmarks', 'photos', 'loop_closures'):
            self.write(name + ".json", [])
        self.write("video.json", {"path":"video.mp4"})
        self.write("imu.jsonl", {"sensor":"pressure","values":[1010.5],"t_ns":110_000_000})
        (self.root / "frames.csv").write_text('sample,pts_us,keyframe\n0,0,1\n')
        (self.root / 'sensors').mkdir()
        (self.root / "sensors/pressure.csv").write_text("Time (s),Pressure (hPa)\n0.01,1010.5\n")

    def write(self, name, value):
        (self.root / name).write_text(json.dumps(value))

    def test_pack_and_validate(self):
        (self.root / 'video.mp4').write_bytes(b"fixture")
        self.assertEqual(validate(self.root)["samples"], {"pressure":1})
        dst = self.base / "agent"
        prepare_agent(self.root,dst)
        graph = json.loads((dst/'evidence-graph.json').read_text())
        self.assertEqual(next(n["modality"] for n in graph['nodes'] if n.get("path") == "raw/video.mp4"), "video")
        self.assertTrue((dst / 'raw/sensors/pressure.csv').is_file())
        self.sync["tracks"]["video"]["table"] = "../file.csv"
        self.write("sync.json",self.sync)
        with self.assertRaises(ValueError):
            validate(self.root)

    @unittest.skipUnless(shutil.which("ffmpeg"), "requires ffmpeg")
    def test_frames_and_delayed_speech_use_media_origin(self):
        self.sync['tracks']['audio'] = dict(table='audio-packets.csv',first_pts_us=436_000,
                                            last_pts_us=1_470_000, samples=17)
        self.write("sync.json", self.sync)
        (self.root / 'audio-packets.csv').write_text('sample,pts_us,keyframe\n0,436000,1\n')
        subprocess.run(['ffmpeg','-loglevel','error','-f','lavfi','-i',
                        'testsrc2=duration=2:size=160x120:rate=10',
                        '-itsoffset','0.5','-f','lavfi','-i','sine=duration=1:sample_rate=16000',
                        '-c:v','mpeg4','-c:a','aac', str(self.root/'video.mp4')],check=True)
        out = self.base/'split'
        result = extract(self.root,out,.5,3)
        self.assertEqual([f['estimated_boot_ns'] for f in result['frames']],
                         [100_000_000,600_000_000,1_100_000_000])
        with wave.open(str(out/'speech.wav')) as audio:
            self.assertEqual((audio.getframerate(),audio.getnchannels()),(16000,1))
            self.assertFalse(any(audio.readframes(4000)))
            self.assertTrue(any(audio.readframes(10000)))
        self.assertEqual(result["alignment"],"callback_estimate")
        with self.assertRaises(ValueError):
            extract(self.root,out)
