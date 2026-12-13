package com.editerya.service

import com.editerya.domain.EnglishStrings
import com.editerya.domain.LiveCpuStatus
import com.editerya.domain.TurkishStrings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CpuPerformanceBoosterDiagnosticsTest {

    @Test
    fun formatsContiguousAndSplitCpuRangesCompactly() {
        assertEquals("0-7", CpuPerformanceBooster.formatCpuListCompact(intArrayOf(0, 1, 2, 3, 4, 5, 6, 7)))
        assertEquals("0-2,4-5,7", CpuPerformanceBooster.formatCpuListCompact(intArrayOf(7, 2, 0, 5, 1, 4, 4)))
        assertEquals("3", CpuPerformanceBooster.formatCpuListCompact(intArrayOf(3)))
        assertEquals("?", CpuPerformanceBooster.formatCpuListCompact(intArrayOf()))
    }

    @Test
    fun formatsBenchmarkKernelDiagnosticTwoLineSummary() {
        val diag = CpuPerformanceBooster.formatBenchmarkKernelDiagnostic(
            totalPhysicalCpus = 8,
            availProcessors = 8,
            procAllowedCpus = "0-7",
            statusAllowedCpus = "0-7",
            cgroupSummary = "v2=/uid_10321/pid_999,cpuset=/top-app",
            workerCount = 19,
            workerNiceMin = 0,
            workerNiceMax = 0,
            workerMaskCounts = linkedMapOf("0-7" to 19),
            execThreadSummary = "fflab-ffmpeg-ex(nice=0,cpus=0-7)",
            freqSummary = "c0-3:1804/1804 c4-6:2400/2400 c7:2630/2630MHz",
            thermalLabel = "NONE(0)",
            powerSave = false,
            batteryUnrestricted = true,
            scudoActive = true,
            niceFixed = 2,
            affExpanded = 1,
            affClamped = 0
        )

        val lines = diag.lines()
        assertEquals(2, lines.size)
        assertTrue(lines[0].startsWith("[BenchDiag] cpus=8(avail=8) proc_aff=0-7 status_aff=0-7"))
        assertTrue(lines[0].contains("workers=19 nice=0..0 masks={0-7:19}"))
        assertTrue(lines[0].contains("exec=fflab-ffmpeg-ex(nice=0,cpus=0-7)"))
        assertTrue(lines[1].contains("cgroup=[v2=/uid_10321/pid_999,cpuset=/top-app]"))
        assertTrue(lines[1].contains("thermal=NONE(0) powerSave=false battUnres=true scudo=on"))
        assertTrue(lines[1].contains("normFix(nice=2,affExp=1,affClamp=0)"))
    }

    @Test
    fun formatsHardwareFrequencyCeilingCapsAndUclampOnCpuFields() {
        val freqText = CpuPerformanceBooster.formatClusterFrequencies(
            listOf(
                CpuPerformanceBooster.CpuFreqEntry(0, 1804, 1804, 1804),
                CpuPerformanceBooster.CpuFreqEntry(1, 1804, 1804, 1804),
                CpuPerformanceBooster.CpuFreqEntry(4, 1651, 1651, 2400),
                CpuPerformanceBooster.CpuFreqEntry(5, 1651, 1651, 2400),
                CpuPerformanceBooster.CpuFreqEntry(7, 1804, 1804, 2630)
            )
        )
        assertEquals("c0-1:1804/1804 c4-5:1651/1651(hw2400!) c7:1804/1804(hw2630!)MHz", freqText)

        val diag = CpuPerformanceBooster.formatBenchmarkKernelDiagnostic(
            totalPhysicalCpus = 8,
            availProcessors = 8,
            procAllowedCpus = "0-7",
            statusAllowedCpus = "0-7",
            cgroupSummary = "cpuset=/vip,cpu=/vip",
            workerCount = 24,
            workerNiceMin = 0,
            workerNiceMax = 0,
            workerMaskCounts = linkedMapOf("0-7" to 24),
            execThreadSummary = "enc0:0:libx264(nice=0,cpus=0-7,umax=1024)",
            freqSummary = freqText,
            thermalLabel = "MODERATE(2)",
            powerSave = false,
            batteryUnrestricted = true,
            scudoActive = true,
            niceFixed = 0,
            affExpanded = 0,
            affClamped = 0,
            tag = "BenchDiag@20s",
            uclampSummary = "0..1024",
            onCpuSummary = "c0:1,c4:2,c7:1",
            uclampFixed = 2,
            uclampClamped = 1
        )
        val lines = diag.lines()
        assertTrue(lines[0].startsWith("[BenchDiag@20s]"))
        assertTrue(lines[0].contains("uclamp=0..1024"))
        assertTrue(lines[0].contains("onCpu={c0:1,c4:2,c7:1}"))
        assertTrue(lines[1].contains("c7:1804/1804(hw2630!)MHz"))
        assertTrue(lines[1].contains("uclampFix=2,uclampClamp=1"))
    }

    @Test
    fun parsesProcStatProcessorAndStateCleanly() {
        // Real Linux /proc/<pid>/task/<tid>/stat format (comm may contain spaces/parens)
        val fieldsAfterComm = (1..38).map { idx ->
            when (idx) {
                1 -> "R"     // state (field 3)
                37 -> "7"    // processor (field 39 -> index 36 in 0-based post-comm array)
                else -> "0"
            }
        }.joinToString(" ")
        val statLine = "12345 (enc0:0:libx264) $fieldsAfterComm"
        val parsed = CpuPerformanceBooster.parseQuickThreadStat(statLine)
        assertEquals("enc0:0:libx264", parsed?.comm)
        assertEquals('R', parsed?.state)
        assertEquals(7, parsed?.processor)
    }

    @Test
    fun formatsLiveCpuStatusForHealthyRestrictedAndThrottledStates() {
        val healthy = LiveCpuStatus(
            activeCores = 8,
            totalCores = 8,
            allowedMask = "0-7",
            topCurrentMaxMhz = 2630L,
            topHardwareMaxMhz = 2630L,
            isThermalThrottled = false
        )
        assertFalse(healthy.isRestrictedOrThrottled)
        assertEquals("8/8 çekirdek aktif (2.63 GHz)", CpuPerformanceBooster.formatLiveCpuSummary(healthy, TurkishStrings))
        assertEquals("8/8 cores active (2.63 GHz)", CpuPerformanceBooster.formatLiveCpuSummary(healthy, EnglishStrings))

        val clamped = LiveCpuStatus(
            activeCores = 3,
            totalCores = 8,
            allowedMask = "4-6",
            topCurrentMaxMhz = 2400L,
            topHardwareMaxMhz = 2630L,
            isThermalThrottled = false
        )
        assertTrue(clamped.isCoreRestricted)
        assertTrue(clamped.isRestrictedOrThrottled)
        assertEquals("3/8 çekirdek [4-6 · kısıtlı · termal]", CpuPerformanceBooster.formatLiveCpuSummary(clamped, TurkishStrings))

        val clampedCold = clamped.copy(topCurrentMaxMhz = 2630L)
        assertEquals("3/8 çekirdek [4-6 · kısıtlı]", CpuPerformanceBooster.formatLiveCpuSummary(clampedCold, TurkishStrings))
        assertEquals("3/8 cores [4-6 · restricted]", CpuPerformanceBooster.formatLiveCpuSummary(clampedCold, EnglishStrings))

        val freqCapped = LiveCpuStatus(
            activeCores = 8,
            totalCores = 8,
            allowedMask = "0-7",
            topCurrentMaxMhz = 1804L,
            topHardwareMaxMhz = 2630L,
            isThermalThrottled = true
        )
        assertFalse(freqCapped.isCoreRestricted)
        assertTrue(freqCapped.isFreqCapped)
        assertTrue(freqCapped.isRestrictedOrThrottled)
        assertEquals("8/8 çekirdek · kısma (1.80/2.63 GHz)", CpuPerformanceBooster.formatLiveCpuSummary(freqCapped, TurkishStrings))
        assertEquals("8/8 cores · throttled (1.80/2.63 GHz)", CpuPerformanceBooster.formatLiveCpuSummary(freqCapped, EnglishStrings))
    }

    @Test
    fun resolvesPlaceholderArgsPerOccurrenceAndTruncatesOversizedBinderPayloads() {
        var openCount = 0
        val resolved = RemoteFfmpegWorkerService.resolveArgsWithUri(
            args = listOf("-y", "-i", "__IN__", "-i", "__IN__", "-c:v", "libx264", "out.mp4"),
            inputPlaceholder = "__IN__",
            resolveUri = {
                openCount++
                "ffkitsaf:$openCount.mp4"
            }
        )
        assertEquals(2, openCount)
        assertEquals(
            listOf("-y", "-i", "ffkitsaf:1.mp4", "-i", "ffkitsaf:2.mp4", "-c:v", "libx264", "out.mp4"),
            resolved
        )

        val unchanged = RemoteFfmpegWorkerService.resolveArgsWithUri(
            args = listOf("-version"),
            inputPlaceholder = "",
            resolveUri = { error("Should not be called when placeholder is blank") }
        )
        assertEquals(listOf("-version"), unchanged)

        val shortText = "bench: utime=10.0s"
        assertEquals(shortText, RemoteFfmpegWorkerService.safeTruncateForBinder(shortText, 100))

        val hugeText = "HEAD_" + "x".repeat(500) + "_TAIL"
        val truncated = RemoteFfmpegWorkerService.safeTruncateForBinder(hugeText, 120)
        assertTrue(truncated.length <= 120)
        assertTrue(truncated.startsWith("HEAD_"))
        assertTrue(truncated.endsWith("_TAIL"))
        assertTrue(truncated.contains("...[truncated]..."))
    }
}
