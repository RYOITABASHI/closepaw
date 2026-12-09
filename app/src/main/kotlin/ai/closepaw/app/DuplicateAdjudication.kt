package ai.closepaw.app

/**
 * A DUPLICATE adjudication: "these server identities were observed alive together". It is evidence,
 * not a standing verdict. It binds only while at least two of its recorded identities
 * (`pid:startTicks`) are still present in the CURRENT inventory. An Absent or One inventory, or a
 * Multiple made of other identities, cannot be blocked by it (measured 2026-12-08: generation 147
 * was refused DUPLICATE with zero live servers because the old incident stage was sticky).
 *
 * [adjudicatedBy] is the ClosePaw process epoch ([ProcessEpoch]) that made the adjudication, and
 * [adjudicatedAtMs] the wall-clock time. Both are evidence for the heal journal. Liveness comes only
 * from the inventory, so an adjudication made by an earlier process is re-checked like any other.
 * Legacy (pre-epoch) adjudications have `adjudicatedBy == null` and `adjudicatedAtMs == 0`.
 */
internal data class DuplicateAdjudication(
    val identities: List<ShizukuServerIdentity.Present>,
    val adjudicatedBy: String?,
    val adjudicatedAtMs: Long,
) {
    val identitiesText: String
        get() = identities.joinToString(",") { "${it.pid}:${it.startTicks}" }

    /** Recorded identities that are present in [inventory]. Only Multiple can hold two or more. */
    fun liveIdentities(inventory: ShizukuInventory): List<ShizukuServerIdentity.Present> {
        val present = when (inventory) {
            is ShizukuInventory.Multiple -> inventory.identities
            is ShizukuInventory.One -> listOf(inventory.identity)
            else -> emptyList()
        }
        return identities.filter { it in present }
    }

    /** Binding iff ≥2 recorded identities are present in the current inventory. */
    fun liveIn(inventory: ShizukuInventory): Boolean = liveIdentities(inventory).size >= 2

    /** Persisted inside the '|' incident record: no '|' may appear. Format `ids;epoch;atMs`. */
    fun encode(): String = listOf(identitiesText, adjudicatedBy.orEmpty(), adjudicatedAtMs.toString())
        .joinToString(";")

    companion object {
        fun of(inventory: ShizukuInventory.Multiple, epoch: String?, nowMs: Long): DuplicateAdjudication =
            DuplicateAdjudication(inventory.identities.sortedBy { it.pid }, epoch, nowMs)

        /** `pid:ticks,pid:ticks`; malformed entries are dropped (they can never be live). */
        fun parseIdentities(text: String?): List<ShizukuServerIdentity.Present> =
            text.orEmpty().split(',').mapNotNull { entry ->
                val parts = entry.trim().split(':')
                if (parts.size != 2) return@mapNotNull null
                val pid = parts[0].toIntOrNull()?.takeIf { it > 0 } ?: return@mapNotNull null
                val ticks = parts[1].toLongOrNull()?.takeIf { it >= 0 } ?: return@mapNotNull null
                ShizukuServerIdentity.Present(pid, ticks)
            }.distinct().sortedBy { it.pid }

        /** A pre-epoch incident that only stored `duplicateIdentities`. */
        fun legacy(identities: String?): DuplicateAdjudication =
            DuplicateAdjudication(parseIdentities(identities), adjudicatedBy = null, adjudicatedAtMs = 0L)

        fun decode(value: String?): DuplicateAdjudication? {
            if (value.isNullOrEmpty()) return null
            val parts = value.split(';')
            if (parts.size != 3) return null
            return DuplicateAdjudication(
                identities = parseIdentities(parts[0]),
                adjudicatedBy = parts[1].takeIf { it.isNotEmpty() && ProcessEpoch.parse(it) != null },
                adjudicatedAtMs = parts[2].toLongOrNull() ?: 0L,
            )
        }

        /**
         * Decide what the incident's adjudication means for the current [inventory]. Called by the
         * dispatcher's reconcile pass and before any start, with a FRESH inventory.
         */
        fun decide(
            incident: ShizukuIncident?,
            inventory: ShizukuInventory,
            currentEpoch: String?,
            nowMs: Long,
        ): DuplicateDecision {
            val held = incident?.duplicate()
            if (held == null) {
                if (inventory is ShizukuInventory.Multiple) {
                    val fresh = of(inventory, currentEpoch, nowMs)
                    return DuplicateDecision(DuplicateVerdict.ADJUDICATE, evidence(null, inventory, 0, "adjudicate"), fresh)
                }
                return DuplicateDecision(DuplicateVerdict.NONE, evidence(null, inventory, 0, "none"))
            }
            val live = held.liveIdentities(inventory).size
            return when {
                // Cannot prove the adjudication dead; the caller refuses UNAVAILABLE regardless.
                inventory == ShizukuInventory.Unavailable ->
                    DuplicateDecision(DuplicateVerdict.KEEP, evidence(held, inventory, live, "keep_unverifiable"))
                live >= 2 ->
                    DuplicateDecision(DuplicateVerdict.KEEP, evidence(held, inventory, live, "keep"), held)
                inventory is ShizukuInventory.Multiple -> {
                    val fresh = of(inventory, currentEpoch, nowMs)
                    DuplicateDecision(DuplicateVerdict.READJUDICATE, evidence(held, inventory, live, "readjudicate"), fresh)
                }
                else -> DuplicateDecision(DuplicateVerdict.DISCARD, evidence(held, inventory, live, "discard"))
            }
        }

        private fun evidence(
            held: DuplicateAdjudication?,
            inventory: ShizukuInventory,
            live: Int,
            verdict: String,
        ): String {
            val observed = when (inventory) {
                ShizukuInventory.Absent -> "absent"
                ShizukuInventory.Unavailable -> "unavailable"
                is ShizukuInventory.One -> "one:${inventory.identity.pid}:${inventory.identity.startTicks}"
                is ShizukuInventory.Multiple ->
                    "multiple:" + inventory.identities.joinToString(",") { "${it.pid}:${it.startTicks}" }
                else -> inventory.javaClass.simpleName.lowercase()
            }
            val recorded = held?.let {
                "adjudicated=${it.identitiesText.ifEmpty { "-" }} by=${it.adjudicatedBy ?: "legacy"} " +
                    "at_ms=${it.adjudicatedAtMs} live=$live/${it.identities.size} "
            }.orEmpty()
            return "${recorded}inventory=$observed verdict=$verdict"
        }
    }
}

internal enum class DuplicateVerdict {
    /** No adjudication held and nothing to adjudicate. */
    NONE,

    /** No adjudication held; the inventory shows ≥2 servers: record [DuplicateDecision.adjudication]. */
    ADJUDICATE,

    /** The held adjudication still binds (or cannot be disproved): refuse DUPLICATE. */
    KEEP,

    /** The held adjudication no longer binds: clear it, journal the evidence, proceed. */
    DISCARD,

    /** ≥2 servers, but not the recorded ones: replace with [DuplicateDecision.adjudication], refuse. */
    READJUDICATE,
}

internal data class DuplicateDecision(
    val verdict: DuplicateVerdict,
    /** One-line evidence for the heal journal (`recordHeal(detail, evidence)`). */
    val evidence: String,
    /** The adjudication to hold after this decision (fresh for ADJUDICATE / READJUDICATE). */
    val adjudication: DuplicateAdjudication? = null,
) {
    /** Whether a coordinator write must be refused DUPLICATE. */
    val refuses: Boolean
        get() = verdict == DuplicateVerdict.KEEP || verdict == DuplicateVerdict.ADJUDICATE ||
            verdict == DuplicateVerdict.READJUDICATE

    /** Apply to the durable incident (for NONE / KEEP-unverifiable the incident is unchanged). */
    fun applyTo(incident: ShizukuIncident): ShizukuIncident = when (verdict) {
        DuplicateVerdict.NONE -> incident
        DuplicateVerdict.KEEP -> incident
        DuplicateVerdict.DISCARD -> incident.withoutDuplicate()
        DuplicateVerdict.ADJUDICATE, DuplicateVerdict.READJUDICATE -> incident.withDuplicate(checkNotNull(adjudication))
    }

    /** Heal-journal detail name for this decision, or null when nothing changed. */
    val healDetail: String?
        get() = when (verdict) {
            DuplicateVerdict.NONE -> null
            DuplicateVerdict.ADJUDICATE -> "shizuku_duplicate"
            DuplicateVerdict.KEEP -> "shizuku_duplicate_kept"
            DuplicateVerdict.DISCARD -> "shizuku_duplicate_discarded"
            DuplicateVerdict.READJUDICATE -> "shizuku_duplicate_readjudicated"
        }
}
