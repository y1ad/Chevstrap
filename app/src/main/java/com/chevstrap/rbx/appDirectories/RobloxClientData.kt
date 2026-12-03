package com.chevstrap.rbx.appDirectories

import android.content.Context
import com.chevstrap.rbx.App

class RobloxClientData : CommonAppData() {

    private fun preferredPackage(): String {
        return when (App.config.data.preferredRobloxApp) {
            "vng" -> VNG
            "galaxy_store" -> GALAXY
            "global" -> GLOBAL
            else -> GLOBAL
        }
    }

    // Si el paquete preferido no esta listo (instalado, habilitado y lanzable),
    // se usa el primer cliente de Roblox que si lo este (mismo comportamiento que Voidstrap).
    override val executablePackage: String
        get() {
            val preferred = preferredPackage()
            val context = App.appContext ?: return preferred
            return resolveReadyPackage(context, preferred) ?: preferred
        }

    companion object {
        const val GLOBAL = "com.roblox.client"
        const val VNG = "com.roblox.client.vnggames"
        const val GALAXY = "com.roblox.client.samsunggalaxy"

        val ALL_PACKAGES = listOf(GLOBAL, VNG, GALAXY)

        fun isReady(context: Context, pkg: String): Boolean {
            return try {
                val pm = context.packageManager
                val info = pm.getApplicationInfo(pkg, 0)
                info.enabled && pm.getLaunchIntentForPackage(pkg) != null
            } catch (_: Exception) {
                false
            }
        }

        fun resolveReadyPackage(context: Context, preferred: String): String? {
            if (isReady(context, preferred)) return preferred
            return ALL_PACKAGES.firstOrNull { it != preferred && isReady(context, it) }
        }
    }
}
