package cc.ptoe.easytier.compose.boot

import cc.ptoe.easytier.compose.data.EasyTierProfile
import cc.ptoe.easytier.compose.data.GlobalSettings
import cc.ptoe.easytier.compose.data.RuntimeState
import cc.ptoe.easytier.compose.data.RuntimeStatus
import cc.ptoe.easytier.compose.data.mergeInto

internal enum class BootStartOutcome {
    COMPLETE,
    RETRY,
    STOP_AND_RETRY,
}

/**
 * Pure decision policy for boot auto-start so selection, active-session guards,
 * and retry/backoff rules stay JVM-testable without Android framework mocks.
 */
internal object BootStartPolicy {
    const val MAX_ATTEMPTS = 5
    const val SETTLE_TIMEOUT_MS = 25_000L
    const val INITIAL_BACKOFF_MS = 15_000L

    fun selectBootProfile(
        profiles: List<EasyTierProfile>,
        selectedProfileId: String?,
        settings: GlobalSettings,
    ): EasyTierProfile? {
        if (profiles.isEmpty()) return null
        val selected = profiles.firstOrNull { it.id == selectedProfileId } ?: profiles.first()
        return selected.takeIf { settings.mergeInto(it).startOnBoot }
    }

    fun shouldSkipBecauseActive(state: RuntimeState): Boolean =
        state in setOf(RuntimeState.STARTING, RuntimeState.RUNNING, RuntimeState.STOPPING)

    fun isSettledSuccess(status: RuntimeStatus, hasConfigServer: Boolean): Boolean =
        status.state == RuntimeState.RUNNING ||
            (hasConfigServer && status.state == RuntimeState.STARTING && status.configServerConnected == true)

    fun evaluate(
        status: RuntimeStatus,
        hasConfigServer: Boolean,
        attempt: Int,
        maxAttempts: Int = MAX_ATTEMPTS,
        nonRetryableError: Boolean = false,
    ): BootStartOutcome {
        if (isSettledSuccess(status, hasConfigServer)) return BootStartOutcome.COMPLETE
        if (nonRetryableError || attempt >= maxAttempts) return BootStartOutcome.COMPLETE
        return when (status.state) {
            RuntimeState.ERROR, RuntimeState.STOPPED -> BootStartOutcome.RETRY
            RuntimeState.STARTING, RuntimeState.STOPPING -> BootStartOutcome.STOP_AND_RETRY
            RuntimeState.RUNNING -> BootStartOutcome.COMPLETE
        }
    }
}
