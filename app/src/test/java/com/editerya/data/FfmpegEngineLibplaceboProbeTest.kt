package com.editerya.data

import android.net.Uri
import com.editerya.domain.BitDepthOption
import com.editerya.domain.EncoderCapabilities
import com.editerya.domain.MediaInfo
import com.editerya.domain.ModeConfigState
import com.editerya.domain.ProcessingMode
import com.editerya.domain.SubtitleEmbedMode
import com.editerya.domain.TrimSubMode
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class FfmpegEngineLibplaceboProbeTest {

    @Test
    fun parseLibplaceboHelpOutputDetectsPresentAbsentAndBlankFfmpeg9Outputs() {
        assertNull(FfmpegEngine.parseLibplaceboHelpOutput(""))
        assertNull(FfmpegEngine.parseLibplaceboHelpOutput("   \n\t  "))
        assertEquals(
            false,
            FfmpegEngine.parseLibplaceboHelpOutput("Unknown filter 'libplacebo'.")
        )
        assertEquals(
            true,
            FfmpegEngine.parseLibplaceboHelpOutput(
                """
                Filter libplacebo
                  Apply various GPU filters from libplacebo
                libplacebo AVOptions:
                  tonemapping <int>
                """.trimIndent()
            )
        )
    }

    @Test
    fun parseLibplaceboBuildconfOutputRequiresBothLibplaceboAndVulkan() {
        assertNull(FfmpegEngine.parseLibplaceboBuildconfOutput(""))
        assertEquals(
            true,
            FfmpegEngine.parseLibplaceboBuildconfOutput(
                """
                  configuration:
                    --enable-gpl
                    --enable-libx265
                    --enable-vulkan
                    --enable-libplacebo
                """.trimIndent()
            )
        )
        assertEquals(
            false,
            FfmpegEngine.parseLibplaceboBuildconfOutput(
                """
                  configuration:
                    --enable-gpl
                    --enable-libx265
                    --enable-libzimg
                """.trimIndent()
            )
        )
        assertEquals(
            false,
            FfmpegEngine.parseLibplaceboBuildconfOutput(
                """
                  configuration:
                    --enable-libplacebo
                    --disable-vulkan
                """.trimIndent()
            )
        )
    }

    @Test
    fun resolveHdrTonemapPlanSelectsGpuOrCpuEngineAndRespectsModeAndSource() {
        val hdr10Media = MediaInfo(
            uri = Uri.EMPTY,
            fileName = "hdr.mkv",
            baseName = "hdr",
            extension = "mkv",
            sizeBytes = 100_000_000L,
            durationSec = 30.0,
            videoCodec = "hevc",
            width = 3840,
            height = 2160,
            pixFmt = "yuv420p10le",
            audioCodec = "aac",
            colorTransfer = "smpte2084",
            colorPrimaries = "bt2020",
            colorSpace = "bt2020nc"
        )
        val bothCaps = EncoderCapabilities(
            zscaleSupportsTonemap = true,
            libplaceboCompiled = true,
            libplaceboSupportsVulkan = true,
            probed = true
        )
        val cpuOnlyCaps = bothCaps.copy(libplaceboSupportsVulkan = false)
        val reencode8Bit = ModeConfigState(
            mode = ProcessingMode.DISCORD_20MB,
            bitDepth = BitDepthOption.BIT_8
        )

        // 1) Vulkan ready -> libplacebo GPU with zscale fallback armed
        val gpuPlan = FfmpegEngine.resolveHdrTonemapPlan(hdr10Media, reencode8Bit, bothCaps)
        assertEquals(FfmpegEngine.HdrTonemapEngine.LIBPLACEBO_VULKAN, gpuPlan.engine)
        assertTrue(gpuPlan.useLibplaceboTonemap)
        assertFalse(gpuPlan.enableHdrToSdrTonemap)
        assertTrue(gpuPlan.canFallbackToZscale)
        assertEquals("[HDR→SDR] libplacebo (Vulkan GPU · BT.2390)", gpuPlan.engine.terminalLogLine)

        // 2) Vulkan unavailable -> zscale + hable CPU
        val cpuPlan = FfmpegEngine.resolveHdrTonemapPlan(hdr10Media, reencode8Bit, cpuOnlyCaps)
        assertEquals(FfmpegEngine.HdrTonemapEngine.ZSCALE_CPU, cpuPlan.engine)
        assertFalse(cpuPlan.useLibplaceboTonemap)
        assertTrue(cpuPlan.enableHdrToSdrTonemap)
        assertFalse(cpuPlan.canFallbackToZscale)
        assertEquals("[HDR→SDR] zscale + hable (CPU)", cpuPlan.engine.terminalLogLine)

        // 3) 10-bit target -> no tone-mapping
        val tenBitPlan = FfmpegEngine.resolveHdrTonemapPlan(
            hdr10Media,
            reencode8Bit.copy(bitDepth = BitDepthOption.BIT_10),
            bothCaps
        )
        assertEquals(FfmpegEngine.HdrTonemapEngine.NONE, tenBitPlan.engine)
        assertNull(tenBitPlan.engine.terminalLogLine)

        // 4) Stream-copy / audio-only modes never log or enable HDR->SDR tone-mapping
        val nonVideoEncodeConfigs = listOf(
            ModeConfigState(mode = ProcessingMode.REMUX_FORMAT, bitDepth = BitDepthOption.BIT_8),
            ModeConfigState(mode = ProcessingMode.EXTRACT_AUDIO, bitDepth = BitDepthOption.BIT_8),
            ModeConfigState(mode = ProcessingMode.AUDIO_ONLY_AAC, bitDepth = BitDepthOption.BIT_8),
            ModeConfigState(
                mode = ProcessingMode.TRIM_VIDEO,
                trimSubMode = TrimSubMode.FULL_LOSSLESS,
                bitDepth = BitDepthOption.BIT_8
            ),
            ModeConfigState(
                mode = ProcessingMode.EMBED_SUBTITLES,
                subtitleEmbedMode = SubtitleEmbedMode.SOFTSUB,
                bitDepth = BitDepthOption.BIT_8
            )
        )
        for (cfg in nonVideoEncodeConfigs) {
            val plan = FfmpegEngine.resolveHdrTonemapPlan(hdr10Media, cfg, bothCaps)
            assertEquals("Expected NONE for ${cfg.mode}", FfmpegEngine.HdrTonemapEngine.NONE, plan.engine)
            assertFalse(plan.useLibplaceboTonemap)
            assertFalse(plan.enableHdrToSdrTonemap)
        }

        // 5) 4K 10-bit wide-gamut SDR (Case A: bt709/unknown/unknown) resolves Gamut->BT.709 GPU/CPU plans
        val sdr4kWideGamutMedia = hdr10Media.copy(
            colorSpace = "bt709",
            colorTransfer = "unknown",
            colorPrimaries = "unknown"
        )
        val gamutGpuPlan = FfmpegEngine.resolveHdrTonemapPlan(sdr4kWideGamutMedia, reencode8Bit, bothCaps)
        assertEquals(FfmpegEngine.HdrTonemapEngine.GAMUT_LIBPLACEBO_VULKAN, gamutGpuPlan.engine)
        assertTrue(gamutGpuPlan.useLibplaceboTonemap)
        assertFalse(gamutGpuPlan.enableHdrToSdrTonemap)
        assertTrue(gamutGpuPlan.canFallbackToZscale)
        assertEquals("[Gamut→BT.709] libplacebo (Vulkan GPU · perceptual)", gamutGpuPlan.engine.terminalLogLine)
        assertEquals(
            "[Gamut→BT.709] Vulkan/libplacebo hatası — zscale (CPU) yedeğine geçiliyor",
            gamutGpuPlan.engine.fallbackLogLine
        )

        val gamutCpuPlan = FfmpegEngine.resolveHdrTonemapPlan(sdr4kWideGamutMedia, reencode8Bit, cpuOnlyCaps)
        assertEquals(FfmpegEngine.HdrTonemapEngine.GAMUT_ZSCALE_CPU, gamutCpuPlan.engine)
        assertFalse(gamutCpuPlan.useLibplaceboTonemap)
        assertTrue(gamutCpuPlan.enableHdrToSdrTonemap)
        assertFalse(gamutCpuPlan.canFallbackToZscale)
        assertEquals("[Gamut→BT.709] zscale (CPU)", gamutCpuPlan.engine.terminalLogLine)

        val gamut10BitPlan = FfmpegEngine.resolveHdrTonemapPlan(
            sdr4kWideGamutMedia,
            reencode8Bit.copy(bitDepth = BitDepthOption.BIT_10),
            bothCaps
        )
        assertEquals(FfmpegEngine.HdrTonemapEngine.NONE, gamut10BitPlan.engine)

        // 6) Explicit wide-gamut SDR (Case B: smpte432 / bt2020 without HDR transfer) also resolves Gamut->BT.709
        val displayP3SdrMedia = hdr10Media.copy(
            width = 1920,
            height = 1080,
            pixFmt = "yuv420p",
            colorSpace = "bt709",
            colorTransfer = "bt709",
            colorPrimaries = "smpte432"
        )
        val p3GpuPlan = FfmpegEngine.resolveHdrTonemapPlan(displayP3SdrMedia, reencode8Bit, bothCaps)
        assertEquals(FfmpegEngine.HdrTonemapEngine.GAMUT_LIBPLACEBO_VULKAN, p3GpuPlan.engine)
        assertTrue(p3GpuPlan.useLibplaceboTonemap)
        assertTrue(p3GpuPlan.canFallbackToZscale)

        // 7) Normal SDR (8-bit 1080p/4K BT.709, 1080p 10-bit BT.709, 4K 10-bit explicit bt709) -> NONE
        val normalSdrCases = listOf(
            hdr10Media.copy(width = 1920, height = 1080, pixFmt = "yuv420p", colorSpace = "bt709", colorTransfer = "bt709", colorPrimaries = "bt709"),
            hdr10Media.copy(pixFmt = "yuv420p", colorSpace = "bt709", colorTransfer = "unknown", colorPrimaries = "unknown"),
            hdr10Media.copy(width = 1920, height = 1080, colorSpace = "bt709", colorTransfer = "unknown", colorPrimaries = "unknown"),
            hdr10Media.copy(colorSpace = "bt709", colorTransfer = "bt709", colorPrimaries = "bt709")
        )
        for (normalSdr in normalSdrCases) {
            val sdrPlan = FfmpegEngine.resolveHdrTonemapPlan(normalSdr, reencode8Bit, bothCaps)
            assertEquals(FfmpegEngine.HdrTonemapEngine.NONE, sdrPlan.engine)
            assertFalse(sdrPlan.useLibplaceboTonemap)
            assertFalse(sdrPlan.enableHdrToSdrTonemap)
            assertNull(sdrPlan.engine.terminalLogLine)
        }
    }

    @Test
    fun isLibplaceboVulkanFailureClassifiesDriverErrorsWithoutMaskingUnrelatedFailures() {
        assertEquals(
            "[HDR→SDR] Vulkan/libplacebo hatası — zscale + hable (CPU) yedeğine geçiliyor",
            FfmpegEngine.LOG_HDR_TONEMAP_FALLBACK
        )

        val vulkanErrors = listOf(
            "Failed creating Vulkan device",
            "vkCreateDevice failed with VK_ERROR_DEVICE_LOST",
            "[Parsed_libplacebo_0 @ 0xb400007] Found no suitable device!",
            "[Parsed_libplacebo_1 @ 0xb400007] Error initializing filter 'libplacebo'",
            "pl_vulkan_create failed: glslang shader compilation error",
            "Encoder worker process disconnected"
        )
        for (err in vulkanErrors) {
            assertTrue(
                "Expected Vulkan/libplacebo failure match for: $err",
                FfmpegEngine.isLibplaceboVulkanFailure(
                    FfmpegStepResult(
                        success = false,
                        cancelled = false,
                        returnCode = 1,
                        logs = listOf(err),
                        rawOutput = err
                    )
                )
            )
        }

        // Non-Vulkan errors, cancellations, and successes must NOT trigger fallback
        assertFalse(
            FfmpegEngine.isLibplaceboVulkanFailure(
                FfmpegStepResult(success = true, cancelled = false, returnCode = 0, logs = listOf("vulkan"))
            )
        )
        assertFalse(
            FfmpegEngine.isLibplaceboVulkanFailure(
                FfmpegStepResult(success = false, cancelled = true, returnCode = 255, logs = listOf("vulkan"))
            )
        )
        assertFalse(
            FfmpegEngine.isLibplaceboVulkanFailure(
                FfmpegStepResult(
                    success = false,
                    cancelled = false,
                    returnCode = 1,
                    logs = listOf("[mp4 @ 0x1] Could not find tag for codec dts in stream #1"),
                    rawOutput = "[mp4 @ 0x1] Could not find tag for codec dts in stream #1"
                )
            )
        )
        assertFalse(
            FfmpegEngine.isLibplaceboVulkanFailure(
                FfmpegStepResult(
                    success = false,
                    cancelled = false,
                    returnCode = 1,
                    logs = listOf("libplacebo: write error", "No space left on device"),
                    rawOutput = "No space left on device"
                )
            )
        )
    }

    @Test
    fun disableLibplaceboVulkanForSessionUpdatesBothRuntimeAndCapabilitiesCaches() = runBlocking {
        try {
            FfmpegEngine.seedLibplaceboCacheForTest(
                capabilities = EncoderCapabilities(
                    x264Supports10Bit = false,
                    x265Supports10Bit = true,
                    libassSupportsHardsub = true,
                    zscaleSupportsTonemap = true,
                    libplaceboCompiled = true,
                    libplaceboSupportsVulkan = true,
                    probed = true
                ),
                vulkanRuntime = true
            )

            FfmpegEngine.disableLibplaceboVulkanForSession()

            assertEquals(false, FfmpegEngine.getCachedLibplaceboVulkanRuntimeForTest())
            val updated = FfmpegEngine.getCachedCapabilitiesForTest()!!
            assertFalse(updated.libplaceboSupportsVulkan)
            assertTrue(updated.zscaleSupportsTonemap)
            assertTrue(updated.libplaceboCompiled)
            assertTrue(updated.x265Supports10Bit)

            // Subsequent runtime probe and capabilities lookup must immediately reflect false
            assertFalse(FfmpegEngine.probeLibplaceboVulkanRuntime())
            val queriedCaps = FfmpegEngine.probeEncoderCapabilities()
            assertFalse(queriedCaps.libplaceboSupportsVulkan)
            assertTrue(queriedCaps.zscaleSupportsTonemap)
        } finally {
            FfmpegEngine.seedLibplaceboCacheForTest(capabilities = null, vulkanRuntime = null)
        }
    }
}
