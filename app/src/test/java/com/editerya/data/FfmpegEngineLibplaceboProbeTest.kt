package com.editerya.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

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
}
