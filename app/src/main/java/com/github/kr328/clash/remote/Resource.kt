package com.github.kr328.clash.remote

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

class Resource<T> {
    private interface Callback<T> {
        fun accept(value: T)
    }

    private val pending: MutableSet<Callback<T>> = mutableSetOf()

    private var value: T? = null

    suspend fun get(): T {
        return suspendCancellableCoroutine { ctx ->
            val callback = object : Callback<T> {
                override fun accept(value: T) {
                    if (ctx.isActive) {
                        ctx.resume(value)
                    }
                }
            }

            ctx.invokeOnCancellation {
                cancel(callback)
            }

            get(callback)
        }
    }

    fun current(): T? = synchronized(this) { value }

    fun set(v: T?) {
        setAndNotify(v)
    }

    fun reset(v: T) {
        resetIfMatched(v)
    }

    private fun get(callback: Callback<T>) {
        val v = synchronized(this) {
            val current = value
            if (current == null) {
                pending.add(callback)
            }
            current
        }
        if (v != null) {
            callback.accept(v)
        }
    }

    private fun setAndNotify(value: T?) {
        val callbacks = synchronized(this) {
            this.value = value
            if (value != null && pending.isNotEmpty()) {
                val snapshot = pending.toList()
                pending.clear()
                snapshot
            } else {
                emptyList()
            }
        }
        if (value != null) {
            callbacks.forEach {
                it.accept(value)
            }
        }
    }

    @Synchronized
    private fun resetIfMatched(value: T) {
        if (this.value === value) {
            this.value = null
        }
    }

    @Synchronized
    private fun cancel(callback: Callback<T>) {
        pending.remove(callback)
    }
}