package com.example.engine

import android.content.ContentValues
import android.content.Context
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.view.Surface
import com.example.data.VideoQuality
import com.example.util.Formatters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.Locale
import kotlin.coroutines.coroutineContext
import kotlin.math.max
import kotlin.math.min

/**
 * Hardware-accelerated on-device H.264 video transcoder with lossless audio passthrough.
 * Lets users keep 1080p resolution while lowering bitrate (e.g., 6 Mbps -> 4 Mbps) or
 * downscale to 720p / 480p / 360p completely offline with zero external libraries.
 */
class VideoTranscoder(private val context: Context) {

    private val tempDir: File
        get() = File(context.cacheDir, "clipforge_studio_tmp").apply { mkdirs() }

    suspend fun transcodeVideo(
        sourceUri: Uri,
        title: String,
        targetQuality: VideoQuality,
        targetBitrateMbps: Float,
        onProgress: suspend (Float) -> Unit
    ): Result<SavedPartInfo> = withContext(Dispatchers.IO) {
        runCatching {
            val safeBitrateBps = (targetBitrateMbps.coerceIn(0.4f, 30f) * 1_000_000f).toInt()
            val tempOut = File(tempDir, "studio_enc_${System.currentTimeMillis()}.mp4")
            try {
                runTranscodePipeline(
                    sourceUri = sourceUri,
                    outputFile = tempOut,
                    targetQuality = targetQuality,
                    targetBitrateBps = safeBitrateBps,
                    onProgress = onProgress
                )
                if (!tempOut.exists() || tempOut.length() == 0L) {
                    throw IllegalStateException("Encoded video output was empty.")
                }
                val qTag = if (targetQuality == VideoQuality.AUTO) "orig" else targetQuality.displayName
                val bTag = String.format(Locale.US, "%.1fMbps", targetBitrateMbps.coerceIn(0.4f, 30f)).replace(".", "p")
                val safeTitle = Formatters.sanitizeFileName(title.substringBeforeLast("."))
                val fileName = "${safeTitle}_${qTag}_${bTag}.mp4"
                saveToMediaStoreVideo(tempOut, fileName)
            } finally {
                if (tempOut.exists()) tempOut.delete()
            }
        }
    }

    private suspend fun runTranscodePipeline(
        sourceUri: Uri,
        outputFile: File,
        targetQuality: VideoQuality,
        targetBitrateBps: Int,
        onProgress: suspend (Float) -> Unit
    ) {
        val extractor = MediaExtractor()
        val audioExtractor = MediaExtractor()
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var eglState: EglTranscodeSurface? = null
        var inputSurface: Surface? = null
        var muxerStarted = false

        try {
            extractor.setDataSource(context, sourceUri, null)
            audioExtractor.setDataSource(context, sourceUri, null)

            var videoTrackIndex = -1
            var videoFormat: MediaFormat? = null
            var audioTrackIndex = -1
            var audioFormat: MediaFormat? = null

            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("video/") && videoTrackIndex == -1) {
                    videoTrackIndex = i
                    videoFormat = fmt
                } else if (mime.startsWith("audio/") && audioTrackIndex == -1) {
                    audioTrackIndex = i
                    audioFormat = fmt
                }
            }
            if (videoTrackIndex < 0 || videoFormat == null) {
                throw IllegalStateException("No compatible video track found in this file.")
            }

            val rawW = videoFormat.getInteger(MediaFormat.KEY_WIDTH)
            val rawH = videoFormat.getInteger(MediaFormat.KEY_HEIGHT)
            val durationUs = if (videoFormat.containsKey(MediaFormat.KEY_DURATION)) {
                videoFormat.getLong(MediaFormat.KEY_DURATION).coerceAtLeast(1L)
            } else {
                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(context, sourceUri)
                    (retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 1L) * 1000L
                } finally {
                    runCatching { retriever.release() }
                }
            }
            val fps = if (videoFormat.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                runCatching { videoFormat.getInteger(MediaFormat.KEY_FRAME_RATE) }
                    .getOrElse { runCatching { videoFormat.getFloat(MediaFormat.KEY_FRAME_RATE).toInt() }.getOrDefault(30) }
                    .coerceIn(15, 60)
            } else {
                30
            }

            val rotation = runCatching {
                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(context, sourceUri)
                    retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                } finally {
                    runCatching { retriever.release() }
                }
            }.getOrDefault(0)

            val (outW, outH) = computeOutputSize(rawW, rawH, rotation, targetQuality)

            val encoderFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, outW, outH).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, targetBitrateBps)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                }
            }

            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            encoder.configure(encoderFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val encInputSurface = encoder.createInputSurface()
            encoder.start()

            eglState = EglTranscodeSurface(encInputSurface)
            eglState.makeCurrent()
            inputSurface = Surface(eglState.surfaceTexture)

            val videoMime = videoFormat.getString(MediaFormat.KEY_MIME).orEmpty()
            extractor.selectTrack(videoTrackIndex)
            decoder = MediaCodec.createDecoderByType(videoMime)
            decoder.configure(videoFormat, inputSurface, null, 0)
            decoder.start()

            muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            if (rotation in listOf(90, 180, 270)) {
                muxer.setOrientationHint(rotation)
            }

            var muxerVideoTrack = -1
            var muxerAudioTrack = -1
            if (audioTrackIndex >= 0 && audioFormat != null) {
                audioExtractor.selectTrack(audioTrackIndex)
            }

            val decInfo = MediaCodec.BufferInfo()
            val encInfo = MediaCodec.BufferInfo()
            var inputDone = false
            var decodeDone = false
            var encodeDone = false
            var lastVideoPtsUs = -1L
            var lastReportMs = 0L

            while (!encodeDone) {
                coroutineContext.ensureActive()

                if (!inputDone) {
                    val inIdx = decoder.dequeueInputBuffer(10_000L)
                    if (inIdx >= 0) {
                        val inBuf = decoder.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            val sampleSize = extractor.readSampleData(inBuf, 0)
                            if (sampleSize < 0) {
                                decoder.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                decoder.queueInputBuffer(inIdx, 0, sampleSize, extractor.sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }
                }

                // Drain encoder outputs
                var encoderDrain = true
                while (encoderDrain) {
                    val outIdx = encoder.dequeueOutputBuffer(encInfo, 5_000L)
                    when {
                        outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> encoderDrain = false
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            if (muxerStarted) error("Encoder output format changed twice.")
                            muxerVideoTrack = muxer.addTrack(encoder.outputFormat)
                            if (audioTrackIndex >= 0 && audioFormat != null) {
                                muxerAudioTrack = runCatching { muxer.addTrack(audioFormat) }.getOrDefault(-1)
                            }
                            muxer.start()
                            muxerStarted = true
                        }
                        outIdx >= 0 -> {
                            val encodedBuf = encoder.getOutputBuffer(outIdx)
                            if (encodedBuf != null && muxerStarted && encInfo.size > 0 &&
                                (encInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                            ) {
                                encodedBuf.position(encInfo.offset)
                                encodedBuf.limit(encInfo.offset + encInfo.size)
                                var pts = encInfo.presentationTimeUs.coerceAtLeast(0L)
                                if (pts <= lastVideoPtsUs) pts = lastVideoPtsUs + 1L
                                lastVideoPtsUs = pts
                                encInfo.presentationTimeUs = pts
                                muxer.writeSampleData(muxerVideoTrack, encodedBuf, encInfo)

                                val now = System.currentTimeMillis()
                                if (now - lastReportMs >= 160L) {
                                    lastReportMs = now
                                    // Reserve final 10% for fast audio passthrough muxing
                                    val p = (pts.toFloat() / durationUs.toFloat()).coerceIn(0f, 1f) * 0.9f
                                    onProgress(p)
                                }
                            }
                            encoder.releaseOutputBuffer(outIdx, false)
                            if ((encInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                encodeDone = true
                                encoderDrain = false
                            }
                        }
                    }
                }

                // Drain decoder outputs -> render onto encoder input surface via GLES OES
                if (!decodeDone) {
                    val outIdx = decoder.dequeueOutputBuffer(decInfo, 10_000L)
                    when {
                        outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> Unit
                        outIdx >= 0 -> {
                            val doRender = decInfo.size > 0
                            val isEos = (decInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                            decoder.releaseOutputBuffer(outIdx, doRender)
                            if (doRender) {
                                eglState.awaitNewImage()
                                eglState.drawImage(outW, outH)
                                eglState.setPresentationTime(decInfo.presentationTimeUs * 1000L)
                                eglState.swapBuffers()
                            }
                            if (isEos) {
                                decodeDone = true
                                encoder.signalEndOfInputStream()
                            }
                        }
                    }
                }
            }

            // Copy audio track losslessly after video finishes encoding
            if (muxerStarted && muxerAudioTrack >= 0) {
                val aBuf = ByteBuffer.allocate(256 * 1024)
                val aInfo = MediaCodec.BufferInfo()
                var lastAudioPts = -1L
                while (true) {
                    coroutineContext.ensureActive()
                    aBuf.clear()
                    val sampleSize = audioExtractor.readSampleData(aBuf, 0)
                    if (sampleSize < 0) break
                    var pts = audioExtractor.sampleTime.coerceAtLeast(0L)
                    if (pts <= lastAudioPts) pts = lastAudioPts + 1L
                    lastAudioPts = pts
                    aInfo.offset = 0
                    aInfo.size = sampleSize
                    aInfo.presentationTimeUs = pts
                    aInfo.flags = if ((audioExtractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                        MediaCodec.BUFFER_FLAG_KEY_FRAME
                    } else 0
                    runCatching { muxer.writeSampleData(muxerAudioTrack, aBuf, aInfo) }
                    if (!audioExtractor.advance()) break
                }
            }
            onProgress(1f)
        } finally {
            if (muxerStarted) runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { encoder?.stop() }
            runCatching { encoder?.release() }
            runCatching { inputSurface?.release() }
            runCatching { eglState?.release() }
            runCatching { extractor.release() }
            runCatching { audioExtractor.release() }
        }
    }

    private fun computeOutputSize(
        rawW: Int,
        rawH: Int,
        rotation: Int,
        quality: VideoQuality
    ): Pair<Int, Int> {
        val isRotated = rotation == 90 || rotation == 270
        val dispW = if (isRotated) rawH else rawW
        val dispH = if (isRotated) rawW else rawH
        val targetShortSide = quality.maxHeight
        val scale = if (targetShortSide <= 0 || min(dispW, dispH) <= targetShortSide) {
            1.0
        } else {
            targetShortSide.toDouble() / min(dispW, dispH).toDouble()
        }
        val outRawW = (((rawW * scale).toInt() / 2) * 2).coerceAtLeast(2)
        val outRawH = (((rawH * scale).toInt() / 2) * 2).coerceAtLeast(2)
        return outRawW to outRawH
    }

    private fun saveToMediaStoreVideo(sourceFile: File, displayName: String): SavedPartInfo {
        val resolver = context.contentResolver
        val size = sourceFile.length()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/ClipForge")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("Could not create MediaStore video entry.")
            resolver.openOutputStream(uri)?.use { out ->
                FileInputStream(sourceFile).use { input -> input.copyTo(out) }
            } ?: throw IllegalStateException("Could not open output stream for video.")
            values.clear()
            values.put(MediaStore.Video.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            return SavedPartInfo(
                fileName = displayName,
                locationPath = "Movies/ClipForge/$displayName",
                contentUri = uri.toString(),
                sizeBytes = size,
                formatLabel = "MP4",
                partNumber = 1
            )
        } else {
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "ClipForge").apply { mkdirs() }
            val dest = File(dir, displayName)
            sourceFile.copyTo(dest, overwrite = true)
            return SavedPartInfo(
                fileName = displayName,
                locationPath = dest.absolutePath,
                contentUri = Uri.fromFile(dest).toString(),
                sizeBytes = size,
                formatLabel = "MP4",
                partNumber = 1
            )
        }
    }
}

/**
 * Minimal EGL14 + GLES20 OES texture bridge between MediaCodec decoder output
 * SurfaceTexture and MediaCodec AVC encoder input Surface.
 */
private class EglTranscodeSurface(private val encoderSurface: Surface) : SurfaceTexture.OnFrameAvailableListener {
    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var program = 0
    private var textureId = 0
    private var muMVPMatrixHandle = 0
    private var muSTMatrixHandle = 0
    private var maPositionHandle = 0
    private var maTextureHandle = 0
    private val mvpMatrix = FloatArray(16)
    private val stMatrix = FloatArray(16)

    private val frameSyncObj = Object()
    private var frameAvailable = false

    val surfaceTexture: SurfaceTexture

    private val triangleVerticesData = floatArrayOf(
        -1.0f, -1.0f, 0f, 0f, 0f,
        1.0f, -1.0f, 0f, 1f, 0f,
        -1.0f, 1.0f, 0f, 0f, 1f,
        1.0f, 1.0f, 0f, 1f, 1f
    )
    private val triangleVertices: FloatBuffer = ByteBuffer
        .allocateDirect(triangleVerticesData.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(triangleVerticesData)
            position(0)
        }

    init {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (eglDisplay === EGL14.EGL_NO_DISPLAY) error("Unable to get EGL14 display")
        val version = IntArray(2)
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) error("Unable to initialize EGL14")

        val attribList = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            0x3142, 1, // EGL_RECORDABLE_ANDROID
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        EGL14.eglChooseConfig(eglDisplay, attribList, 0, configs, 0, configs.size, numConfigs, 0)
        val contextAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, configs[0], EGL14.EGL_NO_CONTEXT, contextAttribs, 0)
        val surfaceAttribs = intArrayOf(EGL14.EGL_NONE)
        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, configs[0], encoderSurface, surfaceAttribs, 0)
        makeCurrent()

        program = createProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        maPositionHandle = GLES20.glGetAttribLocation(program, "aPosition")
        maTextureHandle = GLES20.glGetAttribLocation(program, "aTextureCoord")
        muMVPMatrixHandle = GLES20.glGetUniformLocation(program, "uMVPMatrix")
        muSTMatrixHandle = GLES20.glGetUniformLocation(program, "uSTMatrix")

        val textures = IntArray(1)
        GLES20.glGenTextures(1, textures, 0)
        textureId = textures[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glTexParameterf(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR.toFloat())
        GLES20.glTexParameterf(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR.toFloat())
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        Matrix.setIdentityM(stMatrix, 0)
        Matrix.setIdentityM(mvpMatrix, 0)

        surfaceTexture = SurfaceTexture(textureId)
        surfaceTexture.setOnFrameAvailableListener(this)
    }

    fun makeCurrent() {
        EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)
    }

    override fun onFrameAvailable(st: SurfaceTexture?) {
        synchronized(frameSyncObj) {
            frameAvailable = true
            frameSyncObj.notifyAll()
        }
    }

    fun awaitNewImage() {
        synchronized(frameSyncObj) {
            val deadline = System.currentTimeMillis() + 2500L
            while (!frameAvailable) {
                val waitMs = max(1L, deadline - System.currentTimeMillis())
                if (System.currentTimeMillis() >= deadline) break
                frameSyncObj.wait(waitMs)
            }
            frameAvailable = false
        }
        surfaceTexture.updateTexImage()
    }

    fun drawImage(width: Int, height: Int) {
        surfaceTexture.getTransformMatrix(stMatrix)
        GLES20.glViewport(0, 0, width, height)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)

        triangleVertices.position(0)
        GLES20.glVertexAttribPointer(maPositionHandle, 3, GLES20.GL_FLOAT, false, 20, triangleVertices)
        GLES20.glEnableVertexAttribArray(maPositionHandle)

        triangleVertices.position(3)
        GLES20.glVertexAttribPointer(maTextureHandle, 2, GLES20.GL_FLOAT, false, 20, triangleVertices)
        GLES20.glEnableVertexAttribArray(maTextureHandle)

        Matrix.setIdentityM(mvpMatrix, 0)
        GLES20.glUniformMatrix4fv(muMVPMatrixHandle, 1, false, mvpMatrix, 0)
        GLES20.glUniformMatrix4fv(muSTMatrixHandle, 1, false, stMatrix, 0)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glFinish()
    }

    fun setPresentationTime(nsecs: Long) {
        EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, nsecs)
    }

    fun swapBuffers(): Boolean = EGL14.eglSwapBuffers(eglDisplay, eglSurface)

    fun release() {
        runCatching { surfaceTexture.release() }
        if (eglDisplay !== EGL14.EGL_NO_DISPLAY) {
            runCatching {
                EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                EGL14.eglDestroySurface(eglDisplay, eglSurface)
                EGL14.eglDestroyContext(eglDisplay, eglContext)
                EGL14.eglTerminate(eglDisplay)
            }
        }
        runCatching { encoderSurface.release() }
        eglDisplay = EGL14.EGL_NO_DISPLAY
        eglContext = EGL14.EGL_NO_CONTEXT
        eglSurface = EGL14.EGL_NO_SURFACE
    }

    private fun loadShader(shaderType: Int, source: String): Int {
        val shader = GLES20.glCreateShader(shaderType)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        return shader
    }

    private fun createProgram(vertexSource: String, fragmentSource: String): Int {
        val vertexShader = loadShader(GLES20.GL_VERTEX_SHADER, vertexSource)
        val pixelShader = loadShader(GLES20.GL_FRAGMENT_SHADER, fragmentSource)
        val program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, vertexShader)
        GLES20.glAttachShader(program, pixelShader)
        GLES20.glLinkProgram(program)
        return program
    }

    companion object {
        private const val VERTEX_SHADER =
            "uniform mat4 uMVPMatrix;\n" +
                "uniform mat4 uSTMatrix;\n" +
                "attribute vec4 aPosition;\n" +
                "attribute vec4 aTextureCoord;\n" +
                "varying vec2 vTextureCoord;\n" +
                "void main() {\n" +
                "  gl_Position = uMVPMatrix * aPosition;\n" +
                "  vTextureCoord = (uSTMatrix * aTextureCoord).xy;\n" +
                "}\n"

        private const val FRAGMENT_SHADER =
            "#extension GL_OES_EGL_image_external : require\n" +
                "precision mediump float;\n" +
                "varying vec2 vTextureCoord;\n" +
                "uniform samplerExternalOES sTexture;\n" +
                "void main() {\n" +
                "  gl_FragColor = texture2D(sTexture, vTextureCoord);\n" +
                "}\n"
    }
}
