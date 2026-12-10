package ai.openclaw.companion.parse

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pure Kotlin port of OmniParser V2's pre/post-processing (no Android types, JVM testable).
 * Thresholds match microsoft/OmniParser `get_som_labeled_img` and `remove_overlap_new`.
 */
object ParseCore {

    const val INPUT_SIZE = 1280
    const val CONFIDENCE = 0.05f
    const val NMS_IOU = 0.1f
    const val OVERLAP_IOU = 0.7f
    private const val INSIDE_RATIO = 0.80f
    private const val STRIDE = 32
    private const val MAX_DETECTIONS = 300

    data class Box(val left: Float, val top: Float, val right: Float, val bottom: Float) {
        val area: Float get() = max(0f, right - left) * max(0f, bottom - top)
    }

    data class Detection(val box: Box, val score: Float)

    /** [type] is "text" or "icon". Icons without any OCR text inside them have null [text]. */
    data class Element(val type: String, val box: Box, val text: String?)

    /** Aspect-preserving resize plus minimal padding to a stride multiple (ultralytics rect letterbox). */
    data class Letterbox(
        val scale: Float,
        val resizedWidth: Int,
        val resizedHeight: Int,
        val padLeft: Int,
        val padTop: Int,
        val inputWidth: Int,
        val inputHeight: Int
    )

    fun letterbox(width: Int, height: Int): Letterbox {
        val scale = INPUT_SIZE.toFloat() / max(width, height)
        val w = (width * scale).roundToInt().coerceIn(1, INPUT_SIZE)
        val h = (height * scale).roundToInt().coerceIn(1, INPUT_SIZE)
        val padW = (INPUT_SIZE - w) % STRIDE
        val padH = (INPUT_SIZE - h) % STRIDE
        return Letterbox(scale, w, h, padW / 2, padH / 2, w + padW, h + padH)
    }

    /**
     * Decode a channel-first `[5, anchors]` YOLO output (cx, cy, w, h, score) into source pixels.
     */
    fun decode(
        output: FloatArray,
        anchors: Int,
        lb: Letterbox,
        sourceWidth: Int,
        sourceHeight: Int
    ): List<Detection> {
        require(output.size >= anchors * 5) { "Unexpected model output size ${output.size}" }
        val result = ArrayList<Detection>()
        for (i in 0 until anchors) {
            val score = output[4 * anchors + i]
            if (score <= CONFIDENCE) continue
            val cx = output[i]
            val cy = output[anchors + i]
            val halfW = output[2 * anchors + i] / 2f
            val halfH = output[3 * anchors + i] / 2f
            fun x(v: Float) = ((v - lb.padLeft) / lb.scale).coerceIn(0f, sourceWidth.toFloat())
            fun y(v: Float) = ((v - lb.padTop) / lb.scale).coerceIn(0f, sourceHeight.toFloat())
            result.add(Detection(Box(x(cx - halfW), y(cy - halfH), x(cx + halfW), y(cy + halfH)), score))
        }
        return result
    }

    fun nms(detections: List<Detection>): List<Detection> {
        val kept = ArrayList<Detection>()
        for (candidate in detections.sortedByDescending { it.score }) {
            if (kept.none { iou(it.box, candidate.box) > NMS_IOU }) {
                kept.add(candidate)
                if (kept.size == MAX_DETECTIONS) break
            }
        }
        return kept
    }

    /**
     * OmniParser `remove_overlap_new`: drop the larger of two overlapping icons, let OCR text
     * label the icon containing it, and drop icons that sit inside a text line.
     * As upstream, one OCR line may label more than one icon.
     * Elements with text come first, unlabelled icons last.
     */
    fun merge(icons: List<Box>, texts: List<Element>): List<Element> {
        // Upstream discards boxes under one whole pixel in either direction.
        fun usable(b: Box) = (b.right - b.left).toInt() > 0 && (b.bottom - b.top).toInt() > 0
        val iconBoxes = icons.filter(::usable)
        val textElements = texts.filter { usable(it.box) }
        val result = ArrayList<Element>(textElements)

        for ((i, icon) in iconBoxes.withIndex()) {
            val shadowed = iconBoxes.withIndex().any { (j, other) ->
                i != j && overlap(icon, other) > OVERLAP_IOU && icon.area > other.area
            }
            if (shadowed) continue

            val labels = StringBuilder()
            var insideText = false
            for (text in textElements) {
                if (isInside(text.box, icon)) {
                    labels.append(text.text).append(' ')
                    result.remove(text)
                } else if (isInside(icon, text.box)) {
                    insideText = true
                    break
                }
            }
            if (!insideText) {
                result.add(Element("icon", icon, labels.toString().trim().ifEmpty { null }))
            }
        }
        return result.sortedBy { it.text == null }
    }

    private fun intersection(a: Box, b: Box): Float =
        max(0f, min(a.right, b.right) - max(a.left, b.left)) *
            max(0f, min(a.bottom, b.bottom) - max(a.top, b.top))

    private fun iou(a: Box, b: Box): Float {
        val inter = intersection(a, b)
        val union = a.area + b.area - inter
        return if (union > 0f) inter / union else 0f
    }

    private fun overlap(a: Box, b: Box): Float {
        if (a.area <= 0f || b.area <= 0f) return 0f
        val inter = intersection(a, b)
        return maxOf(iou(a, b), inter / a.area, inter / b.area)
    }

    private fun isInside(inner: Box, outer: Box): Boolean =
        inner.area > 0f && intersection(inner, outer) / inner.area > INSIDE_RATIO
}
