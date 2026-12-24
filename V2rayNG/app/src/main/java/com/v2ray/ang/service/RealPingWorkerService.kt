package com.v2ray.ang.service

import android.content.Context
import com.v2ray.ang.core.CoreConfigManager
import com.v2ray.ang.core.CoreNativeManager
import com.v2ray.ang.dto.RealPingEvent
import com.v2ray.ang.handler.SettingsManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Worker that runs a batch of real-ping tests independently.
 * Each batch owns its own CoroutineScope/dispatcher and can be cancelled separately.
 */
class RealPingWorkerService(
    private val context: Context,
    private val guids: List<String>,
    private val onEvent: (RealPingEvent) -> Unit = {}
) {
    private val job = SupervisorJob()
    private val concurrency = SettingsManager.getRealPingConcurrency()
    private val dispatcher = Executors.newFixedThreadPool(concurrency).asCoroutineDispatcher()
    private val scope = CoroutineScope(job + dispatcher + CoroutineName("RealPingBatchWorker"))

    private val completedCount = AtomicInteger(0)
    private val totalCount = guids.size
    private val quickTestReadyLock = Any()
    private var successfulQuickTests = 0
    private var bestQuickTestGuid: String? = null
    private var bestQuickTestDelay = Long.MAX_VALUE
    private var quickTestReadySent = false
    private val quickTestReadyThreshold = 8

    fun start() {
        val jobs = guids.map { guid ->
            scope.launch {
                try {
                    val result = startRealPing(guid)
                    onEvent(RealPingEvent.Result(guid, result))
                    if (result > 0L) {
                        val readyEvent = synchronized(quickTestReadyLock) {
                            successfulQuickTests++
                            if (result < bestQuickTestDelay) {
                                bestQuickTestDelay = result
                                bestQuickTestGuid = guid
                            }
                            if (!quickTestReadySent && successfulQuickTests >= quickTestReadyThreshold) {
                                quickTestReadySent = true
                                bestQuickTestGuid?.let { RealPingEvent.QuickTestReady(it, bestQuickTestDelay) }
                            } else null
                        }
                        if (readyEvent != null) onEvent(readyEvent)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // A single malformed or unreachable profile must not stop the batch.
                } finally {
                    val completed = completedCount.incrementAndGet()
                    onEvent(RealPingEvent.Progress("$completed / $totalCount"))
                }
            }
        }

        scope.launch {
            try {
                joinAll(*jobs.toTypedArray())
                onEvent(RealPingEvent.Finish("0"))
            } catch (_: CancellationException) {
                onEvent(RealPingEvent.Finish("-1"))
            } finally {
                close()
            }
        }
    }

    fun cancel() {
        job.cancel()
    }

    private fun close() {
        try {
            dispatcher.close()
        } catch (_: Throwable) {
            // ignore
        }
    }

    private fun startRealPing(guid: String): Long {
        val retFailure = -1L
        val configResult = CoreConfigManager.getV2rayConfig4Speedtest(context, guid)
        if (!configResult.status) {
            return retFailure
        }
        return CoreNativeManager.measureOutboundDelay(configResult.content, SettingsManager.getDelayTestUrl())
    }
}
