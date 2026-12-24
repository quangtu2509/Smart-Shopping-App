package com.toked.smartshopping.shopping

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import com.toked.smartshopping.auth.captureFixtureScreenshot
import com.toked.smartshopping.ui.theme.SmartShoppingTheme
import org.junit.Assert.assertTrue
import java.io.File

/** Android's largest text size on a small phone, in the dark theme. Dialogs follow the device's own setting: also run with `settings put system font_scale 2.0`. */
@Composable fun LargeDark(height: Int = 640, content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
        SmartShoppingTheme(darkTheme = true) { Surface { Box(Modifier.size(360.dp, height.dp)) { content() } } }
    }
}
/** `hasVisualOverflow` also reports sub-pixel rounding, so measure the lines and allow 2 px. */
private fun isCut(text: TextLayoutResult) = text.multiParagraph.didExceedMaxLines || text.multiParagraph.height > text.size.height + 2 ||
    (0 until text.lineCount).any { text.isLineEllipsized(it) || text.getLineRight(it) - text.getLineLeft(it) > text.size.width + 2 }
/** Every visible text is drawn whole; `ellipsis` names the one title that may be shortened on purpose. */
fun ComposeTestRule.assertNoCutText(name: String, ellipsis: String? = null) {
    val cut = onAllNodes(hasText("", substring = true), useUnmergedTree = true).fetchSemanticsNodes().mapNotNull { node -> runOnIdle {
        val layout = mutableListOf<TextLayoutResult>()
        node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(layout)
        layout.firstOrNull()?.takeIf(::isCut)?.layoutInput?.text?.text?.takeIf { it != ellipsis }
    } }
    InstrumentationRegistry.getArguments().getString("additionalTestOutputDir")?.let { dir -> File(dir).mkdirs()
        File(dir, "$name.png").outputStream().use { assertTrue(captureFixtureScreenshot().compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)) } }
    assertTrue("$name cuts off: $cut", cut.isEmpty())
}
