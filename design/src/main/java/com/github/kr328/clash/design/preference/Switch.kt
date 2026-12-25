package com.github.kr328.clash.design.preference

import android.graphics.drawable.Drawable
import android.view.View
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import com.github.kr328.clash.common.compat.getDrawableCompat
import com.github.kr328.clash.design.databinding.PreferenceSwitchBinding
import com.github.kr328.clash.design.util.layoutInflater
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.reflect.KMutableProperty0

interface SwitchPreference : Preference {
    var icon: Drawable?
    var title: CharSequence?
    var summary: CharSequence?
    var listener: OnChangedListener?

    /** 与绑定字段同步更新开关视觉状态（用于互斥等程序化场景）。 */
    var checked: Boolean
}

fun PreferenceScreen.switch(
    value: KMutableProperty0<Boolean>,
    @DrawableRes icon: Int? = null,
    @StringRes title: Int? = null,
    @StringRes summary: Int? = null,
    configure: SwitchPreference.() -> Unit = {},
): SwitchPreference {
    val binding = PreferenceSwitchBinding
        .inflate(context.layoutInflater, root, false)
    var loaded = false
    var desiredEnabled = true

    fun applyRootEnabled(enabled: Boolean) {
        binding.root.isEnabled = enabled
        binding.root.isFocusable = enabled
        binding.root.isClickable = enabled
        binding.root.alpha = if (enabled) 1.0f else 0.33f
    }

    val impl = object : SwitchPreference {
        override val view: View
            get() = binding.root
        override var icon: Drawable?
            get() = binding.iconView.background
            set(value) {
                binding.iconView.background = value
            }
        override var title: CharSequence?
            get() = binding.titleView.text
            set(value) {
                binding.titleView.text = value
            }
        override var summary: CharSequence?
            get() = binding.summaryView.text
            set(value) {
                binding.summaryView.text = value
            }
        override var listener: OnChangedListener? = null
        override var checked: Boolean
            get() = binding.switchView.isChecked
            set(checked) {
                binding.switchView.isChecked = checked
                this@switch.launch(Dispatchers.IO) {
                    value.set(checked)
                }
            }
        override var enabled: Boolean
            get() = desiredEnabled
            set(value) {
                desiredEnabled = value
                if (loaded) {
                    applyRootEnabled(value)
                }
            }
    }

    if (icon != null) {
        impl.icon = context.getDrawableCompat(icon)
    }

    if (title != null) {
        impl.title = context.getString(title)
    }

    if (summary != null) {
        impl.summary = context.getString(summary)
    }

    impl.configure()
    applyRootEnabled(false)

    addElement(impl)

    launch(Dispatchers.Main) {
        val initialValue = withContext(Dispatchers.IO) {
            value.get()
        }

        binding.switchView.apply {
            isChecked = initialValue

            binding.root.setOnClickListener {
                isChecked = !isChecked

                this@switch.launch(Dispatchers.Main) {
                    withContext(Dispatchers.IO) {
                        value.set(isChecked)
                    }

                    impl.listener?.onChanged()
                }
            }
        }

        loaded = true
        applyRootEnabled(desiredEnabled)
    }

    return impl
}
