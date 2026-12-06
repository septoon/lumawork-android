package ru.lumastack.lumawork.data.network

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.TetheringInterface
import android.net.TetheringManager
import android.os.Build
import android.os.UserManager
import android.provider.Settings
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat

internal class EthernetTethering(private val context: Context) {
    fun isRestricted(): Boolean = runCatching {
        context.getSystemService(UserManager::class.java)
            ?.hasUserRestriction(UserManager.DISALLOW_CONFIG_TETHERING) == true
    }.getOrDefault(false)

    fun observe(onInterfaces: (Set<String>) -> Unit): (() -> Unit)? =
        if (Build.VERSION.SDK_INT >= 36) runCatching {
            Api36.observe(context, onInterfaces)
        }.getOrNull() else null

    fun readLegacyInterfaces(intent: Intent?): Set<String>? = runCatching {
        intent?.takeIf { it.action == TETHER_STATE_CHANGED }
            ?.getStringArrayListExtra("tetherArray")?.toSet()
    }.getOrNull()

    fun openSettings(launchContext: Context): SettingsPage? {
        for ((page, action) in settingsActions) {
            try {
                val intent = Intent(action)
                val handler = launchContext.packageManager.resolveActivity(
                    intent, PackageManager.MATCH_DEFAULT_ONLY or PackageManager.MATCH_SYSTEM_ONLY,
                )?.activityInfo ?: continue
                intent.setClassName(handler.packageName, handler.name)
                launchContext.startActivity(intent)
                return page
            } catch (_: ActivityNotFoundException) {
                // A firmware can expose an activity that becomes unavailable before it is launched.
            } catch (_: SecurityException) {
                // Some OEM settings activities resolve but are restricted to system callers.
            }
        }
        return null
    }

    @RequiresApi(36)
    private object Api36 {
        fun observe(context: Context, onInterfaces: (Set<String>) -> Unit): (() -> Unit)? {
            val manager = context.getSystemService(TetheringManager::class.java) ?: return null
            val callback = object : TetheringManager.TetheringEventCallback {
                override fun onTetheredInterfacesChanged(interfaces: Set<TetheringInterface>) {
                    // TetheringInterface.type is public. Ethernet's value is defined by AOSP's system SDK.
                    onInterfaces(interfaces.filter { it.type == AOSP_ETHERNET_TYPE }.map { it.`interface` }.toSet())
                }
            }
            manager.registerTetheringEventCallback(ContextCompat.getMainExecutor(context), callback)
            return { runCatching { manager.unregisterTetheringEventCallback(callback) } }
        }

        private const val AOSP_ETHERNET_TYPE = 5
    }

    companion object {
        // Protected system broadcast on AOSP. OEMs may omit it or change the payload.
        const val TETHER_STATE_CHANGED = "android.net.conn.TETHER_STATE_CHANGED"
        private val settingsActions = listOf(
            SettingsPage.Tethering to "android.settings.TETHER_SETTINGS",
            SettingsPage.Wireless to Settings.ACTION_WIRELESS_SETTINGS,
            SettingsPage.General to Settings.ACTION_SETTINGS,
        )
    }
}

internal enum class SettingsPage { Tethering, Wireless, General }
