package com.binisog.amharickeyboard

import android.content.Context
import android.os.Build
import android.os.UserManager

/**
 * Direct Boot support. The keyboard is `directBootAware`, so after a restart it can run on
 * the lock screen before the phone is first unlocked. Until then only *device-protected*
 * storage is readable: settings and the dictionary cache live there, while learned words
 * (private typing data) stay in normal credential-protected storage and are loaded after
 * unlock.
 */
object DirectBoot {
    /** Direct Boot exists from Android 7.0; older phones are always "unlocked" for apps. */
    fun isUnlocked(ctx: Context): Boolean =
        Build.VERSION.SDK_INT < 24 ||
            (ctx.getSystemService(Context.USER_SERVICE) as? UserManager)?.isUserUnlocked ?: true

    /** Context whose files/preferences are readable before the first unlock (the normal one before Android 7). */
    fun deviceProtected(ctx: Context): Context = when {
        Build.VERSION.SDK_INT < 24 -> ctx
        ctx.isDeviceProtectedStorage -> ctx
        else -> ctx.createDeviceProtectedStorageContext()
    }
}
