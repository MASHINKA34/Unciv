package com.unciv.app

import android.app.Activity
import android.content.Intent
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Debug
import android.provider.Settings
import android.view.View
import android.view.ViewTreeObserver
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.backends.android.AndroidGraphics
import com.badlogic.gdx.math.Rectangle
import androidx.core.content.FileProvider
import com.unciv.UncivGame
import com.unciv.logic.IdChecker
import com.unciv.logic.event.EventBus
import com.unciv.online.OnlineLogTags
import com.unciv.ui.screens.basescreen.BaseScreen
import com.unciv.ui.screens.basescreen.UncivStage
import com.unciv.utils.Concurrency
import com.unciv.utils.Log
import com.unciv.utils.isUUID
import java.io.File
import java.util.Locale

class AndroidGame(private val activity: Activity) : UncivGame() {

    private var lastOrientation = activity.resources.configuration.orientation

    fun addScreenObscuredListener() {
        val contentView = (Gdx.graphics as AndroidGraphics).view
        contentView.viewTreeObserver.addOnGlobalLayoutListener(object : ViewTreeObserver.OnGlobalLayoutListener {

            /** [onGlobalLayout] gets triggered not only when the [View.getWindowVisibleDisplayFrame]
             * changes, but also on other things. So we need to check if that was actually
             * the thing that changed. */
            private var lastFrame: Rect? = null
            private var lastVisibleStage: Rectangle? = null

            override fun onGlobalLayout() {

                if (!isInitialized || screen == null)
                    return

                val currentFrame = Rect()
                contentView.getWindowVisibleDisplayFrame(currentFrame)

                val stage = (screen as BaseScreen).stage
                val horizontalRatio = stage.width / contentView.width
                val verticalRatio = stage.height / contentView.height

                // Android coordinate system has the origin in the top left,
                // while GDX uses bottom left.

                val visibleStage = Rectangle(
                    currentFrame.left * horizontalRatio,
                    (contentView.height - currentFrame.bottom)  * verticalRatio,
                    currentFrame.width() * horizontalRatio,
                    currentFrame.height() * verticalRatio
                )

                if (lastFrame == currentFrame && lastVisibleStage == visibleStage)
                    return
                lastFrame = currentFrame
                lastVisibleStage = visibleStage

                val currentOrientation = activity.resources.configuration.orientation
                if (lastOrientation != currentOrientation) {
                    lastOrientation = currentOrientation
                    return
                }

                Concurrency.runOnGLThread {
                    EventBus.send(UncivStage.VisibleAreaChanged(visibleStage))
                }
            }
        })
    }

    /** This is needed in onCreate _and_ onNewIntent to open links and notifications
     *  correctly even if the app was not running */
    fun setDeepLinkedGame(intent: Intent) {
        if (intent.action != Intent.ACTION_VIEW) {
            deepLinkedMultiplayerGame = null
        }
        val uri: Uri? = intent.data
        val idParam = uri?.getQueryParameter("id") //legacy game url
        deepLinkedMultiplayerGame = 
            if (idParam != null && idParam.isUUID()) idParam
            else if (IdChecker.isGameDeepLink(uri.toString())) IdChecker.checkAndReturnUuiId(uri.toString())
            else null
    }

    fun isInitializedProxy() = super.isInitialized

    override fun getGcCount(): Int = 
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) Debug.getRuntimeStat("art.gc.gc-count").toInt() else 0

    override fun getDefaultLocale(): Locale =
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) super.getDefaultLocale()
        else activity.resources.configuration.locales.get(0)

    // region Unciv Online: in-game APK update (com.unciv.online.AppUpdater)

    override val supportsAppUpdate: Boolean get() = true

    /**
     * Android 7+ hands the file to the installer through our FileProvider (res/xml/update_paths.xml: cache/updates).
     * Older versions pass a file:// Uri, which the installer can only read from the app's external cache folder.
     */
    override fun appUpdateFile(build: Int): File {
        val base = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) activity.cacheDir
            else activity.externalCacheDir ?: activity.cacheDir
        return File(File(base, "updates"), "UncivOnline-b$build.apk")
    }

    override fun canInstallAppUpdate(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) activity.packageManager.canRequestPackageInstalls()
        else true // before Android 8 the installer itself asks about unknown sources

    override fun openAppUpdatePermissionSettings() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            Log.info(OnlineLogTags.update, "No per-app 'install unknown apps' setting before Android 8 (SDK %d)", Build.VERSION.SDK_INT)
            return
        }
        val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + activity.packageName))
        activity.runOnUiThread {
            try {
                activity.startActivity(intent)
                Log.info(OnlineLogTags.update, "Opened the 'install unknown apps' settings for %s", activity.packageName)
            } catch (ex: Exception) {
                Log.error(OnlineLogTags.update, "Could not open the 'install unknown apps' settings for ${activity.packageName}", ex)
            }
        }
    }

    override fun installAppUpdate(apk: File): Boolean {
        val uri = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N)
                FileProvider.getUriForFile(activity, activity.packageName + ".updates", apk)
            else Uri.fromFile(apk)
        } catch (ex: Exception) {
            Log.error(OnlineLogTags.update, "No content Uri for the update $apk", ex)
            return false
        }
        @Suppress("DEPRECATION") // ACTION_INSTALL_PACKAGE still works and shows the system "Install" dialog
        val intent = Intent(Intent.ACTION_INSTALL_PACKAGE)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        activity.runOnUiThread {
            try {
                activity.startActivity(intent)
                Log.info(OnlineLogTags.update, "System installer started for %s (%s)", apk.name, uri)
            } catch (ex: Exception) {
                Log.error(OnlineLogTags.update, "Could not start the system installer for $uri", ex)
            }
        }
        return true
    }

    // endregion
}
