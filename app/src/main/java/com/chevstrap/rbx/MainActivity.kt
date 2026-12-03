package com.chevstrap.rbx

import android.content.res.Configuration
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import chevstrap.preference.PrefsManager
import com.chevstrap.rbx.appDirectories.RobloxClientData
import com.chevstrap.rbx.extensions.ResourceManagerEx
import com.chevstrap.rbx.ui.Frontend
import com.chevstrap.rbx.ui.views.main.MainMenuScreen
import com.chevstrap.rbx.ui.viewModels.main.MainMenuScreenViewModel
import java.io.File

class MainActivity : AppCompatActivity() {

    private val viewModel =
        MainMenuScreenViewModel()

    private lateinit var ui: MainMenuScreen

    override fun onCreate(
        savedInstanceState: Bundle?
    ) {
        super.onCreate(savedInstanceState)

        try {
            setContentView(R.layout.main)
            App.savedMainActivity = this

            ui = MainMenuScreen(
                this,
                viewModel
            )

            initialize()
            initializeLogic()

        } catch (e: Exception) {
            Toast.makeText(
                this,
                e.message,
                Toast.LENGTH_LONG
            ).show()
        }
    }

    override fun onDestroy() {
        removeSmallModeListener()

        super.onDestroy()
    }

    private fun initialize() {
        ui.initialize()
    }

    override fun onConfigurationChanged(
        newConfig: Configuration
    ) {
        super.onConfigurationChanged(newConfig)

        App.isSmallMode =
            newConfig.screenWidthDp < 600
    }

    private val smallModeListener: (Boolean) -> Unit =
        { isSmallMode ->
            ui.updateLayoutOrientation(
                isSmallMode
            )
        }

    private fun setupSmallModeListener() {
        App.addSmallModeListener(
            smallModeListener
        )
    }

    private fun removeSmallModeListener() {
        App.removeSmallModeListener(
            smallModeListener
        )
    }

    private fun initializeLogic() {
        App.isSmallMode =
            ui.isSmallMode()

        ui.updateLayoutOrientation(
            App.isSmallMode
        )

        PrefsManager.initialize(applicationContext)
        setupSmallModeListener()
        checkFirst()
    }

    // Antes: si Android bloqueaba el acceso al directorio de Roblox se mostraba un
    // dialogo y al tocar OK la app se cerraba (finish()), dejandola inutilizable.
    // Ahora el acceso bloqueado NO es fatal: solo se avisa una vez y la app sigue
    // funcionando. Lo unico que no anda sin acceso a esa carpeta es el tracking de
    // actividad basado en logs (Rich Presence, historial, ubicacion del servidor).
    private fun checkFirst() {
        val robloxData =
            RobloxClientData()

        val success =
            try {
                val path =
                    robloxData.getRobloxDirectory(false)
                if (path.isNullOrEmpty()) {
                    false
                } else {
                    val robloxDirectory =
                        File(path)

                    robloxDirectory.exists() &&
                            robloxDirectory.isDirectory
                }
            } catch (_: Exception) {
                false
            }

        if (success) return

        App.logger.writeLine(
            "MainActivity::checkFirst",
            "Roblox directories are not accessible. Launching still works; " +
                    "log-based activity tracking will be unavailable."
        )

        val prefs = getSharedPreferences(
            "chevstrap_notices",
            MODE_PRIVATE
        )

        if (!prefs.getBoolean(NOTICE_DIR_BLOCKED_SHOWN, false)) {
            prefs.edit()
                .putBoolean(NOTICE_DIR_BLOCKED_SHOWN, true)
                .apply()

            Frontend.showMessageBox(
                this,
                ResourceManagerEx.getStringOrEmpty(
                    App.appContext,
                    R.string.dialog_access_to_roblox_directories_is_blocked
                ) +
                        " " + "https://github.com/FrosSky/Chevstrap/wiki/Access-to-Roblox-directories-is-blocked"
            )
        }
    }

    companion object {
        private const val NOTICE_DIR_BLOCKED_SHOWN =
            "roblox_dir_blocked_shown"
    }
}
