package info.mx.core.ops

import androidx.test.espresso.idling.CountingIdlingResource


object ImportIdlingResource {

    private const val RESOURCE = "IMPORT"

    val countingIdlingResource = CountingIdlingResource(RESOURCE)
    val diagnostics = SyncDiagnostics()

    fun increment() {
        countingIdlingResource.increment()
    }

    fun decrement() {
        if (!countingIdlingResource.isIdleNow) {
            countingIdlingResource.decrement()
        }
    }

    class SyncDiagnostics {
        @Volatile
        var phase: String = "sync operation has not started"
            private set

        @Volatile
        var firstError: String? = null
            private set

        @Synchronized
        fun start() {
            firstError = null
            phase = "starting sync"
        }

        @Synchronized
        fun updatePhase(value: String) {
            phase = value
        }

        @Synchronized
        fun recordError(error: Exception) {
            if (firstError == null) {
                firstError = "$phase: ${describe(error)}"
            }
        }

        @Synchronized
        fun fail(error: Exception) {
            recordError(error)
            phase = "failed during $phase: ${describe(error)}"
        }

        private fun describe(error: Exception): String =
            "${error.javaClass.simpleName}: ${error.message ?: "(no message)"}"
    }
}
