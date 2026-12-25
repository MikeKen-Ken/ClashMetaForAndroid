package com.github.kr328.clash.design.preference

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import com.github.kr328.clash.design.R
import com.github.kr328.clash.design.dialog.requestModelTextInput
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.reflect.KMutableProperty0

interface EditableTextPreference : ClickablePreference {
    var placeholder: CharSequence?
    var empty: CharSequence?
    var text: String?
    var secret: Boolean
    var secretSummary: CharSequence?
}

fun <T> PreferenceScreen.editableText(
    value: KMutableProperty0<T>,
    adapter: NullableTextAdapter<T>,
    @StringRes title: Int,
    @DrawableRes icon: Int? = null,
    @StringRes placeholder: Int? = null,
    @StringRes empty: Int? = null,
    secret: Boolean = false,
    @StringRes secretSummary: Int? = null,
    onCommit: () -> Unit = {},
    configure: EditableTextPreference.() -> Unit = {},
): EditableTextPreference {
    val clickableImpl = clickable(title, icon)
    var loaded = false
    var desiredEnabled = true

    val impl = object : EditableTextPreference, ClickablePreference by clickableImpl {
        override var placeholder: CharSequence? = null
        override var empty: CharSequence? = null
        override var secret: Boolean = false
        override var secretSummary: CharSequence? = null
        override var text: String? = null
            set(value) {
                field = value

                when {
                    value == null -> {
                        this.summary = this.placeholder
                    }
                    value.isEmpty() -> {
                        this.summary = this.empty
                    }
                    this.secret -> {
                        this.summary = this.secretSummary ?: value
                    }
                    else -> {
                        this.summary = value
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

    if (empty != null) {
        impl.empty = context.getText(empty)
    }

    impl.secret = secret
    if (secretSummary != null) {
        impl.secretSummary = context.getText(secretSummary)
    }

    impl.configure()
    clickableImpl.enabled = false
    if (impl.summary == null) {
        impl.summary = context.getText(R.string.loading)
    }

    launch(Dispatchers.Main) {
        impl.text = withContext(Dispatchers.IO) {
            adapter.from(value.get())
        }

        impl.clicked {
            this@editableText.launch(Dispatchers.Main) {
                val text = context.requestModelTextInput(
                    initial = impl.text,
                    title = impl.title,
                    reset = context.getText(R.string.reset),
                    hint = impl.title,
                    password = impl.secret,
                )

                val newValue = withContext(Dispatchers.IO) {
                    adapter.to(text).apply(value::set)
                }

                impl.text = adapter.from(newValue)
                onCommit()
            }
        }

        loaded = true
        clickableImpl.enabled = desiredEnabled
    }

    return impl
}
