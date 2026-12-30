/*
 * Copyright 2025-2026 @NightMean (https://github.com/NightMean)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.ollitert.llm.server.service.inference

import com.ollitert.llm.server.data.prefs.INFERENCE_START_LIMIT_MS
import com.ollitert.llm.server.service.*
import com.ollitert.llm.server.service.http.*
import com.ollitert.llm.server.service.inference.*
import com.ollitert.llm.server.service.http.*

import com.ollitert.llm.server.diagnostics.Log
import com.ollitert.llm.server.diagnostics.recordHang
import com.ollitert.llm.server.diagnostics.recordInferenceFailure
import com.ollitert.llm.server.data.prefs.BLOCKING_TIMEOUT_SECONDS
import com.ollitert.llm.server.data.prefs.STREAMING_TIMEOUT_SECONDS
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import com.ollitert.llm.server.data.model.ErrorKind
import com.ollitert.llm.server.service.thermal.ThermalSnapshot
import com.ollitert.llm.server.service.thermal.refusalMessage
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

data class InferenceResult(
  val output: String?,
  val thinking: String?,
  val error: String?,
  val totalMs: Long,
  val ttfbMs: Long,
  /** Text and thinking pieces from the runtime. Normally one piece is one token. */
  val generatedChunks: Int = 0,
  /** Partial text/thinking accumulated before cancellation, when available. */
  val partialOutput: String? = null,
  val errorKind: ErrorKind? = null,
)

typealias InferenceFn = (
  prompt: String,
  onPartial: (partial: String, done: Boolean, thought: String?) -> Unit,
  onError: (message: String) -> Unit,
) -> Unit

private const val TAG = "OlliteRT.Gateway"

/**
 * Upper bound on the post-cancellation settlement wait in [InferenceGateway.execute].
 * The client is already gone at that point; if a hung native `cancelProcess()` keeps
 * settlement pending beyond this, the caller returns a terminal error instead of
 * blocking its coroutine (and the inference lock queue behind it) forever.
 */
private const val POST_CANCEL_SETTLEMENT_TIMEOUT_MS = 10_000L

private fun reportGatewayFailure(
  onCaughtThrowable: ((Throwable) -> Unit)?,
  message: String,
  throwable: Throwable,
) {
  try {
    onCaughtThrowable?.invoke(throwable)
  } catch (reportingFailure: Throwable) {
    // Diagnostics must not interrupt native cancellation, recovery, or final cleanup.
    Log.w(TAG, "Throwable reporter failed while handling: $message", reportingFailure)
  }
  Log.w(TAG, message, throwable)
  recordInferenceFailure("request", message, throwable)
}

object InferenceGateway {

  private val cancellationSettlementMonitor =
    ScheduledThreadPoolExecutor(1) { task ->
      Thread(task, "OlliteRT-CancelSettlement").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }

  internal sealed interface CancellationReason {
    data object CALLER : CancellationReason
    data object EXTERNAL : CancellationReason
    data class Thermal(val snapshot: ThermalSnapshot) : CancellationReason
  }

  internal interface InferenceControl {
    /** Returns true only when this signal chose the request's terminal outcome. */
    fun cancel(reason: CancellationReason): Boolean

    /** Ends a protocol-level response successfully while stopping native generation. */
    fun stopSuccessfully(): Boolean
  }

  private sealed interface ExecutionOutcome {
    data object Success : ExecutionOutcome
    data object Stopped : ExecutionOutcome
    data object Timeout : ExecutionOutcome
    data class Cancelled(val reason: CancellationReason) : ExecutionOutcome
    data class Error(val message: String) : ExecutionOutcome
  }

  private enum class ExecutionPhase {
    QUEUED,
    PREPARING,
    RUNNING,
    SETTLING,
    FINISHED,
  }

  /**
   * Owns native-dispatch and terminal-state decisions for one request.
   *
   * There is no lock: a cancellation can come from the main thread, and it must not wait for
   * a runtime that hangs in a native call. The first [outcome] wins. After [beginPreparation],
   * only the inference thread changes the phase, and it starts the native cancellation itself.
   */
  private class RequestExecution(
    private val cancelNative: () -> Unit,
    private val onCancelledInQueue: () -> Unit,
    private val onNativeCancellationStarting: (RequestExecution) -> Unit,
  ) : InferenceControl {
    private val terminalSignal = CountDownLatch(1)
    private val settledSignal = CountDownLatch(1)
    private val phase = AtomicReference(ExecutionPhase.QUEUED)
    private val outcome = AtomicReference<ExecutionOutcome?>(null)
    private var nativeDispatched = false
    private var nativeCancellationStarted = false

    override fun cancel(reason: CancellationReason): Boolean {
      val accepted = complete(ExecutionOutcome.Cancelled(reason))
      // Nothing to settle for a request that still waits in the queue.
      if (accepted && phase.compareAndSet(ExecutionPhase.QUEUED, ExecutionPhase.FINISHED)) {
        onCancelledInQueue()
        settledSignal.countDown()
      }
      return accepted
    }

    override fun stopSuccessfully(): Boolean = complete(ExecutionOutcome.Stopped)

    fun beginPreparation(): Boolean =
      phase.compareAndSet(ExecutionPhase.QUEUED, ExecutionPhase.PREPARING)

    /** Does not start the runtime when the request already has an outcome. */
    fun dispatch(startNative: () -> Unit) {
      if (outcome.get() != null) return
      nativeDispatched = true
      phase.set(ExecutionPhase.RUNNING)
      startNative()
    }

    fun complete(candidate: ExecutionOutcome): Boolean {
      if (!outcome.compareAndSet(null, candidate)) return false
      terminalSignal.countDown()
      return true
    }

    fun awaitTerminal(timeoutSeconds: Long): ExecutionOutcome {
      if (!terminalSignal.await(timeoutSeconds, TimeUnit.SECONDS)) {
        if (complete(ExecutionOutcome.Timeout)) recordHang("timeout", "The model did not finish its answer in $timeoutSeconds seconds")
      }
      return requireNotNull(outcome.get())
    }

    fun settle(
      recover: (afterError: Boolean) -> Unit,
      finish: () -> Unit,
      onFailure: (Throwable) -> Unit,
    ) {
      val terminal = requireNotNull(outcome.get())
      phase.set(ExecutionPhase.SETTLING)
      if (terminal.requiresNativeCancellation() && nativeDispatched && !nativeCancellationStarted) {
        nativeCancellationStarted = true
        onNativeCancellationStarting(this)
        try {
          cancelNative()
        } catch (t: Throwable) {
          onFailure(t)
        }
      }
      if (terminal.requiresRecovery() && nativeDispatched) {
        try {
          recover(terminal is ExecutionOutcome.Error)
        } catch (t: Throwable) {
          onFailure(t)
        }
      }
      try {
        finish()
      } catch (t: Throwable) {
        onFailure(t)
      } finally {
        phase.set(ExecutionPhase.FINISHED)
        settledSignal.countDown()
      }
    }

    fun awaitAnswer(isWarmup: Boolean) {
      terminalSignal.await()
      // Clients need the cancellation immediately. Warmup owns an unpublished engine:
      // only settlement can release it to the loader, even if the watchdog quarantines
      // the runtime. A replacement load already has a bounded wait for this load job.
      if (isWarmup || outcome.get() !is ExecutionOutcome.Cancelled) settledSignal.await()
    }

    /** Timed variant — returns false when settlement did not finish within [timeoutMs]. */
    fun awaitSettlement(timeoutMs: Long): Boolean =
      settledSignal.await(timeoutMs, TimeUnit.MILLISECONDS)

    fun isSettled(): Boolean = settledSignal.count == 0L

    fun acceptsCallbacks(): Boolean = outcome.get() == null

    private fun ExecutionOutcome.requiresNativeCancellation(): Boolean =
      this !is ExecutionOutcome.Success

    private fun ExecutionOutcome.requiresRecovery(): Boolean =
      this !is ExecutionOutcome.Success
  }

  /**
   * Fires inference on [executor] and delivers tokens via [onToken] as they arrive.
   * Returns immediately; the caller receives the stream via [onToken]/[onError] callbacks.
   * [onToken] is called with (partial, done, thought) for each token and (*, true, *) once when done.
   * [onError] is called instead of [onToken] if inference fails.
   *
   * @param onCaughtThrowable Optional callback invoked with the full [Throwable] when an
   *   exception is caught during inference. Used by [ServerService] to emit verbose debug
   *   stack traces when debug mode is enabled. The gateway itself only forwards [Throwable.message]
   *   via [onError] — this callback preserves the full stack trace for diagnostics.
   */

  internal fun executeStreaming(
    prompt: String,
    timeoutSeconds: Long = STREAMING_TIMEOUT_SECONDS,
    executor: Executor,
    inferenceLock: Any,
    resetConversation: () -> Unit,
    runInference: InferenceFn,
    cancelInference: () -> Unit,
    recoverConversation: (afterError: Boolean) -> Unit = { resetConversation() },
    onToken: (partial: String, done: Boolean, thought: String?) -> Unit,
    onError: (error: String) -> Unit,
    onThermalPause: (ThermalSnapshot) -> Unit = { onError(it.refusalMessage()) },
    onInferenceFinished: () -> Unit = {},
    onCaughtThrowable: ((Throwable) -> Unit)? = null,
    onExecutionReady: ((InferenceControl) -> Unit)? = null,
    runtimeHealth: InferenceRuntimeHealth = InferenceRuntimeHealth(),
    postCancelSettlementTimeoutMs: Long = POST_CANCEL_SETTLEMENT_TIMEOUT_MS,
    startLimitMs: Long = INFERENCE_START_LIMIT_MS,
  ) {
    val runtimeOwner = Any()
    if (!runtimeHealth.tryAdmit(runtimeOwner)) {
      onError(INFERENCE_RUNTIME_QUARANTINED_ERROR)
      return
    }
    val execution = RequestExecution(
      cancelNative = cancelInference,
      onCancelledInQueue = { runtimeHealth.markSettled(runtimeOwner) },
      onNativeCancellationStarting = { pendingExecution ->
        monitorSettlement(
          pendingExecution, runtimeHealth, runtimeOwner, postCancelSettlementTimeoutMs, "cancellation",
        )
      },
    )
    val refusal = runtimeHealth.thermalGuard.admit(runtimeOwner) { snapshot ->
      // The writer must also hear about queued work, even if an earlier native call hangs.
      if (execution.cancel(CancellationReason.Thermal(snapshot))) {
        try {
          onThermalPause(snapshot)
        } catch (t: Throwable) {
          reportGatewayFailure(onCaughtThrowable, "Thermal cancellation callback failed", t)
        }
      }
    }
    if (refusal != null) {
      runtimeHealth.markSettled(runtimeOwner)
      onThermalPause(refusal)
      return
    }
    onExecutionReady?.invoke(execution)
    try {
      executor.execute {
        synchronized(inferenceLock) {
          if (!execution.beginPreparation()) return@synchronized
          val startMonitor = monitorSettlement(execution, runtimeHealth, runtimeOwner, startLimitMs, "start")
          val terminal = try {
            resetConversation()
            execution.dispatch {
              runInference(
                prompt,
                { partial, done, thought ->
                  if (done) {
                    if (execution.complete(ExecutionOutcome.Success)) {
                      onToken(partial, true, thought)
                    }
                  } else if (execution.acceptsCallbacks()) {
                    onToken(partial, false, thought)
                  }
                },
                { message -> execution.complete(ExecutionOutcome.Error(message)) },
              )
            }
            startMonitor.cancel(false)
            execution.awaitTerminal(timeoutSeconds)
          } catch (t: Throwable) {
            if (t is OutOfMemoryError) System.gc()
            reportGatewayFailure(onCaughtThrowable, "Streaming inference failed", t)
            execution.complete(ExecutionOutcome.Error(t.message ?: "unknown_error"))
            execution.awaitTerminal(0)
          }
          try {
            when (terminal) {
              ExecutionOutcome.Success -> Unit
              ExecutionOutcome.Stopped -> Unit
              ExecutionOutcome.Timeout -> onError("timeout")
              is ExecutionOutcome.Cancelled -> when (terminal.reason) {
                CancellationReason.CALLER -> onError("client_disconnected")
                CancellationReason.EXTERNAL -> onError("cancelled")
                is CancellationReason.Thermal -> Unit // Already delivered by the listener.
              }
              is ExecutionOutcome.Error -> onError(terminal.message)
            }
          } catch (t: Throwable) {
            reportGatewayFailure(onCaughtThrowable, "Streaming terminal callback failed", t)
          } finally {
            execution.settle(
              recover = recoverConversation,
              finish = onInferenceFinished,
              onFailure = { t ->
                reportGatewayFailure(onCaughtThrowable, "Streaming settlement step failed", t)
              },
            )
            startMonitor.cancel(false)
            runtimeHealth.markSettled(runtimeOwner)
          }
        }
      }
    } catch (t: Throwable) {
      reportGatewayFailure(onCaughtThrowable, "Streaming executor rejected inference", t)
      val rejected = execution.complete(ExecutionOutcome.Error("executor_rejected"))
      try {
        if (rejected) onError("executor_rejected")
      } catch (callbackFailure: Throwable) {
        reportGatewayFailure(onCaughtThrowable, "Streaming rejection callback failed", callbackFailure)
      } finally {
        execution.settle(
          recover = recoverConversation,
          finish = onInferenceFinished,
          onFailure = { failure ->
            reportGatewayFailure(onCaughtThrowable, "Streaming rejection settlement failed", failure)
          },
        )
        runtimeHealth.markSettled(runtimeOwner)
      }
    }
  }

  /**
   * @param onCaughtThrowable Optional callback invoked with the full [Throwable] when an
   *   exception is caught during inference. See [executeStreaming] for details.
   */
  internal suspend fun execute(
    prompt: String,
    timeoutSeconds: Long = BLOCKING_TIMEOUT_SECONDS,
    executor: Executor,
    inferenceLock: Any,
    resetConversation: () -> Unit,
    runInference: InferenceFn,
    cancelInference: () -> Unit,
    recoverConversation: (afterError: Boolean) -> Unit = { resetConversation() },
    onInferenceFinished: () -> Unit = {},
    elapsedMs: () -> Long,
    onCaughtThrowable: ((Throwable) -> Unit)? = null,
    onExecutionReady: ((InferenceControl) -> Unit)? = null,
    runtimeHealth: InferenceRuntimeHealth = InferenceRuntimeHealth(),
    postCancelSettlementTimeoutMs: Long = POST_CANCEL_SETTLEMENT_TIMEOUT_MS,
    startLimitMs: Long = INFERENCE_START_LIMIT_MS,
    isWarmup: Boolean = false,
  ): InferenceResult {
    val bufferLock = Any()
    val sb = StringBuilder()
    val thinkingSb = StringBuilder()
    val startMs = elapsedMs()
    var firstTokenMs: Long? = null
    var generatedChunks = 0
    val runtimeOwner = Any()
    if (!runtimeHealth.tryAdmit(runtimeOwner)) {
      return InferenceResult(
        output = null,
        thinking = null,
        error = INFERENCE_RUNTIME_QUARANTINED_ERROR,
        totalMs = elapsedMs() - startMs,
        ttfbMs = -1,
      )
    }
    val execution = RequestExecution(
      cancelNative = cancelInference,
      onCancelledInQueue = { runtimeHealth.markSettled(runtimeOwner) },
      onNativeCancellationStarting = { pendingExecution ->
        monitorSettlement(
          pendingExecution, runtimeHealth, runtimeOwner, postCancelSettlementTimeoutMs, "cancellation",
        )
      },
    )
    val refusal = runtimeHealth.thermalGuard.admit(runtimeOwner) { snapshot ->
      execution.cancel(CancellationReason.Thermal(snapshot))
    }
    if (refusal != null) {
      runtimeHealth.markSettled(runtimeOwner)
      return InferenceResult(
        output = null,
        thinking = null,
        error = refusal.refusalMessage(),
        errorKind = ErrorKind.THERMAL,
        totalMs = elapsedMs() - startMs,
        ttfbMs = -1,
      )
    }
    onExecutionReady?.invoke(execution)

    try {
      executor.execute {
        synchronized(inferenceLock) {
          if (!execution.beginPreparation()) return@synchronized
          val startMonitor = monitorSettlement(execution, runtimeHealth, runtimeOwner, startLimitMs, "start")
          try {
            resetConversation()
            execution.dispatch {
              runInference(
                prompt,
                { partial, done, thought ->
                  fun recordChunk() {
                    synchronized(bufferLock) {
                      if (partial.isNotEmpty() || !thought.isNullOrEmpty()) {
                        generatedChunks++
                        if (firstTokenMs == null) {
                          firstTokenMs = elapsedMs() - startMs
                        }
                      }
                      if (partial.isNotEmpty()) sb.append(partial)
                      if (!thought.isNullOrEmpty()) thinkingSb.append(thought)
                    }
                  }
                  if (done) {
                    if (execution.acceptsCallbacks()) recordChunk()
                    execution.complete(ExecutionOutcome.Success)
                  } else if (execution.acceptsCallbacks()) {
                    recordChunk()
                  }
                },
                { message -> execution.complete(ExecutionOutcome.Error(message)) },
              )
            }
            startMonitor.cancel(false)
            execution.awaitTerminal(timeoutSeconds)
          } catch (t: Throwable) {
            if (t is OutOfMemoryError) System.gc()
            reportGatewayFailure(onCaughtThrowable, "Blocking inference failed", t)
            execution.complete(ExecutionOutcome.Error(t.message ?: "unknown_error"))
          } finally {
            execution.settle(
              recover = recoverConversation,
              finish = onInferenceFinished,
              onFailure = { t ->
                reportGatewayFailure(onCaughtThrowable, "Inference settlement step failed", t)
              },
            )
            startMonitor.cancel(false)
            runtimeHealth.markSettled(runtimeOwner)
          }
        }
      }
    } catch (t: Throwable) {
      reportGatewayFailure(onCaughtThrowable, "Blocking executor rejected inference", t)
      execution.complete(ExecutionOutcome.Error("executor_rejected"))
      execution.settle(
        recover = recoverConversation,
        finish = onInferenceFinished,
        onFailure = { failure ->
          reportGatewayFailure(onCaughtThrowable, "Blocking rejection settlement failed", failure)
        },
      )
      runtimeHealth.markSettled(runtimeOwner)
    }

    try {
      withContext(Dispatchers.IO) {
        runInterruptible { execution.awaitAnswer(isWarmup) }
      }
    } catch (_: InterruptedException) {
      execution.cancel(CancellationReason.CALLER)
      awaitPostCancelSettlement(execution, postCancelSettlementTimeoutMs)
    } catch (_: CancellationException) {
      execution.cancel(CancellationReason.CALLER)
      // Deliberately not a suspend call: the coroutine is already cancelled here,
      // so any withContext/suspend entry would rethrow CancellationException and
      // skip the settlement wait entirely.
      awaitPostCancelSettlement(execution, postCancelSettlementTimeoutMs)
    }
    if (execution.isSettled()) runtimeHealth.markSettled(runtimeOwner)
    val totalMs = elapsedMs() - startMs
    val outcome = execution.awaitTerminal(0)
    var capturedOutput = ""
    var capturedThinking: String? = null
    var capturedFirstTokenMs: Long? = null
    var capturedChunks = 0
    synchronized(bufferLock) {
      capturedOutput = sb.toString()
      capturedThinking = thinkingSb.toString().takeIf { it.isNotEmpty() }
      capturedFirstTokenMs = firstTokenMs
      capturedChunks = generatedChunks
    }
    val finalError = when (outcome) {
      ExecutionOutcome.Success -> null
      ExecutionOutcome.Stopped -> null
      ExecutionOutcome.Timeout -> "timeout"
      is ExecutionOutcome.Cancelled -> when (outcome.reason) {
        CancellationReason.CALLER -> "client_disconnected"
        CancellationReason.EXTERNAL -> "cancelled"
        is CancellationReason.Thermal -> outcome.reason.snapshot.refusalMessage()
      }
      is ExecutionOutcome.Error -> outcome.message
    }
    val partialOnCancel = if (
      outcome is ExecutionOutcome.Cancelled &&
      (capturedOutput.isNotEmpty() || !capturedThinking.isNullOrEmpty())
    ) {
      buildString {
        if (!capturedThinking.isNullOrEmpty()) {
          append("<think>"); append(capturedThinking); append("</think>")
        }
        append(capturedOutput)
      }
    } else {
      null
    }
    // On error, discard all accumulated tokens — SDK errors may leave the output buffer
    // in a corrupted/incomplete state. Cancelled runs keep a separate partialOutput so
    // the "keep partial response" logging setting works for blocking requests too.
    return InferenceResult(
      output = if (finalError != null) null else capturedOutput,
      thinking = if (finalError != null) null else capturedThinking,
      error = finalError,
      errorKind = if (outcome is ExecutionOutcome.Cancelled && outcome.reason is CancellationReason.Thermal)
        ErrorKind.THERMAL else null,
      totalMs = totalMs,
      ttfbMs = capturedFirstTokenMs ?: -1,
      generatedChunks = capturedChunks,
      partialOutput = partialOnCancel,
    )
  }

  /**
   * Bounded settlement wait for the post-cancellation path. Without the bound, a
   * native `cancelProcess()` that never returns would pin this coroutine — and
   * every queued request behind the inference lock — indefinitely, even though
   * the client has already disconnected. On timeout we proceed with the already
   * recorded Cancelled outcome; late settlement is harmless because terminal
   * arbitration in [RequestExecution] ignores it. The timeout alone does not mean that the
   * runtime hangs, because it can load a model again. [monitorSettlement] decides that.
   *
   * Blocking (non-suspending) by design: both call sites run inside a catch block
   * of an already-cancelled coroutine, where suspend calls throw on entry.
   */
  private fun awaitPostCancelSettlement(
    execution: RequestExecution,
    timeoutMs: Long,
  ) {
    if (!execution.awaitSettlement(timeoutMs)) {
      Log.w(TAG, "The runtime still works on a request whose client left ${timeoutMs}ms ago")
    }
  }

  /** Blocks new requests when [step] takes longer than [timeoutMs], until the request settles. */
  private fun monitorSettlement(
    execution: RequestExecution,
    runtimeHealth: InferenceRuntimeHealth,
    runtimeOwner: Any,
    timeoutMs: Long,
    step: String,
  ): ScheduledFuture<*> = cancellationSettlementMonitor.schedule(
    {
      if (!execution.isSettled() && runtimeHealth.quarantine(runtimeOwner)) {
        Log.w(TAG, "Inference runtime quarantined after native $step exceeded ${timeoutMs}ms")
        recordHang("hang", "The model runtime did not return from the $step in $timeoutMs ms")
      }
    },
    timeoutMs,
    TimeUnit.MILLISECONDS,
  )
}
