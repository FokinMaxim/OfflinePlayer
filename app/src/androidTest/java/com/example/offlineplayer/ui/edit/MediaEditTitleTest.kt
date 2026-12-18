package com.example.offlineplayer.ui.edit

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import com.example.offlineplayer.media.SavedMedia
import com.example.offlineplayer.ui.theme.OfflinePlayerTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import java.net.URI

class MediaEditTitleTest {
    @get:Rule val ui = createComposeRule()

    private val check = mutableStateOf<UrlCheck>(UrlCheck.Idle)
    private val fields get() = ui.onAllNodes(hasSetTextAction())
    private val title get() = fields[0].fetchSemanticsNode().config[SemanticsProperties.EditableText].text
    private var saved: SavedMedia? = null

    private fun open(initial: SavedMedia? = null): StateRestorationTester {
        val restoration = StateRestorationTester(ui)
        restoration.setContent {
            OfflinePlayerTheme {
                MediaEditScreen(
                    initial = initial, isSaving = false, urlCheck = check.value,
                    onSave = { saved = it }, onUrlChanged = { check.value = UrlCheck.Idle },
                    onPickColor = {}, pickedColor = null, onPickedColorConsumed = {}
                )
            }
        }
        return restoration
    }

    private fun link(name: String) {
        fields[1].performTextReplacement("https://example.org/$name.mp4")
        ui.runOnIdle { check.value = UrlCheck.Found(name, 60) }
        ui.waitForIdle()
    }

    @Test fun replacementUsesTheNewSuggestionAndSavesIt() {
        val restoration = open()
        link("first")
        assertEquals("first", title)
        restoration.emulateSavedInstanceStateRestore()
        fields[1].performTextReplacement("https://example.org/second.mp4")
        assertEquals("", title)
        ui.runOnIdle { check.value = UrlCheck.Found("second", 60) }
        ui.onNodeWithText("Сохранить").performScrollTo().performClick()
        assertEquals("second", saved?.title)
        assertEquals("https://example.org/second.mp4", saved?.url.toString())
    }

    @Test fun manualTitleSurvivesNewLinksAndRestoration() {
        val restoration = open()
        link("first")
        fields[0].performTextReplacement("Моё название")
        restoration.emulateSavedInstanceStateRestore()
        link("second")
        assertEquals("Моё название", title)
    }

    @Test fun clearingTheTitleSurvivesRestorationUntilTheNextLink() {
        val restoration = open()
        link("first")
        fields[0].performTextReplacement("")
        restoration.emulateSavedInstanceStateRestore()
        assertEquals("", title)
        link("second")
        assertEquals("second", title)
    }

    @Test fun existingCardKeepsItsStoredTitle() {
        open(SavedMedia(url = URI.create("https://example.org/a"), title = "Из медиатеки"))
        link("second")
        assertEquals("Из медиатеки", title)
    }
}
