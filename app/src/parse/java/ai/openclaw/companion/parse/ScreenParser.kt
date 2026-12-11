package ai.openclaw.companion.parse

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.TimeUnit

/** On-device screen parsing: OmniParser V2 icon detector (ONNX Runtime) plus ML Kit OCR. */
object ScreenParser {

    const val AVAILABLE = true

    private const val MODEL_ASSET = "icon_detect.onnx"
    private const val PAD_GREY = 114f / 255f

    private val environment by lazy { OrtEnvironment.getEnvironment() }
    private val recognizer by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }
    private var session: OrtSession? = null

    /**
     * Elements in [bitmap] pixel coordinates. Blocking; never call on the main thread.
     * Synchronized so only one set of inference buffers is alive at a time.
     */
    @Synchronized
    fun parse(context: Context, bitmap: Bitmap): List<ParseCore.Element> =
        ParseCore.merge(detectIcons(context, bitmap), readText(bitmap))

    private fun readText(bitmap: Bitmap): List<ParseCore.Element> {
        val result = Tasks.await(recognizer.process(InputImage.fromBitmap(bitmap, 0)), 30, TimeUnit.SECONDS)
        return result.textBlocks.flatMap { it.lines }.mapNotNull { line ->
            val r = line.boundingBox ?: return@mapNotNull null
            val box = ParseCore.Box(r.left.toFloat(), r.top.toFloat(), r.right.toFloat(), r.bottom.toFloat())
            ParseCore.Element("text", box, line.text)
        }
    }

    private fun detectIcons(context: Context, bitmap: Bitmap): List<ParseCore.Box> {
        val lb = ParseCore.letterbox(bitmap.width, bitmap.height)
        val shape = longArrayOf(1, 3, lb.inputHeight.toLong(), lb.inputWidth.toLong())
        OnnxTensor.createTensor(environment, preprocess(bitmap, lb), shape).use { input ->
            val model = loadSession(context)
            model.run(mapOf(model.inputNames.first() to input)).use { results ->
                val output = results[0] as OnnxTensor
                val anchors = output.info.shape[2].toInt()
                val buffer = output.floatBuffer
                val values = FloatArray(buffer.remaining()).also { buffer.get(it) }
                val detections = ParseCore.decode(values, anchors, lb, bitmap.width, bitmap.height)
                return ParseCore.nms(detections).map { it.box }
            }
        }
    }

    /** Letterboxed RGB, 0..1, NCHW. */
    private fun preprocess(bitmap: Bitmap, lb: ParseCore.Letterbox): FloatBuffer {
        val area = lb.inputWidth * lb.inputHeight
        val buffer = ByteBuffer.allocateDirect(area * 3 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        for (i in 0 until area * 3) buffer.put(i, PAD_GREY)

        val scaled = Bitmap.createScaledBitmap(bitmap, lb.resizedWidth, lb.resizedHeight, true)
        val row = IntArray(lb.resizedWidth)
        for (y in 0 until lb.resizedHeight) {
            scaled.getPixels(row, 0, lb.resizedWidth, 0, y, lb.resizedWidth, 1)
            val offset = (y + lb.padTop) * lb.inputWidth + lb.padLeft
            for (x in 0 until lb.resizedWidth) {
                val pixel = row[x]
                buffer.put(offset + x, ((pixel shr 16) and 0xFF) / 255f)
                buffer.put(area + offset + x, ((pixel shr 8) and 0xFF) / 255f)
                buffer.put(2 * area + offset + x, (pixel and 0xFF) / 255f)
            }
        }
        if (scaled !== bitmap) scaled.recycle()
        return buffer
    }

    private fun loadSession(context: Context): OrtSession {
        session?.let { return it }
        return OrtSession.SessionOptions().use { options ->
            options.setIntraOpNumThreads(4)
            // This runs inside an always-on service: don't keep inference buffers between calls.
            options.setCPUArenaAllocator(false)
            options.setMemoryPatternOptimization(false)
            environment.createSession(modelFile(context).absolutePath, options)
        }.also { session = it }
    }

    /** ONNX Runtime loads from a path, which avoids holding the whole model on the Java heap. */
    private fun modelFile(context: Context): File {
        val installed = context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
        val target = File(context.filesDir, "icon_detect-$installed.onnx")
        if (!target.exists()) {
            context.filesDir.listFiles { f -> f.name.startsWith("icon_detect") }?.forEach { it.delete() }
            val partial = File(context.filesDir, "icon_detect.partial")
            context.assets.open(MODEL_ASSET).use { input -> partial.outputStream().use { input.copyTo(it) } }
            check(partial.renameTo(target)) { "Could not install detector model" }
        }
        return target
    }
}
