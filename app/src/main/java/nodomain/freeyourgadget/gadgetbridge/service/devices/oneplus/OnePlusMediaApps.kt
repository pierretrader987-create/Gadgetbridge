/*  Copyright (C) 2026 Gadgetbridge contributors

    This file is part of Gadgetbridge.

    Gadgetbridge is free software: you can redistribute it and/or modify
    it under the terms of the GNU Affero General Public License as published
    by the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.

    Gadgetbridge is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU Affero General Public License for more details.

    You should have received a copy of the GNU Affero General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>. */
package nodomain.freeyourgadget.gadgetbridge.service.devices.oneplus

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import nodomain.freeyourgadget.gadgetbridge.activities.devicesettings.dsl.ListEntry
import nodomain.freeyourgadget.gadgetbridge.deviceevents.GBDeviceEventMusicControl
import nodomain.freeyourgadget.gadgetbridge.externalevents.NotificationListener
import nodomain.freeyourgadget.gadgetbridge.model.MusicSpec
import nodomain.freeyourgadget.gadgetbridge.util.MediaManager
import org.slf4j.LoggerFactory

/**
 * Media control limited to chosen apps (device setting "Media apps"). With apps chosen, the watch shows and controls
 * only their media session: Gadgetbridge's own now-playing info (which follows whatever app played last) is ignored,
 * and play / pause / next / previous go straight to that session. With no app chosen, nothing changes.
 *
 * Reads the sessions through Gadgetbridge's notification listener, so it needs notification access (as the rest of
 * the music support does).
 */
internal class OnePlusMediaApps(
    private val context: Context,
    private val handler: Handler,
    /** Called with the chosen session's info (null when none of the apps has a session) and whether it plays. */
    private val onChange: (MusicSpec?, Boolean) -> Unit,
) {
    private var allowed: Set<String> = emptySet()
    private var controller: MediaController? = null
    private var listening = false

    /** True when apps are chosen: the caller then ignores Gadgetbridge's music info and sends controls here. */
    val active: Boolean get() = allowed.isNotEmpty()

    private val sessionManager: MediaSessionManager?
        get() = context.getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager
    private val listenerComponent = ComponentName(context, NotificationListener::class.java)

    private val sessionsChanged = MediaSessionManager.OnActiveSessionsChangedListener { pick(it) }

    private val callback = object : MediaController.Callback() {
        override fun onMetadataChanged(metadata: MediaMetadata?) = report()
        override fun onPlaybackStateChanged(state: PlaybackState?) {
            report()
            // a chosen app that stops may hand over to another chosen app that plays
            if (state?.state != PlaybackState.STATE_PLAYING) pick()
        }
        override fun onSessionDestroyed() = pick()
    }

    fun setAllowed(apps: Set<String>) {
        if (apps == allowed && (apps.isEmpty() || listening)) return
        LOG.info("Media apps: {}", if (apps.isEmpty()) "all (Gadgetbridge decides)" else apps)
        stop()
        allowed = apps
        if (apps.isEmpty()) return
        try {
            sessionManager?.addOnActiveSessionsChangedListener(sessionsChanged, listenerComponent, handler)
            listening = true
        } catch (e: SecurityException) {
            LOG.warn("Media apps: no notification access, cannot read media sessions", e)
        }
        pick()
    }

    fun stop() {
        if (listening) {
            sessionManager?.removeOnActiveSessionsChangedListener(sessionsChanged)
            listening = false
        }
        controller?.unregisterCallback(callback)
        controller = null
    }

    /** Sends a watch button to the chosen app's session. False if none of the chosen apps has a session. */
    fun control(event: GBDeviceEventMusicControl.Event): Boolean {
        val c = controller ?: return false
        val t = c.transportControls
        LOG.info("Media apps: {} -> {}", event, c.packageName)
        when (event) {
            GBDeviceEventMusicControl.Event.PLAY -> t.play()
            GBDeviceEventMusicControl.Event.PAUSE -> t.pause()
            GBDeviceEventMusicControl.Event.PLAYPAUSE -> if (isPlaying(c)) t.pause() else t.play()
            GBDeviceEventMusicControl.Event.NEXT -> t.skipToNext()
            GBDeviceEventMusicControl.Event.PREVIOUS -> t.skipToPrevious()
            GBDeviceEventMusicControl.Event.FORWARD -> t.fastForward()
            GBDeviceEventMusicControl.Event.REWIND -> t.rewind()
            else -> return false
        }
        return true
    }

    /** Picks the chosen app's session: one that plays, else the most recently active one. */
    private fun pick(sessions: List<MediaController>? = null) {
        if (allowed.isEmpty()) return
        val all = sessions ?: try {
            sessionManager?.getActiveSessions(listenerComponent).orEmpty()
        } catch (e: SecurityException) {
            LOG.warn("Media apps: no notification access, cannot read media sessions", e)
            emptyList()
        }
        val candidates = all.filter { it.packageName in allowed }
        val next = candidates.firstOrNull { isPlaying(it) } ?: candidates.firstOrNull()
        if (next?.sessionToken != controller?.sessionToken) {
            controller?.unregisterCallback(callback)
            controller = next
            next?.registerCallback(callback, handler)
            LOG.info("Media apps: following {}", next?.packageName ?: "nothing (no session of the chosen apps)")
        }
        report()
    }

    private fun report() {
        val c = controller
        onChange(c?.metadata?.let { MediaManager.extractMusicSpec(it) }, c != null && isPlaying(c))
    }

    private fun isPlaying(c: MediaController) = c.playbackState?.state == PlaybackState.STATE_PLAYING

    companion object {
        private val LOG = LoggerFactory.getLogger(OnePlusMediaApps::class.java)

        private const val MEDIA_BROWSER_SERVICE = "android.media.browse.MediaBrowserService"

        /**
         * Apps offered in the setting: media-button receivers, media browser services and apps with a media session
         * now (some players, YouTube among them, declare neither), plus the ones already chosen.
         */
        fun choices(context: Context, chosen: Set<String>): List<ListEntry> {
            val pm = context.packageManager
            val packages = LinkedHashSet<String>()
            pm.queryBroadcastReceivers(Intent(Intent.ACTION_MEDIA_BUTTON), 0).mapTo(packages) { it.activityInfo.packageName }
            pm.queryIntentServices(Intent(MEDIA_BROWSER_SERVICE), 0).mapTo(packages) { it.serviceInfo.packageName }
            try {
                val sm = context.getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager
                sm?.getActiveSessions(ComponentName(context, NotificationListener::class.java))?.mapTo(packages) { it.packageName }
            } catch (_: SecurityException) {
            }
            packages.addAll(chosen)
            packages.remove(context.packageName)
            return packages.map { ListEntry.Text(it, label(pm, it)) }.sortedBy { it.label.lowercase() }
        }

        private fun label(pm: PackageManager, pkg: String): String = try {
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        } catch (_: PackageManager.NameNotFoundException) {
            pkg
        }
    }
}
