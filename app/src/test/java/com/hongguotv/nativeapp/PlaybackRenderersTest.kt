// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import androidx.media3.common.Format
import androidx.media3.exoplayer.DecoderReuseEvaluation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 切集分辨率微差复用回归：仅 1920x1080 ↔ 1922x1080 这类对齐抖动走 reconfigure，避免重建解码器黑帧。 */
class PlaybackRenderersTest {
    private fun format(width: Int, height: Int = 1080): Format =
        Format.Builder().setWidth(width).setHeight(height).build()

    private val resolutionChanged = DecoderReuseEvaluation.DISCARD_REASON_VIDEO_RESOLUTION_CHANGED
    private val maxResolutionExceeded = DecoderReuseEvaluation.DISCARD_REASON_VIDEO_MAX_RESOLUTION_EXCEEDED

    @Test fun nearbyWidthJitterReconfiguresInsteadOfRebuilding() {
        for (reasons in listOf(resolutionChanged, maxResolutionExceeded, resolutionChanged or maxResolutionExceeded)) {
            assertEquals(
                DecoderReuseEvaluation.REUSE_RESULT_YES_WITH_RECONFIGURATION,
                nearbyResolutionReuseResult(format(1920), format(1922), reasons))
            assertEquals(
                DecoderReuseEvaluation.REUSE_RESULT_YES_WITH_RECONFIGURATION,
                nearbyResolutionReuseResult(format(1922), format(1920), reasons))
        }
    }

    @Test fun largerWidthChangeStillRebuilds() {
        assertNull(nearbyResolutionReuseResult(format(1920), format(3840), resolutionChanged))
        assertNull(nearbyResolutionReuseResult(format(1920), format(1925), resolutionChanged))
    }

    @Test fun heightChangeStillRebuilds() {
        assertNull(nearbyResolutionReuseResult(format(1920, 1080), format(1922, 720), resolutionChanged))
    }

    @Test fun otherDiscardReasonsAreNotWaived() {
        val withColor = resolutionChanged or DecoderReuseEvaluation.DISCARD_REASON_VIDEO_COLOR_INFO_CHANGED
        val withMime = resolutionChanged or DecoderReuseEvaluation.DISCARD_REASON_MIME_TYPE_CHANGED
        val withRotation = resolutionChanged or DecoderReuseEvaluation.DISCARD_REASON_VIDEO_ROTATION_CHANGED
        for (reasons in listOf(withColor, withMime, withRotation)) {
            assertNull(nearbyResolutionReuseResult(format(1920), format(1922), reasons))
        }
    }

    @Test fun noDiscardReasonIsNotOverridden() {
        assertNull(nearbyResolutionReuseResult(format(1920), format(1922), 0))
    }
}
