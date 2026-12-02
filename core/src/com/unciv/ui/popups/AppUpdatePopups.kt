package com.unciv.ui.popups

import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.scenes.scene2d.Group
import com.badlogic.gdx.scenes.scene2d.ui.Table
import com.unciv.Constants
import com.unciv.UncivGame
import com.unciv.models.translations.tr
import com.unciv.online.AppUpdater
import com.unciv.online.OnlineLogTags
import com.unciv.ui.components.extensions.toLabel
import com.unciv.ui.images.ImageGetter
import com.unciv.ui.screens.basescreen.BaseScreen
import com.unciv.ui.screens.mainmenuscreen.MainMenuScreen
import com.unciv.utils.Concurrency
import com.unciv.utils.Log
import com.unciv.utils.launchOnGLThread
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Unciv Online: the popups of the in-game APK update ([AppUpdater]) - offer, download with a progress bar,
 * "could not download" with retry, the "install unknown apps" explanation and the hand-over to the system installer.
 * All functions run on the GL thread.
 */
object AppUpdatePopups {
    private val tag = OnlineLogTags.update

    /** Why the update is offered - decides how soon after the previous offer it may show up again */
    enum class OfferTrigger(val minIntervalMs: Long) {
        /** The "Update" button in the main menu: always */
        Button(0L),
        /** App start, entering online play: not twice within a few seconds (entering also causes a server refusal) */
        Entry(5_000L),
        /** A refused server request, repeated every few seconds while a screen polls: after "Later", again only after this pause */
        Refusal(30_000L),
    }

    private var currentPopup: Popup? = null
    private var lastOfferAt = 0L

    private fun isShowing() = currentPopup?.stage != null
    private fun currentScreen(): BaseScreen? = UncivGame.Current.screen as? BaseScreen

    private fun show(popup: Popup) {
        currentPopup = popup
        popup.open(force = true)
    }

    /** Once per app start (from the main menu): remove old downloads, ask the server, offer the update if there is one */
    fun startupCheck() {
        if (!AppUpdater.isSupported || AppUpdater.startupCheckStarted) return
        AppUpdater.startupCheckStarted = true
        Concurrency.run("AppUpdateStartupCheck") {
            AppUpdater.cleanupDownloads()
            val result = AppUpdater.check("app start")
            launchOnGLThread {
                (UncivGame.Current.screen as? MainMenuScreen)?.refreshVersionTable()
                if (result == AppUpdater.CheckResult.UpdateAvailable) offer("app start", OfferTrigger.Entry)
            }
        }
    }

    /** Entering online play (multiplayer screen, lobby list): ask the server and offer the update if there is one */
    fun checkAndOffer(reason: String) {
        if (!AppUpdater.isSupported) return
        Concurrency.run("AppUpdateCheck") {
            val result = AppUpdater.check(reason)
            if (result == AppUpdater.CheckResult.UpdateAvailable) launchOnGLThread { offer(reason, OfferTrigger.Entry) }
        }
    }

    /** Shows "A new version is out... Update / Later" if a newer build is known and [trigger] allows it now */
    fun offer(reason: String, trigger: OfferTrigger) {
        val info = AppUpdater.availableUpdate ?: return
        val screen = currentScreen() ?: return
        if (isShowing()) {
            Log.debug(tag, "Update offer (%s) skipped: an update popup is already open", reason)
            return
        }
        val now = System.currentTimeMillis()
        if (now - lastOfferAt < trigger.minIntervalMs) {
            Log.debug(tag, "Update offer (%s, %s) skipped: offered %dms ago", reason, trigger, now - lastOfferAt)
            return
        }
        lastOfferAt = now
        Log.info(tag, "Offering the update to build %d (installed %d) on %s: %s", info.build, AppUpdater.installedBuild,
            screen::class.simpleName, reason)

        val popup = Popup(screen)
        popup.addGoodSizedLabel("A new version of Unciv Online is out: build [${info.build}] (you have [${AppUpdater.installedBuild}]). You need to update to play online.").row()
        popup.addCloseButton("Later") {
            Log.info(tag, "Update to build %d postponed by the player (Later)", info.build)
        }
        popup.addButton("Update") {
            Log.info(tag, "Update to build %d accepted by the player", info.build)
            popup.close()
            startDownload(info)
        }.apply { actor.color = Color.GREEN }
        popup.equalizeLastTwoButtonWidths()
        show(popup)
    }

    private fun megabytes(bytes: Long) = String.format(Locale.getDefault(), "%.1f", bytes / 1_048_576.0)

    private fun downloadText(done: Long, total: Long) =
        "Downloading the update: [${megabytes(done)}] of [${megabytes(total)}] MB".tr()

    private fun startDownload(info: AppUpdater.UpdateInfo) {
        val screen = currentScreen() ?: return
        val popup = Popup(screen)
        val label = downloadText(0, info.size).toLabel()
        val bar = DownloadBar(screen.stage.width / 2)
        val cancelled = AtomicBoolean(false)
        popup.add(label).row()
        popup.add(bar).padTop(10f).row()
        popup.addButton(Constants.cancel) {
            cancelled.set(true)
            popup.close()
        }
        show(popup)

        Concurrency.run("AppUpdateDownload") {
            try {
                val file = AppUpdater.download(info, { done, total ->
                    Concurrency.runOnGLThread {
                        label.setText(downloadText(done, total))
                        bar.setFraction(if (total > 0) done.toFloat() / total else 0f)
                    }
                }, { cancelled.get() })
                launchOnGLThread {
                    popup.close()
                    showReadyToInstall(file, info)
                }
            } catch (_: AppUpdater.AppUpdateCancelledException) {
                // logged by AppUpdater, the popup is already closed
            } catch (ex: AppUpdater.AppUpdateException) {
                launchOnGLThread {
                    popup.close()
                    showDownloadError(info, ex.localizedMessage)
                }
            } catch (ex: Exception) {
                Log.error(tag, "Download of build ${info.build} failed unexpectedly", ex)
                launchOnGLThread {
                    popup.close()
                    showDownloadError(info, ex.message ?: ex::class.simpleName ?: "?")
                }
            }
        }
    }

    private fun showDownloadError(info: AppUpdater.UpdateInfo, reason: String) {
        val screen = currentScreen() ?: return
        Log.info(tag, "Showing 'could not download' for build %d: %s", info.build, reason)
        val popup = Popup(screen)
        popup.addGoodSizedLabel("Could not download the update: [$reason]").row()
        popup.addCloseButton()
        popup.addButton("Retry download") {
            Log.info(tag, "Download of build %d retried by the player", info.build)
            popup.close()
            startDownload(info)
        }.apply { actor.color = Color.GREEN }
        popup.equalizeLastTwoButtonWidths()
        show(popup)
    }

    private fun showReadyToInstall(file: File, info: AppUpdater.UpdateInfo) {
        val screen = currentScreen() ?: return
        val popup = Popup(screen)
        popup.addGoodSizedLabel("The update is downloaded. Android will ask whether to install it: press Install there. Your saves and games stay.").row()
        popup.addCloseButton("Later") { Log.info(tag, "Install of build %d postponed by the player", info.build) }
        popup.addButton("Install") {
            popup.close()
            install(file, info)
        }.apply { actor.color = Color.GREEN }
        popup.equalizeLastTwoButtonWidths()
        show(popup)
    }

    private fun install(file: File, info: AppUpdater.UpdateInfo) {
        if (!AppUpdater.canInstall()) return showPermission(file, info)
        if (!AppUpdater.install(file, info.build)) {
            val screen = currentScreen() ?: return
            val popup = Popup(screen)
            popup.addGoodSizedLabel("Could not start the installation").row()
            popup.addCloseButton()
            show(popup)
        }
    }

    private fun showPermission(file: File, info: AppUpdater.UpdateInfo) {
        val screen = currentScreen() ?: return
        Log.info(tag, "Explaining the 'install unknown apps' permission (build %d)", info.build)
        val popup = Popup(screen)
        popup.addGoodSizedLabel("To install the update, allow Unciv Online to install unknown apps: turn on the switch in the settings that open and come back to the game. If the game restarts, press Update again.").colspan(3).row()
        popup.addCloseButton("Later") { Log.info(tag, "Install of build %d postponed at the permission step", info.build) }
        popup.addButton("Open settings") {
            Log.info(tag, "Opening the 'install unknown apps' settings")
            UncivGame.Current.openAppUpdatePermissionSettings()
        }
        popup.addButton("Install") {
            if (!AppUpdater.canInstall()) return@addButton
            popup.close()
            install(file, info)
        }.apply { actor.color = Color.GREEN }
        show(popup)
    }

    /** A simple horizontal progress bar: grey background, green fill */
    private class DownloadBar(private val barWidth: Float, barHeight: Float = 16f) : Table() {
        private val fill = ImageGetter.getWhiteDot().apply { color = Color.GREEN.cpy() }

        init {
            val background = ImageGetter.getWhiteDot().apply { color = Color.DARK_GRAY.cpy() }
            background.setSize(barWidth, barHeight)
            fill.setSize(0f, barHeight)
            val group = Group()
            group.setSize(barWidth, barHeight)
            group.addActor(background)
            group.addActor(fill)
            add(group).size(barWidth, barHeight)
        }

        fun setFraction(fraction: Float) {
            fill.width = barWidth * fraction.coerceIn(0f, 1f)
        }
    }
}
