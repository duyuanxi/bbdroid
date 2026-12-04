package com.bbdroid.app

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import com.bbdroid.app.bilibili.AudioTrack
import com.bbdroid.app.bilibili.BiliApi
import com.bbdroid.app.bilibili.DownloadControl
import com.bbdroid.app.bilibili.VideoInfo
import com.bbdroid.app.bilibili.VideoTrack
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

object Downloader {
    // 下载音视频分片并合并成 mp4，返回合并后的临时文件
    suspend fun downloadAndMerge(
        video: VideoTrack,
        audio: AudioTrack,
        outputDir: File,
        onProgress: (String) -> Unit,
        onBytes: ((Long, Long) -> Unit)? = null,
        onMergeProgress: (Float) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        val id = java.util.UUID.randomUUID().toString()
        val v = File(outputDir, "$id-video.m4s")
        val a = File(outputDir, "$id-audio.m4s")
        val out = File(outputDir, "$id-merged.mp4")
        try {
            withContext(Dispatchers.Main) { onProgress("下载视频流 (${video.dfn} ${video.resolution})…") }
            downloadStreamWithProgress(video.urls.ifEmpty { listOf(video.baseUrl) }, v) { d, t ->
                onBytes?.invoke(d, t)
            }
            withContext(Dispatchers.Main) { onProgress("下载音频流…") }
            downloadStreamWithProgress(audio.urls.ifEmpty { listOf(audio.baseUrl) }, a) { d, t ->
                onBytes?.invoke(d, t)
            }
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            withContext(Dispatchers.Main) { onMergeProgress(-1f) }
            val durationMs = maxOf(trackDurationMs(v, "video/"), trackDurationMs(a, "audio/"))
            val arguments = listOf("-hide_banner", "-y", "-i", v.absolutePath, "-i", a.absolutePath,
                "-map", "0:v:0", "-map", "1:a:0", "-c", "copy", "-movflags", "+faststart", out.absolutePath)
            val result = mergeWithProgress(arguments, durationMs, onMergeProgress)
            check(result.success && out.length() > 0) { "合并失败：${result.output.takeLast(1200)}" }
            withContext(Dispatchers.Main) { onMergeProgress(1f) }
            out
        } catch (e: Exception) {
            out.delete()
            throw e
        } finally {
            v.delete()
            a.delete()
        }
    }

    private fun trackDurationMs(file: File, mimePrefix: String): Double {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(file.absolutePath)
            for (index in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(index)
                if (format.getString(MediaFormat.KEY_MIME)?.startsWith(mimePrefix) == true) {
                    return if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) / 1000.0 else 0.0
                }
            }
            0.0
        } catch (_: Exception) {
            0.0
        } finally {
            extractor.release()
        }
    }

    private suspend fun mergeWithProgress(arguments: List<String>, durationMs: Double, onProgress: (Float) -> Unit): FFmpegEngine.Result =
        coroutineScope {
            if (durationMs <= 0) return@coroutineScope FFmpegEngine.run(arguments)
            val updates = Channel<Double>(Channel.CONFLATED)
            val consumer = launch(Dispatchers.Main) {
                var progress = 0f
                onProgress(progress)
                for (timeMs in updates) {
                    if (!timeMs.isFinite()) continue
                    val next = (timeMs / durationMs).toFloat().coerceIn(progress, 0.99f)
                    if (next > progress) {
                        progress = next
                        onProgress(progress)
                    }
                }
            }
            val result = try {
                FFmpegEngine.run(arguments) { updates.trySend(it) }
            } finally {
                updates.close()
            }
            consumer.join()
            result
        }

    // 只保留最新进度，避免并行分片从后台线程修改界面状态。
    private suspend fun downloadStreamWithProgress(
        urls: List<String>, dest: File, onBytes: (Long, Long) -> Unit,
    ) = coroutineScope {
        val updates = Channel<Pair<Long, Long>>(Channel.CONFLATED)
        val consumer = launch(Dispatchers.Main) {
            for ((downloaded, total) in updates) onBytes(downloaded, total)
        }
        try {
            downloadStream(urls, dest) { downloaded, total -> updates.trySend(downloaded to total) }
        } finally {
            updates.close()
        }
        consumer.join()
    }

    // 用并行分段下载音视频流，若文件无效（CDN 返回错误页或数据损坏）则回退到可靠的单连接重下
    private suspend fun downloadStream(urls: List<String>, dest: File, onProgress: ((Long, Long) -> Unit)? = null) {
        BiliApi.downloadFileParallel(urls, dest, onProgress = onProgress)
        if (isValidMedia(dest)) return
        dest.delete()
        for (u in urls) {
            if (DownloadControl.cancelled) throw Exception("已取消下载")
            try {
                BiliApi.downloadFile(u, dest, onProgress)
                if (isValidMedia(dest)) return
                dest.delete()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { dest.delete() }
        }
        throw Exception("视频流下载无效（可能是链接过期或CDN异常），请重试或换清晰度")
    }

    // 校验是有效的 MP4/m4s 流（检查 box 头/关键字，避免把 CDN 错误页当媒体下下来）
    private fun isValidMedia(f: File): Boolean {
        if (!f.exists() || f.length() < 64) return false
        val head = ByteArray(1024)
        val n = f.inputStream().use { it.read(head) }
        if (n < 8) return false
        val type = String(head, 4, 4, Charsets.ISO_8859_1)
        val s = String(head, 0, n, Charsets.ISO_8859_1)
        return type in setOf("ftyp", "styp", "moov", "moof", "mdat", "free", "skip", "wide", "pdin", "emsg", "sidx") ||
            s.contains("ftyp") || s.contains("styp") || s.contains("moov") || s.contains("moof") || s.contains("mdat")
    }

    // 下载封面、弹幕、字幕，保存到 Downloads/BBDroid/附赠（按开关逐项跳过）
    suspend fun downloadExtras(
        context: Context,
        info: VideoInfo,
        cid: String,
        outputDir: File,
        cover: Boolean = true,
        danmaku: Boolean = true,
        subtitle: Boolean = true,
        onProgress: (String) -> Unit,
    ): String = withContext(Dispatchers.IO) {
        if (!cover && !danmaku && !subtitle) return@withContext "未下载附赠内容"
        val base = sanitize(info.title)
        val msgs = mutableListOf<String>()
        // 封面
        if (cover && info.pic.isNotEmpty()) {
            withContext(Dispatchers.Main) { onProgress("下载封面...") }
            try {
                val f = File(outputDir, "cover.jpg")
                BiliApi.downloadFile(info.pic, f)
                msgs.add(Storage.saveToDownloads(context, f, base + ".jpg").display)
                f.delete()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {}
        }
        // 弹幕
        if (danmaku) {
            withContext(Dispatchers.Main) { onProgress("下载弹幕...") }
            try {
                val dm = File(outputDir, "danmaku.xml")
                BiliApi.downloadDanmaku(cid, dm)
                msgs.add(Storage.saveToDownloads(context, dm, base + ".xml").display)
                dm.delete()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {}
        }
        // 字幕
        if (subtitle) {
            withContext(Dispatchers.Main) { onProgress("下载字幕...") }
            try {
                val subs = BiliApi.fetchSubtitles(info.aid, cid)
                for ((lan, u) in subs) {
                    val sj = File(outputDir, "sub.json")
                    BiliApi.downloadFile(u, sj)
                    val srt = BiliApi.subtitleJsonToSrt(sj.readText())
                    sj.delete()
                    if (srt.isNotEmpty()) {
                        val sf = File(outputDir, "sub.srt")
                        sf.writeText(srt)
                        msgs.add(Storage.saveToDownloads(context, sf, base + "_" + lan + ".srt").display)
                        sf.delete()
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {}
        }
        if (msgs.isEmpty()) "无封面/弹幕/字幕" else msgs.joinToString(", ")
    }

    private fun sanitize(name: String): String {
        val n = name.replace("/", "_").replace(":", "_").replace("*", "_")
            .replace("?", "_").replace("<", "_").replace(">", "_").replace("|", "_").trim()
        return if (n.isEmpty()) "video" else if (n.length > 80) n.take(80) else n
    }
}
