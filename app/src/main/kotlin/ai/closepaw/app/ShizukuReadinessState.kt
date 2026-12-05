package ai.closepaw.app

internal enum class ShizukuBinderState { UNAVAILABLE, RECEIVED, ATTACHED }

internal data class ShizukuReadinessAssessment(
    val generation: Long,
    val inventory: ShizukuInventory,
    val binderState: ShizukuBinderState,
    val authorized: Boolean?,
    val displayVerified: Boolean,
) {
    val ready: Boolean
        get() = inventory is ShizukuInventory.One &&
            binderState == ShizukuBinderState.ATTACHED && authorized == true && displayVerified
}

/** Tracks observations for the exact Binder instance in a single durable write generation. */
internal class ShizukuReadinessState<B : Any> {
    data class Token<B>(
        val binder: B?,
        val generation: Long,
        val binderEpoch: Long,
    )

    private var active = Token<B>(null, 0, 0)
    private var inventory: ShizukuInventory = ShizukuInventory.Unavailable
    private var authorized: Boolean? = null
    private var displayVerified = false

    @Synchronized
    fun advanceGeneration(generation: Long) {
        if (generation <= active.generation) return
        active = active.copy(generation = generation)
        clearObservations()
    }

    @Synchronized
    fun observeBinder(binder: B?): Boolean {
        if (binder === active.binder) return false
        active = active.copy(binder = binder, binderEpoch = active.binderEpoch + 1)
        clearObservations()
        return true
    }

    @Synchronized
    fun token(): Token<B> = active

    @Synchronized
    fun isCurrent(token: Token<B>, binder: B?): Boolean =
        token === active && binder === active.binder

    @Synchronized
    fun permits(token: Token<B>, binder: B): Boolean =
        isCurrent(token, binder) && assess(binder).ready

    @Synchronized
    fun observe(token: Token<B>, inventory: ShizukuInventory, authorized: Boolean?): Boolean {
        if (token !== active) return false
        val liveAuthorization = authorized.takeIf { token.binder != null }
        if (this.inventory != inventory || liveAuthorization != true) displayVerified = false
        this.inventory = inventory
        this.authorized = liveAuthorization
        return true
    }

    @Synchronized
    fun verifyDisplay(token: Token<B>, inventory: ShizukuInventory.One, verified: Boolean): Boolean {
        if (token !== active || this.inventory != inventory || authorized != true) return false
        displayVerified = verified
        return true
    }

    @Synchronized
    fun assess(binder: B?): ShizukuReadinessAssessment {
        val sameBinder = binder === active.binder
        val currentAuthorization = authorized.takeIf { sameBinder }
        val binderState = when {
            binder == null -> ShizukuBinderState.UNAVAILABLE
            currentAuthorization == null -> ShizukuBinderState.RECEIVED
            else -> ShizukuBinderState.ATTACHED
        }
        return ShizukuReadinessAssessment(
            generation = active.generation,
            inventory = inventory.takeIf { sameBinder } ?: ShizukuInventory.Unavailable,
            binderState = binderState,
            authorized = currentAuthorization,
            displayVerified = sameBinder && binder != null && displayVerified,
        )
    }

    private fun clearObservations() {
        inventory = ShizukuInventory.Unavailable
        authorized = null
        displayVerified = false
    }
}
