package com.editerya.service

import android.content.ComponentName
import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.editerya.data.Media3TurboResult
import com.editerya.data.TurboBitratePlan
import com.editerya.domain.BitDepthOption
import com.editerya.domain.FpsOption
import com.editerya.domain.KeyframePointResult
import com.editerya.domain.LiveCpuStatus
import com.editerya.domain.MediaInfo
import com.editerya.domain.ModeConfigState
import com.editerya.domain.PresetOption
import com.editerya.domain.ProcessingMode
import com.editerya.domain.ResolutionOption
import com.editerya.domain.SubtitleCue
import com.editerya.domain.SubtitleEmbedMode
import com.editerya.domain.SubtitleFontOption
import com.editerya.domain.SubtitleFontSizeOption
import com.editerya.domain.TrimCutStrategy
import com.editerya.domain.TrimScanState
import com.editerya.domain.TrimSubMode
import com.editerya.domain.TrimTimeChoice
import com.editerya.domain.VideoCodecOption
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class RemoteTurboWorkerServiceTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun manifestIsolatesTurboServiceInDedicatedProcessSeparateFromEncoderAndMainUi() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val pm = context.packageManager

        val turboInfo = pm.getServiceInfo(ComponentName(context, RemoteTurboWorkerService::class.java), 0)
        val ffmpegInfo = pm.getServiceInfo(ComponentName(context, RemoteFfmpegWorkerService::class.java), 0)
        val aiInfo = pm.getServiceInfo(ComponentName(context, RemoteAiSubtitleService::class.java), 0)
        val mainFgsInfo = pm.getServiceInfo(ComponentName(context, EncodingForegroundService::class.java), 0)

        assertTrue("Turbo worker must run in :turbo", turboInfo.processName.endsWith(":turbo"))
        assertTrue("FFmpeg worker must remain in :encoder", ffmpegInfo.processName.endsWith(":encoder"))
        assertTrue("AI subtitle worker must remain in :encoder", aiInfo.processName.endsWith(":encoder"))
        assertNotEquals(mainFgsInfo.processName, turboInfo.processName)
        assertNotEquals(ffmpegInfo.processName, turboInfo.processName)
        assertFalse(turboInfo.exported)
    }

    @Test
    fun manifestDeclaresBackgroundAiDownloadServiceAndComEditeryaPackage() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val pm = context.packageManager

        assertEquals("com.editerya", context.packageName)

        val downloadInfo = pm.getServiceInfo(ComponentName(context, AiModelDownloadService::class.java), 0)
        assertFalse(downloadInfo.exported)
        assertTrue(
            "AiModelDownloadService must declare dataSync foregroundServiceType",
            (downloadInfo.foregroundServiceType and android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) != 0
        )
    }

    @Test
    fun roundTripsFullRequestIncludingTrimHardsubCuesAndHdrMetadata() {
        val cuesFile = File(tempFolder.root, "turbo_cues_test.bin")
        val originalCues = listOf(
            SubtitleCue(id = 1L, startSec = 1.25, endSec = 4.75, text = "Merhaba Dünya!\nŞeker, ğüşıöç ĞÜŞİÖÇ"),
            SubtitleCue(id = 2L, startSec = 5.0, endSec = 9.5, text = "Second line with\ttab & symbols: ||| {test}")
        )
        TurboIpcCodec.writeSubtitleCuesFile(cuesFile, originalCues)

        val sourceUri = Uri.parse("content://media/picker/0/video/42")
        val media = MediaInfo(
            uri = sourceUri,
            fileName = "hdr_clip.mkv",
            baseName = "hdr_clip",
            extension = "mkv",
            sizeBytes = 5_368_709_120L,
            durationSec = 123.456,
            videoCodec = "hevc",
            width = 3840,
            height = 2160,
            pixFmt = "yuv420p10le",
            audioCodec = "aac",
            fps = 59.94,
            audioBitrateKbps = 256,
            audioChannels = 6,
            audioBitsPerRawSample = 24,
            audioSampleFmt = "fltp",
            videoProfile = "Main 10",
            colorTransfer = "smpte2084",
            colorSpace = "bt2020nc",
            colorPrimaries = "bt2020",
            colorRange = "tv",
            hdrMasterDisplay = "G(13250,34500)B(7500,3000)R(34000,16000)WP(15635,16450)L(10000000,50)",
            hdrMaxCll = "1200,350",
            bitsPerRawSample = 10,
            rFrameRate = 120.0,
            sampleAspectRatio = 4.0 / 3.0
        )
        val config = ModeConfigState(
            mode = ProcessingMode.EMBED_SUBTITLES,
            targetMbInput = "25",
            manualDurationInput = "120",
            codec = VideoCodecOption.H265,
            bitDepth = BitDepthOption.BIT_10,
            fps = FpsOption.FPS_30,
            resolution = ResolutionOption.P1080,
            preset = PresetOption.SLOW,
            audioBitrateInput = "192",
            startTimeInput = "00:00:10.5",
            endTimeInput = "00:01:45.0",
            trimCutStrategy = TrimCutStrategy.PRECISE_REENCODE,
            trimSubMode = TrimSubMode.CRF_AUDIO_AAC,
            trimTimeChoice = TrimTimeChoice.RAW_USER_TIMES,
            selectedStartKfSec = 10.2,
            selectedEndKfSec = 105.4,
            trimScan = TrimScanState(
                startScan = KeyframePointResult(10.5, 10.2, 12.0, 10.2, null, emptyList()),
                endScan = KeyframePointResult(105.0, 102.0, 105.4, 105.4, null, emptyList())
            ),
            subtitleEmbedMode = SubtitleEmbedMode.HARDSUB,
            subtitleCues = originalCues,
            subtitleFont = SubtitleFontOption.MONTSERRAT,
            subtitleFontSize = SubtitleFontSizeOption.LARGE
        )

        val encoded = TurboIpcCodec.encodeTranscodeRequest(
            mediaUriString = media.uri.toString(),
            media = media,
            config = config,
            outputFilePath = "/data/user/0/app/cache/work/out_Turbo.mp4",
            inputUriOverrideString = "file:///data/user/0/app/cache/work/precut.mp4",
            subtitleCuesFilePath = cuesFile.absolutePath
        )

        val decoded = TurboIpcCodec.decodeTranscodeRequest(encoded)
        val decodedMedia = decoded.media.toMediaInfo()
        assertEquals(sourceUri, decodedMedia.uri)
        assertEquals("hdr_clip.mkv", decodedMedia.fileName)
        assertEquals("hdr_clip", decodedMedia.baseName)
        assertEquals("mkv", decodedMedia.extension)
        assertEquals(5_368_709_120L, decodedMedia.sizeBytes)
        assertEquals(123.456, decodedMedia.durationSec!!, 1e-6)
        assertEquals("hevc", decodedMedia.videoCodec)
        assertEquals(3840, decodedMedia.width)
        assertEquals(2160, decodedMedia.height)
        assertEquals("yuv420p10le", decodedMedia.pixFmt)
        assertEquals("aac", decodedMedia.audioCodec)
        assertEquals(59.94, decodedMedia.fps!!, 1e-6)
        assertEquals(256, decodedMedia.audioBitrateKbps)
        assertEquals(6, decodedMedia.audioChannels)
        assertEquals(24, decodedMedia.audioBitsPerRawSample)
        assertEquals("fltp", decodedMedia.audioSampleFmt)
        assertEquals("Main 10", decodedMedia.videoProfile)
        assertEquals("smpte2084", decodedMedia.colorTransfer)
        assertEquals("bt2020nc", decodedMedia.colorSpace)
        assertEquals("bt2020", decodedMedia.colorPrimaries)
        assertEquals("tv", decodedMedia.colorRange)
        assertEquals("G(13250,34500)B(7500,3000)R(34000,16000)WP(15635,16450)L(10000000,50)", decodedMedia.hdrMasterDisplay)
        assertEquals("1200,350", decodedMedia.hdrMaxCll)
        assertEquals(10, decodedMedia.bitsPerRawSample)
        assertEquals(120.0, decodedMedia.rFrameRate!!, 1e-6)
        assertEquals(4.0 / 3.0, decodedMedia.sampleAspectRatio!!, 1e-6)
        assertTrue(decodedMedia.hasAnamorphicSar)
        assertTrue(decodedMedia.isHdrVideo)

        assertEquals(ProcessingMode.EMBED_SUBTITLES, decoded.config.mode)
        assertEquals("25", decoded.config.targetMbInput)
        assertEquals("120", decoded.config.manualDurationInput)
        assertEquals(VideoCodecOption.H265, decoded.config.codec)
        assertEquals(BitDepthOption.BIT_10, decoded.config.bitDepth)
        assertEquals(FpsOption.FPS_30, decoded.config.fps)
        assertEquals(ResolutionOption.P1080, decoded.config.resolution)
        assertEquals(PresetOption.SLOW, decoded.config.preset)
        assertEquals("192", decoded.config.audioBitrateInput)
        assertEquals("00:00:10.5", decoded.config.startTimeInput)
        assertEquals("00:01:45.0", decoded.config.endTimeInput)
        assertEquals(TrimCutStrategy.PRECISE_REENCODE, decoded.config.trimCutStrategy)
        assertEquals(TrimSubMode.CRF_AUDIO_AAC, decoded.config.trimSubMode)
        assertEquals(TrimTimeChoice.RAW_USER_TIMES, decoded.config.trimTimeChoice)
        assertEquals(10.2, decoded.config.selectedStartKfSec!!, 1e-6)
        assertEquals(105.4, decoded.config.selectedEndKfSec!!, 1e-6)
        val startScan = decoded.config.trimScan.startScan!!
        val endScan = decoded.config.trimScan.endScan!!
        assertEquals(10.2, startScan.prevKf!!, 1e-6)
        assertEquals(105.4, endScan.nextKf!!, 1e-6)
        assertEquals(105.4, endScan.recommendedRawSec!!, 1e-6)
        assertEquals(SubtitleEmbedMode.HARDSUB, decoded.config.subtitleEmbedMode)
        assertEquals(SubtitleFontOption.MONTSERRAT, decoded.config.subtitleFont)
        assertEquals(SubtitleFontSizeOption.LARGE, decoded.config.subtitleFontSize)
        assertEquals(originalCues, decoded.config.subtitleCues)

        assertEquals("/data/user/0/app/cache/work/out_Turbo.mp4", decoded.outputFilePath)
        assertEquals("file:///data/user/0/app/cache/work/precut.mp4", decoded.inputUriOverrideString)
        assertEquals(cuesFile.absolutePath, decoded.subtitleCuesFilePath)
    }

    @Test
    fun roundTripsMinimalNullableMediaAndPlanAndResult() {
        val media = MediaInfo(
            uri = Uri.EMPTY,
            fileName = "silent.mp4",
            baseName = "silent",
            extension = "mp4",
            sizeBytes = 1024L,
            durationSec = null,
            videoCodec = "h264",
            width = null,
            height = null,
            pixFmt = null,
            audioCodec = null
        )
        val config = ModeConfigState(mode = ProcessingMode.DISCORD_20MB)
        val bytes = TurboIpcCodec.encodeTranscodeRequest(
            mediaUriString = "content://doc/1",
            media = media,
            config = config,
            outputFilePath = "/tmp/out.mp4",
            inputUriOverrideString = null,
            subtitleCuesFilePath = null
        )
        val decoded = TurboIpcCodec.decodeTranscodeRequest(bytes)
        assertNull(decoded.media.durationSec)
        assertNull(decoded.media.width)
        assertNull(decoded.media.height)
        assertNull(decoded.media.audioCodec)
        assertNull(decoded.inputUriOverrideString)
        assertNull(decoded.subtitleCuesFilePath)
        assertTrue(decoded.config.subtitleCues.isEmpty())

        val plan = TurboBitratePlan(
            videoBitrateBps = 2_450_000,
            audioBitrateBps = 128_000,
            effectiveDurationSec = 61.2,
            useCbr = true,
            forceAudioReencode = false,
            sourceIsAac = true,
            isTargetSizeMode = true,
            resolvedDisplayDims = 1920 to 1080,
            stressTier = 2
        )
        assertEquals(plan, TurboIpcCodec.decodePlan(TurboIpcCodec.encodePlan(plan)))

        val planNoDims = plan.copy(resolvedDisplayDims = null, useCbr = false)
        assertEquals(planNoDims, TurboIpcCodec.decodePlan(TurboIpcCodec.encodePlan(planNoDims)))

        val successRes = Media3TurboResult(
            success = true,
            cancelled = false,
            isUnsupportedFormat = false,
            errorCodeName = null,
            errorDetail = null,
            elapsedSec = 7.42,
            outputHasAudio = true,
            outputIs10Bit = true
        )
        assertEquals(successRes, TurboIpcCodec.decodeResult(TurboIpcCodec.encodeResult(successRes)))

        val failedRes = Media3TurboResult(
            success = false,
            cancelled = false,
            isUnsupportedFormat = true,
            errorCodeName = "ERROR_CODE_ENCODER_INIT_FAILED",
            errorDetail = "Codec rejected format",
            elapsedSec = 1.1,
            outputHasAudio = null,
            outputIs10Bit = false
        )
        assertEquals(failedRes, TurboIpcCodec.decodeResult(TurboIpcCodec.encodeResult(failedRes)))
    }

    @Test
    fun roundTripsLiveCpuStatusAndRejectsCorruptBytes() {
        val fullActive = LiveCpuStatus(
            activeCores = 8,
            totalCores = 8,
            allowedMask = "0-7",
            topCurrentMaxMhz = 2630L,
            topHardwareMaxMhz = 2630L,
            isThermalThrottled = false
        )
        val decodedFull = TurboIpcCodec.decodeLiveCpuStatus(TurboIpcCodec.encodeLiveCpuStatus(fullActive))
        assertEquals(fullActive, decodedFull)
        assertFalse(decodedFull!!.isRestrictedOrThrottled)

        val restricted = LiveCpuStatus(
            activeCores = 3,
            totalCores = 8,
            allowedMask = "4-6",
            topCurrentMaxMhz = null,
            topHardwareMaxMhz = 2630L,
            isThermalThrottled = true
        )
        val decodedRestricted = TurboIpcCodec.decodeLiveCpuStatus(TurboIpcCodec.encodeLiveCpuStatus(restricted))
        assertEquals(restricted, decodedRestricted)
        assertTrue(decodedRestricted!!.isCoreRestricted)
        assertTrue(decodedRestricted.isThermalThrottled)

        assertNull(TurboIpcCodec.decodeLiveCpuStatus(byteArrayOf(1, 2, 3)))
    }
}
