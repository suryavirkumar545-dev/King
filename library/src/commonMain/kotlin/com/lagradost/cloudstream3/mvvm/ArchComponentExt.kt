@file:Suppress("UNUSED")

package com.lagradost.cloudstream3.mvvm

import com.lagradost.api.Log
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.utils.AppDebug
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.io.PrintWriter
import java.io.StringWriter
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

sealed class Resource<out T> {
    data class Success<out T>(val value: T) : Resource<T>()
    data class Failure(
        val isNetworkError: Boolean,
        val errorCode: Int?,
        val errorResponse: Any?,
        val errorString: String,
    ) : Resource<Nothing>() {
        constructor(isNetworkError: Boolean, errorString: String) : this(
            isNetworkError = isNetworkError,
            errorCode = null,
            errorResponse = null,
            errorString = errorString
        )
    }

    data class Loading(val url: String? = null) : Resource<Nothing>()

    companion object {
        fun <T> fromResult(result: Result<T>): Resource<T> {
            return result.fold(
                onSuccess = { Success(it) },
                onFailure = { throwableToResource(it) }
            )
        }
    }
}

fun logError(throwable: Throwable) {
    Log.e("Safe", "-------------------------------------------------------------------")
    Log.e("Safe", "safeApiCall: ${throwable.localizedMessage ?: throwable.message}")
    throwable.printStackTrace()
    Log.e("Safe", "-------------------------------------------------------------------")
}

fun debugException(lazyMessage: () -> String) {
    if (AppDebug.isDebug) {
        Log.e("DebugException", lazyMessage())
    }
}

fun debugWarning(lazyMessage: () -> String) {
    if (AppDebug.isDebug) {
        Log.w("DebugWarning", lazyMessage())
    }
}

fun debugWarning(assert: () -> Boolean, lazyMessage: () -> String = { "Warning" }) {
    if (AppDebug.isDebug && assert()) {
        Log.w("DebugWarning", lazyMessage())
    }
}

fun debugPrint(lazyMessage: () -> String) {
    if (AppDebug.isDebug) {
        Log.d("DebugPrint", lazyMessage())
    }
}

fun debugAssert(assert: () -> Boolean, lazyMessage: () -> String = { "Assertion failed" }) {
    if (AppDebug.isDebug && assert()) {
        Log.e("DebugAssert", lazyMessage())
    }
}

fun Throwable.getAllMessages(): String {
    val messages = mutableListOf<String>()
    var current: Throwable? = this
    val visited = HashSet<Throwable>()
    while (current != null && visited.add(current)) {
        val msg = current.message?.takeIf { it.isNotBlank() } ?: current::class.simpleName
        if (!msg.isNullOrBlank()) messages.add(msg)
        current = current.cause
    }
    return messages.joinToString("\n")
}

fun Throwable.getStackTracePretty(showMessage: Boolean = true): String {
    val full = runCatching {
        val sw = StringWriter()
        this.printStackTrace(PrintWriter(sw))
        sw.toString()
    }.getOrDefault(this.toString())
    return if (showMessage) full else full.lines().drop(1).joinToString("\n")
}

fun <T> safe(apiCall: () -> T): T? {
    return try {
        apiCall.invoke()
    } catch (throwable: Throwable) {
        if (throwable is CancellationException) throw throwable
        logError(throwable)
        null
    }
}

suspend fun <T> safeAsync(apiCall: suspend () -> T): T? {
    return try {
        apiCall.invoke()
    } catch (throwable: Throwable) {
        if (throwable is CancellationException) throw throwable
        logError(throwable)
        null
    }
}

fun CoroutineScope.launchSafe(
    context: CoroutineContext = EmptyCoroutineContext,
    start: CoroutineStart = CoroutineStart.DEFAULT,
    block: suspend CoroutineScope.() -> Unit
): Job {
    return this.launch(context, start) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (throwable: Throwable) {
            logError(throwable)
        }
    }
}

fun throwAbleToResource(throwable: Throwable): Resource.Failure = throwableToResource(throwable)

fun throwableToResource(throwable: Throwable): Resource.Failure {
    logError(throwable)
    val stackTraceMsg = runCatching {
        val sw = StringWriter()
        throwable.printStackTrace(PrintWriter(sw))
        sw.toString()
    }.getOrDefault(throwable.message ?: throwable.toString())

    val isNetwork = throwable is UnknownHostException ||
        throwable is SocketTimeoutException ||
        throwable is SSLHandshakeException

    val msg = when (throwable) {
        is ErrorLoadingException -> throwable.message ?: "Error loading content"
        is UnknownHostException -> "Connection error: ${throwable.message}"
        is SocketTimeoutException -> "Connection timed out: ${throwable.message}"
        else -> throwable.message ?: stackTraceMsg
    }
    return Resource.Failure(isNetwork, null, null, msg)
}

suspend fun <T> safeApiCall(apiCall: suspend () -> T): Resource<T> {
    return try {
        Resource.Success(apiCall.invoke())
    } catch (throwable: Throwable) {
        if (throwable is CancellationException) throw throwable
        throwableToResource(throwable)
    }
}
