package ai.openclaw.companion.parse

import ai.openclaw.companion.parse.ParseCore.Box
import ai.openclaw.companion.parse.ParseCore.Detection
import ai.openclaw.companion.parse.ParseCore.Element
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ParseCoreTest {

    @Test
    fun letterboxPortraitPadsShortSideToStride() {
        val lb = ParseCore.letterbox(1440, 3168)
        assertEquals(1280, lb.inputHeight)
        assertEquals(582, lb.resizedWidth)
        assertEquals(608, lb.inputWidth)
        assertEquals(13, lb.padLeft)
        assertEquals(0, lb.padTop)
    }

    @Test
    fun letterboxLandscapePadsHeight() {
        val lb = ParseCore.letterbox(3168, 1440)
        assertEquals(1280, lb.inputWidth)
        assertEquals(608, lb.inputHeight)
        assertEquals(13, lb.padTop)
    }

    @Test
    fun decodeUndoesLetterboxAndDropsLowScores() {
        val lb = ParseCore.letterbox(2560, 1280) // scale 0.5, no padding
        // two anchors: cx, cy, w, h, score
        val out = floatArrayOf(100f, 300f, 50f, 300f, 20f, 40f, 10f, 40f, 0.9f, 0.01f)
        val found = ParseCore.decode(out, 2, lb, 2560, 1280)
        assertEquals(listOf(Detection(Box(180f, 90f, 220f, 110f), 0.9f)), found)
    }

    @Test
    fun noDetectionsAndNoTextGiveEmptyResult() {
        assertTrue(ParseCore.merge(ParseCore.nms(emptyList()).map { it.box }, emptyList()).isEmpty())
    }

    @Test
    fun nmsKeepsHighestScore() {
        val a = Detection(Box(0f, 0f, 10f, 10f), 0.5f)
        val b = Detection(Box(1f, 1f, 11f, 11f), 0.9f)
        val c = Detection(Box(50f, 50f, 60f, 60f), 0.1f)
        assertEquals(listOf(b, c), ParseCore.nms(listOf(a, b, c)))
    }

    @Test
    fun textInsideIconLabelsItAndIconInsideTextIsDropped() {
        val button = Box(0f, 0f, 100f, 50f)
        val inWord = Box(210f, 10f, 220f, 20f)
        val merged = ParseCore.merge(
            listOf(button, inWord),
            listOf(
                Element("text", Box(10f, 10f, 90f, 40f), "OK"),
                Element("text", Box(200f, 0f, 300f, 30f), "Hello")
            )
        )
        assertEquals(
            listOf(Element("text", Box(200f, 0f, 300f, 30f), "Hello"), Element("icon", button, "OK")),
            merged
        )
    }

    @Test
    fun zeroAreaBoxesAreIgnored() {
        assertTrue(ParseCore.merge(listOf(Box(5f, 5f, 5f, 50f)), emptyList()).isEmpty())
    }

    /** Fixture produced by tools/make_merge_fixture.py from OmniParser's own Python. */
    @Test
    fun mergeMatchesUpstreamOmniParser() {
        val lines = javaClass.getResource("/merge_cases.txt")!!.readText().trim().lines()
        var cases = 0
        val icons = ArrayList<Box>()
        val texts = ArrayList<Element>()
        val expected = ArrayList<Element>()
        fun box(p: List<String>) = Box(p[1].toFloat(), p[2].toFloat(), p[3].toFloat(), p[4].toFloat())
        for (line in lines) {
            val p = line.split('|')
            when (p[0]) {
                "icon" -> icons.add(box(p))
                "text" -> texts.add(Element("text", box(p), p[5]))
                "out" -> expected.add(Element(p[5], box(p), p[6].ifEmpty { null }))
                "end" -> {
                    assertEquals("case $cases", expected, ParseCore.merge(icons, texts))
                    cases++
                    icons.clear(); texts.clear(); expected.clear()
                }
            }
        }
        assertEquals(200, cases)
    }
}
