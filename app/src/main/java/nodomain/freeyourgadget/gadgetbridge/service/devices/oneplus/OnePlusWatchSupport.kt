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

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import nodomain.freeyourgadget.gadgetbridge.R
import nodomain.freeyourgadget.gadgetbridge.database.DBHelper
import nodomain.freeyourgadget.gadgetbridge.deviceevents.GBDeviceEventAppInfo
import nodomain.freeyourgadget.gadgetbridge.deviceevents.GBDeviceEventBatteryInfo
import nodomain.freeyourgadget.gadgetbridge.deviceevents.GBDeviceEventFindPhone
import nodomain.freeyourgadget.gadgetbridge.deviceevents.GBDeviceEventMusicControl
import nodomain.freeyourgadget.gadgetbridge.deviceevents.GBDeviceEventNotificationControl
import nodomain.freeyourgadget.gadgetbridge.deviceevents.GBDeviceEventVersionInfo
import nodomain.freeyourgadget.gadgetbridge.devices.GenericHeartRateSampleProvider
import nodomain.freeyourgadget.gadgetbridge.devices.GenericSleepStageSampleProvider
import nodomain.freeyourgadget.gadgetbridge.devices.GenericSpo2SampleProvider
import nodomain.freeyourgadget.gadgetbridge.devices.oneplus.OnePlusWatchCoordinator
import nodomain.freeyourgadget.gadgetbridge.entities.GenericHeartRateSample
import nodomain.freeyourgadget.gadgetbridge.entities.DaoSession
import nodomain.freeyourgadget.gadgetbridge.entities.GenericSleepStageSample
import nodomain.freeyourgadget.gadgetbridge.entities.GenericSpo2Sample
import nodomain.freeyourgadget.gadgetbridge.entities.OnePlusActivitySample
import nodomain.freeyourgadget.gadgetbridge.impl.GBDevice
import nodomain.freeyourgadget.gadgetbridge.impl.GBDeviceApp
import nodomain.freeyourgadget.gadgetbridge.model.BatteryState
import nodomain.freeyourgadget.gadgetbridge.model.CallSpec
import nodomain.freeyourgadget.gadgetbridge.model.MusicSpec
import nodomain.freeyourgadget.gadgetbridge.model.MusicStateSpec
import nodomain.freeyourgadget.gadgetbridge.model.NavigationInfoSpec
import nodomain.freeyourgadget.gadgetbridge.model.NotificationSpec
import nodomain.freeyourgadget.gadgetbridge.model.weather.Weather
import nodomain.freeyourgadget.gadgetbridge.service.btbr.AbstractBTBRDeviceSupport
import nodomain.freeyourgadget.gadgetbridge.service.btbr.TransactionBuilder
import nodomain.freeyourgadget.gadgetbridge.service.devices.oneplus.OnePlusProtocol.Proto
import nodomain.freeyourgadget.gadgetbridge.util.GB
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.util.TimeZone
import java.util.UUID

/**
 * OnePlus Watch (2021, W301GB): Bluetooth Classic / RFCOMM, plain protobuf, no app-level authentication
 * (the only requirement is a normal Bluetooth bond). Protocol notes: README.md in this package.
 *
 * Implemented: connect, first-time setup, time and timezone sync, battery level and device info, find my phone, call state (experimental), notifications (+ quick reply, dismiss), music controls and now-playing info, watch faces (list, switch, install, remove), turn-by-turn navigation (2.112 card with built-in arrows), heart-rate history sync and monitoring mode, SpO2 and sleep history sync, steps/distance/calories history, workout import (summary, GPX route, heart-rate series), photo-face pictures, weather.
 */
class OnePlusWatchSupport : AbstractBTBRDeviceSupport(LOG, BUFFER_SIZE) {
    private val deframer = OnePlusProtocol.Deframer()

    // notification id -> spec, so a quick reply from the watch can be routed back to the phone app
    private val sentNotifications = object : LinkedHashMap<Int, NotificationSpec>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, NotificationSpec>?) = size > 64
    }

    override fun getSupportedService(): UUID = SERVICE_UUID

    override fun useAutoConnect(): Boolean = true

    override fun initializeDevice(builder: TransactionBuilder): TransactionBuilder {
        deframer.reset()
        openDataChannel()
        fileTransfer.reset()
        resetWorkoutSync()
        oobeStarted = false
        builder.write(*OnePlusProtocol.HELLO)
        builder.setDeviceState(GBDevice.State.INITIALIZED)
        return builder
    }

    override fun onSocketRead(data: ByteArray) {
        for (msg in deframer.feed(data)) {
            try {
                handle(msg)
            } catch (e: Exception) {
                LOG.warn("Failed to handle {}", msg, e)
            }
        }
    }

    private fun handle(msg: OnePlusProtocol.Message) {
        LOG.debug("RX {}.{} ({} bytes)", msg.service, msg.command, msg.body.size)
        when (msg.service) {
            OnePlusProtocol.SERVICE_DEVICE -> when (msg.command) {
                OnePlusProtocol.CMD_HELLO -> onHelloReply()
                OnePlusProtocol.CMD_BATTERY -> onBattery(msg.body)
                OnePlusProtocol.CMD_DEVICE_INFO -> onDeviceInfo(msg.body)
                OnePlusProtocol.CMD_FIND_PHONE -> onFindPhone()
            }
            OnePlusProtocol.SERVICE_NOTIFICATION -> handleNotification(msg)
            OnePlusProtocol.SERVICE_CALL -> handleCall(msg)
            OnePlusProtocol.SERVICE_WEATHER -> handleWeather(msg)
            OnePlusProtocol.SERVICE_WORKOUT -> when (msg.command) {
                OnePlusWeather.CMD_AIR_PRESSURE -> onAirPressureRequest(msg)
                OnePlusWorkout.CMD_RECORD_LIST -> onWorkoutList(msg.body)
                OnePlusWorkout.CMD_DATA_CHANGED -> {
                    LOG.info("Watch reports new workout data: {}", hex(msg.body))
                    // a workout also changes steps, heart rate and calories: pull those with it
                    requestHistory()
                    requestWorkouts()
                }
            }
            OnePlusFileTransfer.SERVICE -> if (Looper.myLooper() == Looper.getMainLooper()) fileTransfer.handle(msg.command, msg.body)
                else handler.post { fileTransfer.handle(msg.command, msg.body) }
            OnePlusMusic.SERVICE -> handleMusic(msg)
            OnePlusWatchface.SERVICE -> handler.post { handleWatchface(msg) }
            OnePlusProtocol.SERVICE_LOCATION -> handleAgps(msg)
            OnePlusProtocol.SERVICE_OOBE -> handleOobe(msg)
            OnePlusProtocol.SERVICE_FITNESS -> when (msg.command) {
                OnePlusProtocol.CMD_HR_QUERY -> heartRateHistory.onIndex(msg.body)
                OnePlusProtocol.CMD_SPO2_QUERY -> spo2History.onIndex(msg.body)
                OnePlusProtocol.CMD_SLEEP_QUERY -> sleepHistory.onIndex(msg.body)
                OnePlusProtocol.CMD_ACTIVITY_QUERY -> activityHistory.onIndex(msg.body)
                OnePlusProtocol.CMD_HR_DETAIL -> onHeartRatePacket(msg.body)
                OnePlusProtocol.CMD_SPO2_DETAIL -> onSpo2Packet(msg.body)
                OnePlusProtocol.CMD_SLEEP_DETAIL -> onSleepPacket(msg.body)
                OnePlusProtocol.CMD_ACTIVITY_DETAIL -> onActivityPacket(msg.body)
            }
        }
    }

    // ---------------------------------------------------------------- watch faces (service 13)

    /** Faces from the watch's last 13.3 list, in its order. */
    private var watchfaces: List<OnePlusWatchface.Face> = emptyList()
    private var watchfaceMax = 0
    /** Keys of the built-in photo and outfit faces: shown as system faces, never removed. */
    private var watchfaceBuiltIn: Set<String> = emptySet()
    /** Key of the built-in photo face, shown as one card per layout. */
    private var watchfaceAlbum: String? = null

    /** One card in the app manager: a face, in one style. */
    private class FaceEntry(val face: OnePlusWatchface.Face, val style: Int, val uuid: UUID, val name: String)

    /**
     * The installed faces as app-manager cards, by file number. The photo face gets a card per layout (style 1: time
     * below the picture, style 2: time at the side), so either can be picked with a tap.
     */
    private fun watchfaceEntries(): List<FaceEntry> = watchfaces.sortedBy { OnePlusWatchface.fileNumber(it.unique) }.flatMap { face ->
        if (face.unique == watchfaceAlbum) listOf(
            FaceEntry(face, 0, face.uuid, context.getString(R.string.oneplus_photo_style_below)),
            FaceEntry(face, 1, OnePlusWatchface.uuidOf("${face.unique}#1"), context.getString(R.string.oneplus_photo_style_side)),
        ) else listOf(FaceEntry(face, face.style, face.uuid, if (face.isHidden) "${face.name} (hidden)" else face.name))
    }

    /** The face being installed: asked (13.15) -> sending -> added (13.4) -> 13.17. */
    private var install: OnePlusWatchfaceCatalog.Face? = null
    private var installLastPercent = -1
    private val installTimeout = Runnable { finishInstall(false, context.getString(R.string.oneplus_wf_timeout)) }
    private var chunkRetries = 0
    private val chunkRetry = object : Runnable {
        override fun run() {
            if (!fileTransfer.isUploading) return
            if (chunkRetries++ < WATCHFACE_CHUNK_RETRIES && fileTransfer.resendLast()) {
                handler.postDelayed(this, WATCHFACE_CHUNK_TIMEOUT_MS)
            }
        }
    }

    private fun armChunkRetry() {
        chunkRetries = 0
        handler.removeCallbacks(chunkRetry)
        handler.postDelayed(chunkRetry, WATCHFACE_CHUNK_TIMEOUT_MS)
    }

    /**
     * Sends a file to the watch (a watch-face package or a photo-face picture) and resends a chunk the watch did not
     * answer. [progress] gets the percentage sent; [done] the final state on the main thread (0: the watch has the file).
     * Returns false if another upload is running.
     */
    private fun upload(data: ByteArray, uri: String, name: String, progress: (Int) -> Unit, done: (Long) -> Unit): Boolean {
        val started = fileTransfer.upload(data, uri, name, OnePlusWatchface.SERVICE, object : OnePlusFileTransfer.UploadListener {
            override fun onProgress(sent: Int, total: Int) {
                armChunkRetry()
                progress((sent * 100L / total).toInt())
            }

            override fun onDone(state: Long) {
                handler.post {
                    handler.removeCallbacks(chunkRetry)
                    done(state)
                }
            }
        })
        if (started) armChunkRetry()
        return started
    }

    override fun onAppInfoReq() {
        LOG.info("Requesting the watch-face list")
        send("watch face list", OnePlusWatchface.SERVICE, OnePlusWatchface.CMD_SYNC_REQUEST, OnePlusWatchface.syncRequest())
    }

    /**
     * Tapping a face in the app manager. An installed face becomes the current face, in the style it has on the
     * watch; a face from the available list is installed.
     */
    override fun onAppStart(uuid: UUID, start: Boolean) {
        handler.post {
            val entry = watchfaceEntries().firstOrNull { it.uuid == uuid }
            if (entry != null) {
                val face = entry.face
                LOG.info("Switching watch face to {} ({}, style {})", entry.name, face.unique, entry.style)
                val body = if (face.isCurrent && face.style != entry.style) OnePlusWatchface.changeStyle(face.unique, entry.style)
                    else OnePlusWatchface.setCurrent(face.unique, entry.style)
                send("set watch face ${face.unique}", OnePlusWatchface.SERVICE, OnePlusWatchface.CMD_BASE_EVENT, body)
                return@post
            }
            Thread({ startInstall(uuid) }, "oneplus-wf-install").start()
        }
    }

    override fun onAppDelete(uuid: UUID) {
        handler.post {
            val face = watchfaceEntries().firstOrNull { it.uuid == uuid }?.face
            if (face == null) {
                LOG.warn("Delete: unknown watch face {}", uuid)
                return@post
            }
            if (face.unique in watchfaceBuiltIn) {
                GB.toast(context, context.getString(R.string.oneplus_wf_delete_builtin, face.name), Toast.LENGTH_LONG, GB.WARN)
                return@post
            }
            if (face.isCurrent) {
                GB.toast(context, context.getString(R.string.oneplus_wf_delete_current, face.name), Toast.LENGTH_LONG, GB.WARN)
                return@post
            }
            LOG.info("Removing watch face {} ({})", face.name, face.unique)
            send("delete watch face ${face.unique}", OnePlusWatchface.SERVICE, OnePlusWatchface.CMD_BASE_EVENT,
                OnePlusWatchface.deleteFace(face.unique))
        }
    }

    /** Runs on a worker thread (builds the package), then continues on the main thread. */
    private fun startInstall(uuid: UUID) {
        val prefs = getDevicePrefs()
        val catalog = OnePlusWatchfaceCatalog.faces(prefs.getString(OnePlusWatchCoordinator.PREF_WF_SKU, null),
            prefs.getString(OnePlusWatchCoordinator.PREF_WF_ALBUM, null), prefs.getInt(OnePlusWatchCoordinator.PREF_WF_ROM, -1).takeIf { it >= 0 })
        val face = catalog.firstOrNull { it.uuid == uuid }
        if (face != null && face.builtIn) {
            // the photo face is in the firmware: making it current adds it back
            handler.post {
                if (watchfaceMax > 0 && watchfaces.size >= watchfaceMax) {
                    GB.toast(context, context.getString(R.string.oneplus_wf_no_space_count, watchfaces.size, watchfaceMax), Toast.LENGTH_LONG, GB.ERROR)
                    return@post
                }
                LOG.info("Adding the built-in watch face {} back", face.key)
                send("restore watch face ${face.key}", OnePlusWatchface.SERVICE, OnePlusWatchface.CMD_BASE_EVENT,
                    OnePlusWatchface.setCurrent(face.key, 0))
            }
            return
        }
        val data = face?.table?.let { OnePlusWatchfaceCatalog.buildPackage(it) }
        handler.post {
            if (face == null || data == null) {
                LOG.warn("Install: watch face {} not found in the catalog", uuid)
                GB.toast(context, context.getString(R.string.oneplus_wf_not_available), Toast.LENGTH_LONG, GB.ERROR)
                return@post
            }
            if (install != null || photoUpload != null || fileTransfer.isUploading) {
                GB.toast(context, context.getString(R.string.oneplus_wf_busy), Toast.LENGTH_LONG, GB.WARN)
                return@post
            }
            if (watchfaceMax > 0 && watchfaces.size >= watchfaceMax) {
                LOG.info("Install: watch full ({} of {})", watchfaces.size, watchfaceMax)
                GB.toast(context, context.getString(R.string.oneplus_wf_no_space_count, watchfaces.size, watchfaceMax), Toast.LENGTH_LONG, GB.ERROR)
                return@post
            }
            install = face
            installData = data
            installLastPercent = -1
            LOG.info("Installing watch face {} ({}, {} bytes)", face.name, face.key, data.size)
            gbDevice.setBusyTask(R.string.oneplus_wf_uploading, context)
            gbDevice.sendDeviceUpdateIntent(context)
            GB.updateInstallNotification(context.getString(R.string.oneplus_wf_upload_progress, face.name, 0), true, 0, context)
            send("ask watch face space", OnePlusWatchface.SERVICE, OnePlusWatchface.CMD_ASK_STATUS,
                OnePlusWatchface.askStatus(data.size, OnePlusWatchfaceCatalog.fileUnique(face.key)))
            armInstallTimeout()
        }
    }

    private var installData: ByteArray? = null

    private fun armInstallTimeout() {
        handler.removeCallbacks(installTimeout)
        handler.postDelayed(installTimeout, WATCHFACE_INSTALL_TIMEOUT_MS)
    }

    private fun onAskStatusResult(result: Int) {
        val face = install ?: return
        val data = installData ?: return
        when (result) {
            OnePlusWatchface.ASK_OK -> {
                LOG.info("Watch accepts {}, sending {} bytes", face.key, data.size)
                val started = upload(data, OnePlusWatchface.UPLOAD_URI, OnePlusWatchfaceCatalog.fileUnique(face.key), { percent ->
                    armInstallTimeout()
                    if (percent != installLastPercent) {
                        installLastPercent = percent
                        GB.updateInstallNotification(context.getString(R.string.oneplus_wf_upload_progress, face.name, percent), true, percent, context)
                    }
                }, ::onUploadDone)
                if (!started) finishInstall(false, context.getString(R.string.oneplus_wf_busy))
            }
            OnePlusWatchface.ASK_LOW_BATTERY -> finishInstall(false, context.getString(R.string.oneplus_wf_low_battery))
            OnePlusWatchface.ASK_NO_SPACE -> finishInstall(false, context.getString(R.string.oneplus_wf_no_space))
            else -> finishInstall(false, context.getString(R.string.oneplus_wf_install_failed, face.name) + " ($result)")
        }
    }

    private fun onUploadDone(state: Long) {
        val face = install ?: return
        if (state != 0L) {
            LOG.warn("Watch-face upload of {} failed, state {}", face.key, state)
            finishInstall(false, context.getString(R.string.oneplus_wf_install_failed, face.name) + " ($state)")
            return
        }
        LOG.info("Watch-face package {} sent, adding it", face.key)
        GB.updateInstallNotification(context.getString(R.string.oneplus_wf_installing, face.name), true, 100, context)
        send("add watch face ${face.key}", OnePlusWatchface.SERVICE, OnePlusWatchface.CMD_BASE_EVENT, OnePlusWatchface.addFace(face.key))
        armInstallTimeout()
    }

    private fun onInstallResult(key: String, result: Int) {
        val face = install
        LOG.info("Watch-face install result for {}: {}", key, result)
        // the watch names the face by the transfer's file id (MD5 of the package URL), not by its key
        if (face == null || (key.isNotEmpty() && key != face.key && key != OnePlusWatchfaceCatalog.fileUnique(face.key))) return
        when (result) {
            OnePlusWatchface.INSTALL_DONE -> finishInstall(true, context.getString(R.string.oneplus_wf_installed, face.name))
            OnePlusWatchface.INSTALL_CHECK_FAILED, OnePlusWatchface.INSTALL_FAILED ->
                finishInstall(false, context.getString(R.string.oneplus_wf_install_failed, face.name) + " ($result)")
            else -> armInstallTimeout() // checking / installing
        }
    }

    private fun finishInstall(ok: Boolean, message: String) {
        handler.removeCallbacks(installTimeout)
        handler.removeCallbacks(chunkRetry)
        if (install == null) return
        install = null
        installData = null
        fileTransfer.abortUpload(OnePlusFileTransfer.STATE_DISCONNECTED)
        gbDevice.unsetBusyTask()
        gbDevice.sendDeviceUpdateIntent(context)
        GB.updateInstallNotification(message, false, if (ok) 100 else 0, context)
        GB.toast(context, message, Toast.LENGTH_LONG, if (ok) GB.INFO else GB.ERROR)
        onAppInfoReq()
    }

    private fun handleWatchface(msg: OnePlusProtocol.Message) {
        val wf = try {
            OnePlusWatchface.parse(msg.command, msg.body)
        } catch (e: IllegalArgumentException) {
            LOG.warn("Watch face 13.{}: cannot decode {}", msg.command, hex(msg.body))
            return
        }
        if (wf.isAck) {
            LOG.info("Watch face 13.{} acked by the watch (error {})", wf.command, wf.errorCode)
            if (wf.command == OnePlusWatchface.CMD_BASE_EVENT && install == null) onAppInfoReq() // show the change
            return
        }
        send("watch face ack ${wf.command}", OnePlusWatchface.SERVICE, wf.command, OnePlusWatchface.ack(wf))
        when (wf.command) {
            OnePlusWatchface.CMD_DEVICE_INFO -> {
                val info = OnePlusWatchface.parseDeviceInfo(wf.body) ?: return
                val rom = OnePlusWatchface.romVersionCode(info.firmware)
                LOG.info("Watch-face device info: model={} sku={} firmware={} (code {}) screen {}x{}", info.model, info.sku, info.firmware, rom,
                    info.screenWidth, info.screenHeight)
                if (info.screenWidth > 0 && info.screenHeight > 0) {
                    screenWidth = info.screenWidth
                    screenHeight = info.screenHeight
                }
                val prefs = getDevicePrefs()
                if (info.model != null && info.sku != null && (prefs.getString(OnePlusWatchCoordinator.PREF_WF_MODEL, null) != info.model ||
                        prefs.getString(OnePlusWatchCoordinator.PREF_WF_SKU, null) != info.sku || prefs.getInt(OnePlusWatchCoordinator.PREF_WF_ROM, -1) != (rom ?: -1))) {
                    prefs.preferences.edit().putString(OnePlusWatchCoordinator.PREF_WF_MODEL, info.model)
                        .putString(OnePlusWatchCoordinator.PREF_WF_SKU, info.sku).putInt(OnePlusWatchCoordinator.PREF_WF_ROM, rom ?: -1).apply()
                }
            }
            OnePlusWatchface.CMD_SYNC -> {
                val list = OnePlusWatchface.parseFaceList(wf.body)
                if (list == null) {
                    LOG.info("Watch face list without faces: {}", hex(msg.body))
                    return
                }
                LOG.info("Watch faces: current={} max={} count={}", list.current, list.maxCount, list.faces.size)
                for (face in list.faces) LOG.info("  {}", face)
                watchfaces = list.faces
                watchfaceMax = list.maxCount
                watchfaceBuiltIn = setOfNotNull(list.album, list.outfit)
                watchfaceAlbum = list.album
                if (list.album != null && getDevicePrefs().getString(OnePlusWatchCoordinator.PREF_WF_ALBUM, null) != list.album) {
                    getDevicePrefs().preferences.edit().putString(OnePlusWatchCoordinator.PREF_WF_ALBUM, list.album).apply()
                }
                publishWatchfaces()
            }
            OnePlusWatchface.CMD_BASE_EVENT -> {
                val event = OnePlusWatchface.parseBaseEvent(wf.body)
                LOG.info("Watch face event from the watch: type={} faces={}", event?.first, event?.second)
                if (install == null) onAppInfoReq() // refresh
            }
            OnePlusWatchface.CMD_ASK_STATUS_RESULT -> {
                val (unique, result) = OnePlusWatchface.parseAskStatusResult(wf.body) ?: return
                LOG.info("Watch-face space check for {}: result {}", unique, result)
                onAskStatusResult(result)
            }
            OnePlusWatchface.CMD_INSTALL_RESULT -> {
                val (key, result) = OnePlusWatchface.parseInstallResult(wf.body) ?: return
                onInstallResult(key, result)
            }
            OnePlusPhotoFace.CMD_ALBUM -> {
                val (event, ids) = OnePlusPhotoFace.parseAlbumEvent(wf.body) ?: return
                LOG.info("Photo face album from the watch: event {} pictures {}", event, ids)
                if (event == OnePlusPhotoFace.EVENT_SYNC && ids != photoIds) {
                    setPhotoIds(ids)
                    publishWatchfaces() // refreshes the app manager
                }
            }
            else -> LOG.info("Watch face 13.{} from watch: {}", wf.command, hex(msg.body))
        }
    }

    // ---------------------------------------------------------------- photo face pictures

    /** Picture ids on the watch, from its last 13.5 album report (it follows every 13.3 list). */
    private var photoIds: List<String> = emptyList()
    private var screenWidth = OnePlusPhotoFace.DEFAULT_SIZE
    private var screenHeight = OnePlusPhotoFace.DEFAULT_SIZE

    /** Prepared pictures waiting to be sent: (id, RGB565 pixels). */
    private val photoQueue = ArrayDeque<Pair<String, ByteArray>>()
    private var photoUpload: String? = null
    private var photosSent = 0
    private var photosFailed = 0
    private val photoTimeout = Runnable { finishPhoto(false) }

    /** Remembers the watch's pictures; the device settings show their number (OnePlusWatchCoordinator). */
    private fun setPhotoIds(ids: List<String>) {
        photoIds = ids
        getDevicePrefs().preferences.edit().putString(OnePlusWatchCoordinator.PREF_PHOTO_IDS, ids.joinToString(",")).apply()
    }

    /** A picture picked in the device settings (Photo watch face, add pictures): convert it and queue it for the watch. */
    override fun onInstallApp(uri: Uri, options: Bundle) {
        val width = screenWidth
        val height = screenHeight
        Thread({
            val pixels = try {
                OnePlusPhotoFace.prepare(context, uri, width, height)
            } catch (e: Exception) {
                LOG.warn("Cannot read picture {}", uri, e)
                null
            }
            handler.post {
                if (pixels == null) {
                    LOG.warn("Photo face: picture {} could not be decoded", uri)
                    GB.toast(context, context.getString(R.string.oneplus_photo_unreadable), Toast.LENGTH_LONG, GB.ERROR)
                    return@post
                }
                val id = OnePlusPhotoFace.photoId(pixels)
                if (id in photoIds || photoQueue.any { it.first == id } || photoUpload == id) {
                    GB.toast(context, context.getString(R.string.oneplus_photo_duplicate), Toast.LENGTH_SHORT, GB.INFO)
                    return@post
                }
                if (photoIds.size + photoQueue.size + (if (photoUpload != null) 1 else 0) >= OnePlusPhotoFace.MAX_PHOTOS) {
                    GB.toast(context, context.getString(R.string.oneplus_photo_full, OnePlusPhotoFace.MAX_PHOTOS), Toast.LENGTH_LONG, GB.ERROR)
                    return@post
                }
                LOG.info("Photo face: queued picture {} ({} bytes)", id, pixels.size)
                photoQueue.add(id to pixels)
                sendNextPhoto()
            }
        }, "oneplus-photo").start()
    }

    private fun sendNextPhoto() {
        if (photoUpload != null) return
        if (install != null || fileTransfer.isUploading) {
            handler.postDelayed({ sendNextPhoto() }, 2000) // a watch face is being installed
            return
        }
        val (id, pixels) = photoQueue.removeFirstOrNull() ?: return
        photoUpload = id
        // no busy task: Gadgetbridge drops install requests (the next pictures) while a device is busy
        val started = upload(pixels, OnePlusPhotoFace.UPLOAD_URI, "$id.bmp", { percent ->
            handler.removeCallbacks(photoTimeout)
            handler.postDelayed(photoTimeout, WATCHFACE_INSTALL_TIMEOUT_MS)
            val text = context.getString(R.string.oneplus_photo_progress, photosSent + 1, photosSent + photosFailed + 1 + photoQueue.size, percent)
            GB.updateInstallNotification(text, true, percent, context)
        }) { state ->
            LOG.info("Photo face: picture {} sent, state {}", id, state)
            finishPhoto(state == 0L)
        }
        if (!started) {
            photoUpload = null
            photoQueue.addFirst(id to pixels)
            handler.postDelayed({ sendNextPhoto() }, 2000)
            return
        }
        handler.postDelayed(photoTimeout, WATCHFACE_INSTALL_TIMEOUT_MS)
    }

    private fun finishPhoto(ok: Boolean) {
        handler.removeCallbacks(photoTimeout)
        val id = photoUpload ?: return
        photoUpload = null
        if (fileTransfer.isUploading) fileTransfer.abortUpload(OnePlusFileTransfer.STATE_DISCONNECTED)
        if (ok) {
            photosSent++
            setPhotoIds(photoIds + id)
        } else {
            photosFailed++
        }
        if (photoQueue.isNotEmpty()) {
            sendNextPhoto()
            return
        }
        val failed = photosFailed
        val message = if (failed == 0) context.resources.getQuantityString(R.plurals.oneplus_photo_sent, photosSent, photosSent)
        else context.getString(R.string.oneplus_photo_failed, failed, photosSent + failed)
        if (photosSent > 0) showPhotoFace()
        photosSent = 0
        photosFailed = 0
        GB.updateInstallNotification(message, false, 100, context)
        GB.toast(context, message, Toast.LENGTH_LONG, if (failed == 0) GB.INFO else GB.ERROR)
        onAppInfoReq() // the watch answers with its list and album
    }

    /**
     * After new pictures arrived: makes the photo face current, in the layout it had (time below or at the side).
     * Nothing if it is already shown; if it was removed, this adds it back (it is in the firmware).
     */
    private fun showPhotoFace() {
        val album = watchfaceAlbum ?: getDevicePrefs().getString(OnePlusWatchCoordinator.PREF_WF_ALBUM, null) ?: return
        val face = watchfaces.firstOrNull { it.unique == album }
        if (face?.isCurrent == true) return
        val style = face?.style ?: 0
        LOG.info("Photo face: switching to it ({}, style {})", album, style)
        send("show photo face", OnePlusWatchface.SERVICE, OnePlusWatchface.CMD_BASE_EVENT, OnePlusWatchface.setCurrent(album, style))
    }

    /** Device settings, "install a watch face": the picked face's key; the setting is cleared again. */
    private fun installFromSettings() {
        val key = getDevicePrefs().getString(OnePlusWatchCoordinator.PREF_WF_INSTALL, "")
        if (key.isNullOrEmpty()) return
        getDevicePrefs().preferences.edit().putString(OnePlusWatchCoordinator.PREF_WF_INSTALL, "").apply()
        onAppStart(OnePlusWatchface.uuidOf(key), true) // installed: switch to it; else install
    }

    /** Device settings: remove all pictures from the photo face. */
    private fun clearPhotos() {
        LOG.info("Photo face: removing all pictures")
        send("clear photos", OnePlusWatchface.SERVICE, OnePlusPhotoFace.CMD_ALBUM, OnePlusPhotoFace.deleteAllMessage())
        setPhotoIds(emptyList())
        handler.postDelayed({ onAppInfoReq() }, 1000)
    }

    private fun publishWatchfaces() {
        val entries = watchfaceEntries()
        val apps = entries.map { e ->
            // built-in faces stay WATCHFACE: the installed tab lists only that type (deleting them is refused below)
            val current = e.face.isCurrent && e.face.style == e.style
            GBDeviceApp(e.uuid, if (current) "${e.name} \u2713" else e.name, "", e.face.unique, GBDeviceApp.Type.WATCHFACE)
        }
        evaluateGBDeviceEvent(GBDeviceEventAppInfo().apply { this.apps = apps.toTypedArray() })
    }

    // ---------------------------------------------------------------- music control (watch -> phone)

    private fun handleMusic(msg: OnePlusProtocol.Message) {
        when (msg.command) {
            OnePlusMusic.CMD_CONTROL, OnePlusMusic.CMD_VOLUME_STEP -> {
                val event = OnePlusMusic.controlEvent(msg.command, msg.body)
                LOG.info("Music control 8.{} from watch: {}", msg.command, event ?: "unknown " + hex(msg.body))
                when {
                    event == null -> {}
                    mediaApps.active && event != GBDeviceEventMusicControl.Event.VOLUMEUP &&
                        event != GBDeviceEventMusicControl.Event.VOLUMEDOWN ->
                        if (!mediaApps.control(event)) LOG.info("Music control dropped: none of the chosen media apps has a session")
                    else -> evaluateGBDeviceEvent(GBDeviceEventMusicControl(event))
                }
            }
            OnePlusMusic.CMD_VOLUME_SET -> setMusicVolume(msg.body)
            OnePlusMusic.CMD_REQUEST_INFO -> {
                val info = musicTotalInfo()
                LOG.info("Watch asks for the now-playing info, playing={} {}", musicPlaying, musicSpec)
                send("music info reply", OnePlusMusic.SERVICE, OnePlusMusic.CMD_INFO_REPLY, OnePlusMusic.infoReply(musicPlaying, info))
                lastMusicInfo = info
            }
            else -> LOG.info("Music 8.{} from watch, not handled: {}", msg.command, hex(msg.body))
        }
    }

    // ---------------------------------------------------------------- music info (phone -> watch)

    private var musicSpec: MusicSpec? = null
    private var musicPlaying = false
    /** The last now-playing info sent, so repeated updates with nothing new are not sent again. */
    private var lastMusicInfo: ByteArray? = null

    /** Device setting "Media apps": when apps are chosen, music info comes from their session, not Gadgetbridge. */
    private val mediaApps by lazy {
        OnePlusMediaApps(context, handler) { spec, playing ->
            musicSpec = spec
            musicPlaying = playing
            sendMusicInfo()
        }
    }

    private fun applyMediaApps() {
        mediaApps.setAllowed(getDevicePrefs().getStringSet(OnePlusWatchCoordinator.PREF_MEDIA_APPS, emptySet()))
    }

    override fun onSetMusicInfo(musicSpec: MusicSpec) {
        if (mediaApps.active) return
        this.musicSpec = musicSpec
        sendMusicInfo()
    }

    override fun onSetMusicState(stateSpec: MusicStateSpec) {
        if (mediaApps.active) return
        musicPlaying = stateSpec.state.toInt() == MusicStateSpec.STATE_PLAYING
        sendMusicInfo()
    }

    override fun onSetPhoneVolume(volume: Float) {
        if (lastMusicInfo != null) sendMusicInfo()
    }

    private fun musicTotalInfo(): ByteArray {
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val volume = audio?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: 0
        val max = audio?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: 0
        return OnePlusMusic.totalInfo(musicSpec, musicPlaying, volume, max)
    }

    /** 8.3 with the now-playing info; 8.6 once when the player goes away. */
    private fun sendMusicInfo() {
        if (OnePlusMusic.isEmpty(musicSpec) && !musicPlaying) {
            if (lastMusicInfo != null) {
                LOG.info("Music closed")
                send("music closed", OnePlusMusic.SERVICE, OnePlusMusic.CMD_CLOSED, ByteArray(0))
                lastMusicInfo = null
            }
            return
        }
        val info = musicTotalInfo()
        if (lastMusicInfo?.contentEquals(info) == true) return
        LOG.debug("Music info to watch: playing={} {}", musicPlaying, musicSpec)
        send("music info", OnePlusMusic.SERVICE, OnePlusMusic.CMD_TOTAL_INFO, info)
        lastMusicInfo = info
    }

    // ---------------------------------------------------------------- navigation (phone -> watch)

    private var lastNavigation: Triple<String, String, Int>? = null
    private var lastNavigationAt = 0L

    /**
     * Gadgetbridge's parsed navigation (Google Maps, OsmAnd, CoMaps) as a navigation card:
     * a 2.112 card with distance, instruction and one of the watch's built-in arrows (see [OnePlusNavigation]).
     */
    override fun onSetNavigationInfo(navigationInfoSpec: NavigationInfoSpec) {
        val distance = navigationInfoSpec.distanceToTurn?.trim().orEmpty()
        val instruction = navigationInfoSpec.instruction?.trim().orEmpty()
        if (distance.isEmpty() && instruction.isEmpty()) {
            // Maps removes and re-posts its notification every few seconds while navigating; only end
            // navigation on the watch when it stays away.
            if (lastNavigation != null) {
                handler.removeCallbacks(endNavigation)
                handler.postDelayed(endNavigation, NAVIGATION_END_DELAY_MS)
            }
            return
        }
        handler.removeCallbacks(endNavigation)
        val now = System.currentTimeMillis()
        val update = Triple(distance, instruction, navigationInfoSpec.nextAction)
        if (update == lastNavigation) return
        // a new instruction goes out at once; a distance that is only counting down at most every few seconds
        val last = lastNavigation
        if (last != null && instruction == last.second && update.third == last.third &&
            now - lastNavigationAt < NAVIGATION_MIN_INTERVAL_MS) return
        LOG.info("Navigation to watch: '{}' '{}' (next action {} -> arrow {}, ETA {})", distance, instruction,
            navigationInfoSpec.nextAction, OnePlusNavigation.arrowId(navigationInfoSpec.nextAction), navigationInfoSpec.ETA)
        send("navigation", OnePlusProtocol.SERVICE_NOTIFICATION, OnePlusNavigation.CMD_FLASHBACK,
            OnePlusNavigation.show(distance, instruction, navigationInfoSpec.nextAction, NAVIGATION_APP_NAME))
        lastNavigation = update
        lastNavigationAt = now
    }

    private val endNavigation = Runnable {
        if (lastNavigation == null) return@Runnable
        LOG.info("Navigation ended")
        send("navigation end", OnePlusProtocol.SERVICE_NOTIFICATION, OnePlusNavigation.CMD_FLASHBACK, OnePlusNavigation.close())
        lastNavigation = null
    }

    /** 8.17: the watch's volume slider. Scaled to the phone's range when the watch says its maximum. */
    private fun setMusicVolume(body: ByteArray) {
        val (current, watchMax) = OnePlusMusic.volume(body)
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val volume = (if (watchMax != null && watchMax > 0 && watchMax != max) current * max / watchMax else current).coerceIn(0, max)
        LOG.info("Music volume from watch: {} (watch max {}) -> {}/{}", current, watchMax, volume, max)
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, volume, 0)
    }

    // ---------------------------------------------------------------- first-time setup (OOBE)

    private var oobeStarted = false

    /** The watch repeats an empty 11.12 while it sits on its pairing/setup screen: answer with the setup steps. */
    private fun handleOobe(msg: OnePlusProtocol.Message) {
        if (msg.command == OnePlusProtocol.CMD_OOBE_WAITING && !oobeStarted) {
            oobeStarted = true
            LOG.info("Watch is waiting for setup: starting OOBE sequence")
            val b = createTransactionBuilder("oobe")
            b.write(*OnePlusProtocol.frame(OnePlusProtocol.SERVICE_DEVICE, OnePlusProtocol.CMD_BIND_REQUEST))
            b.sleep(700)
            b.write(*OnePlusProtocol.frame(OnePlusProtocol.SERVICE_OOBE, OnePlusProtocol.CMD_OOBE_START_SETTING, Proto.encode(1 to 1L, 2 to 2L)))
            b.sleep(700)
            b.write(*OnePlusProtocol.frame(OnePlusProtocol.SERVICE_OOBE, OnePlusProtocol.CMD_OOBE_CONNECT_RESULT, Proto.encode(2 to 2L)))
            b.sleep(700)
            b.write(*OnePlusProtocol.frame(OnePlusProtocol.SERVICE_OOBE, OnePlusProtocol.CMD_OOBE_GET_STATUS))
            b.sleep(1500)
            // wrist side (0/1), then the capability-sync handshake
            b.write(*OnePlusProtocol.frame(OnePlusProtocol.SERVICE_OOBE, OnePlusProtocol.CMD_OOBE_HAND, Proto.encode(1 to 1L)))
            b.sleep(1500)
            b.write(*OnePlusProtocol.frame(OnePlusProtocol.SERVICE_OOBE, OnePlusProtocol.CMD_OOBE_SYNC_START,
                Proto.encode(5 to 11L, 4 to 10L, 6 to 9L, 3 to 12L, 2 to 13L, 9 to 1L)))
            b.sleep(1500)
            b.write(*OnePlusProtocol.frame(OnePlusProtocol.SERVICE_OOBE, OnePlusProtocol.CMD_OOBE_SYNC_END,
                Proto.encode(5 to 10L, 2 to 11L, 6 to 9L, 4 to 12L, 9 to 1L)))
            b.sleep(1500)
            b.write(*OnePlusProtocol.frame(OnePlusProtocol.SERVICE_OOBE, OnePlusProtocol.CMD_OOBE_SYNC_FINISH,
                Proto.encode(5 to 10L, 2 to 11L, 6 to 9L, 4 to 12L, 9 to 1L)))
            b.sleep(1500)
            b.write(*OnePlusProtocol.frame(OnePlusProtocol.SERVICE_OOBE, OnePlusProtocol.CMD_OOBE_TRANSFER_STATE, Proto.encode(1 to 18L)))
            b.sleep(1500)
            b.write(*OnePlusProtocol.frame(OnePlusProtocol.SERVICE_OOBE, OnePlusProtocol.CMD_OOBE_GET_STATUS))
            b.queue()
        }
    }

    private fun onHelloReply() {
        LOG.info("Watch is ready")
        requestDeviceInfo()
        requestBattery()
        syncTime()
        sendCallState(CALL_STATUS_ENDED, "", null)
        sendSimState()
        requestHistory()
        requestWorkouts()
        applyHeartRateMonitoring()
        handler.post { applyMediaApps() } // media sessions are followed on the main thread
    }

    // ---------------------------------------------------------------- time sync

    private val mac: String get() = gbDevice.address.uppercase()

    override fun onSetTime() {
        syncTime()
    }

    /**
     * 1.5 in two steps: first the clock, then the timezone.
     * The timezone offset goes on the wire in half-minute units (UTC+2 = 120 min is sent as 240).
     */
    private fun syncTime() {
        val prefs = getDevicePrefs().preferences
        val now = System.currentTimeMillis() / 1000
        val oldTime = prefs.getLong(PREF_LAST_TIME_SYNC, now)
        val tz = TimeZone.getDefault()
        val offset = tz.getOffset(System.currentTimeMillis()) / 60_000 * 2
        val oldOffset = prefs.getInt(PREF_LAST_TZ_OFFSET, offset)

        val gmt = Proto.encode(1 to Proto.encode(1 to now, 2 to oldTime))
        val sys = Proto.encode(2 to Proto.encode(1 to now, 2 to oldTime, 3 to offset.toLong(), 4 to oldOffset.toLong(), 6 to tz.id))
        val b = createTransactionBuilder("time sync")
        b.write(*OnePlusProtocol.frame(OnePlusProtocol.SERVICE_DEVICE, OnePlusProtocol.CMD_TIME_SYNC, Proto.encode(1 to 4L, 5 to gmt)))
        b.sleep(400)
        b.write(*OnePlusProtocol.frame(OnePlusProtocol.SERVICE_DEVICE, OnePlusProtocol.CMD_TIME_SYNC, Proto.encode(1 to 4L, 5 to sys)))
        b.queue()
        prefs.edit().putLong(PREF_LAST_TIME_SYNC, now).putInt(PREF_LAST_TZ_OFFSET, offset).apply()
        LOG.info("Time sync sent: {} offset={} half-minutes", tz.id, offset)
    }

    // ---------------------------------------------------------------- battery and device info

    private fun requestBattery() {
        send("battery", OnePlusProtocol.SERVICE_DEVICE, OnePlusProtocol.CMD_BATTERY, Proto.encode(1 to mac))
    }

    /** 1.8: {1: percent, 2: mac, 3: charging}; also pushed by the watch when the level changes. */
    private fun onBattery(body: ByteArray) {
        val f = Proto.decode(body)
        val level = Proto.long(f, 1)?.toInt() ?: return
        val charging = (Proto.long(f, 3) ?: 0L) != 0L
        val event = GBDeviceEventBatteryInfo()
        event.level = level.coerceIn(0, 100)
        event.state = when {
            charging -> BatteryState.BATTERY_CHARGING
            level <= 15 -> BatteryState.BATTERY_LOW
            else -> BatteryState.BATTERY_NORMAL
        }
        evaluateGBDeviceEvent(event)
    }

    private fun requestDeviceInfo() {
        send("device info", OnePlusProtocol.SERVICE_DEVICE, OnePlusProtocol.CMD_DEVICE_INFO, Proto.encode(1 to mac, 13 to mac))
    }

    /** 1.7 reply: 7 = firmware, 21 = full firmware build, 10 = model, 20 = hardware version. */
    private fun onDeviceInfo(body: ByteArray) {
        val f = Proto.decode(body)
        Proto.string(f, 10)?.takeIf { it.isNotBlank() }?.let { renameToModel(it) }
        val event = GBDeviceEventVersionInfo()
        event.fwVersion = Proto.string(f, 21) ?: Proto.string(f, 7) ?: return
        event.hwVersion = Proto.string(f, 20) ?: Proto.string(f, 10)
        evaluateGBDeviceEvent(event)
    }

    /**
     * The watch advertises as "OnePlus Watch XXXX", the last 4 hex digits of its Bluetooth address, which is the name
     * Gadgetbridge picks up when pairing. Named after the model instead ("OnePlus Watch W301", from device info field 10,
     * "W301GB", without the region letters).
     * A user alias still takes precedence.
     */
    private fun renameToModel(model: String) {
        val name = MODEL_NAME_PREFIX + model.replace(Regex("[A-Z]+$"), "") // W301GB -> W301 (no region letters)
        if (gbDevice.name == name) return
        LOG.info("Renaming {} to {}", gbDevice.name, name)
        gbDevice.setName(name)
        try {
            OnePlusDatabase.acquire(context).use { DBHelper.getDevice(gbDevice, it.daoSession) } // stores the new name
        } catch (e: Exception) {
            LOG.warn("Cannot store the device name", e)
        }
        gbDevice.sendDeviceUpdateIntent(context)
    }

    // ---------------------------------------------------------------- find my phone

    private var findPhoneActive = false
    private val findPhoneStop = Runnable {
        findPhoneActive = false
        evaluateGBDeviceEvent(GBDeviceEventFindPhone().also { it.event = GBDeviceEventFindPhone.Event.STOP })
    }

    /**
     * While the watch's find-phone screen is open it sends an empty 1.15 about once a second (captured on a real
     * watch). The first one starts the phone ringing; the ringing stops when the messages stop arriving.
     */
    private fun onFindPhone() {
        if (!findPhoneActive) {
            findPhoneActive = true
            LOG.info("Find phone requested by watch")
            evaluateGBDeviceEvent(GBDeviceEventFindPhone().also { it.event = GBDeviceEventFindPhone.Event.START })
        }
        handler.removeCallbacks(findPhoneStop)
        handler.postDelayed(findPhoneStop, FIND_PHONE_TIMEOUT_MS)
    }

    // ---------------------------------------------------------------- phone calls (experimental)

    /**
     * Tells the watch about the state of a phone call with the 6.1 message. The status values follow the
     * app's mapping of the Android call state (ringing 1, off-hook 2, idle 3); they have not been verified on a watch,
     * which may also handle calls through the Bluetooth hands-free profile on its own.
     */
    override fun onSetCallState(callSpec: CallSpec) {
        val status = when (callSpec.command) {
            CallSpec.CALL_INCOMING -> CALL_STATUS_RINGING
            CallSpec.CALL_OUTGOING, CallSpec.CALL_START, CallSpec.CALL_ACCEPT -> CALL_STATUS_ACTIVE
            CallSpec.CALL_END, CallSpec.CALL_REJECT -> CALL_STATUS_ENDED
            else -> return
        }
        LOG.info("Call state to watch: command={} status={}", callSpec.command, status)
        sendCallState(status, callSpec.number ?: "", callSpec.name)
    }

    /**
     * Call state: {1 status, 2 number, 4 subscription id, 9 is contact, 10 name, 13 primary}. The "primary" flag is
     * set as in the one captured 6.1 message (an "ended" status sent right after the time sync).
     */
    private fun sendCallState(status: Int, number: String, name: String?) {
        val fields = ArrayList<Pair<Int, Any>>()
        fields.add(1 to status.toLong())
        if (number.isNotEmpty()) fields.add(2 to number)
        fields.add(4 to voiceSubscriptionId().toLong())
        if (!name.isNullOrEmpty()) {
            fields.add(9 to 1L)
            fields.add(10 to name)
        }
        fields.add(13 to 1L)
        send("call state", OnePlusProtocol.SERVICE_CALL, OnePlusProtocol.CMD_CALL_STATE, Proto.encode(*fields.toTypedArray()))
    }

    /** 6.6: the SIM slots of the phone: list {1 slot, 2 subscription id, 5 SIM state, 6 default voice card}, 2 primary. */
    private fun sendSimState() {
        val tm = context.getSystemService(android.telephony.TelephonyManager::class.java) ?: return
        val voiceId = voiceSubscriptionId()
        val entries = ArrayList<Pair<Int, Any>>()
        for (slot in 0 until tm.phoneCount) {
            val subId = try {
                context.getSystemService(android.telephony.SubscriptionManager::class.java)
                    ?.getSubscriptionIds(slot)?.firstOrNull() ?: -1
            } catch (e: SecurityException) { -1 }
            if (subId == -1) continue
            val state = tm.createForSubscriptionId(subId).simState
            entries.add(1 to Proto.encode(1 to slot.toLong(), 2 to subId.toLong(), 5 to state.toLong(), 6 to if (subId == voiceId) 1L else 0L))
        }
        entries.add(2 to 1L)
        LOG.info("SIM state to watch: {} slot(s)", entries.size - 1)
        send("sim state", OnePlusProtocol.SERVICE_CALL, OnePlusProtocol.CMD_SIM_STATE, Proto.encode(*entries.toTypedArray()))
    }

    private fun voiceSubscriptionId(): Int = android.telephony.SubscriptionManager.getDefaultVoiceSubscriptionId().let { if (it < 0) 0 else it }

    /** 6.2 from the watch (presumably answer / reject / hang up / mute): only logged until the values are known. */
    private fun handleCall(msg: OnePlusProtocol.Message) {
        val f = Proto.decode(msg.body)
        LOG.info("Call message from watch: 6.{} status={} mute={}", msg.command, Proto.long(f, 1), Proto.long(f, 3))
        if (msg.command == OnePlusProtocol.CMD_SIM_STATE) sendSimState()
    }

    // ---------------------------------------------------------------- weather

    override fun onSendWeather() {
        val spec = Weather.getWeatherSpec() ?: return
        LOG.info("Weather from Gadgetbridge: {} {}K code {}", spec.location, spec.currentTemp, spec.currentConditionCode)
        send("weather city list", OnePlusProtocol.SERVICE_WEATHER, OnePlusWeather.CMD_CITY_LIST, OnePlusWeather.cityList(spec))
        send("weather detail", OnePlusProtocol.SERVICE_WEATHER, OnePlusWeather.CMD_DETAIL, OnePlusWeather.weatherDetail(OnePlusWeather.CITY_KEY, spec))
    }

    /** The watch asks for the city list (9.1), a city's weather (9.2) and the phone location (9.5). */
    private fun handleWeather(msg: OnePlusProtocol.Message) {
        val spec = Weather.getWeatherSpec()
        LOG.info("Weather request from watch: 9.{} body={}", msg.command, msg.body.joinToString("") { "%02x".format(it) })
        when (msg.command) {
            OnePlusWeather.CMD_CITY_LIST ->
                if (spec != null) send("weather city list", OnePlusProtocol.SERVICE_WEATHER, OnePlusWeather.CMD_CITY_LIST, OnePlusWeather.cityList(spec))
            OnePlusWeather.CMD_DETAIL -> {
                val key = Proto.string(Proto.decode(msg.body), 1) ?: OnePlusWeather.CITY_KEY
                if (spec != null) send("weather detail", OnePlusProtocol.SERVICE_WEATHER, OnePlusWeather.CMD_DETAIL, OnePlusWeather.weatherDetail(key, spec))
            }
            OnePlusWeather.CMD_LOCATION ->
                send("weather location", OnePlusProtocol.SERVICE_WEATHER, OnePlusWeather.CMD_LOCATION, OnePlusWeather.location(spec))
        }
    }

    /**
     * 4.14: the watch wants the sea-level air pressure to calibrate its altitude. Here it comes from the
     * weather data (sea-level pressure, hPa); without weather data the request is not answered.
     */
    private fun onAirPressureRequest(msg: OnePlusProtocol.Message) {
        val spec = Weather.getWeatherSpec()
        LOG.info("Air pressure request from watch: body={}, weather pressure={}", hex(msg.body), spec?.pressure)
        if (spec == null || spec.pressure <= 0f) return
        send("air pressure", OnePlusProtocol.SERVICE_WORKOUT, OnePlusWeather.CMD_AIR_PRESSURE, OnePlusWeather.airPressure(spec.pressure))
    }

    /**
     * 25.5: the watch asks for satellite assist (AGPS) files, which would have to come from an online service.
     * Gadgetbridge does not fetch them, so the request is answered with "failed" (25.6,
     * error 100001) and the watch falls back to a normal, slower, GPS fix.
     */
    private fun handleAgps(msg: OnePlusProtocol.Message) {
        LOG.info("AGPS message from watch: 25.{} body={}", msg.command, hex(msg.body))
        if (msg.command != OnePlusWeather.CMD_AGPS_REQUEST) return
        val combo = Proto.long(Proto.decode(msg.body), 3) ?: 0L
        send("agps unavailable", OnePlusProtocol.SERVICE_LOCATION, OnePlusWeather.CMD_AGPS_INFO, OnePlusWeather.agpsUnavailable(combo))
    }

    // ---------------------------------------------------------------- notifications

    override fun onNotification(notificationSpec: NotificationSpec) {
        val pkg = notificationSpec.sourceAppId ?: "nodomain.freeyourgadget.gadgetbridge"
        val title = notificationSpec.title ?: notificationSpec.sender ?: notificationSpec.sourceName ?: ""
        val text = notificationSpec.body ?: notificationSpec.subject ?: ""
        sentNotifications[notificationSpec.id] = notificationSpec

        val body = notificationPostBody(
            notificationSpec.id, pkg, title, text, notificationSpec.`when` / 1000, notificationSpec.sourceName ?: pkg, canReply = true,
        )
        send("notification", OnePlusProtocol.SERVICE_NOTIFICATION, OnePlusProtocol.CMD_NOTIFICATION_POST, body)
    }

    override fun onDeleteNotification(id: Int) {
        val spec = sentNotifications.remove(id) ?: return
        val pkg = spec.sourceAppId ?: return
        send("remove notification", OnePlusProtocol.SERVICE_NOTIFICATION, OnePlusProtocol.CMD_NOTIFICATION_REMOVE, notificationRemoveBody(id, pkg))
    }

    /** BleNotificationPosted {1 id, 3 package, 5 title, 6 text, 7 post time (s), 9 app name, 11 can reply, 12 key}. */
    private fun notificationPostBody(id: Int, pkg: String, title: String, text: String, postTime: Long, appName: String, canReply: Boolean): ByteArray {
        val fields = arrayListOf<Pair<Int, Any>>(1 to id.toLong(), 3 to pkg, 5 to title, 6 to text, 7 to postTime, 9 to appName)
        if (canReply) fields += 11 to 1L
        fields += 12 to notificationKey(id, pkg)
        return Proto.encode(*fields.toTypedArray())
    }

    /** BleNotificationRemoved {1 id, 3 package, 6 key}. */
    private fun notificationRemoveBody(id: Int, pkg: String): ByteArray =
        Proto.encode(1 to id.toLong(), 3 to pkg, 6 to notificationKey(id, pkg))

    private fun notificationKey(id: Int, pkg: String) = "0|$pkg|$id|null|10000"

    private fun handleNotification(msg: OnePlusProtocol.Message) {
        val fields = Proto.decode(msg.body)
        val id = Proto.long(fields, 1)?.toInt() ?: return
        when (msg.command) {
            OnePlusProtocol.CMD_NOTIFICATION_REPLY -> {
                val text = Proto.string(fields, 5) ?: return
                LOG.info("Quick reply from watch for notification {}", id)
                val event = GBDeviceEventNotificationControl()
                event.handle = id.toLong()
                event.event = GBDeviceEventNotificationControl.Event.REPLY
                event.reply = text
                val spec = sentNotifications[id]
                if (spec != null) {
                    val replyAction = spec.attachedActions?.firstOrNull { it?.isReply == true }
                    if (replyAction != null) {
                        event.handle = replyAction.handle
                    } else {
                        event.phoneNumber = spec.phoneNumber
                    }
                }
                evaluateGBDeviceEvent(event)
            }
            OnePlusProtocol.CMD_NOTIFICATION_DISMISSED -> {
                val event = GBDeviceEventNotificationControl()
                event.handle = id.toLong()
                event.event = GBDeviceEventNotificationControl.Event.DISMISS
                evaluateGBDeviceEvent(event)
            }
        }
    }

    // ---------------------------------------------------------------- heart rate history

    override fun onFetchRecordedData(dataTypes: Int) {
        requestBattery()
        requestHistory()
        requestWorkouts()
    }

    /**
     * One history type (heart rate, SpO2, sleep, activity). All are fetched the same way: the query `5.n {1 from, 2 to}`
     * is answered with `{1 packet count, 2 start}`, then each packet is asked for with `5.(n+1) {1 index, 2 start}`. The
     * watch only answers packets that hold data, so the samples are stored once no packet arrived for a moment. The sync
     * point moves to "now" only when storing worked.
     */
    private inner class History<T>(
        val queryCmd: Int,
        val pref: String,
        /** First sync: how far back (s). Later syncs start this long before the last one (s). */
        val firstSync: Long,
        val overlap: Long,
        val maxPackets: Int,
        val save: (DaoSession, List<T>) -> Unit,
    ) {
        val samples = ArrayList<T>()
        private val flush = Runnable { store() }

        fun request() {
            val now = System.currentTimeMillis() / 1000
            val last = getDevicePrefs().getLong(pref, 0L)
            val from = if (last > 0) last - overlap else now - firstSync
            send("history 5.$queryCmd", OnePlusProtocol.SERVICE_FITNESS, queryCmd, Proto.encode(1 to from, 2 to now))
        }

        fun onIndex(body: ByteArray) {
            val f = Proto.decode(body)
            val total = Proto.long(f, 1)?.toInt() ?: 0
            val start = Proto.long(f, 2) ?: return
            LOG.info("History 5.{}: {} packets from {}", queryCmd, total, start)
            for (i in 1..minOf(total, maxPackets)) {
                send("history 5.${queryCmd + 1} #$i", OnePlusProtocol.SERVICE_FITNESS, queryCmd + 1, Proto.encode(1 to i.toLong(), 2 to start))
            }
            storeAfter(HISTORY_INDEX_QUIET_MS)
        }

        fun onPacket() = storeAfter(HISTORY_PACKET_QUIET_MS)

        private fun storeAfter(ms: Long) {
            handler.removeCallbacks(flush)
            handler.postDelayed(flush, ms)
        }

        private fun store() {
            val now = System.currentTimeMillis() / 1000
            if (samples.isNotEmpty()) {
                val batch = ArrayList(samples)
                samples.clear()
                try {
                    OnePlusDatabase.acquire(context).use { db -> save(db.daoSession, batch) }
                    LOG.info("History 5.{}: stored {} samples", queryCmd, batch.size)
                    GB.signalActivityDataFinish(gbDevice)
                } catch (e: Exception) {
                    LOG.error("History 5.{}: storing {} samples failed", queryCmd, batch.size, e)
                    return
                }
            }
            getDevicePrefs().preferences.edit().putLong(pref, now).apply()
        }
    }

    private val heartRateHistory = History<GenericHeartRateSample>(OnePlusProtocol.CMD_HR_QUERY, PREF_LAST_HR_SYNC,
        DAY, HR_SYNC_OVERLAP, Int.MAX_VALUE) { session, samples -> GenericHeartRateSampleProvider(gbDevice, session).addSamples(samples) }
    private val spo2History = History<GenericSpo2Sample>(OnePlusProtocol.CMD_SPO2_QUERY, PREF_LAST_SPO2_SYNC,
        14 * DAY, DAY, MAX_PACKETS) { session, samples -> GenericSpo2SampleProvider(gbDevice, session).addSamples(samples) }
    // later syncs re-ask from one day before the last one: a night spans midnight
    private val sleepHistory = History<GenericSleepStageSample>(OnePlusProtocol.CMD_SLEEP_QUERY, PREF_LAST_SLEEP_SYNC,
        14 * DAY, DAY, MAX_PACKETS) { session, samples -> GenericSleepStageSampleProvider(gbDevice, session).addSamples(samples) }
    private val activityHistory = History<OnePlusActivitySample>(OnePlusProtocol.CMD_ACTIVITY_QUERY, PREF_LAST_ACTIVITY_SYNC,
        14 * DAY, DAY, MAX_PACKETS) { session, samples -> session.onePlusActivitySampleDao.insertOrReplaceInTx(samples) }

    private fun requestHistory() {
        for (history in listOf(heartRateHistory, spo2History, sleepHistory, activityHistory)) history.request()
    }

    /** (userId, deviceId) */
    private fun idsOrNull(): Pair<Long, Long>? = try {
        OnePlusDatabase.acquire(context).use { db ->
            Pair(DBHelper.getUser(db.daoSession).id!!, DBHelper.getDevice(gbDevice, db.daoSession).id!!)
        }
    } catch (e: Exception) {
        LOG.error("Cannot resolve user/device ids", e)
        null
    }

    /** 5.12, see [OnePlusProtocol.parseHeartRate]. */
    private fun onHeartRatePacket(body: ByteArray) {
        val ids = idsOrNull() ?: return
        for (r in OnePlusProtocol.parseHeartRate(body)) {
            heartRateHistory.samples.add(GenericHeartRateSample(r.timestamp * 1000, ids.second, ids.first, r.bpm))
        }
        heartRateHistory.onPacket()
    }

    // ---------------------------------------------------------------- heart-rate monitoring mode + polling

    private val handler = Handler(Looper.getMainLooper())

    private val hrPollTask = object : Runnable {
        override fun run() {
            heartRateHistory.request()
            handler.postDelayed(this, hrPollIntervalMs)
        }
    }
    private var hrPollIntervalMs = 0L

    override fun onSendConfiguration(config: String) {
        super.onSendConfiguration(config)
        when (config) {
            OnePlusWatchCoordinator.PREF_HR_MONITORING -> applyHeartRateMonitoring()
            OnePlusWatchCoordinator.PREF_MEDIA_APPS -> handler.post { applyMediaApps() }
            OnePlusWatchCoordinator.PREF_WF_INSTALL -> handler.post { installFromSettings() }
            OnePlusWatchCoordinator.ACTION_PHOTO_CLEAR -> handler.post { clearPhotos() }
        }
    }

    /**
     * Off / Smart / Continuous. The watch is told to measure automatically
     * (HeartRateMeasure{sw, interval}: interval 3 = AI smart monitoring, 4 = real-time monitoring),
     * and Gadgetbridge pulls the heart-rate history every 10 min / every minute.
     */
    private fun applyHeartRateMonitoring() {
        val prefs = getDevicePrefs()
        val mode = prefs.getString(OnePlusWatchCoordinator.PREF_HR_MONITORING, OnePlusWatchCoordinator.HR_MODE_OFF)
        val applied = prefs.getString(PREF_HR_APPLIED, "")
        val (type, pollMs) = when (mode) {
            OnePlusWatchCoordinator.HR_MODE_SMART -> 3L to 10 * 60_000L
            OnePlusWatchCoordinator.HR_MODE_REALTIME -> 4L to 60_000L
            else -> 3L to 0L
        }
        LOG.info("Heart-rate monitoring: {} (applied before: '{}', type={}, poll={} ms)", mode, applied, type, pollMs)

        handler.removeCallbacks(hrPollTask)
        hrPollIntervalMs = pollMs
        if (pollMs > 0) handler.postDelayed(hrPollTask, pollMs)

        // "Off" leaves the watch's own setting alone, unless we changed it earlier: then restore smart mode.
        val touchWatch = mode != OnePlusWatchCoordinator.HR_MODE_OFF || applied.isNotEmpty()
        if (!touchWatch || applied == mode) return

        // The watch acknowledges 5.4 with {1: 100000}; the "MCU" variant 5.180 is not used by this model.
        send("heart rate monitoring", OnePlusProtocol.SERVICE_FITNESS, OnePlusProtocol.CMD_HR_AUTO_MEASURE, Proto.encode(1 to 1L, 2 to type))
        prefs.preferences.edit().putString(PREF_HR_APPLIED, if (mode == OnePlusWatchCoordinator.HR_MODE_OFF) "" else mode).apply()
    }

    override fun dispose() {
        if (install != null) {
            install = null
            gbDevice.unsetBusyTask()
            GB.updateInstallNotification(context.getString(R.string.oneplus_wf_timeout), false, 0, context)
        }
        handler.removeCallbacksAndMessages(null)
        mediaApps.stop()
        dataChannel?.close()
        dataChannel = null
        super.dispose()
    }

    /** 5.24, see [OnePlusProtocol.parseSpo2]. */
    private fun onSpo2Packet(body: ByteArray) {
        val ids = idsOrNull() ?: return
        for (r in OnePlusProtocol.parseSpo2(body)) {
            spo2History.samples.add(GenericSpo2Sample(r.timestamp * 1000, ids.second, ids.first, r.percent))
        }
        spo2History.onPacket()
    }

    /** 5.14, see [OnePlusProtocol.parseSleep]. */
    private fun onSleepPacket(body: ByteArray) {
        val ids = idsOrNull() ?: return
        for (r in OnePlusProtocol.parseSleep(body)) {
            sleepHistory.samples.add(GenericSleepStageSample(r.timestamp * 1000, ids.second, ids.first, r.minutes, r.stage))
        }
        sleepHistory.onPacket()
    }

    /**
     * 5.10 reply: per-minute items, see [OnePlusProtocol.parseActivity]. Stored once the packets stop arriving.
     * The watch reports kcal; Gadgetbridge counts active calories in 1/1000 kcal (its charts divide by 1000).
     */
    private fun onActivityPacket(body: ByteArray) {
        val ids = idsOrNull() ?: return
        for (m in OnePlusProtocol.parseActivity(body)) {
            activityHistory.samples.add(OnePlusActivitySample(m.timestamp.toInt(), ids.second, ids.first, m.steps, m.distanceMeters * 100, m.calories * 1000))
        }
        activityHistory.onPacket()
    }

    // ---------------------------------------------------------------- workouts

    // The watch sends files only over its second RFCOMM link, see OnePlusDataChannel.
    private var dataChannel: OnePlusDataChannel? = null
    private val dataDeframer = OnePlusProtocol.Deframer()
    private var workoutsWanted = false

    private fun openDataChannel() {
        dataChannel?.close()
        dataDeframer.reset()
        dataChannel = OnePlusDataChannel(
            gbDevice.address,
            onConnected = { handler.post { if (workoutsWanted) requestWorkouts() } },
            onData = { bytes ->
                handler.post {
                    for (msg in dataDeframer.feed(bytes)) {
                        try {
                            handle(msg)
                        } catch (e: Exception) {
                            LOG.warn("Failed to handle {} from the data channel", msg, e)
                        }
                    }
                }
            },
        ).also { it.connect() }
    }

    private val fileTransfer = OnePlusFileTransfer(
        send = { command, body ->
            val frame = OnePlusProtocol.frame(OnePlusFileTransfer.SERVICE, command, body)
            if (dataChannel?.write(frame) != true) {
                LOG.warn("Data channel not open, sending file transfer {} on the command channel", command)
                createTransactionBuilder("file transfer $command").write(*frame).queue()
            }
        },
        onFile = { path, data -> handler.post { onWorkoutFile(path, data) } },
    )

    private val workoutQueue = ArrayDeque<OnePlusWorkout.RecordFile>()
    private var workoutCurrent: OnePlusWorkout.RecordFile? = null
    private var workoutRawPath: String? = null
    private var workoutMore = false
    private var workoutLastEnd = 0L
    private var workoutListPending = false
    private var workoutsStored = 0
    // set when a record could not be fetched: later records are still stored, but the sync point does not move past it
    private var workoutFailed = false
    private val workoutTimeout = Runnable {
        LOG.warn("Workout file {} timed out", workoutCurrent)
        workoutFailed = true
        nextWorkout()
    }

    private fun resetWorkoutSync() {
        handler.removeCallbacks(workoutTimeout)
        workoutQueue.clear()
        workoutCurrent = null
        workoutListPending = false
        workoutMore = false
    }

    /** 4.1: list the workout records since the last one stored (first sync: everything the watch keeps). */
    private fun requestWorkouts(from: Long? = null) {
        if (workoutCurrent != null || workoutListPending) return
        if (dataChannel?.isConnected != true) {
            LOG.info("Workout sync waits for the data channel")
            workoutsWanted = true
            return
        }
        workoutsWanted = false
        val now = System.currentTimeMillis() / 1000
        // a parser update re-imports everything; records with the same start time are replaced
        val upToDate = getDevicePrefs().getInt(PREF_WORKOUT_PARSER, 0) >= WORKOUT_PARSER_VERSION
        val last = if (upToDate) getDevicePrefs().getLong(PREF_LAST_WORKOUT_SYNC, 0L) else 0L
        val start = from ?: if (last > 0) last else WORKOUT_HISTORY_START
        workoutListPending = true
        workoutLastEnd = start
        if (from == null) {
            workoutsStored = 0
            workoutFailed = false
        }
        LOG.info("Requesting workouts from {}", start)
        send("workout list", OnePlusProtocol.SERVICE_WORKOUT, OnePlusWorkout.CMD_RECORD_LIST, OnePlusWorkout.timeRangeRequest(start, now))
    }

    private fun onWorkoutList(body: ByteArray) {
        workoutListPending = false
        val list = OnePlusWorkout.parseFileList(body)
        LOG.info("Workout list: {} more={} body={}", list.files, list.moreData, hex(body))
        workoutQueue.addAll(list.files)
        workoutMore = list.moreData && list.files.isNotEmpty()
        if (workoutCurrent == null) nextWorkout()
    }

    /** 4.2: ask for the next record; the watch answers with a file transfer. */
    private fun nextWorkout() {
        handler.removeCallbacks(workoutTimeout)
        workoutRawPath = null
        val next = workoutQueue.removeFirstOrNull()
        workoutCurrent = next
        if (next == null) {
            if (workoutMore) {
                workoutMore = false
                requestWorkouts(workoutLastEnd)
            } else {
                finishWorkouts()
            }
            return
        }
        if (next.format != OnePlusWorkout.FORMAT_JSON) {
            LOG.warn("Workout {}: format not supported, saving the raw file only", next)
        }
        LOG.info("Requesting workout {}", next)
        send("workout ${next.name}", OnePlusProtocol.SERVICE_WORKOUT, OnePlusWorkout.CMD_RECORD_REQUEST, OnePlusWorkout.recordRequest(next.name))
        handler.postDelayed(workoutTimeout, WORKOUT_FILE_TIMEOUT_MS)
    }

    /** A workout record from the watch. The raw file is kept and linked to the workout (raw details). */
    private fun onWorkoutFile(path: String, data: ByteArray?) {
        val current = workoutCurrent
        LOG.info("Workout file {} received: {} bytes (record {})", path, data?.size, current)
        if (current == null) return
        handler.removeCallbacks(workoutTimeout)
        if (data == null) {
            LOG.warn("Workout file {} failed", path)
            workoutFailed = true
            nextWorkout()
            return
        }
        workoutRawPath = saveRaw(path, data)
        val record = try {
            OnePlusWorkout.parse(current.format, data)
        } catch (e: Exception) {
            LOG.error("Failed to parse workout file {}", path, e)
            null
        }
        if (record == null) {
            LOG.warn("Workout {} could not be parsed", current)
            workoutFailed = true
        } else {
            storeWorkout(record)
        }
        nextWorkout()
    }

    private fun storeWorkout(record: OnePlusWorkout.Record) {
        try {
            OnePlusWorkoutStore.store(gbDevice, record, workoutRawPath)
            workoutsStored++
            if (!workoutFailed && record.endTime > workoutLastEnd) workoutLastEnd = record.endTime
        } catch (e: Exception) {
            LOG.error("Failed to store workout {}", record, e)
        }
    }

    private fun finishWorkouts() {
        LOG.info("Workout sync done: {} stored, failures={}", workoutsStored, workoutFailed)
        if (!workoutFailed) getDevicePrefs().preferences.edit().putInt(PREF_WORKOUT_PARSER, WORKOUT_PARSER_VERSION).apply()
        if (workoutsStored > 0) {
            getDevicePrefs().preferences.edit().putLong(PREF_LAST_WORKOUT_SYNC, workoutLastEnd + 1).apply()
            GB.signalActivityDataFinish(gbDevice)
        }
        workoutsStored = 0
    }

    private fun saveRaw(path: String, data: ByteArray): String? = try {
        val file = java.io.File(OnePlusWorkoutStore.directory(gbDevice), path.substringAfterLast('/'))
        file.writeBytes(data)
        file.absolutePath
    } catch (e: Exception) {
        LOG.warn("Cannot save raw workout file {}", path, e)
        null
    }

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    // ---------------------------------------------------------------- helpers

    private fun send(task: String, service: Int, command: Int, body: ByteArray) {
        createTransactionBuilder(task).write(*OnePlusProtocol.frame(service, command, body)).queue()
    }

    companion object {
        private val LOG: Logger = LoggerFactory.getLogger(OnePlusWatchSupport::class.java)

        /** SDP service "SPP SERVER2" (RFCOMM channel 4 on the W301GB). */
        val SERVICE_UUID: UUID = UUID.fromString("db764ac8-4b08-7f25-aafe-59d03c27bae3")
        private const val BUFFER_SIZE = 8192
        private const val FIND_PHONE_TIMEOUT_MS = 3500L
        private const val CALL_STATUS_RINGING = 1
        private const val CALL_STATUS_ACTIVE = 2
        private const val CALL_STATUS_ENDED = 3
        private const val NAVIGATION_APP_NAME = "Maps"
        private const val MODEL_NAME_PREFIX = "OnePlus Watch "
        private const val NAVIGATION_MIN_INTERVAL_MS = 3000L
        private const val NAVIGATION_END_DELAY_MS = 30_000L
        private const val WATCHFACE_INSTALL_TIMEOUT_MS = 30_000L
        private const val WATCHFACE_CHUNK_TIMEOUT_MS = 5_000L
        private const val WATCHFACE_CHUNK_RETRIES = 3

        private const val DAY = 86400L
        /** The watch hands over heart rate in batches 4-5 minutes late: later syncs re-ask the last 15 minutes. */
        private const val HR_SYNC_OVERLAP = 15 * 60L
        private const val HISTORY_INDEX_QUIET_MS = 4000L
        private const val HISTORY_PACKET_QUIET_MS = 1500L
        private const val PREF_LAST_HR_SYNC = "oneplus_last_hr_sync"
        private const val PREF_LAST_SPO2_SYNC = "oneplus_last_spo2_sync"
        private const val PREF_LAST_SLEEP_SYNC = "oneplus_last_sleep_sync"
        private const val PREF_LAST_ACTIVITY_SYNC = "oneplus_last_activity_sync"
        private const val PREF_LAST_WORKOUT_SYNC = "oneplus_last_workout_sync"
        private const val PREF_WORKOUT_PARSER = "oneplus_workout_parser_version"
        /** Raise when stored workouts should be fetched again (2: inline JSON series, 3: full history, 4: GPS speed). */
        private const val WORKOUT_PARSER_VERSION = 4
        /** First sync start: 2020-01-01, before the watch was released. */
        private const val WORKOUT_HISTORY_START = 1577836800L
        private const val WORKOUT_FILE_TIMEOUT_MS = 60_000L
        private const val MAX_PACKETS = 60
        private const val PREF_HR_APPLIED = "oneplus_hr_monitoring_applied"
        private const val PREF_LAST_TIME_SYNC = "oneplus_last_time_sync"
        private const val PREF_LAST_TZ_OFFSET = "oneplus_last_tz_offset"
    }
}
