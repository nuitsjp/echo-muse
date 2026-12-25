package jp.nuits.echomuse.service

import android.content.Context
import java.util.Locale

internal object AppStrings {
    fun get(context: Context?, resId: Int, fallback: String): String =
        context?.getString(resId)?.takeIf { it.isNotEmpty() } ?: fallback

    fun format(context: Context?, resId: Int, fallback: String, vararg args: Any): String =
        context?.getString(resId, *args)?.takeIf { it.isNotEmpty() }
            ?: String.format(Locale.US, fallback, *args)
}
