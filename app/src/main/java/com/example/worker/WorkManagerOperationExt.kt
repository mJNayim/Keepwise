package com.example.worker

import androidx.work.Operation
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.ExecutionException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Suspends without blocking any thread until the WorkManager [Operation] finishes persistence
 * in WorkManager's database, propagating asynchronous [ExecutionException] causes or cancellation.
 */
internal suspend fun Operation.awaitConfirmed(): Operation.State.SUCCESS {
    val future = result
    if (future.isDone) {
        return try {
            future.get()
        } catch (e: ExecutionException) {
            throw (e.cause ?: e)
        }
    }
    return suspendCancellableCoroutine { continuation ->
        future.addListener(
            {
                if (!continuation.isActive) return@addListener
                try {
                    continuation.resume(future.get())
                } catch (e: ExecutionException) {
                    continuation.resumeWithException(e.cause ?: e)
                } catch (t: Throwable) {
                    continuation.resumeWithException(t)
                }
            },
            { runnable -> runnable.run() }
        )
    }
}
