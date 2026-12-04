package com.bbdroid.app

import android.os.Looper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.bbdroid.app.bilibili.AudioTrack
import com.bbdroid.app.bilibili.DownloadControl
import com.bbdroid.app.bilibili.VideoTrack
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class DownloadMergeTest {
    @Test fun downloadsBothStreamsThenReportsRealMergeProgressBeforeCompletion() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val sample = instrumentation.context.assets.open("sample.mp4").use { it.readBytes() }
        val dir = File(instrumentation.targetContext.cacheDir, "merge-test").apply { mkdirs() }
        try {
            MockWebServer().use { server ->
                // A 200 response to the size probe makes this small fixture use the full-body path.
                repeat(4) { server.enqueue(MockResponse().setBody(Buffer().write(sample))) }
                server.start()
                val url = server.url("/sample.mp4").toString()
                val progress = mutableListOf<Float>()
                val stages = mutableListOf<String>()
                DownloadControl.reset()
                val output = Downloader.downloadAndMerge(
                    VideoTrack("1", "测试画质", url, "", 0, "", ""),
                    AudioTrack("2", url, "", 0),
                    dir,
                    onProgress = { stages.add(it) },
                    onMergeProgress = {
                        assertEquals(Looper.getMainLooper(), Looper.myLooper())
                        assertEquals(2, stages.size)
                        progress.add(it)
                    },
                )
                assertTrue(stages.first().startsWith("下载视频流"))
                assertTrue(stages.last().startsWith("下载音频流"))
                assertTrue(progress.any { it > 0f && it < 1f })
                assertTrue(progress.zipWithNext().all { (before, after) -> before <= after })
                assertEquals(1f, progress.last(), 0f)
                assertTrue(output.length() > 0)
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
