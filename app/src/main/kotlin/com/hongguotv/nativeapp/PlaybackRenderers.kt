// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import android.os.Handler
import android.util.Log
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener
import android.media.MediaCodecInfo.CodecProfileLevel
import kotlin.math.abs

/** 同步上游 N3urda 0.16.37 的 HEVC 兼容解码策略：
 * 片源 hvcC 常把小尺寸 SDR Main 视频虚标为 hvc1.1.6.L186（Main@L6.2），
 * 电视硬件实际只声明到 L4.1，直接按 level 拒绝会导致短剧全档黑屏。
 * 仅对「Main profile + L6.2 + ≤1080P/30fps」放宽 level，并在渲染器候选里
 * 交给通过 profile/尺寸/帧率实测的硬件解码器；其他 profile/尺寸/帧率仍严格拒绝。
 */
@UnstableApi
internal fun playbackRenderers(
    context: Context,
    mode: DecoderMode = DecoderMode.AUTO,
): DefaultRenderersFactory =
    PlaybackRenderers(context, mode).setEnableDecoderFallback(true)

internal fun <T> orderVideoDecoders(
    candidates: List<T>,
    softwareOnly: (T) -> Boolean,
    hardwareAccelerated: (T) -> Boolean,
    supportsFormat: (T) -> Boolean,
    supportsCompatibleHardware: (T) -> Boolean = { false },
): List<T> {
    val (software, others) = candidates.partition(softwareOnly)
    val (supported, unsupported) = others.partition(supportsFormat)
    val preferred = supported.sortedByDescending(hardwareAccelerated)
    return preferred + unsupported.filter(supportsCompatibleHardware) + software
}

@UnstableApi
internal fun supportsHevcWithoutLevel(codec: MediaCodecInfo, format: Format): Boolean =
    codec.hardwareAccelerated && format.sampleMimeType == MimeTypes.VIDEO_H265 &&
        format.width > 0 && format.height > 0 && codec.isFormatFunctionallySupported(format) &&
        codec.isVideoSizeAndRateSupportedV21(format.width, format.height, format.frameRate.toDouble())

@UnstableApi
internal fun supportsSoftwareProfile(codec: MediaCodecInfo, format: Format): Boolean =
    codec.softwareOnly &&
        (codec.profileLevels.isEmpty() || codec.isFormatFunctionallySupported(format))

@UnstableApi
internal fun supportsSoftwareFormat(codec: MediaCodecInfo, format: Format): Boolean =
    supportsSoftwareProfile(codec, format) &&
        (format.width <= 0 || format.height <= 0 || codec.capabilities?.videoCapabilities == null ||
            codec.isVideoSizeAndRateSupportedV21(format.width, format.height, format.frameRate.toDouble()))

@UnstableApi
internal fun supportsCompatibleHevc(codec: MediaCodecInfo, format: Format): Boolean {
    val profile = MediaCodecUtil.getCodecProfileAndLevel(format) ?: return false
    if (profile.first != CodecProfileLevel.HEVCProfileMain ||
        profile.second != CodecProfileLevel.HEVCMainTierLevel62 ||
        minOf(format.width, format.height) !in 1..1080 || maxOf(format.width, format.height) > 1920 ||
        format.frameRate > 30f) return false
    return supportsHevcWithoutLevel(codec,
        if (format.frameRate <= 0) format.buildUpon().setFrameRate(30f).build() else format)
}

/** 同源视频流分辨率在 1920x1080 与 1922x1080 间对齐抖动时，MediaCodecInfo 会置
 * DISCARD_REASON_VIDEO_RESOLUTION_CHANGED，MediaCodecVideoRenderer 另会因超过首次
 * 计算的 codecMaxValues 置 DISCARD_REASON_VIDEO_MAX_RESOLUTION_EXCEEDED，最终判 NO
 * 并销毁重建解码器、更换 Surface generation，切集时出现单帧黑屏。仅这两种原因且
 * 分辨率微差时改走同一解码器 reconfigure，保留 Surface 不重建；其余原因一律不豁免。
 */
@UnstableApi
internal fun nearbyResolutionReuseResult(
    oldFormat: Format,
    newFormat: Format,
    discardReasons: Int,
    maxWidthDelta: Int = 4,
): Int? {
    val resolutionReasons =
        DecoderReuseEvaluation.DISCARD_REASON_VIDEO_RESOLUTION_CHANGED or
            DecoderReuseEvaluation.DISCARD_REASON_VIDEO_MAX_RESOLUTION_EXCEEDED
    if (discardReasons == 0 || (discardReasons and resolutionReasons.inv()) != 0) return null
    if (oldFormat.height <= 0 || oldFormat.height != newFormat.height) return null
    if (oldFormat.width <= 0 || newFormat.width <= 0 ||
        abs(oldFormat.width - newFormat.width) > maxWidthDelta) return null
    return DecoderReuseEvaluation.REUSE_RESULT_YES_WITH_RECONFIGURATION
}

@UnstableApi
internal fun videoDecoderCandidates(
    candidates: List<MediaCodecInfo>,
    format: Format,
    mode: DecoderMode = DecoderMode.AUTO,
): List<MediaCodecInfo> = orderVideoDecoders(
    candidates.filter { codec ->
        if (codec.softwareOnly) supportsSoftwareFormat(codec, format)
        else supportsCompatibleHevc(codec, format) || codec.isFormatSupported(format)
    }.let { list ->
        when (mode) {
            DecoderMode.HARDWARE -> list.filterNot { it.softwareOnly }
            DecoderMode.SOFTWARE -> list.filter { it.softwareOnly }
            else -> list
        }
    },
    { it.softwareOnly }, { it.hardwareAccelerated }, { it.isFormatSupported(format) },
).let { ordered ->
    if (mode == DecoderMode.SOFTWARE_FIRST) {
        val (software, hardware) = ordered.partition { it.softwareOnly }
        software + hardware
    } else ordered
}

@UnstableApi
private class PlaybackVideoRenderer(
    builder: MediaCodecVideoRenderer.Builder,
    private val mode: DecoderMode,
) : MediaCodecVideoRenderer(builder) {
    override fun getDecoderInfos(
        mediaCodecSelector: MediaCodecSelector,
        format: Format,
        requiresSecureDecoder: Boolean,
    ): List<MediaCodecInfo> {
        val candidates = videoDecoderCandidates(
            super.getDecoderInfos(mediaCodecSelector, format, requiresSecureDecoder),
            format,
            mode,
        )
        Log.i("HongguoTV", "videoCandidates mime=${format.sampleMimeType} codecs=${format.codecs} " +
            "size=${format.width}x${format.height} decoders=${candidates.joinToString { it.name }}")
        return candidates
    }

    override fun canReuseCodec(
        codecInfo: MediaCodecInfo,
        oldFormat: Format,
        newFormat: Format,
    ): DecoderReuseEvaluation {
        val canUse = supportsSoftwareFormat(codecInfo, newFormat) ||
            codecInfo.isFormatSupported(newFormat) || supportsCompatibleHevc(codecInfo, newFormat)
        return if (!canUse) {
            DecoderReuseEvaluation(
                codecInfo.name, oldFormat, newFormat,
                DecoderReuseEvaluation.REUSE_RESULT_NO,
                DecoderReuseEvaluation.DISCARD_REASON_APP_OVERRIDE,
            )
        } else {
            val base = super.canReuseCodec(codecInfo, oldFormat, newFormat)
            if (base.result != DecoderReuseEvaluation.REUSE_RESULT_NO) return base
            val reuse = nearbyResolutionReuseResult(oldFormat, newFormat, base.discardReasons)
                ?: return base
            Log.i("HongguoTV", "reuseCodec nearby resolution ${oldFormat.width}x${oldFormat.height}->" +
                "${newFormat.width}x${newFormat.height} decoder=${codecInfo.name}")
            DecoderReuseEvaluation(codecInfo.name, oldFormat, newFormat, reuse, 0)
        }
    }
}

@UnstableApi
private class PlaybackRenderers(
    context: Context,
    private val mode: DecoderMode,
) : DefaultRenderersFactory(context) {
    override fun buildVideoRenderers(
        context: Context,
        extensionRendererMode: Int,
        mediaCodecSelector: MediaCodecSelector,
        enableDecoderFallback: Boolean,
        eventHandler: Handler,
        eventListener: VideoRendererEventListener,
        allowedVideoJoiningTimeMs: Long,
        out: ArrayList<Renderer>,
    ) {
        out += PlaybackVideoRenderer(
            MediaCodecVideoRenderer.Builder(context)
                .setCodecAdapterFactory(codecAdapterFactory)
                .setMediaCodecSelector(mediaCodecSelector)
                .setEnableDecoderFallback(enableDecoderFallback)
                .setAllowedJoiningTimeMs(allowedVideoJoiningTimeMs)
                .setEventHandler(eventHandler)
                .setEventListener(eventListener)
                .setMaxDroppedFramesToNotify(MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY)
                , mode
        )
    }
}
