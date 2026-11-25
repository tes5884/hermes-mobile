package com.nousresearch.hermesmobile

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * A proposed file edit is Deny-only on both approval routes (Shomer, vc98): the inline card and the dialog take their
 * buttons from [com.nousresearch.hermesmobile.data.ApprovalCards], and both answer paths refuse an Allow the route
 * did not offer.
 */
class EditApprovalWiringTest {
    private fun src(path: String) = File("src/main/java/com/nousresearch/hermesmobile/$path").readText()
    private fun body(text: String, start: String): String {
        val from = text.indexOf(start).also { assertTrue("missing $start", it >= 0) }
        val end = text.indexOf("\n    fun ", from + start.length).let { if (it < 0) text.length else it }
        return text.substring(from, end)
    }

    @Test fun theDialogOffersOnlyWhatDialogChoicesAllowsAndSaysWhy() {
        val dialog = body(src("ui/components/HermesPrimitives.kt"), "fun InteractionDialog(")
        assertTrue(dialog.contains("ApprovalCards.dialogChoices(p)"))
        assertTrue(dialog.contains("R.string.approval_edit_deny_only"))
        // The old local choice list (which ignored `edit`) is gone.
        assertFalse(dialog.contains("(it + \"deny\").distinct()"))
    }

    @Test fun theDialogAnswerSendsDenyForAnythingItDidNotOffer() {
        val answer = body(src("HermesViewModel.kt"), "fun answerApproval(")
        assertTrue(answer.contains("ApprovalCards.dialogChoices(interaction.params)"))
        assertTrue(answer.contains("if (choice in offered) choice else \"deny\""))
        assertTrue(answer.contains("put(\"choice\", answer)"))
        assertFalse(answer.contains("put(\"choice\", choice)"))
    }

    @Test fun theInlineCardHasNoApproveOnADenyOnlyRequestAndItsAnswerIsRefused() {
        val card = src("ui/screens/ApprovalCard.kt")
        assertTrue(card.contains("if (card.allowOnce) Button("))
        assertTrue(card.contains("if (card.editDenyOnly) Text(stringResource(R.string.approval_edit_deny_only)"))
        val answer = body(src("HermesViewModel.kt"), "fun answerInlineApproval(")
        assertTrue(answer.contains("choice == \"once\" && uiState.approvalCards.any { it.requestId == requestId && !it.allowOnce }"))
    }
}
