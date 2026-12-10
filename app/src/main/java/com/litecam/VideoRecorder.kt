package com.litecam

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.view.Surface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

class VideoRecorder(
    private val context: Context
) {
    private var mediaStoreUri: Uri? = null
    private var pfd: ParcelFileDescriptor? = null
    private var muxer: MediaMuxer? = null

    private var videoCodec: MediaCodec? = null
    private var audioCodec: MediaCodec? = null
    private var audioRecord: AudioRecord? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    var inputSurface: Surface? = null
        private set

    private var videoTrackIndex = -1
    private var audioTrackIndex = -1
    private val muxerLock = Object()
    @Volatile
    private var muxerStarted = false

    @Volatile
    var proMicEnabled: Boolean = true
    @Volatile
    var reverbEnabled: Boolean = false

    private val audioProcessor = AudioProcessor(48_000)

    private val isRecording = AtomicBoolean(false)
    private var videoDrainThread: Thread? = null
    private var audioThread: Thread? = null

    private var lastVideoPtsUs = -1L
    private var lastAudioPtsUs = -1L
    private var baseTimeNs = 0L

    @SuppressLint("MissingPermission")
    fun start(
        width: Int,
        height: Int,
        formatOption: VideoFormatOption,
        recordingBaseTimeNs: Long,
        proMic: Boolean,
        reverb: Boolean
    ) {
        proMicEnabled = proMic
        reverbEnabled = reverb
        baseTimeNs = recordingBaseTimeNs
        lastVideoPtsUs = -1L
        lastAudioPtsUs = -1L
        videoTrackIndex = -1
        audioTrackIndex = -1
        muxerStarted = false

        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val fileName = "LiteCam_$timestamp.${formatOption.extension}"
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Video.Media.MIME_TYPE, formatOption.fileMimeType)
            put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/LiteCam")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }

        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("Failed to create MediaStore video entry")
        mediaStoreUri = uri

        try {
            val descriptor = resolver.openFileDescriptor(uri, "rw")
                ?: throw IllegalStateException("Failed to open MediaStore file descriptor")
            pfd = descriptor

            muxer = MediaMuxer(descriptor.fileDescriptor, formatOption.muxerFormat)

            val videoBitrate = (width.toLong() * height * 30.0 * 0.15).toInt()
                .coerceAtLeast(1_500_000)
            val videoFormat = MediaFormat.createVideoFormat(formatOption.videoMime, width, height).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                )
                setInteger(MediaFormat.KEY_BIT_RATE, videoBitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, 30)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }

            val vCodec = MediaCodec.createEncoderByType(formatOption.videoMime)
            vCodec.configure(videoFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            inputSurface = vCodec.createInputSurface()
            vCodec.start()
            videoCodec = vCodec

            val sampleRate = 48_000
            val audioFormat = MediaFormat.createAudioFormat(formatOption.audioMime, sampleRate, 1).apply {
                setInteger(MediaFormat.KEY_BIT_RATE, formatOption.audioBitrate)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
                if (formatOption.audioMime == MediaFormat.MIMETYPE_AUDIO_AAC) {
                    setInteger(
                        MediaFormat.KEY_AAC_PROFILE,
                        MediaCodecInfo.CodecProfileLevel.AACObjectLC
                    )
                }
            }

            val aCodec = MediaCodec.createEncoderByType(formatOption.audioMime)
            aCodec.configure(audioFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            aCodec.start()
            audioCodec = aCodec

            val minBuf = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            val bufSize = maxOf(minBuf * 2, 4096)
            val recorder = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufSize
            )
            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                recorder.release()
                throw IllegalStateException("AudioRecord failed to initialize")
            }

            // Attach hardware noise suppressor & echo canceler if supported
            if (proMicEnabled) {
                try {
                    if (NoiseSuppressor.isAvailable()) {
                        noiseSuppressor = NoiseSuppressor.create(recorder.audioSessionId)?.apply {
                            enabled = true
                        }
                    }
                    if (AcousticEchoCanceler.isAvailable()) {
                        echoCanceler = AcousticEchoCanceler.create(recorder.audioSessionId)?.apply {
                            enabled = true
                        }
                    }
                } catch (_: Throwable) {
                }
            }

            recorder.startRecording()
            audioRecord = recorder

            isRecording.set(true)

            videoDrainThread = Thread({ drainVideoLoop() }, "LiteCam-VideoDrain").apply { start() }
            audioThread = Thread({ audioLoop(bufSize) }, "LiteCam-Audio").apply { start() }
        } catch (t: Throwable) {
            cleanupOnFailure()
            throw t
        }
    }

    private fun drainVideoLoop() {
        val codec = videoCodec ?: return
        val info = MediaCodec.BufferInfo()
        while (true) {
            val outIndex = try {
                codec.dequeueOutputBuffer(info, 10_000L)
            } catch (_: Throwable) {
                break
            }
            if (outIndex == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!isRecording.get()) continue
            } else if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                synchronized(muxerLock) {
                    if (videoTrackIndex == -1) {
                        videoTrackIndex = muxer?.addTrack(codec.outputFormat) ?: -1
                        tryStartMuxerLocked()
                    }
                }
            } else if (outIndex >= 0) {
                val encoded = codec.getOutputBuffer(outIndex)
                if (encoded != null && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && info.size > 0) {
                    if (muxerStarted) {
                        encoded.position(info.offset)
                        encoded.limit(info.offset + info.size)
                        if (info.presentationTimeUs <= lastVideoPtsUs) {
                            info.presentationTimeUs = lastVideoPtsUs + 1L
                        }
                        lastVideoPtsUs = info.presentationTimeUs
                        synchronized(muxerLock) {
                            if (muxerStarted && videoTrackIndex >= 0) {
                                muxer?.writeSampleData(videoTrackIndex, encoded, info)
                            }
                        }
                    }
                }
                codec.releaseOutputBuffer(outIndex, false)
                if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    break
                }
            }
        }
    }

    private fun audioLoop(readBufSize: Int) {
        val recorder = audioRecord ?: return
        val codec = audioCodec ?: return
        val pcmBuffer = ByteArray(readBufSize)
        val info = MediaCodec.BufferInfo()
        var eosSent = false

        while (isRecording.get() || !eosSent) {
            if (isRecording.get()) {
                val read = recorder.read(pcmBuffer, 0, pcmBuffer.size)
                if (read > 0) {
                    audioProcessor.processPcm16(pcmBuffer, read, proMicEnabled, reverbEnabled)
                    val inIndex = try {
                        codec.dequeueInputBuffer(10_000L)
                    } catch (_: Throwable) {
                        -1
                    }
                    if (inIndex >= 0) {
                        val inBuf = codec.getInputBuffer(inIndex)
                        if (inBuf != null) {
                            inBuf.clear()
                            val toCopy = minOf(read, inBuf.remaining())
                            inBuf.put(pcmBuffer, 0, toCopy)
                            val ptsUs = ((System.nanoTime() - baseTimeNs) / 1000L).coerceAtLeast(0L)
                            codec.queueInputBuffer(inIndex, 0, toCopy, ptsUs, 0)
                        }
                    }
                }
            } else if (!eosSent) {
                val inIndex = try {
                    codec.dequeueInputBuffer(10_000L)
                } catch (_: Throwable) {
                    -1
                }
                if (inIndex >= 0) {
                    val ptsUs = ((System.nanoTime() - baseTimeNs) / 1000L).coerceAtLeast(0L)
                    codec.queueInputBuffer(inIndex, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    eosSent = true
                }
            }

            while (true) {
                val outIndex = try {
                    codec.dequeueOutputBuffer(info, 0L)
                } catch (_: Throwable) {
                    MediaCodec.INFO_TRY_AGAIN_LATER
                }
                if (outIndex == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    break
                } else if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    synchronized(muxerLock) {
                        if (audioTrackIndex == -1) {
                            audioTrackIndex = muxer?.addTrack(codec.outputFormat) ?: -1
                            tryStartMuxerLocked()
                        }
                    }
                } else if (outIndex >= 0) {
                    val encoded = codec.getOutputBuffer(outIndex)
                    if (encoded != null && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && info.size > 0) {
                        if (muxerStarted) {
                            encoded.position(info.offset)
                            encoded.limit(info.offset + info.size)
                            if (info.presentationTimeUs <= lastAudioPtsUs) {
                                info.presentationTimeUs = lastAudioPtsUs + 1L
                            }
                            lastAudioPtsUs = info.presentationTimeUs
                            synchronized(muxerLock) {
                                if (muxerStarted && audioTrackIndex >= 0) {
                                    muxer?.writeSampleData(audioTrackIndex, encoded, info)
                                }
                            }
                        }
                    }
                    codec.releaseOutputBuffer(outIndex, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        return
                    }
                }
            }
        }
    }

    private fun tryStartMuxerLocked() {
        if (!muxerStarted && videoTrackIndex >= 0 && audioTrackIndex >= 0) {
            muxer?.start()
            muxerStarted = true
        }
    }

    fun stop(): Uri? {
        isRecording.set(false)
        try {
            videoCodec?.signalEndOfInputStream()
        } catch (_: Throwable) {
        }
        try {
            videoDrainThread?.join(2500L)
        } catch (_: Throwable) {
        }
        try {
            audioThread?.join(2500L)
        } catch (_: Throwable) {
        }
        videoDrainThread = null
        audioThread = null

        releaseAudioEffects()

        try {
            audioRecord?.stop()
        } catch (_: Throwable) {
        }
        try {
            audioRecord?.release()
        } catch (_: Throwable) {
        }
        audioRecord = null

        try {
            videoCodec?.stop()
        } catch (_: Throwable) {
        }
        try {
            videoCodec?.release()
        } catch (_: Throwable) {
        }
        videoCodec = null

        try {
            audioCodec?.stop()
        } catch (_: Throwable) {
        }
        try {
            audioCodec?.release()
        } catch (_: Throwable) {
        }
        audioCodec = null

        try {
            inputSurface?.release()
        } catch (_: Throwable) {
        }
        inputSurface = null

        synchronized(muxerLock) {
            if (muxerStarted) {
                try {
                    muxer?.stop()
                } catch (_: Throwable) {
                }
            }
            try {
                muxer?.release()
            } catch (_: Throwable) {
            }
            muxer = null
            muxerStarted = false
        }

        try {
            pfd?.close()
        } catch (_: Throwable) {
        }
        pfd = null

        val uri = mediaStoreUri
        mediaStoreUri = null
        if (uri != null) {
            val doneValues = ContentValues().apply {
                put(MediaStore.Video.Media.IS_PENDING, 0)
            }
            try {
                context.contentResolver.update(uri, doneValues, null, null)
            } catch (_: Throwable) {
            }
        }
        return uri
    }

    private fun releaseAudioEffects() {
        try {
            noiseSuppressor?.release()
        } catch (_: Throwable) {
        }
        noiseSuppressor = null
        try {
            echoCanceler?.release()
        } catch (_: Throwable) {
        }
        echoCanceler = null
    }

    private fun cleanupOnFailure() {
        isRecording.set(false)
        releaseAudioEffects()
        try {
            audioRecord?.release()
        } catch (_: Throwable) {
        }
        audioRecord = null
        try {
            videoCodec?.release()
        } catch (_: Throwable) {
        }
        videoCodec = null
        try {
            audioCodec?.release()
        } catch (_: Throwable) {
        }
        audioCodec = null
        try {
            inputSurface?.release()
        } catch (_: Throwable) {
        }
        inputSurface = null
        try {
            muxer?.release()
        } catch (_: Throwable) {
        }
        muxer = null
        try {
            pfd?.close()
        } catch (_: Throwable) {
        }
        pfd = null
        mediaStoreUri?.let { uri ->
            try {
                context.contentResolver.delete(uri, null, null)
            } catch (_: Throwable) {
            }
        }
        mediaStoreUri = null
    }
}
