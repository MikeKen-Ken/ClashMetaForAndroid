package com.github.kr328.clash.design.preference

import android.content.Context
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import com.github.kr328.clash.design.R
import com.github.kr328.clash.design.adapter.EditableTextMapAdapter
import com.github.kr328.clash.design.databinding.DialogEditableMapTextFieldBinding
import com.github.kr328.clash.design.util.layoutInflater
import com.github.kr328.clash.design.util.root
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.*
import kotlin.coroutines.resume
import kotlin.reflect.KMutableProperty0

interface EditableTextMapPreference<K, V> : ClickablePreference {
    var placeholder: CharSequence?
    var map: Map<K, V>?
}

fun <K, V> PreferenceScreen.editableTextMap(
    value: KMutableProperty0<Map<K, V>?>,
    keyAdapter: TextAdapter<K>,
    valueAdapter: TextAdapter<V>,
    @StringRes title: Int,
    @DrawableRes icon: Int? = null,
    @StringRes placeholder: Int? = null,
    configure: EditableTextMapPreference<K, V>.() -> Unit = {}
): EditableTextMapPreference<K, V> {
    val clickableImpl = clickable(title, icon)
    var loaded = false
    var desiredEnabled = true

    val impl =
        object : EditableTextMapPreference<K, V>, ClickablePreference by clickableImpl {
            override var placeholder: CharSequence? = null
            override var map: Map<K, V>? = null
                set(value) {
                    field = value

                    when {
                        value == null -> {
                            this.summary = this.placeholder
                        }
                        value.isEmpty() -> {
                            this.summary = context.getString(R.string.empty)
                        }
                        else -> {
                            this.summary = context.getString(R.string.format_elements, value.size)
                        }
                    }
                }
            override var enabled: Boolean
                get() = desiredEnabled
                set(value) {
                    desiredEnabled = value
                    if (loaded) {
                        clickableImpl.enabled = value
                    }
                }
        }

    if (placeholder != null) {
        impl.placeholder = context.getText(placeholder)
    }

    impl.configure()
    clickableImpl.enabled = false
    if (impl.summary == null) {
        impl.summary = context.getText(R.string.loading)
    }

    launch(Dispatchers.Main) {
        val v = withContext(Dispatchers.IO) {
            value.get()
        }

        impl.map = v

        impl.clicked {
            this@editableTextMap.launch(Dispatchers.Main) {
                val newMap = requestEditTextMap(
                    impl.map,
                    context,
                    keyAdapter,
                    valueAdapter,
                    impl.title
                )

                withContext(Dispatchers.IO) {
                    value.set(newMap)
                }

                impl.map = newMap
            }
        }

        loaded = true
        clickableImpl.enabled = desiredEnabled
    }

    return impl
}

private suspend fun <K, V> requestEditTextMap(
    initialValue: Map<K, V>?,
    context: Context,
    keyAdapter: TextAdapter<K>,
    valueAdapter: TextAdapter<V>,
    title: CharSequence
): Map<K, V>? {
    val editableValue = withContext(Dispatchers.Default) {
        initialValue?.map { it.key to it.value }?.toMutableList() ?: mutableListOf()
    }

    val recyclerAdapter = EditableTextMapAdapter(
        context,
        editableValue,
        keyAdapter,
        valueAdapter,
    )

    val result = requestEditableListOverlay(context, recyclerAdapter, title) {
        val newItem = requestModelInputEntry(context, title)

        if (newItem != null) {
            recyclerAdapter.addElement(newItem.first, newItem.second)
        }
    }

    return when (result) {
        EditableListOverlayResult.Cancel -> initialValue
        EditableListOverlayResult.Apply -> recyclerAdapter.values.toMap()
        EditableListOverlayResult.Reset -> null
    }
}

private suspend fun requestModelInputEntry(
    context: Context,
    title: CharSequence
): Pair<String, String>? {
    return suspendCancellableCoroutine { ctx ->
        val binding = DialogEditableMapTextFieldBinding
            .inflate(context.layoutInflater, context.root, false)

        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle(title)
            .setNegativeButton(R.string.cancel) { _, _ -> }
            .setPositiveButton(R.string.ok) { _, _ ->
                val k = binding.keyView.text?.toString()?.trim() ?: ""
                val v = binding.valueView.text?.toString()?.trim() ?: ""

                if (k.isNotEmpty() && v.isNotEmpty() && ctx.isActive) {
                    ctx.resume(k to v)
                }
            }
            .setView(binding.root)
            .create()

        dialog.setOnCancelListener {
            if (ctx.isActive) {
                ctx.resume(null)
            }
        }

        dialog.setOnDismissListener {
            if (ctx.isActive) {
                ctx.resume(null)
            }
        }

        ctx.invokeOnCancellation {
            dialog.dismiss()
        }

        dialog.show()
    }
}