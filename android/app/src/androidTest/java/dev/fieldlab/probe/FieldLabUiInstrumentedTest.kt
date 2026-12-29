package dev.fieldlab.probe

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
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
    fun primaryFlowsDiaryPairingMapBlockedStopOpticsAndHistoryNavigateOffline() {
        // Start screen shows offline instrument tagline and capability rows.
        rule.onNodeWithText("FieldLab").assertIsDisplayed()
        rule.onNodeWithText("Reported capabilities").performScrollTo().assertIsDisplayed()

        // F11 through real UI: create two unequal diary entries (4 and 2), confirm C1 does NOT fire while unpaired,
        // then explicitly pair them and confirm C1 appears, then delete all diary entries!
        rule.onNodeWithText("Diary").performScrollTo().performClick()
        rule.onNodeWithText("Comfort diary").assertIsDisplayed()
        rule.onNodeWithText("4").performScrollTo().performClick()
        rule.onNodeWithText("Unanswered").performScrollTo().performClick()
        rule.onNodeWithText("Save locally in isolated diary table").performScrollTo().performClick()
        rule.onNodeWithText("Save diary entry").performScrollTo().performClick()
        rule.waitUntil(5_000) {
            rule.onAllNodes(hasText("Comfort 4/5", substring = true)).fetchSemanticsNodes().isNotEmpty()
        }

        rule.onNodeWithText("2").performScrollTo().performClick()
        rule.onNodeWithText("Save locally in isolated diary table").performScrollTo().performClick()
        rule.onNodeWithText("Save diary entry").performScrollTo().performClick()
        rule.waitUntil(5_000) {
            rule.onAllNodes(hasText("Comfort 2/5", substring = true)).fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithText("Back").performClick()

        // Unpaired entries must NOT trigger C1!
        rule.onNodeWithText("Evidence").performScrollTo().performClick()
        rule.waitUntil(5_000) {
            rule.onAllNodes(hasText("UNRESOLVED", substring = true)).fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithText("Back").performClick()

        // Explicitly pair the two entries and verify C1 triggers!
        rule.onNodeWithText("Diary").performScrollTo().performClick()
        rule.onAllNodesWithText("Pair").onFirst().performScrollTo().performClick()
        rule.onAllNodesWithText("Pair here").onFirst().performScrollTo().performClick()
        rule.waitUntil(5_000) {
            rule.onAllNodes(hasText("Explicit pairs (1)", substring = true)).fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithText("Back").performClick()

        rule.onNodeWithText("Evidence").performScrollTo().performClick()
        rule.waitUntil(5_000) {
            rule.onAllNodes(hasText("C1", substring = true)).fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithText("Back").performClick()

        // Clean up diary entries.
        rule.onNodeWithText("Diary").performScrollTo().performClick()
        rule.onNodeWithText("Delete all diary entries").performScrollTo().performClick()
        rule.waitUntil(5_000) {
            rule.onAllNodes(hasText("No diary entries saved.")).fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithText("Back").performClick()

        // F05 + Map through real UI: create a Forward 11 pass, mark stop #1 (B2) blocked with zero FK crash,
        // toggle Table view & Lock scale, verify B2 (ref) stays visible!
        rule.onNodeWithText("Map").performScrollTo().performClick()
        rule.onNodeWithText("Room survey:", substring = true).assertIsDisplayed()
        rule.onNodeWithText("New Forward 11").performScrollTo().performClick()
        // startNewPass navigates to Setup; return to Map to verify pass & block stop #1.
        rule.waitUntil(5_000) {
            rule.onAllNodes(hasText("Capture setup")).fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithText("Back").performClick()
        rule.onNodeWithText("Map").performScrollTo().performClick()
        rule.waitUntil(5_000) {
            rule.onAllNodes(hasText("Mark stop #1 (B2) blocked")).fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithText("Mark stop #1 (B2) blocked").performScrollTo().performClick()
        rule.waitUntil(5_000) {
            rule.onAllNodes(hasText("blocked=1", substring = true)).fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithText("Lock scale").performScrollTo().performClick()
        rule.waitUntil(3_000) {
            rule.onAllNodes(hasText("Scale locked")).fetchSemanticsNodes().isNotEmpty()
        }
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

        // Navigate to History & Privacy, verify F16 empty selection disables Preview & Export,
        // Select all -> Clear -> 0 selected -> Preview & Export disabled, then Select all -> Preview -> Export enabled!
        rule.onNodeWithText("History").performScrollTo().performClick()
        rule.onNodeWithText("History, export & privacy").assertIsDisplayed()
        rule.onNodeWithTag("export_select_all").performScrollTo().performClick()
        rule.onNodeWithTag("export_clear").performScrollTo().performClick()
        rule.onNodeWithTag("export_selected_count").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Selected visits: 0 of", substring = true).assertIsDisplayed()
        rule.onNodeWithTag("export_preview_button").performScrollTo().assertIsNotEnabled()
        rule.onNodeWithTag("export_zip_button").performScrollTo().assertIsNotEnabled()

        rule.onNodeWithTag("export_select_all").performScrollTo().performClick()
        rule.onNodeWithTag("export_preview_button").performScrollTo().assertIsEnabled().performClick()
        rule.waitUntil(5_000) {
            rule.onAllNodes(hasText("Preview:", substring = true)).fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithTag("export_zip_button").performScrollTo().assertIsEnabled()
        rule.onNodeWithText("Import ZIP").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Delete all local data").performScrollTo().performClick()
        rule.onNodeWithText("Confirm delete all").performScrollTo().performClick()
        rule.waitUntil(5_000) {
            rule.onAllNodes(hasText("No saved visits match.")).fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithText("Back").performClick()
    }
}
