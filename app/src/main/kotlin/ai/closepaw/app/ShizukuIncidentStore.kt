package ai.closepaw.app

import android.content.SharedPreferences

/** A single durable open incident and the last completed incident. */
internal class ShizukuIncidentStore(private val prefs: SharedPreferences) {
    fun open(): ShizukuIncident? = decode(prefs.getString(OPEN, null))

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
            nextStartAtMs, nextRebindAtMs, nextRestartAtMs, duplicateIdentities.orEmpty()).joinToString("|")
    }

    private fun decode(value: String?): ShizukuIncident? {
        val parts = value?.split('|') ?: return null
        check(parts.size in 9..10) { "Invalid Shizuku incident record" }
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
            duplicateIdentities = parts.getOrNull(9)?.ifEmpty { null },
        )
    }

    private companion object {
        const val OPEN = "coordinatorIncidentOpen"
        const val COMPLETED = "coordinatorIncidentCompleted"
    }
}
