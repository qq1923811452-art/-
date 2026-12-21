package com.mistbell.tavern.v3.feature.memory

import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Executes one persisted extraction job at a time.
 *
 * The queue owns retry state; callers provide source reconstruction and the actual pipeline so
 * this coordinator remains deterministic and testable. A callback is guarded against accidental
 * double delivery, and synchronous setup failures are recorded just like asynchronous failures.
 */
class MemoryExtractionQueueRunner(
    private val repository: MemoryExtractionJobRepository,
    private val clockMillis: () -> Long = System::currentTimeMillis,
) {
    sealed interface Result {
        data object Idle : Result

        data class Finished(
            val jobId: String,
            val state: MemoryExtractionJob.State,
        ) : Result

        data class Started(val jobId: String) : Result

        /** Queue-state persistence failed; the caller must stop this worker attempt and retry later. */
        data class PersistenceFailure(val jobId: String) : Result
    }

    /** A source could not be read for a transient reason; leave the job retryable. */
    class RetryableInputException(cause: Throwable? = null) : Exception("Extraction input is temporarily unavailable.", cause)

    sealed interface ExecutionResult {
        data object Success : ExecutionResult

        data class Failure(
            val safeCategory: String = "unknown",
            val permanent: Boolean = false,
            /** When true and the job is about to fail permanently with >1 turns, split it in half first. */
            val bisectMultiTurn: Boolean = false,
        ) : ExecutionResult
    }

    fun recoverInterrupted(): Int = repository.recoverInterrupted(now())

    /**
     * Claims the oldest due job and dispatches it. The source builder must reject missing or
     * incomplete history rather than silently sending a partial batch.
     */
    fun <T> runNext(
        buildInput: (MemoryExtractionJob) -> T,
        execute: (MemoryExtractionJob, T, (ExecutionResult) -> Unit) -> Unit,
        observer: (Result) -> Unit = {},
    ): Result {
        val safeObserver: (Result) -> Unit = { result -> runCatching { observer(result) } }
        val job = repository.claimDue(now()) ?: return Result.Idle.also(safeObserver)
        val finished = AtomicBoolean(false)
        // Inline callbacks can finish before runNext returns; asynchronous callbacks still return Started.
        val synchronousResult = AtomicReference<Result?>(null)

        fun finish(result: ExecutionResult) {
            if (!finished.compareAndSet(false, true)) return
            val currentTime = runCatching(::now).getOrElse { job.createdAtEpochMillis }
            val terminal: Result =
                try {
                    val transitioned =
                        when (result) {
                            ExecutionResult.Success -> repository.complete(job)
                            is ExecutionResult.Failure ->
                                repository.fail(
                                    claim = job,
                                    now = currentTime,
                                    safeError = result.safeCategory,
                                    permanent = result.permanent,
                                    bisectMultiTurn = result.bisectMultiTurn,
                                )
                        }
                    val current = repository.list().firstOrNull { it.id == job.id }
                    val state =
                        when {
                            current != null -> current.state
                            // Parent job was replaced by two PENDING bisected child jobs.
                            transitioned && result is ExecutionResult.Failure && result.bisectMultiTurn ->
                                MemoryExtractionJob.State.PENDING
                            else -> MemoryExtractionJob.State.PERMANENT_FAILURE
                        }
                    Result.Finished(job.id, state)
                } catch (_: Exception) {
                    // Do not claim success when the durable state transition failed. The job may
                    // remain RUNNING; the next worker invocation recovers it to RETRY_WAIT.
                    Result.PersistenceFailure(job.id)
                }
            synchronousResult.set(terminal)
            safeObserver(terminal)
        }

        val input =
            try {
                buildInput(job)
            } catch (cancelled: CancellationException) {
                finish(ExecutionResult.Failure(safeCategory = "cancelled"))
                throw cancelled
            } catch (retryable: RetryableInputException) {
                finish(ExecutionResult.Failure(safeCategory = "source_unavailable", permanent = false))
                return synchronousResult.get() ?: Result.Started(job.id)
            } catch (_: Exception) {
                finish(ExecutionResult.Failure(permanent = true, bisectMultiTurn = true))
                return synchronousResult.get() ?: Result.Started(job.id)
            }

        try {
            execute(job, input, ::finish)
        } catch (cancelled: CancellationException) {
            finish(ExecutionResult.Failure(safeCategory = "cancelled"))
            throw cancelled
        } catch (_: Exception) {
            finish(ExecutionResult.Failure())
        }
        return synchronousResult.get() ?: Result.Started(job.id)
    }

    private fun now(): Long = clockMillis().also { require(it >= 0L) }
}

/** Classifies provider failures without exposing response bodies or credentials to durable queue state. */
internal object MemoryExtractionFailurePolicy {
    private val retryableClientStatuses = setOf(408, 409, 425, 429)

    @Suppress("CyclomaticComplexMethod")
    fun classify(
        safeMessage: String,
        httpStatus: Int?,
    ): MemoryExtractionQueueRunner.ExecutionResult.Failure {
        val category =
            when {
                httpStatus == 429 -> "rate_limit"
                httpStatus != null && httpStatus in 500..599 -> "server"
                httpStatus != null && httpStatus in 400..499 -> "client"
                safeMessage.contains("timed out", ignoreCase = true) -> "timeout"
                safeMessage == "Memory extraction was cancelled." -> "cancelled"
                safeMessage.contains("truncated", ignoreCase = true) -> "truncated"
                safeMessage.contains("failed validation", ignoreCase = true) ||
                    safeMessage.contains("empty or too large", ignoreCase = true) ||
                    safeMessage.contains("could not be processed", ignoreCase = true) ||
                    safeMessage.contains("returned an error", ignoreCase = true) -> "response"
                else -> "network"
            }
        // Deterministic response-format failures bisect multi-turn batches so a single poison turn
        // is isolated without sacrificing sibling turns; single-turn response failures terminate
        // immediately instead of spinning 5x at temperature=0.1.
        // Truncated responses stay retryable (and bisect before permanent failure) because model
        // load, streaming recovery, or splitting the batch frequently resolves them.
        val permanent =
            (
                httpStatus != null &&
                    httpStatus in 400..499 &&
                    httpStatus !in retryableClientStatuses
            ) || category == "response"
        val bisectMultiTurn = category == "response" || category == "truncated"
        return MemoryExtractionQueueRunner.ExecutionResult.Failure(
            safeCategory = category,
            permanent = permanent,
            bisectMultiTurn = bisectMultiTurn,
        )
    }
}
