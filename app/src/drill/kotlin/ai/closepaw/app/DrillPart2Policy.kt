package ai.closepaw.app

private const val QUALIFYING_OUTAGE_MS = 120_000L
private const val MAX_SAMPLE_GAP_MS = 30_000L

internal fun List<DrillPart2Sample>.hasQualifyingSkip(droppedAt: Long): Boolean {
    val latest = lastOrNull() ?: return false
    val decisionAt = latest.decisionAtMs ?: return false
    if (latest.decision != SelfRestartDecision.SKIP_ADB.name ||
        decisionAt !in (latest.atMs - MAX_SAMPLE_GAP_MS)..latest.atMs
    ) return false

    var next = latest
    for (sample in asReversed()) {
        if (sample.atMs < droppedAt ||
            sample.binderState != ShizukuBinderState.UNAVAILABLE ||
            !sample.inventoryUnavailable || sample.writeRefused ||
            next.atMs - sample.atMs !in 0L..MAX_SAMPLE_GAP_MS ||
            next.elapsedSinceDropMs - sample.elapsedSinceDropMs !in 0L..MAX_SAMPLE_GAP_MS
        ) break

        if (decisionAt - sample.atMs >= QUALIFYING_OUTAGE_MS &&
            latest.elapsedSinceDropMs - sample.elapsedSinceDropMs >= QUALIFYING_OUTAGE_MS
        ) return true
        next = sample
    }
    return false
}
