package com.github.kr328.clash.design.preference

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.appcompat.widget.ListPopupWindow
import com.github.kr328.clash.design.R
import com.github.kr328.clash.design.adapter.PopupListAdapter
import com.github.kr328.clash.design.util.getPixels
import com.github.kr328.clash.design.util.measureWidth
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.reflect.KMutableProperty0

interface SelectableListPreference<T> : ClickablePreference {
    var selected: Int

    var listener: OnChangedListener?
}

fun <T> PreferenceScreen.selectableList(
    value: KMutableProperty0<T>,
    values: Array<T>,
    valuesText: Array<Int>,
    @StringRes title: Int,
    @DrawableRes icon: Int? = null,
    configure: SelectableListPreference<T>.() -> Unit = {},
): SelectableListPreference<T> {
    val clickableImpl = clickable(title, icon)
    var loaded = false
    var desiredEnabled = true

    val impl = object : SelectableListPreference<T>, ClickablePreference by clickableImpl {
        override var selected: Int = 0
            set(value) {
                val safeIndex = if (value in valuesText.indices) value else 0
                field = safeIndex

                this.summary = if (valuesText.isNotEmpty()) {
                    context.getText(valuesText[safeIndex])
                } else {
                    null
                }
            }
        override var listener: OnChangedListener? = null
        override var enabled: Boolean
            get() = desiredEnabled
            set(value) {
                desiredEnabled = value
                if (loaded) {
                    clickableImpl.enabled = value
                }
            }
    }

    impl.configure()
    clickableImpl.enabled = false
    if (impl.summary == null) {
        impl.summary = context.getText(R.string.loading)
    }

    launch(Dispatchers.Main) {
        val initial = withContext(Dispatchers.IO) {
            value.get()
        }

        val index = values.indexOf(initial)
        impl.selected = if (index >= 0) index else 0

        impl.clicked {
            popupSelectMenu(impl, value, valuesText.map { context.getText(it) }, values)
        }

        loaded = true
        clickableImpl.enabled = desiredEnabled
    }

    return impl
}

private fun <T> PreferenceScreen.popupSelectMenu(
    impl: SelectableListPreference<T>,
    value: KMutableProperty0<T>,
    valuesText: List<CharSequence>,
    values: Array<T>,
) {
    ListPopupWindow(context).apply {
        val adapter = PopupListAdapter(
            context,
            valuesText,
            impl.selected,
        )

        setAdapter(adapter)

        anchorView = impl.view

        width = adapter.measureWidth(context)
            .coerceAtLeast(context.getPixels(R.dimen.dialog_menu_min_width))

        isModal = true

        horizontalOffset = context.getPixels(R.dimen.item_header_component_size) +
                context.getPixels(R.dimen.item_header_margin) * 2

        setOnItemClickListener { _, _, position, _ ->
            dismiss()
            if (position !in values.indices) return@setOnItemClickListener

            launch(Dispatchers.Main) {
                withContext(Dispatchers.IO) {
                    value.set(values[position])
                }

                impl.selected = position
                impl.listener?.onChanged()
            }
        }

        show()
    }
}
