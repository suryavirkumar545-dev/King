@file:Suppress("UNUSED")

package com.lagradost.cloudstream3.utils

import org.mozilla.javascript.Context
import org.mozilla.javascript.Scriptable

fun evalJs(script: String, resultVar: String? = null): Any? {
    val rhino = Context.enter()
    return try {
        rhino.optimizationLevel = -1
        val scope: Scriptable = rhino.initStandardObjects()
        val res = rhino.evaluateString(scope, script, "evalJs", 1, null)
        if (resultVar != null) {
            scope.get(resultVar, scope)?.takeIf { it != Scriptable.NOT_FOUND }
        } else {
            res
        }
    } catch (_: Throwable) {
        null
    } finally {
        Context.exit()
    }
}
