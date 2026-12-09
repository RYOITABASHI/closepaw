package ai.closepaw.app

import android.content.SharedPreferences

/** A single durable open incident and the last completed incident. */
internal class ShizukuIncidentStore(private val prefs: SharedPreferences) {
    fun open(): ShizukuIncident? = synchronized(this) { decode(prefs.getString(OPEN, null)) }

    /** Serialized: permits (binder threads) and the recovery pass both update the incident (item 2). */
    @Synchronized
    fun update(nowMs: Long, change: (ShizukuIncident) -> ShizukuIncident): ShizukuIncident {
        val incident = change(open() ?: ShizukuIncident(nowMs))
        val transaction = prefs.edit()
        if (incident.readiness == RecoveryStage.VERIFIED) {
            transaction.putString(COMPLETED, encode(incident)).remove(OPEN)
        } else {
            transaction.putString(OPEN, encode(incident))
        }
        check(transaction.commit()) { "Unable to persist Shizuku incident" }
        return incident
    }

    private fun encode(incident: ShizukuIncident): String = with(incident) {
        listOf(openedAtMs, spawn, rebind, recreation, readiness, observedIdentity.orEmpty(),
            nextStartAtMs, nextRebindAtMs, nextRestartAtMs,
            duplicateAdjudication?.encode() ?: duplicateIdentities.orEmpty()).joinToString("|")
    }

    private fun decode(value: String?): ShizukuIncident? {
        val parts = value?.split('|') ?: return null
        // 9 fields: original; 10: + duplicate field. The duplicate field is either the legacy
        // `pid:ticks,...` list or an encoded DuplicateAdjudication (`ids;epoch;atMs`). Keeping the
        // field count lets a rolled-back build (which only stores the field as text) still decode.
        check(parts.size in 9..10) { "Invalid Shizuku incident record" }
        val duplicateField = parts.getOrNull(9)?.ifEmpty { null }
        val adjudication = duplicateField?.takeIf { ';' in it }?.let(DuplicateAdjudication::decode)
        return ShizukuIncident(
            openedAtMs = parts[0].toLong(),
            spawn = RecoveryStage.valueOf(parts[1]),
            rebind = RecoveryStage.valueOf(parts[2]),
            recreation = RecoveryStage.valueOf(parts[3]),
            readiness = RecoveryStage.valueOf(parts[4]),
            observedIdentity = parts[5].ifEmpty { null },
            nextStartAtMs = parts[6].toLong(),
            nextRebindAtMs = parts[7].toLong(),
            nextRestartAtMs = parts[8].toLong(),
            duplicateIdentities = adjudication?.identitiesText?.ifEmpty { null }
                ?: duplicateField?.takeIf { ';' !in it },
            duplicateAdjudication = adjudication,
        )
    }

    private companion object {
        const val OPEN = "coordinatorIncidentOpen"
        const val COMPLETED = "coordinatorIncidentCompleted"
    }
}
