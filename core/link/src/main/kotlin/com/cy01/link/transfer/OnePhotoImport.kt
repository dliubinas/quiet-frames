package com.cy01.link.transfer

import com.cy01.link.Cy01Session
import com.cy01.link.Cy01TransferCapability
import com.cy01.link.RemoteMediaItem
import com.cy01.link.SendResult
import com.cy01.link.TransferSession
import com.cy01.protocol.Cy01CommandFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withContext
import java.net.URI
import java.util.concurrent.atomic.AtomicBoolean

data class ImportedPhoto(val filename: String, val uri: URI)

enum class ImportStage { Entering, Listing, Receiving, SavingAndVerifying, Cleanup }
class ImportListingMismatch : IllegalStateException("Listing didn't match the sole fresh photo count. Nothing was fetched.")

/**
 * One owner action, one selected JPEG, and one ordered cleanup under the session's capability.
 *
 * The importer subscribes before sending exit, waits up to [exitReplyTimeoutMs] for
 * the exit's `0x41` reply, then waits [settleMs] before the Wi-Fi Direct reset. Without
 * a reply it withholds the reset. If the link drops, the transfer cannot resume.
 *
 * In a live import on one unit, a reset sent 1 ms after exit got `FF 04`, while earlier
 * live traffic showed `FF FF` after a larger gap. Whether the unpaced reset took effect
 * is uncertain. Live traffic also showed the reported album count drop without a reset.
 * The current exit-wait and settle logic is verified offline.
 */
class OnePhotoImport(
    private val session: Cy01Session,
    private val capability: Cy01TransferCapability,
    private val enterTransfer: suspend () -> Result<TransferSession>,
    private val listRemote: (TransferSession) -> Flow<RemoteMediaItem>,
    private val fetch: suspend (TransferSession, RemoteMediaItem) -> Result<URI>,
    private val release: (TransferSession) -> Unit,
    private val finishTransfer: suspend () -> List<String>,
    private val record: suspend (String) -> Boolean,
    /** Saves file metadata to the trace before the exit. */
    private val inspectSaved: suspend (ImportedPhoto) -> Boolean = { true },
    /** How long to wait for the exit's `0x41` reply before withholding the reset. */
    private val exitReplyTimeoutMs: Long = EXIT_REPLY_TIMEOUT_MS,
    /** Time for the firmware to act on the exit before the reset, as `DeletionTriggerProbe` allows. */
    private val settleMs: Long = SETTLE_MS,
    private val pause: suspend (Long) -> Unit = { delay(it) },
    /** Rechecks the acknowledged device/count below the UI, immediately before entry. */
    private val preflight: suspend () -> Result<Unit> = {
        Result.failure(IllegalStateException("A fresh single-photo guard is required"))
    },
    private val observe: (ImportStage, String?) -> Unit = { _, _ -> },
) {
    private val used = AtomicBoolean(false)
    var cleanupWarning: String? = null
        private set
    var writeCallbackTimedOut: Boolean = false
        private set

    suspend fun run(): Result<ImportedPhoto> {
        var recordingFailed = false
        suspend fun requiredRecord(line: String): Boolean {
            val saved = try { record(line) } catch (cancel: CancellationException) {
                recordingFailed = true
                throw cancel
            } catch (_: Exception) { false }
            if (!saved) recordingFailed = true
            return saved
        }
        if (!used.compareAndSet(false, true)) return Result.failure(IllegalStateException("This process already attempted its one-photo import"))
        preflight().exceptionOrNull()?.let { return Result.failure(it) }
        if (!requiredRecord("one-photo import starting; album may be erased")) return Result.failure(IllegalStateException("Session evidence unavailable"))
        var transfer: TransferSession? = null
        var photo: ImportedPhoto? = null
        var failure: Throwable? = null
        try {
            reportStage(ImportStage.Entering, null)
            if (!requiredRecord("intent: enter transfer flow")) error("Entry intent could not be saved")
            preflight().getOrThrow()
            transfer = enterTransfer().getOrThrow()
            if (!requiredRecord("transfer established: ${transfer.glassesIpv4}")) error("Transfer evidence could not be saved")
            if (!requiredRecord("intent: list media.config")) error("Listing intent could not be saved")
            reportStage(ImportStage.Listing, null)
            val listed = try { listRemote(transfer).toList() }
                catch (_: com.cy01.link.InvalidMediaListingException) { throw ImportListingMismatch() }
            if (!requiredRecord("media.config listed: ${listed.joinToString { it.filename }}")) error("Listing evidence could not be saved")
            // A sole fresh photo count plus one listed JPEG is the identity check.
            // Counts contain no capture ID or filename; never claim such a mapping.
            val selected = listed.singleOrNull()?.takeIf {
                it.filename.endsWith(".jpg", ignoreCase = true) && com.cy01.link.HttpMediaSyncService.isValidMediaFilename(it.filename)
            } ?: throw ImportListingMismatch()
            preflight().getOrThrow()
            reportStage(ImportStage.Receiving, selected.filename)
            if (!requiredRecord("intent: fetch exactly one photo ${selected.filename} (sole listed JPEG)")) error("Fetch intent could not be saved")
            preflight().getOrThrow()
            val uri = fetch(transfer, selected).getOrThrow()
            photo = ImportedPhoto(selected.filename, uri)
            reportStage(ImportStage.SavingAndVerifying, selected.filename)
            val metadataSaved = try { inspectSaved(photo) } catch (cancel: CancellationException) {
                recordingFailed = true
                throw cancel
            } catch (_: Exception) { false }
            if (!metadataSaved) { recordingFailed = true; error("Saved photo metadata could not be recorded") }
            if (!requiredRecord("photo verified on phone: ${selected.filename} at $uri")) error("Saved-file evidence could not be recorded")
        } catch (cancel: CancellationException) {
            failure = cancel
            recordingFailed = true
        } catch (error: Exception) {
            failure = error
            recordingFailed = true
            runCatching { record("one-photo import failed: ${error.message}") }
        } finally {
            withContext(NonCancellable) {
                suspend fun cleanupRecord(line: String): Boolean = try { record(line) }
                    catch (error: Exception) { cleanupWarning = error.message ?: "Cleanup evidence unavailable"; false }
                reportStage(ImportStage.Cleanup, photo?.filename)
                transfer?.let { runCatching { release(it) }.onFailure { cleanupWarning = it.message ?: it.javaClass.simpleName; failure = failure ?: it } }
                if (!capability.permits(Cy01CommandFactory.transferModeEnterCommand())) {
                    if (failure != null || photo == null) recordingFailed = true
                    // The trace writer flushes each awaited line before returning.
                    val exitAllowed = if (recordingFailed) {
                        cleanupRecord("recovery intent: send 02 01 09 with incomplete pre-exit evidence")
                    } else {
                        cleanupRecord("pre-exit evidence flushed: listing and saved-file record complete")
                    }
                    // Cleared only once the exit was sent, answered, recorded and settled.
                    var resetWithheld: String? = "the exit was not sent"
                    if (exitAllowed) {
                        if (cleanupRecord("intent: send 02 01 09 (exit)")) {
                            runCatching {
                                awaitExitAndSettle(session, capability, exitReplyTimeoutMs, settleMs, pause, ::cleanupRecord)
                                resetWithheld = null
                            }.onFailure {
                                cleanupWarning = it.message ?: it.javaClass.simpleName; failure = failure ?: it
                                resetWithheld = it.message ?: it.javaClass.simpleName
                            }
                        } else { cleanupWarning = "Exit intent could not be saved"; failure = failure ?: IllegalStateException(cleanupWarning) }
                    } else { cleanupWarning = "Pre-exit evidence could not be flushed"; failure = failure ?: IllegalStateException(cleanupWarning) }
                    val withheld = resetWithheld
                    if (withheld != null) {
                        cleanupRecord("reset withheld: $withheld")
                        cleanupWarning = "P2P reset withheld: $withheld"
                        failure = failure ?: IllegalStateException(cleanupWarning)
                    } else if (cleanupRecord("intent: send 02 01 0F (P2P reset)")) {
                        runCatching {
                            val sent = session.send(Cy01CommandFactory.transferP2pResetCommand(), capability)
                            check(cleanupRecord("02 01 0F (P2P reset): $sent")) { "Reset result could not be recorded" }
                            check(sent is SendResult.Sent) { "P2P reset was not sent: $sent" }
                        }.onFailure { cleanupWarning = it.message ?: it.javaClass.simpleName; failure = failure ?: it }
                    } else { cleanupWarning = "Reset intent could not be saved"; failure = failure ?: IllegalStateException(cleanupWarning) }
                }
                runCatching {
                    val steps = finishTransfer()
                    check(cleanupRecord("P2P join ended: ${steps.joinToString()}")) { "Cleanup result could not be recorded" }
                    check(steps.none { it.contains(" failed:") }) { steps.filter { it.contains(" failed:") }.joinToString() }
                }
                    .onFailure { cleanupWarning = it.message ?: it.javaClass.simpleName; failure = failure ?: it }
                if (session.transferWriteCallbackTimedOut(capability)) {
                    writeCallbackTimedOut = true
                    cleanupWarning = "GATT callback timeout: glasses may still be in transfer mode; power-cycle required"
                    cleanupRecord("GATT callback timeout: connection writes barred; cleanup incomplete; power-cycle required")
                }
            }
        }
        if (failure is CancellationException) throw failure
        return if (failure != null) Result.failure(failure) else Result.success(checkNotNull(photo))
    }

    private fun reportStage(stage: ImportStage, filename: String?) { runCatching { observe(stage, filename) } }

    companion object {
        const val EXIT_REPLY_TIMEOUT_MS = TRANSFER_EXIT_REPLY_TIMEOUT_MS
        const val SETTLE_MS = TRANSFER_EXIT_SETTLE_MS
    }
}
