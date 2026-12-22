package dev.indoormap.capture

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.zip.ZipFile

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class CaptureTimingTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun csvTimeIncludesSignedNanosecondsWithoutRounding() {
        assertEquals("-0.000000001", CaptureTiming.seconds(-1))
        assertEquals("0.000000000", CaptureTiming.seconds(0))
        assertEquals("1200.000000012", CaptureTiming.seconds(1200000000012))
    }

    @Test fun identifiesUniqueSequenceWithDroppedFramesAndMediaOffset() {
        val pts = listOf(17000L,50000L,82000L,116000L,148000L,215000L,249000L,280000L,315000L,348000L)
        val origin = 60_000_000_000L
        val camera = pts.map { origin + it * 1000 } + listOf(origin - 13_000_000, origin + 181_000_000)
        val result = CaptureTiming.align(pts, camera, true, origin + 80_000_000)
        assertEquals("camera_pts_candidate", result.quality)
        assertEquals(origin, result.originNs)
        assertEquals(10, result.matches)
        assertEquals("callback_estimate", CaptureTiming.align(pts,camera,false,origin).quality)
    }

    @Test fun repeatedCadenceAndShortClipsAreUncertain() {
        val ticks = List(15) { it * 33_000L }
        val camera = ticks.map { 100_000L + it * 1000 }
        assertEquals("callback_estimate", CaptureTiming.align(ticks.take(10),camera,true,400_000L).quality)
        assertEquals(400_000L,CaptureTiming.align(emptyList(),camera,true,400_000L).originNs)
    }

    @Test fun photoAndSensorsHaveCommonOriginAndRawRowsSurviveExport() {
        val dir = temp.newFolder()
        val raw = """{"sensor":"pressure","t_ns":1500000000,"values":[1010.5],"accuracy":3}"""
        File(dir,"imu.jsonl").writeText(raw)
        for (name in listOf("photos","audio")) File(dir,"$name.json").writeText("[]")
        SessionFiles.write(File(dir,"manifest.json"),JSONObject()
            .put("schema_version","1.2").put("mode","photo").put("session_id","test")
            .put("status","complete").put("warnings",JSONArray()).put("start_boot_ns",1000000000L)
            .put("start_utc_ms",1000L))
        val file = File(temp.root,"test.zip")
        SessionFiles.export(dir,file)
        ZipFile(file).use { zip ->
            fun text(path: String) = zip.getInputStream(zip.getEntry(path)).bufferedReader().use { it.readText() }
            assertEquals(raw,text("imu.jsonl"))
            assertTrue(text("sensors/pressure.csv").contains("0.500000000,1010.5,1500000000,3"))
            assertEquals(1000000000L, JSONObject(text("sync.json")).getLong("origin_boot_ns"))
        }
    }

    @Test fun coverageChecksLaterFramesForDrift() {
        val frames = temp.newFile()
        val camera = temp.newFile()
        frames.writeText("sample,pts_us,keyframe,Time (s)\n0,0,1,0\n30,1000000,1,1\n60,2000000,1,2\n")
        camera.writeText("camera_ns,callback_boot_ns\n5000000,0\n1005000000,0\n2010000000,0\n")
        assertEquals(2L to 3L, CaptureTiming.checkCoverage(frames, camera, 5_000_000))
    }

    @Test fun incompleteVideoStillExportsIndependentStreams() {
        val dir = temp.newFolder()
        File(dir,"imu.jsonl").writeText("")
        val sync = CaptureTiming.export(dir,JSONObject().put("start_boot_ns", 500L)
            .put("start_utc_ms", 30L).put("mode","video"))
        assertFalse(sync.has("tracks"))
        assertTrue(sync.getJSONArray("warnings").length() >= 2)
    }
}
