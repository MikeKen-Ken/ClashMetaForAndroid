package com.github.kr328.clash.common.log

object Log {
    private const val TAG = "ClashMetaForAndroid"

    fun i(message: String, throwable: Throwable? = null) =
        android.util.Log.i(TAG, message, throwable)

    fun w(message: String, throwable: Throwable? = null): Int {
        DiagFileLog.record('W', TAG, message, throwable)
        return android.util.Log.w(TAG, message, throwable)
    }

    fun e(message: String, throwable: Throwable? = null): Int {
        DiagFileLog.record('E', TAG, message, throwable)
        return android.util.Log.e(TAG, message, throwable)
    }

    fun d(message: String, throwable: Throwable? = null) =
        android.util.Log.d(TAG, message, throwable)

    fun v(message: String, throwable: Throwable? = null) =
        android.util.Log.v(TAG, message, throwable)

    fun f(message: String, throwable: Throwable): Int {
        DiagFileLog.record('F', TAG, message, throwable)
        return android.util.Log.wtf(message, throwable)
    }

    fun diag(tag: String, message: String): Int {
        DiagFileLog.record('I', tag, message)
        return android.util.Log.i(TAG, "[$tag] $message")
    }
}
