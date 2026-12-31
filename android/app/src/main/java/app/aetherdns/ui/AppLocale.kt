package app.aetherdns.ui

import android.app.LocaleManager
import android.content.Context
import android.os.LocaleList
import app.aetherdns.core.AppLanguage

/** Returns true when the per-app locale was changed. Requires API 33+ (minSdk 33). */
fun applyAppLanguage(context: Context, language: AppLanguage): Boolean {
    val localeManager = context.getSystemService(LocaleManager::class.java) ?: return false
    val current = localeManager.applicationLocales
    val currentTag = if (current.isEmpty) null else current.get(0)?.toLanguageTag()
    if (currentTag == language.tag) return false
    localeManager.applicationLocales = LocaleList.forLanguageTags(language.tag)
    return true
}
