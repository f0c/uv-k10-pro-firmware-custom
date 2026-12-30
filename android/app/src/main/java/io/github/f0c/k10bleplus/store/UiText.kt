package io.github.f0c.k10bleplus.store

import android.content.Context

/** A text of the resources with its arguments, put together where it is shown. */
data class UiText(val id: Int, val args: List<Any> = emptyList(), val failed: Boolean = false) {
    fun get(c: Context): String = if (args.isEmpty()) c.getString(id) else c.getString(id, *args.toTypedArray())
}
fun ui(id: Int, vararg a: Any) = UiText(id, a.toList())
fun uiError(id: Int, vararg a: Any) = UiText(id, a.toList(), true)
