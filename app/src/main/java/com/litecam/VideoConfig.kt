package com.litecam

import android.media.MediaFormat
import android.media.MediaMuxer

enum class VideoFormatOption(
    val label: String,
    val shortLabel: String,
    val videoMime: String,
    val audioMime: String,
    val muxerFormat: Int,
    val extension: String,
    val fileMimeType: String,
    val audioBitrate: Int
) {
    MP4_H264(
        label = "MP4 (H.264 + AAC)",
        shortLabel = "MP4 H264",
        videoMime = MediaFormat.MIMETYPE_VIDEO_AVC,
        audioMime = MediaFormat.MIMETYPE_AUDIO_AAC,
        muxerFormat = MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4,
        extension = "mp4",
        fileMimeType = "video/mp4",
        audioBitrate = 96_000
    ),
    MP4_HEVC(
        label = "MP4 (HEVC + AAC)",
        shortLabel = "MP4 HEVC",
        videoMime = MediaFormat.MIMETYPE_VIDEO_HEVC,
        audioMime = MediaFormat.MIMETYPE_AUDIO_AAC,
        muxerFormat = MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4,
        extension = "mp4",
        fileMimeType = "video/mp4",
        audioBitrate = 96_000
    ),
    WEBM_VP9(
        label = "WebM (VP9 + Opus)",
        shortLabel = "WebM VP9",
        videoMime = MediaFormat.MIMETYPE_VIDEO_VP9,
        audioMime = MediaFormat.MIMETYPE_AUDIO_OPUS,
        muxerFormat = MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM,
        extension = "webm",
        fileMimeType = "video/webm",
        audioBitrate = 64_000
    ),
    WEBM_VP8(
        label = "WebM (VP8 + Opus)",
        shortLabel = "WebM VP8",
        videoMime = MediaFormat.MIMETYPE_VIDEO_VP8,
        audioMime = MediaFormat.MIMETYPE_AUDIO_OPUS,
        muxerFormat = MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM,
        extension = "webm",
        fileMimeType = "video/webm",
        audioBitrate = 64_000
    ),
    THREE_GP_H264(
        label = "3GP (H.264 + AAC)",
        shortLabel = "3GP H264",
        videoMime = MediaFormat.MIMETYPE_VIDEO_AVC,
        audioMime = MediaFormat.MIMETYPE_AUDIO_AAC,
        muxerFormat = MediaMuxer.OutputFormat.MUXER_OUTPUT_3GPP,
        extension = "3gp",
        fileMimeType = "video/3gpp",
        audioBitrate = 64_000
    )
}

enum class VideoQuality(
    val label: String,
    val maxCameraWidth: Int
) {
    HD_720P("720p", 1280),
    FHD_1080P("1080p", 1920),
    UHD_4K("4K", 3840);

    fun next(): VideoQuality {
        val all = entries
        return all[(ordinal + 1) % all.size]
    }
}

enum class BlurLevel(val label: String, val radiusMultiplier: Float) {
    LOW("Low", 0.65f),
    MEDIUM("Med", 1.25f),
    HIGH("High", 2.0f);

    fun next(): BlurLevel {
        val all = entries
        return all[(ordinal + 1) % all.size]
    }
}
