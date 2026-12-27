package dev.fieldlab.probe

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FieldLabUiInstrumentedTest {
    @get:Rule
    val rule = createAndroidComposeRule<FieldLabActivity>()

    @Test
    fun primaryFlowsDiaryMapOpticsAndHistoryNavigateOffline() {
        // Start screen shows offline instrument tagline and capability rows.
        rule.onNodeWithText("FieldLab").assertIsDisplayed()
        rule.onNodeWithText("Reported capabilities").performScrollTo().assertIsDisplayed()

        // Navigate to Comfort Diary (independent of sensors), create and delete an entry.
        rule.onNodeWithText("Diary").performScrollTo().performClick()
        rule.onNodeWithText("Comfort diary").assertIsDisplayed()
        rule.onNodeWithText("4").performScrollTo().performClick()
        rule.onNodeWithText("Save locally in isolated diary table").performScrollTo().performClick()
        rule.onNodeWithText("Save diary entry").performScrollTo().performClick()
        rule.waitUntil(3_000) {
            rule.onAllNodes(hasText("Comfort 4/5", substring = true)).fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithText("Delete all diary entries").performScrollTo().performClick()
        rule.onNodeWithText("No diary entries saved.").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Back").performClick()

        // Navigate to Map, toggle Table view, check A1..C3 reference B2*.
        rule.onNodeWithText("Map").performScrollTo().performClick()
        rule.onNodeWithText("Room survey:", substring = true).assertIsDisplayed()
        rule.onNodeWithText("B2*").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Table view").performScrollTo().performClick()
        rule.onNodeWithText("B2 (ref)").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Back").performClick()

        // Navigate to Optics and run native synthetic kernel check inside libfieldlab.so.
        rule.onNodeWithText("Camera").performScrollTo().performClick()
        rule.onNodeWithText("Run synthetic kernel check").performScrollTo().performClick()
        rule.waitUntil(10_000) {
            rule.onAllNodes(hasText("SYNTHETIC FIXTURE RESULT", substring = true)).fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithText("Back").performClick()

        // Navigate to History & Privacy, check Export/Import & Delete controls visible.
        rule.onNodeWithText("History").performScrollTo().performClick()
        rule.onNodeWithText("History, export & privacy").assertIsDisplayed()
        rule.onNodeWithText("Export ZIP").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Import ZIP").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Back").performClick()
    }
}
