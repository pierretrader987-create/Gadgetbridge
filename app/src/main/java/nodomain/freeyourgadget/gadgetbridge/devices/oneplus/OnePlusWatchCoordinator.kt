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
package nodomain.freeyourgadget.gadgetbridge.devices.oneplus

import android.app.Activity
import android.companion.AssociationRequest
import android.os.Bundle
import nodomain.freeyourgadget.gadgetbridge.GBApplication
import nodomain.freeyourgadget.gadgetbridge.R
import nodomain.freeyourgadget.gadgetbridge.activities.appmanager.AppManagerActivity
import nodomain.freeyourgadget.gadgetbridge.activities.devicesettings.dsl.DeviceSettingsSpec
import nodomain.freeyourgadget.gadgetbridge.activities.devicesettings.dsl.ListEntry
import nodomain.freeyourgadget.gadgetbridge.activities.devicesettings.dsl.deviceSettings
import nodomain.freeyourgadget.gadgetbridge.devices.AbstractBLClassicDeviceCoordinator
import nodomain.freeyourgadget.gadgetbridge.devices.DeviceCoordinator
import nodomain.freeyourgadget.gadgetbridge.devices.GenericSpo2SampleProvider
import nodomain.freeyourgadget.gadgetbridge.devices.SampleProvider
import nodomain.freeyourgadget.gadgetbridge.devices.SleepSessionProvider
import nodomain.freeyourgadget.gadgetbridge.devices.TimeSampleProvider
import nodomain.freeyourgadget.gadgetbridge.entities.AbstractActivitySample
import nodomain.freeyourgadget.gadgetbridge.entities.DaoSession
import nodomain.freeyourgadget.gadgetbridge.impl.GBDevice
import nodomain.freeyourgadget.gadgetbridge.service.devices.oneplus.OnePlusMediaApps
import nodomain.freeyourgadget.gadgetbridge.service.devices.oneplus.OnePlusPhotoFace
import nodomain.freeyourgadget.gadgetbridge.service.devices.oneplus.OnePlusWatchface
import nodomain.freeyourgadget.gadgetbridge.service.devices.oneplus.OnePlusWatchfaceCatalog
import nodomain.freeyourgadget.gadgetbridge.model.Spo2Sample
import nodomain.freeyourgadget.gadgetbridge.service.DeviceSupport
import nodomain.freeyourgadget.gadgetbridge.service.devices.oneplus.OnePlusWatchSupport
import nodomain.freeyourgadget.gadgetbridge.util.FileUtils
import java.io.File
import java.util.regex.Pattern

/**
 * OnePlus Watch (2021, model W301GB). It advertises as "OnePlus Watch XXXX" (the last 4 hex digits of its Bluetooth
 * address), which is what pairing matches; once connected the driver renames it after the model ("OnePlus Watch W301").
 * Not the Wear OS "Watch 2".
 */
class OnePlusWatchCoordinator : AbstractBLClassicDeviceCoordinator() {
    override fun getSupportedDeviceName(): Pattern = Pattern.compile("^OnePlus Watch [0-9A-F]{4}$")

    override fun getManufacturer(): String = "OnePlus"

    override fun isExperimental(): Boolean = true

    override fun getDeviceNameResource(): Int = R.string.devicetype_oneplus_watch_gen1

    override fun getDefaultIconResource(): Int = R.drawable.ic_device_default

    override fun getDeviceKind(device: GBDevice): DeviceCoordinator.DeviceKind = DeviceCoordinator.DeviceKind.WATCH

    override fun createDeviceSupport(device: GBDevice): DeviceSupport = OnePlusWatchSupport()

    // Standard Bluetooth bond (SSP numeric comparison) is all the watch needs; no app-level key.
    override fun getBondingStyle(): Int = BONDING_STYLE_BOND

    /** Associate with the watch profile, so Android connects the watch's headset link (calls, find phone). */
    override fun getCompanionDeviceProfile(): String = AssociationRequest.DEVICE_PROFILE_WATCH

    override fun supportsWeather(device: GBDevice): Boolean = true

    override fun supportsPhoneCalls(device: GBDevice): Boolean = true

    override fun supportsAppNotifications(device: GBDevice): Boolean = true

    override fun supportsMusicInfo(device: GBDevice): Boolean = true

    /** Sent as a Google Maps notification, which the watch shows on its navigation screen. */
    override fun supportsNavigation(device: GBDevice): Boolean = true

    /** Watch faces (service 13): the list the watch reports, shown in the app manager. */
    override fun supportsAppsManagement(device: GBDevice): Boolean = true

    override fun supportsWatchfaceManagement(device: GBDevice): Boolean = true

    /** No watch apps: only the watch-face tab (installing faces and photo pictures are in the device settings). */
    override fun supportsInstalledAppManagement(device: GBDevice): Boolean = false

    override fun supportsCachedAppManagement(device: GBDevice): Boolean = false

    override fun supportsAppListFetching(device: GBDevice): Boolean = true

    override fun getAppsManagementActivity(device: GBDevice): Class<out Activity> = AppManagerActivity::class.java

    /** The app manager is only offered when a cache folder exists; the driver stores nothing in it. */
    override fun getAppCacheDir(): File = File(FileUtils.getExternalFilesDir(), "oneplus-watch-app-cache")

    /** The app manager builds cache file names from this once a cache folder exists; null crashes it. */
    override fun getAppFileExtension(): String = ".bin"

    override fun supportsHeartRateMeasurement(device: GBDevice): Boolean = true

    override fun supportsDataFetching(device: GBDevice): Boolean = true

    override fun supportsCharts(device: GBDevice): Boolean = true

    override fun supportsActivityTracking(device: GBDevice): Boolean = true

    override fun supportsRecordedActivities(device: GBDevice): Boolean = true

    override fun supportsStepCounter(device: GBDevice): Boolean = true

    override fun supportsActiveCalories(device: GBDevice): Boolean = true

    override fun getSampleProvider(device: GBDevice, session: DaoSession): SampleProvider<out AbstractActivitySample>? =
        OnePlusActivitySampleProvider(device, session)

    override fun supportsSpo2(device: GBDevice): Boolean = true

    override fun supportsSleepMeasurement(device: GBDevice): Boolean = true

    override fun supportsAwakeSleep(device: GBDevice): Boolean = true

    override fun getSpo2SampleProvider(device: GBDevice, session: DaoSession): TimeSampleProvider<out Spo2Sample> =
        GenericSpo2SampleProvider(device, session)

    override fun getSleepSessionProvider(device: GBDevice, session: DaoSession): SleepSessionProvider =
        OnePlusSleepSessionProvider(device, session)

    /** The faces this watch can install (edition, firmware), as list entries "name (number)"; key = face key. */
    private fun installableFaces(device: GBDevice): List<ListEntry> {
        val prefs = GBApplication.getDeviceSpecificSharedPrefs(device.address)
        return OnePlusWatchfaceCatalog.faces(prefs.getString(PREF_WF_SKU, null), prefs.getString(PREF_WF_ALBUM, null),
            prefs.getInt(PREF_WF_ROM, -1).takeIf { it >= 0 }).map { face ->
            ListEntry.Text(face.key, "${face.name} (${face.key.substringAfterLast('_').trimStart('0')})")
        }
    }

    override fun getDeviceSettings(device: GBDevice): DeviceSettingsSpec = deviceSettings {
        screen(
            key = "oneplus_health",
            title = R.string.pref_header_health,
            icon = R.drawable.ic_heartrate,
        ) {
            list(
                key = PREF_HR_MONITORING,
                title = R.string.oneplus_hr_monitoring_title,
                icon = R.drawable.ic_heartrate,
                entries = listOf(
                    ListEntry.Res(HR_MODE_OFF, R.string.oneplus_hr_monitoring_off),
                    ListEntry.Res(HR_MODE_SMART, R.string.oneplus_hr_monitoring_smart),
                    ListEntry.Res(HR_MODE_REALTIME, R.string.oneplus_hr_monitoring_realtime),
                ),
                defaultValue = HR_MODE_OFF,
            )
        }
        screen(
            key = "oneplus_media",
            title = R.string.oneplus_media_title,
            icon = R.drawable.ic_music_note,
        ) {
            multiSelect(
                key = PREF_MEDIA_APPS,
                title = R.string.oneplus_media_apps_title,
                summary = R.string.oneplus_media_apps_summary,
                icon = R.drawable.ic_music_note,
                entriesProvider = { prefs ->
                    OnePlusMediaApps.choices(GBApplication.getContext(), prefs.getStringSet(PREF_MEDIA_APPS, emptySet()))
                },
                connectedOnly = false,
            )
        }
        screen(
            key = "oneplus_watchfaces",
            title = R.string.oneplus_wf_settings_title,
            icon = R.drawable.ic_watch,
        ) {
            list(
                key = PREF_WF_INSTALL,
                title = R.string.oneplus_wf_install_title,
                summary = R.string.oneplus_wf_install_summary,
                icon = R.drawable.ic_add,
                entries = installableFaces(device),
                defaultValue = "",
            )
        }
        screen(
            key = "oneplus_photo_face",
            title = R.string.oneplus_photo_face_title,
            icon = R.drawable.ic_photo_library,
        ) {
            info(
                key = "oneplus_photo_status",
                title = R.string.oneplus_photo_status_title,
                icon = R.drawable.ic_watch,
                summaryProvider = { context, prefs ->
                    val ids = prefs.getString(PREF_PHOTO_IDS, null)
                    if (ids == null) context.getString(R.string.oneplus_photo_status_unknown)
                    else context.getString(R.string.oneplus_photo_status, ids.split(',').count { it.isNotEmpty() }, OnePlusPhotoFace.MAX_PHOTOS)
                },
            )
            filePicker(
                key = "oneplus_photo_add",
                title = R.string.oneplus_photo_add_title,
                summary = R.string.oneplus_photo_add_summary,
                icon = R.drawable.ic_add,
                mimeTypes = listOf("image/*"),
            ) { _, dev, uris ->
                if (dev != null) uris.forEach { GBApplication.deviceService(dev).onInstallApp(it, Bundle()) }
            }
            action(
                key = ACTION_PHOTO_CLEAR,
                title = R.string.oneplus_photo_clear_title,
                icon = R.drawable.ic_delete,
                confirmationMessage = R.string.oneplus_photo_clear_confirm,
                onClick = { _, dev ->
                    if (dev != null) GBApplication.deviceService(dev).onSendConfiguration(ACTION_PHOTO_CLEAR)
                    true
                },
            )
        }
    }

    companion object {
        /** Heart-rate monitoring mode: how the watch measures and how often Gadgetbridge pulls the history. */
        const val PREF_HR_MONITORING = "oneplus_hr_monitoring"
        /** Package names of the media apps the watch shows and controls; empty = Gadgetbridge's choice (last played). */
        const val PREF_MEDIA_APPS = "oneplus_media_apps"
        /** Watch model and SKU from the watch-face service (13.1); they pick the edition's face catalog. */
        const val PREF_WF_MODEL = "oneplus_wf_model"
        const val PREF_WF_SKU = "oneplus_wf_sku"
        /** Firmware version code (OnePlusWatchface.romVersionCode), -1 if unknown; hides faces that need newer firmware. */
        const val PREF_WF_ROM = "oneplus_wf_rom"
        /** Key of the built-in photo face (13.3 album_wf_unique), offered in "available" when it was removed. */
        const val PREF_WF_ALBUM = "oneplus_wf_album"
        /** Ids of the photo face's pictures (comma-separated), from the watch's 13.5 album report. */
        const val PREF_PHOTO_IDS = "oneplus_photo_ids"
        /** Device-settings action (sent with onSendConfiguration): remove all photo-face pictures. */
        const val ACTION_PHOTO_CLEAR = "oneplus_photo_clear"
        /** Device-settings list: the key of a face to install; the driver clears it once the install started. */
        const val PREF_WF_INSTALL = "oneplus_wf_install"
        const val HR_MODE_OFF = "off"
        const val HR_MODE_SMART = "smart"
        const val HR_MODE_REALTIME = "realtime"
    }
}
