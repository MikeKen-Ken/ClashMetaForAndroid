package com.github.kr328.clash.design

import android.app.Dialog
import android.content.Context
import android.view.View
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.github.kr328.clash.design.ui.Surface
import com.github.kr328.clash.design.ui.ToastDuration
import com.github.kr328.clash.design.util.setOnInsertsChangedListener
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withContext
import java.lang.ref.WeakReference

abstract class Design<R>(
    val context: Context,
    private val designJob: kotlinx.coroutines.CompletableJob = SupervisorJob(),
) : CoroutineScope by CoroutineScope(designJob + Dispatchers.Main.immediate) {
    abstract val root: View

    val surface = Surface()
    val requests: Channel<R> = Channel(Channel.UNLIMITED)

    private val managedDialogs = mutableListOf<WeakReference<Dialog>>()

    /** 跟踪并展示弹窗（WeakReference 防泄漏），在 [destroy] 时统一关闭避免 WindowLeaked。 */
    fun <D : Dialog> showManagedDialog(dialog: D): D {
        pruneDeadDialogs()
        managedDialogs.add(WeakReference(dialog))
        dialog.show()
        return dialog
    }

    fun showManagedDialog(builder: MaterialAlertDialogBuilder): AlertDialog {
        return showManagedDialog(builder.create())
    }

    private fun pruneDeadDialogs() {
        managedDialogs.removeAll { ref ->
            val d = ref.get()
            d == null || !d.isShowing
        }
    }

    open fun destroy() {
        for (ref in managedDialogs.toList()) {
            runCatching { ref.get()?.takeIf { it.isShowing }?.dismiss() }
        }
        managedDialogs.clear()
        designJob.cancel()
        cancel()
    }

    suspend fun showToast(
        resId: Int,
        duration: ToastDuration,
        configure: Snackbar.() -> Unit = {}
    ) {
        return showToast(context.getString(resId), duration, configure)
    }

    suspend fun showToast(
        message: CharSequence,
        duration: ToastDuration,
        configure: Snackbar.() -> Unit = {}
    ) {
        withContext(Dispatchers.Main) {
            Snackbar.make(
                root,
                message,
                when (duration) {
                    ToastDuration.Short -> Snackbar.LENGTH_SHORT
                    ToastDuration.Long -> Snackbar.LENGTH_LONG
                    ToastDuration.Indefinite -> Snackbar.LENGTH_INDEFINITE
                }
            ).apply(configure).show()
        }
    }

    /**
     * 系统 [Toast]，与历史版本「DNS cache cleared」等轻提示的样式一致（非 Snackbar）。
     */
    suspend fun showNativeToast(@StringRes resId: Int, length: Int = Toast.LENGTH_SHORT) {
        withContext(Dispatchers.Main) {
            Toast.makeText(context, resId, length).show()
        }
    }

    /**
     * 系统 [Toast]，与历史版本「DNS cache cleared」等轻提示的样式一致（非 Snackbar）。
     */
    suspend fun showNativeToast(message: CharSequence, length: Int = Toast.LENGTH_SHORT) {
        withContext(Dispatchers.Main) {
            Toast.makeText(context, message, length).show()
        }
    }

    init {
        when (context) {
            is AppCompatActivity -> {
                context.window.decorView.setOnInsertsChangedListener {
                    if (surface.insets != it) {
                        surface.insets = it
                    }
                }
            }
        }
    }
}
