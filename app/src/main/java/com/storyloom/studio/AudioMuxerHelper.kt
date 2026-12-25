package com.storyloom.studio

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min

/**
 * Pure Android SDK (API 24+) multi-track audio mixer & MP4 muxer for StoryLoom.
 * Reads the optional `audio` array from story_v2.json, matches Arabic/English
 * filenames against the user's picked audio URIs, applies start/end, loop,
 * volume, fade_in/fade_out, and basic effects, then muxes the mixed AAC track
 * with ANY rendered MP4 (built-in styles AND downloaded plugins).
 *
 * Memory-optimized: uses 16-bit ShortArray mixing buffers (50% less RAM than FloatArray),
 * decodes each unique audio file only ONCE, and uses filesDir/sl_audio_tmp/ instead of cacheDir.
 */
object AudioMuxerHelper {

    private const val TAG = "StoryLoomAudio"
    private const val TARGET_SAMPLE_RATE = 44_100
    private const val TARGET_CHANNELS = 2
    private const val AAC_BIT_RATE = 128_000
    private const val TIMEOUT_US = 10_000L

    data class AudioSpec(
        val file: String,
        val uri: Uri,
        val startSec: Double,
        val endSec: Double,
        val volume: Float,
        val loop: Boolean,
        val fadeInSec: Double,
        val fadeOutSec: Double,
        val effect: String
    )

    fun hasAudioTracks(storyJson: String): Boolean {
        return try {
            val arr = JSONObject(storyJson).optJSONArray("audio") ?: return false
            arr.length() > 0
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Returns a new RenderResult containing the mixed audio track, or the
     * original RenderResult unchanged when no matching audio tracks apply.
     */
    fun muxAudioIfPresent(
        context: Context,
        videoResult: KaragozRenderer.RenderResult,
        storyJson: String,
        audioFilesByName: Map<String, Uri>,
        onProgress: (Int, String) -> Unit = { _, _ -> }
    ): KaragozRenderer.RenderResult {
        if (audioFilesByName.isEmpty()) {
            Log.w(TAG, "No audio URIs provided.")
            return videoResult
        }

        val specs = parseMatchingSpecs(storyJson, videoResult.durationSec, audioFilesByName)
        if (specs.isEmpty()) {
            Log.w(TAG, "No matching audio specs found in story_v2.json.")
            onProgress(95, "لم تتطابق أسماء ملفات الصوت مع story_v2.json")
            return videoResult
        }

        onProgress(92, "جارٍ دمج الأصوات (${specs.size})...")

        val tmpDir = File(context.filesDir, "sl_audio_tmp").apply { if (!exists()) mkdirs() }
        val tempVideo = File(tmpDir, "sl_silent_${System.currentTimeMillis()}.mp4")
        val tempMuxed = File(tmpDir, "sl_muxed_${System.currentTimeMillis()}.mp4")

        return try {
            // 1. Copy silent video locally so MediaExtractor can seek reliably
            context.contentResolver.openInputStream(videoResult.uri)?.use { input ->
                FileOutputStream(tempVideo).use { out -> input.copyTo(out) }
            } ?: run {
                onProgress(95, "تعذّر فتح ملف الفيديو لدمج الصوت")
                return videoResult
            }

            // 2. Mix all matched tracks into a 44.1kHz stereo ShortArray (50% less RAM)
            val totalFrames = max(1, (videoResult.durationSec * TARGET_SAMPLE_RATE).toInt())
            val mixBuffer = ShortArray(totalFrames * TARGET_CHANNELS)

            // Group specs by URI so repeated files (e.g. birdsong used twice) are decoded ONCE
            val grouped = specs.groupBy { it.uri.toString() }
            var groupIdx = 0
            var decodedCount = 0
            for ((_, groupSpecs) in grouped) {
                val representative = groupSpecs.first()
                onProgress(
                    92 + (groupIdx * 4) / max(1, grouped.size),
                    "معالجة صوت: ${representative.file}"
                )
                val pcm = decodeToStereo44kShort(context, representative.uri)
                if (pcm != null && pcm.isNotEmpty()) {
                    for (spec in groupSpecs) {
                        mixTrackInto(mixBuffer, pcm, spec, totalFrames)
                    }
                    decodedCount++
                } else {
                    Log.w(TAG, "Failed to decode audio: ${representative.file}")
                    onProgress(95, "تعذّر فك ترميز: ${representative.file}")
                }
                groupIdx++
            }

            if (decodedCount == 0) {
                onProgress(96, "لم ينجح فك ترميز أي ملف صوتي")
                return videoResult
            }

            // 3. Encode mixed PCM -> AAC and mux with H.264 video track
            onProgress(97, "جارٍ حفظ الفيديو مع الصوت...")
            muxVideoAndPcmToMp4(tempVideo, mixBuffer, tempMuxed)

            if (!tempMuxed.exists() || tempMuxed.length() == 0L) {
                onProgress(98, "فشل حفظ الملف النهائي مع الصوت")
                return videoResult
            }

            val outName = videoResult.fileName.replace(".mp4", "_audio.mp4")
            val savedUri: Uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val cv = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, outName)
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/StoryLoom")
                }
                val uri = context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv)
                    ?: run {
                        onProgress(98, "تعذّر إنشاء ملف الفيديو الصوتي في المعرض")
                        return videoResult
                    }
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    tempMuxed.inputStream().use { inp -> inp.copyTo(out) }
                }
                // Remove the silent duplicate so only the muxed version stays
                try { context.contentResolver.delete(videoResult.uri, null, null) } catch (_: Exception) {}
                uri
            } else {
                val dest = File(
                    context.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: context.filesDir,
                    outName
                )
                tempMuxed.copyTo(dest, overwrite = true)
                Uri.fromFile(dest)
            }

            KaragozRenderer.RenderResult(savedUri, outName, videoResult.width, videoResult.height, videoResult.durationSec)
        } catch (e: Exception) {
            Log.e(TAG, "muxAudioIfPresent failed", e)
            onProgress(98, "خطأ في دمج الصوت: ${e.message ?: "غير معروف"}")
            videoResult
        } finally {
            try { tempVideo.delete() } catch (_: Exception) {}
            try { tempMuxed.delete() } catch (_: Exception) {}
        }
    }

    private fun parseMatchingSpecs(
        storyJson: String,
        durationSec: Double,
        audioFilesByName: Map<String, Uri>
    ): List<AudioSpec> {
        val root = try { JSONObject(storyJson) } catch (_: Exception) { return emptyList() }
        val arr: JSONArray = root.optJSONArray("audio") ?: return emptyList()
        val lowerMap = audioFilesByName.entries.associate { it.key.trim().lowercase() to it.value }

        val out = mutableListOf<AudioSpec>()
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val rawName = item.optString("file", "").trim()
            if (rawName.isEmpty()) continue
            val uri = audioFilesByName[rawName] ?: lowerMap[rawName.lowercase()] ?: continue
            val start = max(0.0, item.optDouble("start", 0.0))
            val endRaw = if (item.has("end") && !item.isNull("end")) item.optDouble("end", durationSec) else durationSec
            val end = max(start + 0.1, min(durationSec, endRaw))
            val volume = max(0.0, min(3.0, item.optDouble("volume", 1.0))).toFloat()
            val loop = item.optBoolean("loop", false)
            val fadeIn = max(0.0, item.optDouble("fade_in", 0.0))
            val fadeOut = max(0.0, item.optDouble("fade_out", 0.0))
            val effect = item.optString("effect", "none").trim().lowercase()
            out.add(AudioSpec(rawName, uri, start, end, volume, loop, fadeIn, fadeOut, effect))
        }
        return out
    }

    private fun clampShort(v: Int): Short = when {
        v > 32767 -> 32767
        v < -32768 -> -32768
        else -> v.toShort()
    }

    private fun mixTrackInto(
        mixBuffer: ShortArray,
        clipPcm: ShortArray,
        spec: AudioSpec,
        totalFrames: Int
    ) {
        val clipFrames = clipPcm.size / TARGET_CHANNELS
        if (clipFrames <= 0) return

        val startFrame = max(0, min(totalFrames, (spec.startSec * TARGET_SAMPLE_RATE).toInt()))
        val endFrame = max(startFrame, min(totalFrames, (spec.endSec * TARGET_SAMPLE_RATE).toInt()))
        val spanFrames = endFrame - startFrame
        if (spanFrames <= 0) return

        val fadeInFrames = max(0, (spec.fadeInSec * TARGET_SAMPLE_RATE).toInt())
        val fadeOutFrames = max(0, (spec.fadeOutSec * TARGET_SAMPLE_RATE).toInt())

        // Simple per-track effect filters
        var lpL = 0f; var lpR = 0f
        var hpPrevInL = 0f; var hpPrevInR = 0f
        var hpPrevOutL = 0f; var hpPrevOutR = 0f
        val echoDelay = if (spec.effect == "echo" || spec.effect == "distant") (TARGET_SAMPLE_RATE * 0.22).toInt() else 0
        val echoBufL = if (echoDelay > 0) FloatArray(echoDelay) else null
        val echoBufR = if (echoDelay > 0) FloatArray(echoDelay) else null
        var echoIdx = 0

        for (i in 0 until spanFrames) {
            val srcFrame = if (spec.loop) i % clipFrames else i
            if (!spec.loop && srcFrame >= clipFrames) break

            var env = spec.volume
            if (fadeInFrames > 0 && i < fadeInFrames) {
                env *= i.toFloat() / fadeInFrames.toFloat()
            }
            if (fadeOutFrames > 0 && (spanFrames - 1 - i) < fadeOutFrames) {
                env *= max(0, spanFrames - 1 - i).toFloat() / fadeOutFrames.toFloat()
            }

            var l = clipPcm[srcFrame * 2].toFloat()
            var r = clipPcm[srcFrame * 2 + 1].toFloat()

            when (spec.effect) {
                "muffled" -> {
                    lpL += 0.14f * (l - lpL); l = lpL
                    lpR += 0.14f * (r - lpR); r = lpR
                }
                "distant" -> {
                    lpL += 0.22f * (l - lpL); l = lpL
                    lpR += 0.22f * (r - lpR); r = lpR
                    if (echoBufL != null && echoBufR != null) {
                        val dl = echoBufL[echoIdx]; val dr = echoBufR[echoIdx]
                        echoBufL[echoIdx] = l + dl * 0.25f
                        echoBufR[echoIdx] = r + dr * 0.25f
                        l += dl * 0.25f; r += dr * 0.25f
                        echoIdx = (echoIdx + 1) % echoDelay
                    }
                }
                "echo" -> {
                    if (echoBufL != null && echoBufR != null) {
                        val dl = echoBufL[echoIdx]; val dr = echoBufR[echoIdx]
                        echoBufL[echoIdx] = l + dl * 0.35f
                        echoBufR[echoIdx] = r + dr * 0.35f
                        l += dl * 0.35f; r += dr * 0.35f
                        echoIdx = (echoIdx + 1) % echoDelay
                    }
                }
                "radio" -> {
                    val hpl = 0.92f * (hpPrevOutL + l - hpPrevInL)
                    val hpr = 0.92f * (hpPrevOutR + r - hpPrevInR)
                    hpPrevInL = l; hpPrevOutL = hpl
                    hpPrevInR = r; hpPrevOutR = hpr
                    lpL += 0.35f * (hpl - lpL); l = lpL
                    lpR += 0.35f * (hpr - lpR); r = lpR
                }
                "bass" -> {
                    lpL += 0.03f * (l - lpL); l += lpL * 0.8f
                    lpR += 0.03f * (r - lpR); r += lpR * 0.8f
                }
            }

            val dst = (startFrame + i) * 2
            mixBuffer[dst] = clampShort(mixBuffer[dst].toInt() + (l * env).toInt())
            mixBuffer[dst + 1] = clampShort(mixBuffer[dst + 1].toInt() + (r * env).toInt())
        }
    }

    /** Decodes any Android-supported audio URI into 16-bit 44.1kHz stereo ShortArray. */
    private fun decodeToStereo44kShort(context: Context, uri: Uri): ShortArray? {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(context, uri, null)
            var trackIndex = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    trackIndex = i
                    format = f
                    break
                }
            }
            if (trackIndex < 0 || format == null) return null
            extractor.selectTrack(trackIndex)

            val mime = format.getString(MediaFormat.KEY_MIME)!!
            val srcRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            val srcChannels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)

            val codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0)
            codec.start()

            val info = MediaCodec.BufferInfo()
            val chunks = ArrayList<ShortArray>()
            var totalShorts = 0
            var inputDone = false
            var outputDone = false

            while (!outputDone) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(TIMEOUT_US)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)!!
                        val size = extractor.readSampleData(inBuf, 0)
                        if (size < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val outIdx = codec.dequeueOutputBuffer(info, TIMEOUT_US)
                if (outIdx >= 0) {
                    val outBuf = codec.getOutputBuffer(outIdx)!!
                    if (info.size > 0) {
                        outBuf.position(info.offset)
                        outBuf.limit(info.offset + info.size)
                        val sb = outBuf.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                        val arr = ShortArray(sb.remaining())
                        sb.get(arr)
                        chunks.add(arr)
                        totalShorts += arr.size
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        outputDone = true
                    }
                }
            }

            codec.stop(); codec.release()
            if (totalShorts == 0) return null

            val merged = ShortArray(totalShorts)
            var pos = 0
            for (c in chunks) {
                System.arraycopy(c, 0, merged, pos, c.size)
                pos += c.size
            }
            chunks.clear()

            if (srcRate == TARGET_SAMPLE_RATE && srcChannels == TARGET_CHANNELS) {
                return merged
            }

            val srcFrames = totalShorts / max(1, srcChannels)
            val dstFrames = ((srcFrames.toLong() * TARGET_SAMPLE_RATE) / max(1, srcRate)).toInt()
            val out = ShortArray(dstFrames * TARGET_CHANNELS)

            for (i in 0 until dstFrames) {
                val srcPos = (i.toDouble() * srcRate) / TARGET_SAMPLE_RATE
                val s0 = min(srcFrames - 1, srcPos.toInt())
                val base = s0 * srcChannels
                val l = merged[base]
                val r = if (srcChannels >= 2) merged[base + 1] else l
                out[i * 2] = l
                out[i * 2 + 1] = r
            }
            out
        } catch (e: Exception) {
            Log.e(TAG, "decodeToStereo44kShort failed for $uri", e)
            null
        } finally {
            try { extractor.release() } catch (_: Exception) {}
        }
    }

    private fun muxVideoAndPcmToMp4(videoFile: File, mixBuffer: ShortArray, outFile: File) {
        val videoExtractor = MediaExtractor()
        videoExtractor.setDataSource(videoFile.absolutePath)
        var videoTrackSrc = -1
        var videoFormat: MediaFormat? = null
        for (i in 0 until videoExtractor.trackCount) {
            val f = videoExtractor.getTrackFormat(i)
            val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith("video/")) {
                videoTrackSrc = i
                videoFormat = f
                break
            }
        }
        if (videoTrackSrc < 0 || videoFormat == null) {
            videoExtractor.release()
            videoFile.copyTo(outFile, overwrite = true)
            return
        }
        videoExtractor.selectTrack(videoTrackSrc)

        val aacFormat = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, TARGET_SAMPLE_RATE, TARGET_CHANNELS).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, AAC_BIT_RATE)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384)
        }
        val aacEncoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        aacEncoder.configure(aacFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        aacEncoder.start()

        val muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        val muxVideoTrack = muxer.addTrack(videoFormat)
        var muxAudioTrack = -1
        var muxerStarted = false

        val totalSamples = mixBuffer.size
        var sampleCursor = 0
        var audioInputDone = false
        var audioOutputDone = false
        val aacInfo = MediaCodec.BufferInfo()
        val encodedAudioChunks = ArrayList<Pair<ByteArray, MediaCodec.BufferInfo>>()

        while (!audioOutputDone) {
            if (!audioInputDone) {
                val inIdx = aacEncoder.dequeueInputBuffer(TIMEOUT_US)
                if (inIdx >= 0) {
                    val inBuf = aacEncoder.getInputBuffer(inIdx)!!
                    inBuf.clear()
                    val maxShorts = inBuf.remaining() / 2
                    val count = min(maxShorts, totalSamples - sampleCursor)
                    if (count <= 0) {
                        val ptsUs = (sampleCursor.toLong() / TARGET_CHANNELS) * 1_000_000L / TARGET_SAMPLE_RATE
                        aacEncoder.queueInputBuffer(inIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        audioInputDone = true
                    } else {
                        val ptsUs = (sampleCursor.toLong() / TARGET_CHANNELS) * 1_000_000L / TARGET_SAMPLE_RATE
                        val sb = inBuf.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                        sb.put(mixBuffer, sampleCursor, count)
                        sampleCursor += count
                        aacEncoder.queueInputBuffer(inIdx, 0, count * 2, ptsUs, 0)
                    }
                }
            }
            val outIdx = aacEncoder.dequeueOutputBuffer(aacInfo, TIMEOUT_US)
            if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                if (muxAudioTrack < 0) {
                    muxAudioTrack = muxer.addTrack(aacEncoder.outputFormat)
                }
            } else if (outIdx >= 0) {
                val outBuf = aacEncoder.getOutputBuffer(outIdx)!!
                if ((aacInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && aacInfo.size > 0) {
                    outBuf.position(aacInfo.offset)
                    outBuf.limit(aacInfo.offset + aacInfo.size)
                    val bytes = ByteArray(aacInfo.size)
                    outBuf.get(bytes)
                    val copyInfo = MediaCodec.BufferInfo().apply {
                        set(0, aacInfo.size, aacInfo.presentationTimeUs, aacInfo.flags)
                    }
                    encodedAudioChunks.add(bytes to copyInfo)
                }
                aacEncoder.releaseOutputBuffer(outIdx, false)
                if ((aacInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    audioOutputDone = true
                }
            }
        }
        aacEncoder.stop(); aacEncoder.release()

        muxer.start()
        muxerStarted = true

        val vBuf = ByteBuffer.allocateDirect(512 * 1024)
        val vInfo = MediaCodec.BufferInfo()
        while (true) {
            vBuf.clear()
            val sz = videoExtractor.readSampleData(vBuf, 0)
            if (sz < 0) break
            vInfo.set(0, sz, videoExtractor.sampleTime, videoExtractor.sampleFlags)
            muxer.writeSampleData(muxVideoTrack, vBuf, vInfo)
            videoExtractor.advance()
        }
        videoExtractor.release()

        if (muxAudioTrack >= 0) {
            for ((bytes, info) in encodedAudioChunks) {
                muxer.writeSampleData(muxAudioTrack, ByteBuffer.wrap(bytes), info)
            }
        }

        if (muxerStarted) muxer.stop()
        muxer.release()
    }
}