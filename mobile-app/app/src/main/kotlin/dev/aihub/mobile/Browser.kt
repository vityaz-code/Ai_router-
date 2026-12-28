package dev.aihub.mobile

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import androidx.browser.customtabs.CustomTabsClient
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.net.toUri

/**
 * Страница платформы в Custom Tab: там действуют сохранённые в браузере входы, а приложение не видит
 * ни страницу, ни пароль. Нет Custom Tabs - обычный браузер. false, если браузера нет совсем.
 */
fun openPage(context: Context, url: String): Boolean {
    val page = url.toUri()
    return try {
        val tabs = CustomTabsClient.getPackageName(context, null)
        if (tabs != null) {
            val intent = CustomTabsIntent.Builder().setShowTitle(true).setShareState(CustomTabsIntent.SHARE_STATE_OFF).build()
            intent.intent.setPackage(tabs)
            intent.launchUrl(context, page)
        } else {
            context.startActivity(Intent(Intent.ACTION_VIEW, page).addCategory(Intent.CATEGORY_BROWSABLE))
        }
        true
    } catch (_: ActivityNotFoundException) {
        false
    }
}
