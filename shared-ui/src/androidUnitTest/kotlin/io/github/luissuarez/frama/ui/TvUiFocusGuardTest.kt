package io.github.luissuarez.frama.ui

import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Source-level TV D-pad safety guard preventing single-line OutlinedTextFields from
 * silently trapping remote-control focus on Android TV (Sony 75X9500H real-device regression).
 */
class TvUiFocusGuardTest {

    @Test
    fun allFormOutlinedTextFieldsMountTvSingleLineDpadNavigation() {
        val uiDir = listOf(
            File("src/commonMain/kotlin/io/github/luissuarez/frama/ui"),
            File("shared-ui/src/commonMain/kotlin/io/github/luissuarez/frama/ui"),
        ).firstOrNull { it.isDirectory }
            ?: error("Could not locate shared-ui commonMain ui source directory")

        val allUiFiles = uiDir.listFiles()
            ?.filter { it.isFile && it.extension == "kt" }
            ?.sortedBy { it.name }
            .orEmpty()
        assertTrue(allUiFiles.isNotEmpty(), "Expected UI source files in ${uiDir.path}")

        val violations = mutableListOf<String>()
        var checkedFields = 0

        for (file in allUiFiles) {
            val fileName = file.name
            val lines = file.readLines()
            lines.forEachIndexed { idx, line ->
                if (!line.contains("OutlinedTextField(")) return@forEachIndexed
                checkedFields++
                var depth = 0
                var sawOpen = false
                val callChunk = StringBuilder()
                for (cursor in idx until minOf(lines.size, idx + 150)) {
                    val cur = lines[cursor]
                    callChunk.appendLine(cur)
                    for (ch in cur) {
                        if (ch == '(') {
                            depth++
                            sawOpen = true
                        } else if (ch == ')') {
                            depth--
                        }
                    }
                    if (sawOpen && depth <= 0) break
                }
                val chunk = callChunk.toString()
                if (fileName == "SearchScreen.kt") {
                    if (!chunk.contains("readOnly = !") || !chunk.contains("shouldEscapeSearchFieldRight(")) {
                        violations += "$fileName:${idx + 1} (missing readOnly + shouldEscapeSearchFieldRight)"
                    }
                } else {
                    if (!chunk.contains("readOnly = !") || !chunk.contains("tvConfirmToEditTextField(")) {
                        violations += "$fileName:${idx + 1} (missing readOnly + tvConfirmToEditTextField)"
                    }
                }
            }
        }

        assertTrue(
            checkedFields >= 8,
            "Expected at least 8 guarded OutlinedTextFields across TV UI screens, found $checkedFields",
        )

        assertTrue(
            violations.isEmpty(),
            "Every OutlinedTextField across shared-ui must guard against D-pad focus traps " +
                "and accidental IME popups. Missing at: $violations",
        )
    }

    @Test
    fun settingsProxyInputPinsDownFocusToSafeActionAndRecoversFocusOnClear() {
        val file = listOf(
            File("src/commonMain/kotlin/io/github/luissuarez/frama/ui/SettingsServersAndRoutesSections.kt"),
            File("shared-ui/src/commonMain/kotlin/io/github/luissuarez/frama/ui/SettingsServersAndRoutesSections.kt"),
        ).firstOrNull { it.isFile }
            ?: error("Could not locate SettingsServersAndRoutesSections.kt")

        val source = file.readText()
        val proxyCardStart = source.indexOf("item(key = \"proxy-card\")")
        assertTrue(proxyCardStart >= 0, "Expected proxy-card item in SettingsServersAndRoutesSections.kt")
        val routesHeaderStart = source.indexOf("item(key = \"routes-header\")", startIndex = proxyCardStart)
        assertTrue(routesHeaderStart > proxyCardStart, "Expected routes-header item after proxy-card")
        val proxyCardChunk = source.substring(proxyCardStart, routesHeaderStart)

        assertTrue(
            proxyCardChunk.contains("downTarget = proxyTestFocus"),
            "Proxy OutlinedTextField must explicitly pin tvConfirmToEditTextField downTarget to proxyTestFocus " +
                "so DPAD_DOWN from a full-width field never drifts right onto the destructive 恢复直连 button.",
        )
        assertTrue(
            proxyCardChunk.contains("down = proxyTestFocus"),
            "Proxy OutlinedTextField must also pin focusProperties { down = proxyTestFocus } for 2D traversal.",
        )
        assertTrue(
            proxyCardChunk.contains("focusRequester(proxyTestFocus)"),
            "The non-destructive 测试连接 action button must bind proxyTestFocus.",
        )

        val clearBtnStart = proxyCardChunk.indexOf("text = \"恢复直连\"")
        assertTrue(clearBtnStart >= 0, "Expected 恢复直连 action button inside proxy-card")
        val clearBtnChunk = proxyCardChunk.substring(clearBtnStart)
        assertTrue(
            clearBtnChunk.contains("proxyTestFocus.requestFocus()"),
            "Clicking 恢复直连 unmounts the button; focus must be explicitly transferred back to proxyTestFocus " +
                "before clearing the draft so focus never escapes to the top navigation bar.",
        )
    }

    @Test
    fun settingsBooleanSwitchesUseClickOnlyToggleWithoutDirectionalInterception() {
        val settingsFile = listOf(
            File("src/commonMain/kotlin/io/github/luissuarez/frama/ui/SettingsPlaybackAndSystemSections.kt"),
            File("shared-ui/src/commonMain/kotlin/io/github/luissuarez/frama/ui/SettingsPlaybackAndSystemSections.kt"),
        ).firstOrNull { it.isFile }
            ?: error("Could not locate SettingsPlaybackAndSystemSections.kt")
        val componentsFile = listOf(
            File("src/commonMain/kotlin/io/github/luissuarez/frama/ui/CinemaComponents.kt"),
            File("shared-ui/src/commonMain/kotlin/io/github/luissuarez/frama/ui/CinemaComponents.kt"),
        ).firstOrNull { it.isFile }
            ?: error("Could not locate CinemaComponents.kt")

        val settingsSource = settingsFile.readText()
        val toggleCount = Regex("""\bCinemaToggleSwitch\s*\(""").findAll(settingsSource).count()
        assertTrue(
            toggleCount == 5,
            "All 5 boolean settings toggles must use CinemaToggleSwitch, found $toggleCount.",
        )

        val compSource = componentsFile.readText()
        val fnStart = compSource.indexOf("fun CinemaToggleSwitch(")
        assertTrue(fnStart >= 0, "Expected CinemaToggleSwitch definition in CinemaComponents.kt")
        val nextFn = compSource.indexOf("\n@Composable", startIndex = fnStart + 1)
        val fnBody = if (nextFn > fnStart) compSource.substring(fnStart, nextFn) else compSource.substring(fnStart)
        assertFalse(
            fnBody.contains(".focusable("),
            "CinemaToggleSwitch must not stack .focusable() after .clickable() (Compose 1.7 double-FocusTarget bug).",
        )
        assertFalse(
            fnBody.contains("onPreviewKeyEvent") || fnBody.contains("DirectionLeft") || fnBody.contains("DirectionRight"),
            "CinemaToggleSwitch must only toggle on click / DPAD_CENTER and leave DPAD directional keys free for navigation.",
        )
    }
}
