package com.ainscel.ainsmail.ui.settings

import androidx.annotation.StringRes
import com.ainscel.ainsmail.R
import kotlinx.serialization.Serializable

/** 设置栏目。没有内容的栏目先留空页。 */
@Serializable
enum class SettingsSection(@param:StringRes @get:StringRes val label: Int) {
    Accounts(R.string.settings_accounts),
    Display(R.string.settings_display),
    Tags(R.string.settings_tags),
    Notifications(R.string.settings_notifications),
    Privacy(R.string.settings_privacy),
    Storage(R.string.settings_storage),
    Secrets(R.string.settings_secrets),
}
