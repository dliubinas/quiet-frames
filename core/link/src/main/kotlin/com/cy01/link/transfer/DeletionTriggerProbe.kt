package com.cy01.link.transfer

import com.cy01.link.Cy01DomainEvent
import com.cy01.link.Cy01Session
import com.cy01.link.Cy01TransferCapability
import com.cy01.link.RemoteMediaItem
import com.cy01.link.SendResult
import com.cy01.link.TransferSession
import com.cy01.protocol.Cy01CommandFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** What the glasses reported at the stages of the list-only probe. */
sealed interface DeletionTriggerResult {
    val summary: String

    data object ListingClearsAlbum : DeletionTriggerResult {
        override val summary = "The glasses reported zero photos after listing, before any file fetch or exit."
    }

    data object ExitClearsAlbum : DeletionTriggerResult {
        override val summary = "The glasses reported one photo before exit and zero after. No file was fetched."
    }

    data object ResetClearsAlbum : DeletionTriggerResult {
        override val summary = "The glasses reported one photo after exit and zero after the Wi-Fi Direct reset."
    }

    data object SurvivesBoth : DeletionTriggerResult {
        override val summary = "The glasses still reported one photo after listing, exit and the Wi-Fi Direct reset. " +
            "The probe fetched no file, so the effect of fetching remains uncertain."
    }

    /** The test ran but its answer cannot be read. */
    data class Inconclusive(override val summary: String) : DeletionTriggerResult

    /** A precondition failed before anything mode-changing was sent. */
    data class NotRun(override val summary: String) : DeletionTriggerResult
}

/**
 * List-only probe for an album with exactly one expendable photo and no other media.
 * Read the counts, establish a bound transfer and list media.config. Recount after listing
 * and after each cleanup write. The companion list-only run still reported one photo after
 * cleanup. A separate run reported zero after importing one file and cleaning up. Counts
 * alone cannot establish physical erasure or which operation changed the reported count.
 *
 * The probe records intent and result for each write. If entry may have been sent, the
 * cleanup path runs even on failure or cancellation.
 */
class DeletionTriggerProbe(
    private val session: Cy01Session,
    private val capability: Cy01TransferCapability,
    private val enterTransfer: suspend () -> Result<TransferSession>,
    private val listRemote: (TransferSession) -> Flow<RemoteMediaItem>,
    private val release: (TransferSession) -> Unit,
    /** Ends the P2P join; returns what it did. Production passes the flow's `finish()`. */
    private val finishTransfer: suspend () -> List<String>,
    /**
     * Waits for each line to be saved and reports whether it succeeded. A forward
     * write whose intent cannot be saved is not sent.
     */
    private val record: suspend (String) -> Boolean = { true },
    private val countTimeoutMs: Long = COUNT_TIMEOUT_MS,
    /** Local settling interval after the exit reply and before recounting after reset. */
    private val settleMs: Long = SETTLE_MS,
    private val pause: suspend (Long) -> Unit = { delay(it) },
    private val exitReplyTimeoutMs: Long = TRANSFER_EXIT_REPLY_TIMEOUT_MS,
) {
    @Volatile
    var trail: List<String> = emptyList()
        private set

    /** Set when any line could not be saved; a result is then never definitive. */
    @Volatile
    private var recordingFailed = false

    /** Keeps [line] in [trail] and saves it durably; returns whether it was saved. */
    private suspend fun note(line: String): Boolean {
        trail = trail + line
        val saved = try {
            record(line)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Exception) {
            trail = trail + "note could not be saved: ${error.message ?: error.javaClass.simpleName}"
            false
        }
        if (!saved) recordingFailed = true
        return saved
    }

    /** Runs one cleanup step; a thrown failure is recorded and never skips later steps. */
    private suspend fun isolated(label: String, step: suspend () -> Unit) {
        try {
            step()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Throwable) {
            note("$label failed: ${error.message ?: error.javaClass.simpleName}")
        }
    }

    private data class Counts(val photos: Int, val videos: Int, val recordings: Int) {
        override fun toString() = "$photos photo(s), $videos video(s), $recordings recording(s)"
        val onlyPhotos get() = videos == 0 && recordings == 0
    }

    suspend fun run(): DeletionTriggerResult {
        if (!note("deletion test starting")) {
            return DeletionTriggerResult.NotRun("The session notes could not be written, so nothing was sent")
        }
        val before = countStep("before")
            ?: return notRun("Could not read the media counts before starting")
        if (before != Counts(1, 0, 0)) {
            return notRun("The album must hold exactly one expendable photo and nothing else (found $before)")
        }

        var transfer: TransferSession? = null
        var listed: List<RemoteMediaItem>? = null
        var afterListing: Counts? = null
        var failure: String? = null
        var afterExit: Counts? = null
        var afterReset: Counts? = null
        var resetWithheld: String? = null
        var resetSent = false
        try {
            // The flow saves intent before sending entry and heartbeat, so both writes are traceable.
            if (!note("starting the transfer flow (entry, heartbeat, rendezvous, binding)")) {
                throw IllegalStateException("the transfer start could not be recorded, so nothing was sent")
            }
            val entered = enterTransfer()
            transfer = entered.getOrNull()
            note(if (transfer != null) "transfer established at ${transfer.glassesIpv4}" else
                "transfer not established: ${entered.exceptionOrNull()?.message}")
            if (transfer == null) failure = "Transfer mode was not established"
            if (transfer != null) {
                if (!note("intent: read media.config only; no file is fetched")) {
                    throw IllegalStateException("the listing intent could not be recorded, so it was not read")
                }
                listed = listRemote(transfer).toList()
                note("media.config listed ${listed.size} file(s): ${listed.joinToString { it.filename }}")
                afterListing = countStep("after listing")
                if (afterListing == null) note("media counts could not be read in transfer mode after listing")
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Exception) {
            failure = "Failed during transfer: ${error.message ?: error.javaClass.simpleName}"
            note(failure)
        } finally {
            // Cleanup runs on success, failure and cancellation alike.
            withContext(NonCancellable) {
                // Each step is isolated: a thrown failure is recorded and the rest still run.
                transfer?.let { acquired ->
                    isolated("binding release") {
                        release(acquired)
                        note("binding released")
                    }
                }
                // If entry may have been sent, run the individually recorded and authorized cleanup steps.
                val entryAttempted = !capability.permits(Cy01CommandFactory.transferModeEnterCommand())
                if (entryAttempted) {
                    if (failure != null || listed == null || afterListing == null) recordingFailed = true
                    // Earlier missing evidence cannot be repaired by one later successful note.
                    // Recovery is separately labelled and still uses the one-use capability.
                    val exitAllowed = if (recordingFailed) {
                        note("recovery intent: send 02 01 09 with incomplete pre-exit evidence")
                    } else {
                        note("pre-exit evidence flushed: listing and transfer-mode recount recorded")
                    }
                    resetWithheld = try {
                        check(exitAllowed && note("intent: send 02 01 09 (exit)")) {
                            "The exit was not sent because its intent could not be saved"
                        }
                        awaitExitAndSettle(session, capability, exitReplyTimeoutMs, settleMs, pause, ::note)
                        afterExit = checkNotNull(countStep("after exit", requireRecorded = true)) {
                            "The post-exit media count could not be read or recorded"
                        }
                        null
                    } catch (cancellation: CancellationException) {
                        throw cancellation
                    } catch (error: Throwable) {
                        error.message ?: error.javaClass.simpleName
                    }
                    val withheld = resetWithheld
                    if (withheld != null) {
                        note("reset withheld: $withheld")
                    } else isolated("P2P reset") {
                        resetSent = writeStep("02 01 0F (P2P reset)", Cy01CommandFactory.transferP2pResetCommand())
                    }
                    if (resetSent) {
                        isolated("recount after reset") {
                            pause(settleMs)
                            afterReset = countStep("after reset")
                        }
                    }
                }
                isolated("P2P finish") {
                    note("P2P join ended: ${finishTransfer().joinToString()}")
                }
            }
        }

        val withheldSummary = resetWithheld?.let { "The Wi-Fi Direct reset was withheld. $it." }
        val decision = decide(failure, listed, afterListing, withheldSummary, afterExit, resetSent, afterReset)
        return if (note(decision.summary)) decision else DeletionTriggerResult.Inconclusive(
            listOfNotNull("The final album safety test result could not be saved.", withheldSummary).joinToString(" "),
        )
    }

    /** Classifies the reported counts only when the listing, recounts and record are complete. */
    private fun decide(
        failure: String?,
        listed: List<RemoteMediaItem>?,
        afterListing: Counts?,
        withheldSummary: String?,
        afterExit: Counts?,
        resetSent: Boolean,
        afterReset: Counts?,
    ): DeletionTriggerResult {
        if (withheldSummary != null) {
            return DeletionTriggerResult.Inconclusive(listOfNotNull(failure, withheldSummary).joinToString(" "))
        }
        failure?.let { return DeletionTriggerResult.Inconclusive(it) }
        if (afterListing == null && listed != null) return DeletionTriggerResult.Inconclusive(
            "Media counts were unreadable after listing while in transfer mode",
        )
        if (recordingFailed) return DeletionTriggerResult.Inconclusive("A session note could not be saved, so the record is incomplete")
        val listing = listed ?: return DeletionTriggerResult.Inconclusive("media.config was not read")
        if (listing.size != 1 || !listing.single().filename.lowercase().endsWith(".jpg")) {
            return DeletionTriggerResult.Inconclusive(
                "media.config did not list exactly one .jpg (${listing.joinToString { it.filename }})",
            )
        }
        val postList = afterListing ?: return DeletionTriggerResult.Inconclusive("Counts unreadable after listing")
        if (!postList.onlyPhotos || postList.photos !in 0..1) {
            return DeletionTriggerResult.Inconclusive("Unexpected counts after listing: $postList")
        }
        val exit = afterExit ?: return DeletionTriggerResult.Inconclusive("Counts unreadable after the exit")
        if (!exit.onlyPhotos || exit.photos !in 0..1) {
            return DeletionTriggerResult.Inconclusive("Unexpected counts after the exit: $exit")
        }
        if (exit.photos == 0) {
            // Require a consistent post-reset report as part of the probe record.
            if (!resetSent) return DeletionTriggerResult.Inconclusive("The glasses reported zero photos after exit. The Wi-Fi Direct reset was not sent")
            val reset = afterReset ?: return DeletionTriggerResult.Inconclusive("Counts unreadable after the reset")
            if (reset != Counts(0, 0, 0)) {
                return DeletionTriggerResult.Inconclusive("Unexpected counts after the reset: $reset")
            }
            return if (postList.photos == 0) DeletionTriggerResult.ListingClearsAlbum else DeletionTriggerResult.ExitClearsAlbum
        }
        if (postList.photos == 0) return DeletionTriggerResult.Inconclusive("The photo count changed from zero after listing to one after exit")
        if (!resetSent) return DeletionTriggerResult.Inconclusive("The glasses reported one photo after exit. The Wi-Fi Direct reset was not sent")
        val reset = afterReset ?: return DeletionTriggerResult.Inconclusive("Counts unreadable after the reset")
        if (!reset.onlyPhotos || reset.photos !in 0..1) {
            return DeletionTriggerResult.Inconclusive("Unexpected counts after the reset: $reset")
        }
        return if (reset.photos == 0) DeletionTriggerResult.ResetClearsAlbum else DeletionTriggerResult.SurvivesBoth
    }

    /**
     * A cleanup write requires its intent to have reached the session trace first.
     */
    private suspend fun writeStep(label: String, command: com.cy01.protocol.Cy01Command): Boolean {
        if (!note("intent: send $label")) return false
        val result = session.send(command, capability)
        note("$label: $result")
        return result is SendResult.Sent
    }

    /** A read-only query; not sent if its intent cannot be saved. */
    private suspend fun countStep(label: String, requireRecorded: Boolean = false): Counts? {
        if (!note("intent: send media-count query ($label)")) return null
        val counts = readCounts()
        val recorded = note("counts $label: ${counts ?: "unreadable"}")
        return counts.takeIf { recorded || !requireRecorded }
    }

    /** Sends the read-only media-count query and waits for its answer, listening first. */
    private suspend fun readCounts(): Counts? = coroutineScope {
        val sent = CompletableDeferred<SendResult>()
        val answer = async {
            session.events
                .onSubscription { sent.complete(session.send(Cy01CommandFactory.mediaCountsQueryCommand())) }
                .filterIsInstance<Cy01DomainEvent.MediaCounts>()
                .first()
        }
        if (sent.await() !is SendResult.Sent) {
            answer.cancel()
            return@coroutineScope null
        }
        val event = withTimeoutOrNull(countTimeoutMs) { answer.await() }
        if (event == null) answer.cancel()
        event?.let { Counts(it.photos, it.videos, it.recordings) }
    }

    private suspend fun notRun(reason: String): DeletionTriggerResult {
        note("not run: $reason")
        return DeletionTriggerResult.NotRun(reason)
    }

    companion object {
        const val COUNT_TIMEOUT_MS = 5_000L
        const val SETTLE_MS = TRANSFER_EXIT_SETTLE_MS
    }
}
