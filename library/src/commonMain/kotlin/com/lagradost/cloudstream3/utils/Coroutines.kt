@file:Suppress("UNUSED")

package com.lagradost.cloudstream3.utils

import com.lagradost.cloudstream3.mvvm.logError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

expect val workerDispatcher: CoroutineDispatcher

expect fun runOnMainThreadNative(work: () -> Unit)

object Coroutines {
    fun <T> T.main(work: suspend (T) -> Unit): Job {
        val value = this
        return CoroutineScope(Dispatchers.Main).launch {
            work(value)
        }
    }

    fun <T> T.ioSafe(work: suspend (CoroutineScope.(T) -> Unit)): Job {
        val value = this
        return CoroutineScope(workerDispatcher).launch {
            try {
                work(value)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                logError(e)
            }
        }
    }

    suspend fun <T, V> T.ioWork(work: suspend (CoroutineScope.(T) -> V)): V {
        val value = this
        return withContext(workerDispatcher) {
            work(value)
        }
    }

    suspend fun <T, V> T.ioWorkSafe(work: suspend (CoroutineScope.(T) -> V)): V? {
        val value = this
        return withContext(workerDispatcher) {
            try {
                work(value)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                logError(e)
                null
            }
        }
    }

    suspend fun <T, V> T.mainWork(work: suspend (CoroutineScope.(T) -> V)): V {
        val value = this
        return withContext(Dispatchers.Main) {
            work(value)
        }
    }

    fun runOnMainThread(work: () -> Unit) {
        runOnMainThreadNative(work)
    }

    fun <T> threadSafeListOf(vararg items: T): MutableList<T> = atomicListOf(*items)

    fun <T> atomicListOf(vararg items: T): AtomicMutableList<T> =
        AtomicMutableList(items.toMutableList())
}
