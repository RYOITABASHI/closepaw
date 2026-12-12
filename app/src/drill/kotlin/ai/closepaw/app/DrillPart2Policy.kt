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

internal fun DrillPart2Result.recordSample(
    sample: DrillPart2Sample,
    state: DrillPart2State,
    sampledElapsedMs: Long,
    currentBootCount: Int?,
): DrillPart2Result {
    val attached = sample.binderState == ShizukuBinderState.ATTACHED
    val establishesBaseline = attached && state.serverIdentity is ShizukuServerIdentity.Present && pre == null
    val opensDeath = sample.binderState == ShizukuBinderState.UNAVAILABLE && deathStartedAtMs == null
    // Keep the stretch through RECEIVED. Only attachment provides a post-state for recovery.
    return copy(
        pre = if (establishesBaseline) state else pre,
        bootCount = if (establishesBaseline) currentBootCount else bootCount,
        samples = samples + sample,
        lastSampleElapsedMs = sampledElapsedMs,
        sessionBootCount = currentBootCount,
        deathStartedAtMs = when {
            opensDeath -> sample.atMs
            attached -> null
            else -> deathStartedAtMs
        },
        deathStartedElapsedMs = when {
            opensDeath -> sampledElapsedMs
            attached -> null
            else -> deathStartedElapsedMs
        },
        deathPre = when {
            opensDeath -> pre
            attached -> null
            else -> deathPre
        },
        deathPreUnknown = deathPreUnknown || (opensDeath && pre == null),
        closedDeathStretches = if (attached && deathStartedAtMs != null) {
            closedDeathStretches + DrillPart2DeathStretch(deathStartedAtMs, sample.atMs, deathPre)
        } else {
            closedDeathStretches
        },
    )
}

internal fun DrillPart2Result.windowOutcome(): DrillPart2Result {
    if (outcome != null) return this
    if (!observedDeath()) return copy(outcome = DrillPart2Outcome.NO_NATURAL_DEATH_IN_WINDOW)
    return copy(
        outcome = DrillPart2Outcome.DEATH_OBSERVED_UNQUALIFIED,
        reason = when {
            deathPreUnknown -> "pre_unknown"
            deathStartedAtMs != null -> "window_ended_during_death"
            else -> "qualification_not_reached"
        },
    )
}

private fun DrillPart2Result.observedDeath(): Boolean =
    samples.any { it.binderState == ShizukuBinderState.UNAVAILABLE } ||
        priorCycles.any { it.observedDeath() }

internal fun DrillPart2Result.withRecovery(
    post: DrillPart2State,
    evidence: DrillPart2RecoveryEvidence,
    fromMs: Long,
    toMs: Long,
): DrillPart2Result = copy(
    post = post,
    outcome = classifyDrillPart2Path(checkNotNull(pre), post, evidence.reacceptedAtMs, fromMs, toMs),
    reacceptedAtMs = evidence.reacceptedAtMs,
    dispatchCount = evidence.dispatchCount,
)
