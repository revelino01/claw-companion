package ai.openclaw.companion.parse

import android.content.Context
import android.graphics.Bitmap

/** Standard build: no screen parser, so no AGPL model and no native libraries. */
object ScreenParser {

    const val AVAILABLE = false

    fun parse(context: Context, bitmap: Bitmap): List<ParseCore.Element> =
        throw UnsupportedOperationException("This build has no screen parser")
}
