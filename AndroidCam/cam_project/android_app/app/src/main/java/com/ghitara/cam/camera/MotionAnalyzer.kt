package com.ghitara.cam.camera

import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.YuvImage
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import java.io.ByteArrayOutputStream
import kotlin.math.abs

class MotionAnalyzer(
    private val exclusionProvider: () -> RectF?,
    private val isArmedProvider: () -> Boolean,
    private val isStreamActiveProvider: () -> Boolean,
    private val isFrontCameraProvider: () -> Boolean,
    private val onMotionDetected: () -> Unit,
    private val onFrameForStream: (ByteArray) -> Unit
) : ImageAnalysis.Analyzer {

    private var prevLuma: ByteArray? = null
    private val pixelDiffThreshold = 25
    private val changedPixelsTrigger = 0.025
    private var lastStreamTimestamp = 0L

    override fun analyze(image: ImageProxy) {
        val now = System.currentTimeMillis()
        if (isStreamActiveProvider() && (now - lastStreamTimestamp >= 120)) {
            lastStreamTimestamp = now
            imageToJpeg(image, 45, isFrontCameraProvider())?.let { onFrameForStream(it) }
        }

        if (!isArmedProvider()) {
            prevLuma = null
            image.close()
            return
        }

        val yPlane = image.planes[0]
        val yBuffer = yPlane.buffer
        val rowStride = yPlane.rowStride
        val width = image.width
        val height = image.height

        val currentLuma = ByteArray(width * height)
        for (y in 0 until height) {
            yBuffer.position(y * rowStride)
            yBuffer.get(currentLuma, y * width, width)
        }

        val prev = prevLuma
        if (prev != null && prev.size == currentLuma.size) {
            val excl = exclusionProvider()
            var changedCount = 0
            var sampledCount = 0

            for (y in 0 until height step 4) {
                val normY = y.toFloat() / height
                for (x in 0 until width step 4) {
                    val normX = x.toFloat() / width
                    if (excl != null && excl.contains(normX, normY)) {
                        continue
                    }
                    sampledCount++
                    val idx = y * width + x
                    val diff = abs((currentLuma[idx].toInt() and 0xFF) - (prev[idx].toInt() and 0xFF))
                    if (diff > pixelDiffThreshold) {
                        changedCount++
                    }
                }
            }

            if (sampledCount > 0 && (changedCount.toDouble() / sampledCount) > changedPixelsTrigger) {
                onMotionDetected()
            }
        }

        prevLuma = currentLuma
        image.close()
    }

    private fun imageToJpeg(image: ImageProxy, quality: Int, frontCamera: Boolean): ByteArray? {
        return try {
            val width = image.width
            val height = image.height
            val yPlane = image.planes[0]
            val uPlane = image.planes[1]
            val vPlane = image.planes[2]

            val nv21 = ByteArray(width * height * 3 / 2)
            var pos = 0

            val yBuf = yPlane.buffer
            for (row in 0 until height) {
                yBuf.position(row * yPlane.rowStride)
                yBuf.get(nv21, pos, width)
                pos += width
            }

            val vBuf = vPlane.buffer
            val uBuf = uPlane.buffer
            val uvHeight = height / 2
            val uvWidth = width / 2
            for (row in 0 until uvHeight) {
                for (col in 0 until uvWidth) {
                    val vIndex = row * vPlane.rowStride + col * vPlane.pixelStride
                    val uIndex = row * uPlane.rowStride + col * uPlane.pixelStride
                    nv21[pos++] = vBuf.get(vIndex)
                    nv21[pos++] = uBuf.get(uIndex)
                }
            }

            val yuvImage = YuvImage(nv21, ImageFormat.NV21, width, height, null)
            val out = ByteArrayOutputStream()
            yuvImage.compressToJpeg(Rect(0, 0, width, height), quality, out)
            val jpeg = out.toByteArray()
            val degrees = image.imageInfo.rotationDegrees
            if (degrees == 0) return jpeg

            val source = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return jpeg
            val matrix = Matrix().apply {
                postRotate(degrees.toFloat())
                if (frontCamera) {
                    postScale(-1f, 1f, source.width / 2f, source.height / 2f)
                }
            }
            val rotated = Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
            val rotatedOut = ByteArrayOutputStream()
            rotated.compress(Bitmap.CompressFormat.JPEG, quality, rotatedOut)
            if (rotated !== source) rotated.recycle()
            source.recycle()
            rotatedOut.toByteArray()
        } catch (e: Exception) {
            null
        }
    }
}
