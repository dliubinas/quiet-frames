package com.cy01.companion.media

import android.content.Context
import com.cy01.link.transfer.DeletionTriggerResult

/**
 * The album safety test result survives process death. Unknown or corrupt values grant no permit.
 *
 * The one-use BLE capability lasts only for the process, so record the test attempt on disk.
 * [claimProbeRun] stays spent until the app's data is cleared. [consumeImportPermit] spends the
 * import permit from a qualifying test result. Only a new result saved with [save] can issue
 * another permit.
 */
interface DeletionResultStore {
    fun read(): DeletionTriggerResult?
    /** Saves the result synchronously. A qualifying result grants a fresh permit only if the commit succeeds. */
    fun save(result: DeletionTriggerResult?): Boolean

    /** Records the one-use test attempt synchronously. Returns false if already spent or the commit fails. */
    fun claimProbeRun(): Boolean

    /**
     * Returns the stored result after marking it used with a synchronous commit, or null when
     * there is none, it was already used, or the mark could not be committed.
     */
    fun consumeImportPermit(): DeletionTriggerResult?

    /** Read-only availability; never consumes, creates, reissues or resets a permit. */
    fun importPermitStatus(): ImportPermitStatus = ImportPermitStatus.Unknown
}

enum class ImportPermitStatus { Available, Spent, Unknown }

class PreferencesDeletionResultStore(
    context: Context,
    private val selectedAddress: () -> String?,
) : DeletionResultStore {
    private val preferences = context.getSharedPreferences("cy01_deletion_probe", Context.MODE_PRIVATE)

    override fun read(): DeletionTriggerResult? {
        val address = selectedAddress()?.uppercase() ?: return null
        if (preferences.getString("device", null) != address) return null
        return when (preferences.getString("result", null)) {
            "exit" -> DeletionTriggerResult.ExitClearsAlbum
            "reset" -> DeletionTriggerResult.ResetClearsAlbum
            "survives" -> DeletionTriggerResult.SurvivesBoth
            "listing" -> DeletionTriggerResult.ListingClearsAlbum
            else -> null
        }
    }

    override fun save(result: DeletionTriggerResult?): Boolean = synchronized(LOCK) {
        val address = selectedAddress()?.uppercase()
        if (result != null && address == null) return false
        val value = when (result) {
            DeletionTriggerResult.ExitClearsAlbum -> "exit"
            DeletionTriggerResult.ResetClearsAlbum -> "reset"
            DeletionTriggerResult.SurvivesBoth -> "survives"
            DeletionTriggerResult.ListingClearsAlbum -> "listing"
            else -> null
        }
        preferences.edit().putString("device", if (value == null) null else address)
            .putString("result", value).putBoolean(IMPORT_USED, false).commit()
    }

    override fun claimProbeRun(): Boolean = synchronized(LOCK) {
        if (preferences.getBoolean(PROBE_USED, false)) return false
        preferences.edit().putBoolean(PROBE_USED, true).commit()
    }

    override fun consumeImportPermit(): DeletionTriggerResult? = synchronized(LOCK) {
        if (preferences.getBoolean(IMPORT_USED, false)) return null
        val result = read() ?: return null
        if (!preferences.edit().putBoolean(IMPORT_USED, true).commit()) return null
        result
    }

    override fun importPermitStatus(): ImportPermitStatus = synchronized(LOCK) {
        when (read()) {
            DeletionTriggerResult.ExitClearsAlbum, DeletionTriggerResult.ResetClearsAlbum,
            DeletionTriggerResult.SurvivesBoth -> if (preferences.getBoolean(IMPORT_USED, false)) ImportPermitStatus.Spent else ImportPermitStatus.Available
            else -> ImportPermitStatus.Unknown
        }
    }

    private companion object {
        /** One lock for every instance, so a read-then-mark cannot interleave within the process. */
        val LOCK = Any()
        const val PROBE_USED = "probe_used"
        const val IMPORT_USED = "import_used"
    }
}
