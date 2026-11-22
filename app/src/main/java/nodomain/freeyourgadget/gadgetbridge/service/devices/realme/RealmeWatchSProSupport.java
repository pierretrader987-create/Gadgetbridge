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
package nodomain.freeyourgadget.gadgetbridge.service.devices.realme;

import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCharacteristic;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import nodomain.freeyourgadget.gadgetbridge.GBApplication;
import nodomain.freeyourgadget.gadgetbridge.R;
import nodomain.freeyourgadget.gadgetbridge.activities.devicesettings.DeviceSettingsPreferenceConst;
import nodomain.freeyourgadget.gadgetbridge.database.DBHandler;
import nodomain.freeyourgadget.gadgetbridge.database.DBHelper;
import nodomain.freeyourgadget.gadgetbridge.deviceevents.GBDeviceEventBatteryInfo;
import nodomain.freeyourgadget.gadgetbridge.deviceevents.GBDeviceEventCallControl;
import nodomain.freeyourgadget.gadgetbridge.deviceevents.GBDeviceEventVersionInfo;
import nodomain.freeyourgadget.gadgetbridge.devices.realme.RealmeActivitySampleProvider;
import nodomain.freeyourgadget.gadgetbridge.entities.BaseActivitySummary;
import nodomain.freeyourgadget.gadgetbridge.entities.BaseActivitySummaryDao;
import nodomain.freeyourgadget.gadgetbridge.entities.DaoSession;
import nodomain.freeyourgadget.gadgetbridge.entities.Device;
import nodomain.freeyourgadget.gadgetbridge.entities.RealmeActivitySample;
import nodomain.freeyourgadget.gadgetbridge.entities.User;
import nodomain.freeyourgadget.gadgetbridge.impl.GBDevice;
import nodomain.freeyourgadget.gadgetbridge.model.ActivityKind;
import nodomain.freeyourgadget.gadgetbridge.model.ActivitySample;
import nodomain.freeyourgadget.gadgetbridge.model.BatteryState;
import nodomain.freeyourgadget.gadgetbridge.model.WeatherSpec;
import nodomain.freeyourgadget.gadgetbridge.model.weather.Weather;
import nodomain.freeyourgadget.gadgetbridge.model.CallSpec;
import nodomain.freeyourgadget.gadgetbridge.model.NotificationSpec;
import nodomain.freeyourgadget.gadgetbridge.model.NotificationType;
import nodomain.freeyourgadget.gadgetbridge.service.btle.AbstractBTLESingleDeviceSupport;
import nodomain.freeyourgadget.gadgetbridge.service.btle.TransactionBuilder;
import nodomain.freeyourgadget.gadgetbridge.service.btle.actions.SetDeviceStateAction;
import nodomain.freeyourgadget.gadgetbridge.util.GB;

/**
 * Support for the realme Watch S Pro, which speaks the TouchGUI protocol.
 */
public class RealmeWatchSProSupport extends AbstractBTLESingleDeviceSupport {
    private static final Logger LOG = LoggerFactory.getLogger(RealmeWatchSProSupport.class);

    /** Maximum payload of an extended frame, matching the vendor SDK. */
    private static final int MAX_MESSAGE_FRAME_PAYLOAD = 749;

    /** Extended-frame command used by the vendor for health/SpO2 records. */
    private static final short EXT_CMD_HEALTH_DATA = 4;

    /** Device specific preference holding the TouchGUI bind/auth key. */
    private static final String PREF_AUTH_KEY = "realme_touchgui_auth_key";

    /** How long to wait for a bind/auth response before continuing anyway. */
    private static final long AUTH_TIMEOUT_MS = 4000;

    /** How long to wait for the next packet of a health data stream. */
    private static final long HEALTH_TIMEOUT_MS = 12000;

    private static final int HEALTH_STATE_IDLE = 0;
    private static final int HEALTH_STATE_SUMMARY = 1;
    private static final int HEALTH_STATE_STEPS_TODAY = 2;
    private static final int HEALTH_STATE_SLEEP_TODAY = 3;
    private static final int HEALTH_STATE_HR_TODAY = 4;
    private static final int HEALTH_STATE_STEPS_YESTERDAY = 5;
    private static final int HEALTH_STATE_SLEEP_YESTERDAY = 6;
    private static final int HEALTH_STATE_HR_YESTERDAY = 7;

    /** How long to wait for the next workout record packet. */
    private static final long WORKOUT_TIMEOUT_MS = 8000;
    private static final int WORKOUT_STATE_IDLE = 0;
    private static final int WORKOUT_STATE_COUNT = 1;
    private static final int WORKOUT_STATE_RECORD = 2;

    private final TouchGuiPacket.Reassembler reassembler = new TouchGuiPacket.Reassembler();
    private final AtomicInteger sequence = new AtomicInteger(1);

    private BluetoothGattCharacteristic writeCharacteristic;
    private BluetoothGattCharacteristic notifyCharacteristic;
    private BluetoothGattCharacteristic notifyHealthCharacteristic;

    private int deviceId = -1;
    private int protocolVersion;
    private boolean handshakeStarted;
    private boolean authenticated;
    private boolean postAuthCommandsSent;
    private boolean unbindTried;
    private boolean rebindRequested;
    private boolean authWithStoredKey;
    private boolean authRequested;
    /** Incremented on every bind/auth attempt to invalidate stale timeouts. */
    private int authAttempt;

    // Health sync state machine
    private int healthState = HEALTH_STATE_IDLE;
    private int healthAttempt;
    private int healthKey;
    private int healthYear;
    private int healthMonth;
    private int healthDay;
    private int healthMinuteOffset;
    private int healthPerMinute;
    private int healthItemCount;
    private int healthPacketCount;
    private int healthEndHour;
    private int healthEndMinute;
    private int healthTotalMinutes;
    private int healthSleepElapsedMinutes;
    private int healthSilentHr;
    private int healthHrOffset;
    private int healthParsedItems;
    private final Map<Integer, RealmeActivitySample> healthSamples = new HashMap<>();
    private final List<RealmeActivitySample> spoSamples = new ArrayList<>();
    private int spo2RecordCount;

    // Workout records state machine
    private int workoutState = WORKOUT_STATE_IDLE;
    private int workoutAttempt;
    private int workoutCount;
    private int workoutIndex;
    private boolean workoutHasData;
    private int workoutYear;
    private int workoutMonth;
    private int workoutDay;
    private int workoutHour;
    private int workoutMinute;
    private int workoutSecond;
    private int workoutMinHr;
    private int workoutAvgPaceSeconds;
    private int workoutType;
    private int workoutSteps;
    private int workoutDurationSeconds;
    private int workoutCalories;
    private int workoutDistanceMeters;
    private int workoutAvgHr;
    private int workoutMaxHr;
    private int workoutWarmUpMinutes;
    private int workoutFatBurningMinutes;
    private int workoutAerobicMinutes;
    private int workoutAnaerobicMinutes;
    private int workoutExtremeMinutes;
    private final ByteArrayOutputStream workoutRaw = new ByteArrayOutputStream();

    public RealmeWatchSProSupport() {
        super(LOG);
        addSupportedService(TouchGuiConstants.UUID_SERVICE_TOUCHGUI);
    }

    @Override
    protected TransactionBuilder initializeDevice(TransactionBuilder builder) {
        writeCharacteristic = getCharacteristic(TouchGuiConstants.UUID_CHARACTERISTIC_WRITE);
        notifyCharacteristic = getCharacteristic(TouchGuiConstants.UUID_CHARACTERISTIC_NOTIFY);
        notifyHealthCharacteristic = getCharacteristic(TouchGuiConstants.UUID_CHARACTERISTIC_NOTIFY_HEALTH);

        deviceId = -1;
        protocolVersion = 0;
        handshakeStarted = false;
        authenticated = false;
        postAuthCommandsSent = false;
        unbindTried = false;
        rebindRequested = false;
        authWithStoredKey = false;
        authRequested = false;
        authAttempt = 0;
        reassembler.reset();

        healthState = HEALTH_STATE_IDLE;
        healthAttempt++;
        healthSamples.clear();
        spoSamples.clear();

        workoutState = WORKOUT_STATE_IDLE;
        workoutAttempt++;
        workoutRaw.reset();

        builder.add(new SetDeviceStateAction(getDevice(), GBDevice.State.INITIALIZING, getContext()));

        if (writeCharacteristic == null || notifyCharacteristic == null) {
            LOG.error("TouchGUI characteristics not found");
            return builder;
        }

        // The vendor SDK writes without response (WRITE_TYPE_NO_RESPONSE).
        writeCharacteristic.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE);

        builder.notify(notifyCharacteristic, true);
        if (notifyHealthCharacteristic != null) {
            builder.notify(notifyHealthCharacteristic, true);
        }
        builder.requestMtu(247);

        // The vendor app authenticates before sending any other command. The
        // watch rejects authentication that arrives too late in the session.
        final String initialKey = getStoredAuthKey();
        if (initialKey != null && !initialKey.isEmpty()) {
            final byte[] authCommand = buildAuthCommand(initialKey);
            if (authCommand != null) {
                LOG.info("Authenticating first with stored TouchGUI key");
                authWithStoredKey = true;
                authRequested = true;
                builder.write(writeCharacteristic, authCommand);
                builder.sleep(400);
            }
        }

        // The watch drops commands that are sent too quickly, the vendor SDK
        // waits for the response of one command before sending the next one.
        builder.write(writeCharacteristic,
                TouchGuiPacket.shortCommand(TouchGuiConstants.CMD_DEVICE, TouchGuiConstants.KEY_DEVICE_INFO));
        builder.sleep(500);
        builder.write(writeCharacteristic,
                TouchGuiPacket.shortCommand(TouchGuiConstants.CMD_DEVICE, TouchGuiConstants.KEY_VERSION_INFO));
        builder.sleep(500);
        // The vendor SDK reads the supported functions right after device info.
        builder.write(writeCharacteristic,
                TouchGuiPacket.shortCommand(TouchGuiConstants.CMD_DEVICE, TouchGuiConstants.KEY_FUNCTIONS));
        builder.sleep(500);
        // The bind/auth handshake and the time/battery commands are started as
        // soon as the response to KEY_FUNCTIONS_EXT arrives, because the watch
        // only processes those commands after the authentication.
        builder.write(writeCharacteristic,
                TouchGuiPacket.shortCommand(TouchGuiConstants.CMD_DEVICE, TouchGuiConstants.KEY_FUNCTIONS_EXT));

        builder.add(new SetDeviceStateAction(getDevice(), GBDevice.State.INITIALIZED, getContext()));

        return builder;
    }

    @Override
    public boolean useAutoConnect() {
        return true;
    }

    @Override
    public boolean onCharacteristicChanged(final BluetoothGatt gatt,
                                           final BluetoothGattCharacteristic characteristic,
                                           final byte[] value) {
        if (TouchGuiConstants.UUID_CHARACTERISTIC_NOTIFY.equals(characteristic.getUuid())
                || TouchGuiConstants.UUID_CHARACTERISTIC_NOTIFY_HEALTH.equals(characteristic.getUuid())) {
            LOG.debug("Notify ({}): {}", characteristic.getUuid(), GB.hexdump(value));
            handleIncoming(reassembler.add(value));
            return true;
        }

        return super.onCharacteristicChanged(gatt, characteristic, value);
    }

    @Override
    public void onSetTime() {
        sendCommand("set time", buildTimeSyncCommand());
    }

    @Override
    public void onNotification(final NotificationSpec notificationSpec) {
        if (!GBApplication.getDeviceSpecificSharedPrefs(getDevice().getAddress())
                .getBoolean(DeviceSettingsPreferenceConst.PREF_NOTIFICATION_ENABLE, true)) {
            LOG.debug("Notifications are disabled in the device settings");
            return;
        }

        String title = firstNotEmpty(notificationSpec.getTitle(), notificationSpec.getSender(),
                notificationSpec.getSourceName());
        final String phone = notificationSpec.getPhoneNumber();
        final String body = firstNotEmpty(notificationSpec.getBody(), notificationSpec.getSubject());

        if (title == null && body == null) {
            LOG.debug("Skipping empty notification");
            return;
        }

        if (notificationSpec.getSourceName() != null && title != null
                && !title.equals(notificationSpec.getSourceName())) {
            // Keep the app name visible, like the official app does.
            title = notificationSpec.getSourceName() + ": " + title;
        }

        final int type = mapNotificationType(notificationSpec.getType());
        final byte[] payload = buildMessagePayload(title, phone, body, type);
        if (payload == null) {
            return;
        }

        sendExtendedFrame("send notification", TouchGuiConstants.CMD_MESSAGE, payload);
    }

    @Override
    public void onFindDevice(final boolean start) {
        if (!start) {
            // The fallback is a normal notification, which the watch dismisses
            // on its own and which cannot be cancelled remotely.
            return;
        }
        // The vendor command 03 12 AA is "find phone" (it rings the phone),
        // not "find watch": this firmware acknowledges it but never vibrates.
        // A normal notification does make the watch vibrate.
        LOG.info("Find device: sending a notification as fallback");
        final byte[] payload = buildMessagePayload(getContext().getString(R.string.find_device_you_found_it),
                null, null, TouchGuiConstants.MESSAGE_TYPE_OTHER);
        if (payload != null) {
            sendExtendedFrame("find device", TouchGuiConstants.CMD_MESSAGE, payload);
        }
    }

    @Override
    public void onSetCallState(final CallSpec callSpec) {
        if (callSpec.getCommand() == CallSpec.CALL_INCOMING) {
            final byte[] payload = buildIncomingCallPayload(callSpec.getName(), callSpec.getNumber());
            // The vendor SDK sends this command through its chunked builder:
            // [cmd][key][chunkCount][chunkIndex][payload]. Without those two
            // extra bytes the watch acknowledges the write but ignores it.
            sendCommand("incoming call", TouchGuiPacket.chunkedShortCommand(
                    TouchGuiConstants.CMD_CALL, TouchGuiConstants.KEY_CALL_INCOMING,
                    payload, TouchGuiPacket.DEFAULT_WRITE_SIZE));
        } else if (callSpec.getCommand() == CallSpec.CALL_END
                || callSpec.getCommand() == CallSpec.CALL_REJECT
                || callSpec.getCommand() == CallSpec.CALL_OUTGOING
                || callSpec.getCommand() == CallSpec.CALL_START) {
            // The vendor app always sends status 2 to dismiss an incoming call.
            sendCommand("stop call",
                    TouchGuiPacket.shortCommand(TouchGuiConstants.CMD_CALL,
                            TouchGuiConstants.KEY_CALL_STATUS, new byte[]{2}));
        }
    }

    /**
     * Sends weather to the watch using the vendor TGWeather format
     * ({@code com.touchgui.sdk.k0.f.t.a}): {@code [type][current][max][min][humidity][uv][pm]}
     * followed by up to 3 daily forecasts {@code [type][max][min]}. Temperatures are
     * in whole degrees Celsius.
     */
    @Override
    public void onSendWeather() {
        final List<WeatherSpec> weatherSpecs = Weather.getWeatherSpecs();
        if (weatherSpecs == null || weatherSpecs.isEmpty()) {
            LOG.warn("No weather available to send");
            return;
        }
        final WeatherSpec weather = weatherSpecs.get(0);
        final byte[] payload = new byte[16];
        payload[0] = (byte) toTouchGuiWeatherType(weather.getCurrentConditionCode());
        payload[1] = (byte) kelvinToCelsius(weather.getCurrentTemp());
        payload[2] = (byte) kelvinToCelsius(weather.getTodayMaxTemp());
        payload[3] = (byte) kelvinToCelsius(weather.getTodayMinTemp());
        payload[4] = (byte) Math.max(0, Math.min(100, weather.getCurrentHumidity()));
        payload[5] = (byte) Math.max(0, Math.min(255, Math.round(weather.getUvIndex())));
        payload[6] = 0; // PM value is not exposed by WeatherSpec in a stable way

        int offset = 7;
        final int forecastCount = Math.min(3, weather.getForecasts().size());
        for (int i = 0; i < forecastCount; i++) {
            final WeatherSpec.Daily forecast = weather.getForecasts().get(i);
            payload[offset++] = (byte) toTouchGuiWeatherType(forecast.getConditionCode());
            payload[offset++] = (byte) kelvinToCelsius(forecast.getMaxTemp());
            payload[offset++] = (byte) kelvinToCelsius(forecast.getMinTemp());
        }
        LOG.info("Sending weather: type={}, temp={}C, forecasts={}",
                payload[0] & 0xFF, payload[1], forecastCount);
        sendCommand("set weather", TouchGuiPacket.paddedShortCommand(
                TouchGuiConstants.CMD_WEATHER, TouchGuiConstants.KEY_WEATHER_SET, payload));
        // Enable the weather widget on the watch face (vendor setWeatherOnOff(true)).
        sendCommand("weather on", TouchGuiPacket.paddedShortCommand(
                TouchGuiConstants.CMD_SETTINGS, TouchGuiConstants.KEY_WEATHER_ON_OFF, new byte[]{1}));
    }

    private static int kelvinToCelsius(final int kelvin) {
        return Math.round(kelvin - 273.15f);
    }

    /** Maps OpenWeatherMap condition codes to the vendor TGWeatherType values. */
    private static int toTouchGuiWeatherType(final int conditionCode) {
        if (conditionCode >= 200 && conditionCode < 300) {
            return 6;  // THUNDER_SHOWER
        } else if (conditionCode >= 300 && conditionCode < 500) {
            return 18; // SHOWER
        } else if (conditionCode >= 500 && conditionCode < 600) {
            return 4;  // RAINY
        } else if (conditionCode >= 600 && conditionCode < 700) {
            return 7;  // SNOWY
        } else if (conditionCode >= 700 && conditionCode < 800) {
            return 17; // MIST / HAZE
        } else if (conditionCode == 800) {
            return 1;  // SUNNY
        } else if (conditionCode > 800 && conditionCode < 900) {
            return conditionCode <= 802 ? 2 : 3; // CLOUDY / OVERCAST
        }
        return 2; // CLOUDY fallback
    }

    @Override
    public void onFetchRecordedData(final int dataTypes) {
        if (healthState != HEALTH_STATE_IDLE) {
            LOG.warn("Health sync already in progress, ignoring fetch request");
            return;
        }
        LOG.info("Starting TouchGUI health sync, dataTypes={}", dataTypes);
        startHealthSync();
    }

    private void startHealthSync() {
        healthAttempt++;
        healthSamples.clear();
        spoSamples.clear();
        spo2RecordCount = 0;
        healthState = HEALTH_STATE_SUMMARY;
        scheduleHealthTimeout();
        // Ask for the live totals first: the history is only written when a
        // 15 minute slot is complete, so this is the only way to see the steps
        // of the current slot.
        sendCommand("realtime data", TouchGuiPacket.shortCommand(TouchGuiConstants.CMD_DEVICE,
                TouchGuiConstants.KEY_REALTIME_DATA));
        sendCommand("health data counts",
                TouchGuiPacket.shortCommand(TouchGuiConstants.CMD_DEVICE, (byte) 0xF3));
        sendCommand("health summary", TouchGuiPacket.shortCommand(TouchGuiConstants.CMD_HEALTH,
                TouchGuiConstants.KEY_HEALTH_SYNC, (byte) 0x01, (byte) 0x00));
    }

    private void handleHealthResponse(final TouchGuiPacket.Incoming incoming) {
        if (incoming.key == (TouchGuiConstants.KEY_HEALTH_END & 0xFF)) {
            finishHealthType();
            return;
        }

        if (healthState == HEALTH_STATE_IDLE) {
            LOG.debug("Ignoring health packet while idle, key=0x{}", Integer.toHexString(incoming.key));
            return;
        }

        if (healthState == HEALTH_STATE_SUMMARY) {
            if (incoming.key == (TouchGuiConstants.KEY_HEALTH_SYNC & 0xFF)) {
                LOG.info("Health summary raw: {}", GB.hexdump(incoming.payload));
                parseHealthSummary(incoming.payload);
            }
            return;
        }

        if (incoming.key != (healthKey & 0xFF)) {
            // Late acknowledgement for the previous data type.
            LOG.debug("Ignoring health packet for key 0x{} while waiting for 0x{}",
                    Integer.toHexString(incoming.key), Integer.toHexString(healthKey));
            return;
        }

        final byte[] payload = incoming.payload;
        if (payload.length < 2) {
            return;
        }

        final int type = payload[0] & 0xFF;
        if (type == 1) {
            parseHealthHeader(payload);
        } else if (type >= 3) {
            parseHealthData(payload);
        }
        // type 2 carries the daily totals; the per-slot data is more precise.
    }

    private void parseHealthSummary(final byte[] payload) {
        if (payload.length < 6) {
            LOG.warn("Health summary too short: {}", GB.hexdump(payload));
            startHealthRequest(HEALTH_STATE_STEPS_TODAY);
            return;
        }
        final int stepDays = payload[2] & 0xFF;
        final int sleepDays = payload[3] & 0xFF;
        final int hrDays = payload[4] & 0xFF;
        final int bpDays = payload[5] & 0xFF;
        LOG.info("Health summary: stepDays={}, sleepDays={}, hrDays={}, bpDays={}",
                stepDays, sleepDays, hrDays, bpDays);
        startHealthRequest(HEALTH_STATE_STEPS_TODAY);
    }

    private void startHealthRequest(final int state) {
        if (state == HEALTH_STATE_IDLE) {
            finishHealthSync();
            return;
        }
        healthState = state;
        healthKey = keyForState(state);
        resetHealthType();

        if (writeCharacteristic == null) {
            LOG.warn("Cannot request health data: write characteristic is null");
            finishHealthSync();
            return;
        }

        LOG.info("Requesting health data, state={}, key=0x{}", state, Integer.toHexString(healthKey));
        scheduleHealthTimeout();
        sendCommand("health request",
                TouchGuiPacket.shortCommand(TouchGuiConstants.CMD_HEALTH, (byte) healthKey,
                        (byte) 0x01, (byte) 0x00, (byte) 0x00));
    }

    private void finishHealthType() {
        if (healthState == HEALTH_STATE_IDLE) {
            return;
        }

        LOG.info("Health data complete for key=0x{} ({} items)", Integer.toHexString(healthKey),
                healthParsedItems);
        // Acknowledge the received stream, exactly like the vendor app.
        sendCommand("health ack", TouchGuiPacket.shortCommand(TouchGuiConstants.CMD_HEALTH,
                (byte) healthKey, (byte) 0x02));

        final int nextState = nextHealthState(healthState);
        // Invalidate any pending timeout for the current state.
        healthAttempt++;

        if (nextState == HEALTH_STATE_IDLE) {
            finishHealthSync();
            return;
        }

        // Give the watch a moment to process the acknowledgement before asking
        // for the next data type.
        healthState = nextState;
        healthKey = keyForState(nextState);
        resetHealthType();
        scheduleHealthTimeout();
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            if (healthState == nextState) {
                startHealthRequest(nextState);
            }
        }, 300);
    }

    private int keyForState(final int state) {
        switch (state) {
            case HEALTH_STATE_STEPS_TODAY:
                return TouchGuiConstants.KEY_STEPS_TODAY & 0xFF;
            case HEALTH_STATE_SLEEP_TODAY:
                return TouchGuiConstants.KEY_SLEEP_TODAY & 0xFF;
            case HEALTH_STATE_HR_TODAY:
                return TouchGuiConstants.KEY_HEART_RATE_TODAY & 0xFF;
            case HEALTH_STATE_STEPS_YESTERDAY:
                return TouchGuiConstants.KEY_STEPS_YESTERDAY & 0xFF;
            case HEALTH_STATE_SLEEP_YESTERDAY:
                return TouchGuiConstants.KEY_SLEEP_YESTERDAY & 0xFF;
            case HEALTH_STATE_HR_YESTERDAY:
                return TouchGuiConstants.KEY_HEART_RATE_YESTERDAY & 0xFF;
            case HEALTH_STATE_SUMMARY:
            default:
                return TouchGuiConstants.KEY_HEALTH_SYNC & 0xFF;
        }
    }

    private int nextHealthState(final int state) {
        switch (state) {
            case HEALTH_STATE_STEPS_TODAY:
                return HEALTH_STATE_SLEEP_TODAY;
            case HEALTH_STATE_SLEEP_TODAY:
                return HEALTH_STATE_HR_TODAY;
            case HEALTH_STATE_HR_TODAY:
                return HEALTH_STATE_STEPS_YESTERDAY;
            case HEALTH_STATE_STEPS_YESTERDAY:
                return HEALTH_STATE_SLEEP_YESTERDAY;
            case HEALTH_STATE_SLEEP_YESTERDAY:
                return HEALTH_STATE_HR_YESTERDAY;
            case HEALTH_STATE_HR_YESTERDAY:
            default:
                return HEALTH_STATE_IDLE;
        }
    }

    private boolean isSleepState() {
        return healthState == HEALTH_STATE_SLEEP_TODAY
                || healthState == HEALTH_STATE_SLEEP_YESTERDAY;
    }

    private boolean isHeartRateState() {
        return healthState == HEALTH_STATE_HR_TODAY
                || healthState == HEALTH_STATE_HR_YESTERDAY;
    }

    private void resetHealthType() {
        healthYear = 0;
        healthMonth = 0;
        healthDay = 0;
        healthMinuteOffset = 0;
        healthPerMinute = 0;
        healthItemCount = 0;
        healthPacketCount = 0;
        healthEndHour = 0;
        healthEndMinute = 0;
        healthTotalMinutes = 0;
        healthSleepElapsedMinutes = 0;
        healthSilentHr = 0;
        healthHrOffset = 0;
        healthParsedItems = 0;
    }

    private void parseHealthHeader(final byte[] payload) {
        if (payload.length < 10) {
            LOG.warn("Health header too short: {}", GB.hexdump(payload));
            return;
        }

        healthYear = u16(payload, 2);
        healthMonth = payload[4] & 0xFF;
        healthDay = payload[5] & 0xFF;

        if (healthYear < 2000 || healthMonth < 1 || healthMonth > 12
                || healthDay < 1 || healthDay > 31) {
            LOG.debug("Empty health header: {}", GB.hexdump(payload));
            healthItemCount = 0;
            healthPacketCount = 0;
            return;
        }

        if (isSleepState()) {
            if (payload.length < 12) {
                LOG.warn("Sleep header too short: {}", GB.hexdump(payload));
                return;
            }
            healthEndHour = payload[6] & 0xFF;
            healthEndMinute = payload[7] & 0xFF;
            healthTotalMinutes = u16(payload, 8);
            healthItemCount = payload[10] & 0xFF;
            healthPacketCount = payload[11] & 0xFF;
            LOG.info("Sleep header: {}-{}-{}, end={}:{}, total={}min, items={}, packets={}",
                    healthYear, healthMonth, healthDay, healthEndHour, healthEndMinute,
                    healthTotalMinutes, healthItemCount, healthPacketCount);
        } else if (isHeartRateState()) {
            healthMinuteOffset = u16(payload, 6);
            healthSilentHr = payload[8] & 0xFF;
            healthItemCount = u16(payload, 9);
            healthPacketCount = payload.length > 11 ? payload[11] & 0xFF : 0;
            healthHrOffset = 0;
            LOG.info("Heart rate header: {}-{}-{}, minuteOffset={}, silentHr={}, items={}, packets={}",
                    healthYear, healthMonth, healthDay, healthMinuteOffset, healthSilentHr,
                    healthItemCount, healthPacketCount);
        } else {
            healthMinuteOffset = u16(payload, 6);
            healthPerMinute = payload[8] & 0xFF;
            healthItemCount = payload[9] & 0xFF;
            healthPacketCount = payload.length > 10 ? payload[10] & 0xFF : 0;
            LOG.info("Steps header: {}-{}-{}, minuteOffset={}, perMinute={}, items={}, packets={}",
                    healthYear, healthMonth, healthDay, healthMinuteOffset, healthPerMinute,
                    healthItemCount, healthPacketCount);
        }

        healthParsedItems = 0;
    }

    private void parseHealthData(final byte[] payload) {
        if (healthItemCount <= 0) {
            return;
        }

        int position = 2;
        if (isSleepState()) {
            while (position + 2 <= payload.length && healthParsedItems < healthItemCount) {
                final int status = payload[position] & 0xFF;
                final int duration = payload[position + 1] & 0xFF;
                position += 2;
                addSleepItem(status, duration);
                healthParsedItems++;
            }
        } else if (isHeartRateState()) {
            while (position + 2 <= payload.length && healthParsedItems < healthItemCount) {
                final int delta = payload[position] & 0xFF;
                final int heartRate = payload[position + 1] & 0xFF;
                position += 2;
                // The delta is relative to the previous reading and must keep
                // accumulating even when a slot has no measurement.
                healthHrOffset += delta;
                if (heartRate > 0) {
                    addHeartRateItem(healthHrOffset, heartRate);
                }
                healthParsedItems++;
            }
        } else {
            while (position + 5 <= payload.length && healthParsedItems < healthItemCount) {
                addStepItem(payload, position);
                position += 5;
                healthParsedItems++;
            }
        }
    }

    private void addStepItem(final byte[] payload, final int position) {
        final int first = u16(payload, position);
        final int second = u16(payload, position + 2);
        final int last = payload[position + 4] & 0xFF;

        final int steps = (first >> 2) & 0x0FFF;
        final int activeMinutes = ((first >> 14) & 0x03) | ((second & 0x03) << 2);
        final int calories = (second >> 2) & 0x03FF;
        final int distance = (second >> 12) | (last << 4);

        // Empty slots are reported as 0xC000/0xC001, whose "active time" bits
        // always decode to the full slot length. Only keep a sample when the
        // slot actually contains activity.
        if (steps <= 0 && calories <= 0 && distance <= 0) {
            return;
        }

        final int timestamp = healthBaseSeconds()
                + (healthMinuteOffset + healthParsedItems * healthPerMinute) * 60;
        final RealmeActivitySample sample = getOrCreateSample(timestamp);
        sample.setSteps(steps);
        sample.setActiveTimeMinutes(Math.min(activeMinutes, healthPerMinute));
        sample.setCaloriesBurnt(calories);
        sample.setDistanceMeters(distance);
        if (!isSleepKind(sample.getRawKind())) {
            sample.setRawKind(ActivityKind.ACTIVITY.getCode());
        }
    }

    private void addSleepItem(final int status, final int duration) {
        if (duration <= 0) {
            return;
        }
        final ActivityKind kind = sleepStatusToActivityKind(status);
        final int start = healthSleepStartSeconds() + healthSleepElapsedMinutes * 60;
        for (int i = 0; i < duration; i++) {
            final RealmeActivitySample sample = getOrCreateSample(start + i * 60);
            sample.setRawKind(kind.getCode());
        }
        healthSleepElapsedMinutes += duration;
    }

    private void addHeartRateItem(final int minuteOffset, final int heartRate) {
        if (heartRate <= 0) {
            return;
        }
        final int timestamp = healthBaseSeconds()
                + (healthMinuteOffset + minuteOffset) * 60;
        getOrCreateSample(timestamp).setHeartRate(heartRate);
    }

    private RealmeActivitySample getOrCreateSample(final int timestamp) {
        RealmeActivitySample sample = healthSamples.get(timestamp);
        if (sample == null) {
            sample = new RealmeActivitySample();
            sample.setTimestamp(timestamp);
            sample.setSteps(0);
            sample.setRawKind(ActivityKind.UNKNOWN.getCode());
            sample.setHeartRate(ActivitySample.NOT_MEASURED);
            sample.setCaloriesBurnt(0);
            sample.setDistanceMeters(0);
            sample.setActiveTimeMinutes(0);
            healthSamples.put(timestamp, sample);
        }
        return sample;
    }

    private int healthBaseSeconds() {
        final Calendar calendar = Calendar.getInstance();
        calendar.clear();
        calendar.set(healthYear, healthMonth - 1, healthDay, 0, 0, 0);
        return (int) (calendar.getTimeInMillis() / 1000L);
    }

    private int healthSleepStartSeconds() {
        final Calendar calendar = Calendar.getInstance();
        calendar.clear();
        calendar.set(healthYear, healthMonth - 1, healthDay, healthEndHour, healthEndMinute, 0);
        return (int) (calendar.getTimeInMillis() / 1000L) - healthTotalMinutes * 60;
    }

    private static ActivityKind sleepStatusToActivityKind(final int status) {
        switch (status) {
            case 0:
                // The watch interleaves short 1-minute status 0 items between
                // sleep stages. They are not defined by TouchGUI's TGSleepData,
                // but they occur inside a sleep record and mark brief wake ups.
                // Mapping them to UNKNOWN would split the night into many
                // sub-5-minute fragments which SleepAnalysis discards, so keep
                // them inside the session as awake sleep.
                return ActivityKind.AWAKE_SLEEP;
            case 1:
                return ActivityKind.AWAKE_SLEEP;
            case 2:
                return ActivityKind.LIGHT_SLEEP;
            case 3:
                return ActivityKind.DEEP_SLEEP;
            case 4:
                return ActivityKind.REM_SLEEP;
            case 5:
                return ActivityKind.ACTIVITY;
            default:
                return ActivityKind.UNKNOWN;
        }
    }

    private static boolean isSleepKind(final int rawKind) {
        return rawKind == ActivityKind.LIGHT_SLEEP.getCode()
                || rawKind == ActivityKind.DEEP_SLEEP.getCode()
                || rawKind == ActivityKind.REM_SLEEP.getCode()
                || rawKind == ActivityKind.AWAKE_SLEEP.getCode();
    }

    private static int u16(final byte[] data, final int offset) {
        return (data[offset] & 0xFF) | ((data[offset + 1] & 0xFF) << 8);
    }

    private static long u32(final byte[] data, final int offset) {
        return (data[offset] & 0xFFL)
                | ((data[offset + 1] & 0xFFL) << 8)
                | ((data[offset + 2] & 0xFFL) << 16)
                | ((data[offset + 3] & 0xFFL) << 24);
    }

    private void scheduleHealthTimeout() {
        final int attempt = ++healthAttempt;
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            if (attempt != healthAttempt || healthState == HEALTH_STATE_IDLE) {
                return;
            }
            LOG.warn("Health sync timed out in state {}, saving {} samples",
                    healthState, healthSamples.size());
            finishHealthSync();
        }, HEALTH_TIMEOUT_MS);
    }

    private void finishHealthSync() {
        healthAttempt++;
        healthState = HEALTH_STATE_IDLE;
        healthKey = 0;
        saveHealthSamples();
        // Read the SpO2 history through the extended-frame health channel.
        if (spo2RecordCount > 0) {
            sendExtendedFrame("spo2 data", EXT_CMD_HEALTH_DATA,
                    new byte[]{0, 1, 1, 0, 0});
        } else {
            saveSpo2Samples();
        }
        // The workout records are independent from the health data, read them
        // once the health stream is over so the two do not interleave.
        startWorkoutSync();
    }

    private void handleSpo2Frame(final byte[] payload) {
        LOG.debug("Spo2 frame: {}", GB.hexdump(payload));
        if (payload.length < 7) {
            LOG.warn("Spo2 frame too short: {}", GB.hexdump(payload));
            return;
        }

        final int itemCount = u16(payload, 5);
        if (itemCount == 0) {
            // The watch sends an empty packet when the history is complete.
            saveSpo2Samples();
            return;
        }

        if (payload.length < 27) {
            LOG.warn("Spo2 frame too short: {}", GB.hexdump(payload));
            return;
        }

        final int year = u16(payload, 14);
        final int month = payload[16] & 0xFF;
        final int day = payload[17] & 0xFF;
        LOG.info("Spo2 data for {}: {} records",
                String.format(Locale.ROOT, "%d-%02d-%02d", year, month, day), itemCount);

        int offset = 27;
        for (int i = 0; i < itemCount && offset + 6 <= payload.length; i++) {
            final int timestamp = (int) u32(payload, offset);
            final int spo2 = payload[offset + 4] & 0xFF;
            final int heartRate = payload[offset + 5] & 0xFF;
            if (spo2 > 0 && spo2 <= 100 && timestamp > 0) {
                final RealmeActivitySample sample = new RealmeActivitySample();
                sample.setTimestamp(timestamp);
                sample.setRawKind(ActivityKind.UNKNOWN.getCode());
                sample.setSteps(0);
                sample.setHeartRate(heartRate);
                sample.setSpo2(spo2);
                spoSamples.add(sample);
            }
            offset += 6;
        }

        // The vendor acknowledges every data packet so the next one is sent.
        sendExtendedFrame("spo2 ack", EXT_CMD_HEALTH_DATA, new byte[]{1, 1, 1, 0, 0});
    }

    private void saveSpo2Samples() {
        if (spoSamples.isEmpty()) {
            return;
        }
        final List<RealmeActivitySample> samples = new ArrayList<>(spoSamples);
        spoSamples.clear();
        try (DBHandler dbHandler = GBApplication.acquireDB()) {
            final DaoSession session = dbHandler.getDaoSession();
            final Device device = DBHelper.getDevice(getDevice(), session);
            final User user = DBHelper.getUser(session);
            if (device == null || user == null) {
                LOG.warn("Cannot save SpO2 samples: device or user not found");
                return;
            }
            final RealmeActivitySampleProvider provider =
                    new RealmeActivitySampleProvider(getDevice(), session);
            for (final RealmeActivitySample sample : samples) {
                sample.setDeviceId(device.getId());
                sample.setUserId(user.getId());
                sample.setProvider(provider);
            }
            provider.addGBActivitySamples(samples);
            LOG.info("Saved {} SpO2 samples", samples.size());
        } catch (final Exception e) {
            LOG.error("Unable to save SpO2 samples", e);
        }
    }

    private void saveHealthSamples() {
        if (healthSamples.isEmpty()) {
            LOG.info("Health sync finished without new samples");
            GB.signalActivityDataFinish(getDevice());
            return;
        }

        final List<RealmeActivitySample> samples = new ArrayList<>(healthSamples.values());
        try (DBHandler dbHandler = GBApplication.acquireDB()) {
            final DaoSession session = dbHandler.getDaoSession();
            final Device device = DBHelper.getDevice(getDevice(), session);
            final User user = DBHelper.getUser(session);
            if (device == null || user == null) {
                LOG.warn("Cannot save health samples: device or user not found");
                return;
            }

            final RealmeActivitySampleProvider provider =
                    new RealmeActivitySampleProvider(getDevice(), session);
            for (final RealmeActivitySample sample : samples) {
                sample.setDeviceId(device.getId());
                sample.setUserId(user.getId());
                sample.setProvider(provider);
            }
            provider.addGBActivitySamples(samples);
            LOG.info("Saved {} health samples", samples.size());
        } catch (final Exception e) {
            LOG.error("Unable to save health samples", e);
            return;
        }

        GB.signalActivityDataFinish(getDevice());
    }

    private void startWorkoutSync() {
        if (workoutState != WORKOUT_STATE_IDLE) {
            return;
        }
        workoutState = WORKOUT_STATE_COUNT;
        workoutCount = 0;
        workoutIndex = 0;
        workoutAttempt++;
        scheduleWorkoutTimeout();
        LOG.info("Requesting workout record count");
        sendCommand("workout count", TouchGuiPacket.shortCommand(TouchGuiConstants.CMD_SPORT,
                TouchGuiConstants.KEY_SPORT_RECORD_COUNT));
    }

    private void handleSportResponse(final TouchGuiPacket.Incoming incoming) {
        if (incoming.key == (TouchGuiConstants.KEY_SPORT_RECORD_COUNT & 0xFF)) {
            final int count = incoming.payload.length > 0 ? incoming.payload[0] & 0xFF : 0;
            LOG.info("Workout records on watch: {}", count);
            if (workoutState != WORKOUT_STATE_COUNT) {
                return;
            }
            workoutCount = count;
            if (count <= 0) {
                finishWorkoutSync();
                return;
            }
            workoutIndex = 0;
            startWorkoutRecord();
            return;
        }

        if (incoming.key == (TouchGuiConstants.KEY_SPORT_RECORD & 0xFF)) {
            parseWorkoutRecord(incoming.payload);
            return;
        }

        LOG.debug("Unhandled sport response, key={}", incoming.key);
    }

    private void startWorkoutRecord() {
        resetWorkoutRecord();
        workoutState = WORKOUT_STATE_RECORD;
        workoutAttempt++;
        scheduleWorkoutTimeout();
        LOG.info("Requesting workout record {}/{}", workoutIndex + 1, workoutCount);
        sendCommand("workout record", TouchGuiPacket.shortCommand(TouchGuiConstants.CMD_SPORT,
                TouchGuiConstants.KEY_SPORT_RECORD, (byte) 0x01));
    }

    private void resetWorkoutRecord() {
        workoutHasData = false;
        workoutRaw.reset();
        workoutYear = 0;
        workoutMonth = 0;
        workoutDay = 0;
        workoutHour = 0;
        workoutMinute = 0;
        workoutSecond = 0;
        workoutMinHr = 0;
        workoutAvgPaceSeconds = 0;
        workoutType = 0;
        workoutSteps = 0;
        workoutDurationSeconds = 0;
        workoutCalories = 0;
        workoutDistanceMeters = 0;
        workoutAvgHr = 0;
        workoutMaxHr = 0;
        workoutWarmUpMinutes = 0;
        workoutFatBurningMinutes = 0;
        workoutAerobicMinutes = 0;
        workoutAnaerobicMinutes = 0;
        workoutExtremeMinutes = 0;
    }

    /**
     * A workout consists of several short frames sharing the {@code 09 04} key:
     * the first byte of the payload is the sub-type, {@code 0} marks the end of
     * the record.
     */
    private void parseWorkoutRecord(final byte[] payload) {
        if (workoutState != WORKOUT_STATE_RECORD) {
            LOG.debug("Ignoring workout packet while idle: {}", GB.hexdump(payload));
            return;
        }
        if (payload.length < 1) {
            return;
        }

        final int subtype = payload[0] & 0xFF;
        workoutAttempt++;
        scheduleWorkoutTimeout();

        if (subtype == 0) {
            if (workoutHasData) {
                finishWorkoutRecord();
            } else {
                // Response to our acknowledgement frame, not a new record.
                LOG.debug("Ignoring empty workout end frame");
            }
            return;
        }

        workoutHasData = true;
        workoutRaw.write(payload, 0, payload.length);

        if (subtype == 1) {
            if (payload.length >= 15) {
                workoutYear = (payload[2] & 0xFF) + 2000;
                workoutMonth = payload[3] & 0xFF;
                workoutDay = payload[4] & 0xFF;
                workoutHour = payload[5] & 0xFF;
                workoutMinute = payload[6] & 0xFF;
                workoutSecond = payload[7] & 0xFF;
                workoutMinHr = payload[8] & 0xFF;
                workoutAvgPaceSeconds = u16(payload, 9);
            }
        } else if (subtype == 2) {
            if (payload.length >= 15) {
                workoutType = payload[2] & 0xFF;
                workoutSteps = (int) u32(payload, 3);
                workoutDurationSeconds = u16(payload, 7);
                workoutCalories = u16(payload, 9);
                workoutDistanceMeters = (int) u32(payload, 11);
            }
        } else if (subtype == 3) {
            if (payload.length >= 9) {
                workoutAvgHr = payload[2] & 0xFF;
                workoutMaxHr = payload[3] & 0xFF;
                workoutWarmUpMinutes = payload[4] & 0xFF;
                workoutFatBurningMinutes = payload[5] & 0xFF;
                workoutAerobicMinutes = payload[6] & 0xFF;
                workoutAnaerobicMinutes = payload[7] & 0xFF;
                workoutExtremeMinutes = payload[8] & 0xFF;
            }
        } else {
            // Heart rate samples, used only for debug for now.
            if (payload.length >= 3) {
                LOG.debug("Workout {} heart rate samples: {}", workoutIndex + 1, payload[2] & 0xFF);
            }
        }
    }

    private void finishWorkoutRecord() {
        LOG.info("Workout {}: type={}, steps={}, duration={}s, calories={}, distance={}m, "
                        + "avgHr={}, maxHr={}",
                workoutIndex + 1, workoutType, workoutSteps, workoutDurationSeconds,
                workoutCalories, workoutDistanceMeters, workoutAvgHr, workoutMaxHr);
        saveWorkoutSummary();

        // Acknowledge the record so the watch can send the next one.
        sendCommand("workout ack", TouchGuiPacket.shortCommand(TouchGuiConstants.CMD_SPORT,
                TouchGuiConstants.KEY_SPORT_RECORD, (byte) 0x00));

        workoutIndex++;
        if (workoutIndex < workoutCount) {
            new Handler(Looper.getMainLooper()).postDelayed(() -> {
                if (workoutState == WORKOUT_STATE_RECORD) {
                    startWorkoutRecord();
                }
            }, 300);
        } else {
            finishWorkoutSync();
        }
    }

    private void saveWorkoutSummary() {
        if (workoutYear < 2000 || workoutMonth < 1 || workoutDay < 1) {
            LOG.warn("Workout without a valid date, not saving");
            return;
        }

        final Calendar calendar = Calendar.getInstance();
        calendar.clear();
        calendar.set(workoutYear, workoutMonth - 1, workoutDay,
                workoutHour, workoutMinute, workoutSecond);
        final Date startTime = calendar.getTime();
        final Date endTime = new Date(startTime.getTime() + workoutDurationSeconds * 1000L);

        try (DBHandler dbHandler = GBApplication.acquireDB()) {
            final DaoSession session = dbHandler.getDaoSession();
            final Device device = DBHelper.getDevice(getDevice(), session);
            final User user = DBHelper.getUser(session);
            if (device == null || user == null) {
                LOG.warn("Cannot save workout: device or user not found");
                return;
            }

            final BaseActivitySummaryDao dao = session.getBaseActivitySummaryDao();
            final List<BaseActivitySummary> existing = dao.queryBuilder()
                    .where(BaseActivitySummaryDao.Properties.StartTime.eq(startTime),
                            BaseActivitySummaryDao.Properties.DeviceId.eq(device.getId()),
                            BaseActivitySummaryDao.Properties.UserId.eq(user.getId()))
                    .list();
            final BaseActivitySummary summary = existing.isEmpty()
                    ? new BaseActivitySummary() : existing.get(0);

            summary.setStartTime(startTime);
            summary.setEndTime(endTime);
            summary.setActivityKind(workoutTypeToActivityKind(workoutType).getCode());
            summary.setDevice(device);
            summary.setUser(user);
            summary.setRawSummaryData(workoutRaw.toByteArray());
            dao.insertOrReplace(summary);

            LOG.info("Saved workout summary from {} to {}", startTime, endTime);
        } catch (final Exception e) {
            LOG.error("Unable to save workout summary", e);
        }
    }

    private static ActivityKind workoutTypeToActivityKind(final int type) {
        switch (type) {
            case 1:
            case 48:
                return ActivityKind.RUNNING;
            case 2:
            case 52:
                return ActivityKind.WALKING;
            case 3:
            case 50:
                return ActivityKind.CYCLING;
            case 4:
            case 5:
                return ActivityKind.HIKING;
            case 8:
                return ActivityKind.STRENGTH_TRAINING;
            case 10:
                return ActivityKind.INDOOR_CYCLING;
            case 18:
                return ActivityKind.YOGA;
            case 21:
                return ActivityKind.BASKETBALL;
            case 49:
                return ActivityKind.TREADMILL;
            case 53:
                return ActivityKind.INDOOR_WALKING;
            case 54:
                return ActivityKind.POOL_SWIM;
            case 56:
                return ActivityKind.ELLIPTICAL_TRAINER;
            case 57:
                return ActivityKind.ROWING_MACHINE;
            case 58:
                return ActivityKind.EXERCISE;
            case 75:
                return ActivityKind.CRICKET;
            case 76:
                return ActivityKind.SOCCER;
            default:
                return ActivityKind.UNKNOWN;
        }
    }

    private void scheduleWorkoutTimeout() {
        final int attempt = ++workoutAttempt;
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            if (attempt != workoutAttempt || workoutState == WORKOUT_STATE_IDLE) {
                return;
            }
            LOG.warn("Workout sync timed out in state {}", workoutState);
            finishWorkoutSync();
        }, WORKOUT_TIMEOUT_MS);
    }

    private void finishWorkoutSync() {
        workoutAttempt++;
        workoutState = WORKOUT_STATE_IDLE;
        LOG.info("Workout sync finished");
        GB.signalActivityDataFinish(getDevice());
    }

    private void handleIncoming(final TouchGuiPacket.Incoming incoming) {
        if (incoming == null) {
            return;
        }

        LOG.debug("Incoming packet: {}", incoming);

        if (incoming.extended) {
            if (incoming.command == TouchGuiConstants.CMD_MESSAGE) {
                LOG.debug("Message acknowledged, result={}",
                        incoming.payload.length > 0 ? incoming.payload[0] & 0xFF : -1);
            } else if (incoming.command == EXT_CMD_HEALTH_DATA) {
                handleSpo2Frame(incoming.payload);
            } else {
                LOG.debug("Unhandled extended frame, command={}", incoming.command);
            }
            return;
        }

        switch (incoming.command) {
            case TouchGuiConstants.CMD_DEVICE:
                handleDeviceResponse(incoming);
                break;
            case TouchGuiConstants.CMD_SETTINGS:
                if (incoming.key == TouchGuiConstants.KEY_TIME) {
                    LOG.debug("Time sync acknowledged");
                }
                break;
            case TouchGuiConstants.CMD_BIND:
                handleBindAuthResponse(incoming);
                break;
            case TouchGuiConstants.CMD_CALL:
                LOG.debug("Call response: key={}", incoming.key);
                break;
            case TouchGuiConstants.CMD_EVENT:
                handleCallEvent(incoming);
                break;
            case TouchGuiConstants.CMD_HEALTH:
                handleHealthResponse(incoming);
                break;
            case TouchGuiConstants.CMD_SPORT:
                handleSportResponse(incoming);
                break;
            default:
                LOG.debug("Unhandled short response, command={}, key={}",
                        incoming.command, incoming.key);
                break;
        }
    }

    /**
     * Handles events pushed by the watch, in particular the call buttons
     * (answer/refuse/silence). The vendor SDK registers a listener for command
     * 0x07 key 0x01 and reads the event id from the first payload byte.
     */
    private void handleCallEvent(final TouchGuiPacket.Incoming incoming) {
        if (incoming.key != TouchGuiConstants.KEY_CALL_EVENT || incoming.payload.length < 1) {
            return;
        }
        final int event = incoming.payload[0] & 0xFF;
        final GBDeviceEventCallControl.Event callEvent;
        switch (event) {
            case TouchGuiConstants.CALL_EVENT_ANSWER:
                callEvent = GBDeviceEventCallControl.Event.ACCEPT;
                break;
            case TouchGuiConstants.CALL_EVENT_REFUSE:
                callEvent = GBDeviceEventCallControl.Event.REJECT;
                break;
            case TouchGuiConstants.CALL_EVENT_SILENT:
                callEvent = GBDeviceEventCallControl.Event.IGNORE;
                break;
            default:
                LOG.debug("Unknown call event from watch: {}", event);
                return;
        }
        LOG.info("Call event from watch: {} -> {}", event, callEvent);
        evaluateGBDeviceEvent(new GBDeviceEventCallControl(callEvent));
    }

    private void handleDeviceResponse(final TouchGuiPacket.Incoming incoming) {
        switch (incoming.key) {
            case TouchGuiConstants.KEY_BATTERY:
                handleBattery(incoming.payload);
                break;
            case TouchGuiConstants.KEY_VERSION_INFO:
                handleVersionInfo(incoming.payload);
                break;
            case TouchGuiConstants.KEY_DEVICE_INFO:
                handleDeviceInfo(incoming.payload);
                break;
            case TouchGuiConstants.KEY_FUNCTIONS:
                LOG.info("Functions (key=0x{}): {}",
                        Integer.toHexString(incoming.key & 0xFF), GB.hexdump(incoming.payload));
                break;
            case TouchGuiConstants.KEY_FUNCTIONS_EXT:
                LOG.info("Functions (key=0x{}): {}",
                        Integer.toHexString(incoming.key & 0xFF), GB.hexdump(incoming.payload));
                // The vendor SDK considers the device ready after this response.
                startHandshake();
                break;
            // The key arrives as an unsigned byte (0..255), while the constant
            // is a signed byte, so it has to be widened before comparing.
            case TouchGuiConstants.KEY_REALTIME_DATA & 0xFF:
                handleRealtimeData(incoming.payload);
                break;
            case 0xF3:
                if (incoming.payload.length >= 10) {
                    spo2RecordCount = u16(incoming.payload, 8);
                    LOG.info("Health data counts: spo2={}", spo2RecordCount);
                }
                break;
            default:
                LOG.debug("Unhandled device response, key={}", incoming.key);
                break;
        }
    }

    private void handleRealtimeData(final byte[] payload) {
        if (payload.length < 17) {
            LOG.warn("Realtime data too short: {}", GB.hexdump(payload));
            return;
        }
        final int totalSteps = (int) u32(payload, 0);
        final int totalCalories = (int) u32(payload, 4);
        final int totalDistance = (int) u32(payload, 8);
        final int totalActiveTime = (int) u32(payload, 12);
        final int heartRate = payload[16] & 0xFF;
        LOG.info("Realtime data: steps={}, calories={}, distance={}, activeTime={}, heartRate={}",
                totalSteps, totalCalories, totalDistance, totalActiveTime, heartRate);
    }

    private void handleBattery(final byte[] payload) {
        if (payload.length < 5) {
            LOG.warn("Battery response too short: {}", GB.hexdump(payload));
            return;
        }

        final GBDeviceEventBatteryInfo batteryInfo = new GBDeviceEventBatteryInfo();
        batteryInfo.level = payload[4] & 0xFF;
        batteryInfo.voltage = ((payload[1] & 0xFF) | ((payload[2] & 0xFF) << 8)) / 1000f;

        final int status = payload[3] & 0xFF;
        final boolean full = payload.length > 12 && (payload[12] & 0xFF) == 1;
        if (status == 1) {
            batteryInfo.state = full ? BatteryState.BATTERY_CHARGING_FULL : BatteryState.BATTERY_CHARGING;
        } else {
            batteryInfo.state = full ? BatteryState.BATTERY_NOT_CHARGING_FULL : BatteryState.BATTERY_NORMAL;
        }

        LOG.info("Battery: level={}, voltage={}, status={}", batteryInfo.level, batteryInfo.voltage, status);
        evaluateGBDeviceEvent(batteryInfo);
    }

    private void handleVersionInfo(final byte[] payload) {
        if (payload.length < 6) {
            LOG.warn("Version response too short: {}", GB.hexdump(payload));
            return;
        }

        final StringBuilder detail = new StringBuilder();
        for (int i = 6; i < payload.length; i++) {
            final int value = payload[i] & 0xFF;
            if (value == 0 || value == 0xFF) {
                break;
            }
            detail.append((char) value);
        }

        final GBDeviceEventVersionInfo versionInfo = new GBDeviceEventVersionInfo();
        versionInfo.fwVersion = detail.length() > 0 ? detail.toString() : String.format(
                "SDK %d.%d.%d / HR %d / sleep %d / step %d",
                payload[0] & 0xFF, payload[1] & 0xFF, payload[2] & 0xFF,
                payload[3] & 0xFF, payload[4] & 0xFF, payload[5] & 0xFF);
        versionInfo.hwVersion = String.format("%02X%02X%02X%02X%02X%02X",
                payload[0], payload[1], payload[2], payload[3], payload[4], payload[5]);
        LOG.info("Version: {}", versionInfo);
        evaluateGBDeviceEvent(versionInfo);
    }

    private void handleDeviceInfo(final byte[] payload) {
        if (payload.length < 2) {
            return;
        }
        final int id = (payload[0] & 0xFF) | ((payload[1] & 0xFF) << 8);
        deviceId = id;
        protocolVersion = payload.length >= 14
                ? (payload[12] & 0xFF) | ((payload[13] & 0xFF) << 8)
                : 0;
        LOG.info("Device info: id={}, protocolVersion={}, raw={}",
                id, protocolVersion, GB.hexdump(payload));

        // Fall back to the battery level reported by the device info, since this
        // watch does not always answer the dedicated battery query.
        if (payload.length > 5) {
            final GBDeviceEventBatteryInfo batteryInfo = new GBDeviceEventBatteryInfo();
            batteryInfo.level = payload[5] & 0xFF;
            batteryInfo.state = BatteryState.BATTERY_NORMAL;
            evaluateGBDeviceEvent(batteryInfo);
        }
    }

    /**
     * Starts the TouchGUI bind/auth sequence. The vendor app keeps a per-device
     * key obtained during the initial bind; when it is available we simply
     * authenticate, otherwise a new bind is requested.
     */
    private void startHandshake() {
        if (handshakeStarted) {
            return;
        }
        handshakeStarted = true;

        if (authenticated) {
            postAuthCommands();
            return;
        }
        if (authRequested) {
            // Authentication was already sent as the first command.
            LOG.info("Waiting for the first-command authentication response");
            scheduleAuthTimeout();
            return;
        }

        final String storedKey = getStoredAuthKey();
        if (storedKey != null && !storedKey.isEmpty()) {
            LOG.info("Authenticating with stored TouchGUI key");
            authWithStoredKey = true;
            sendAuth(storedKey);
        } else {
            LOG.info("No stored TouchGUI key, requesting bind");
            sendBind();
        }
    }

    private void sendBind() {
        authRequested = true;
        sendCommand("bind", TouchGuiPacket.shortCommand(TouchGuiConstants.CMD_BIND,
                TouchGuiConstants.KEY_BIND, (byte) 0xF3, (byte) 0x00, (byte) 0x00, (byte) 0x00));
        scheduleAuthTimeout();
    }

    /**
     * Tells the watch to drop the current binding (the same command the vendor
     * app uses when the user removes the device) and requests a new bind once
     * the watch acknowledged it.
     */
    private void sendUnbind() {
        // Invalidate any timeout scheduled for the previous bind attempt.
        authAttempt++;
        sendCommand("unbind", TouchGuiPacket.shortCommand(TouchGuiConstants.CMD_BIND,
                TouchGuiConstants.KEY_UNBIND, (byte) 0xAA));

        final Handler handler = new Handler(Looper.getMainLooper());
        handler.postDelayed(this::rebindAfterUnbind, 2500);
    }

    private void rebindAfterUnbind() {
        if (rebindRequested) {
            return;
        }
        rebindRequested = true;
        LOG.info("Re-sending bind after unbind");
        sendBind();
    }

    private void sendAuth(final String keyHex) {
        final byte[] payload = buildAuthPayload(keyHex);
        if (payload == null) {
            return;
        }
        authRequested = true;
        sendCommand("auth", TouchGuiPacket.shortCommand(TouchGuiConstants.CMD_BIND,
                TouchGuiConstants.KEY_AUTH, payload));
        scheduleAuthTimeout();
    }

    private byte[] buildAuthCommand(final String keyHex) {
        final byte[] payload = buildAuthPayload(keyHex);
        if (payload == null) {
            return null;
        }
        return TouchGuiPacket.shortCommand(TouchGuiConstants.CMD_BIND,
                TouchGuiConstants.KEY_AUTH, payload);
    }

    private byte[] buildAuthPayload(final String keyHex) {
        final byte[] key = hexDecode(keyHex);
        if (key == null || key.length < 2) {
            LOG.warn("Invalid TouchGUI key: {}", keyHex);
            return null;
        }

        final byte[] scrambled = scrambleAuthKey(key);
        final byte[] payload = new byte[2 + scrambled.length];
        // The vendor protocol sends the key length followed by a flags byte.
        // Captured Realme Link traffic for this watch (aes status disabled)
        // uses 0x00 here, then the obfuscated 12-byte key.
        payload[0] = (byte) scrambled.length;
        payload[1] = 0x00;
        System.arraycopy(scrambled, 0, payload, 2, scrambled.length);
        return payload;
    }

    private void handleBindAuthResponse(final TouchGuiPacket.Incoming incoming) {
        if (incoming.key == TouchGuiConstants.KEY_BIND) {
            if (incoming.payload.length < 1) {
                LOG.warn("Empty bind response");
                return;
            }
            final int result = incoming.payload[0] & 0xFF;
            final int length = incoming.payload.length > 1 ? incoming.payload[1] & 0xFF : 0;
            final int encryptedVersion = incoming.payload.length > 2 ? incoming.payload[2] & 0xFF : -1;
            final String randomData = (length > 0 && incoming.payload.length >= 3 + length)
                    ? hexEncode(incoming.payload, 3, length)
                    : null;

            LOG.info("Bind response: result={}, encryptedVersion={}, randomData={}",
                    result, encryptedVersion, randomData);

            if (result == 0) {
                if (randomData != null && !randomData.isEmpty()) {
                    storeAuthKey(randomData);
                    authWithStoredKey = false;
                    sendAuth(randomData);
                } else {
                    LOG.info("Bind accepted without auth key");
                    postAuthCommands();
                }
            } else if (result == 2) {
                // The watch is bound to another phone/app (usually Realme
                // Link).  Never unbind it automatically: doing so would break
                // the user's existing pairing and discard the key.  The user
                // must unpair it from the vendor app (or reset the watch)
                // before pairing it with Gadgetbridge.
                LOG.warn("Watch is already bound to another app, no auth key available");
                postAuthCommands();
            } else {
                LOG.warn("Bind refused with result {}, continuing without authentication", result);
                postAuthCommands();
            }
        } else if (incoming.key == TouchGuiConstants.KEY_UNBIND) {
            final int result = incoming.payload.length > 0 ? incoming.payload[0] & 0xFF : -1;
            LOG.info("Unbind response: result={}", result);
            final Handler handler = new Handler(Looper.getMainLooper());
            handler.postDelayed(this::rebindAfterUnbind, 800);
        } else if (incoming.key == TouchGuiConstants.KEY_AUTH) {
            final int result = incoming.payload.length > 0 ? incoming.payload[0] & 0xFF : -1;
            LOG.info("Auth response: result={}", result);
            if (result == 0) {
                authenticated = true;
                if (handshakeStarted) {
                    postAuthCommands();
                } else {
                    // Initialization handshake (functions) has not completed
                    // yet; make sure time and battery are still requested.
                    new Handler(Looper.getMainLooper())
                            .postDelayed(this::postAuthCommands, 2000);
                }
            } else if (authWithStoredKey) {
                // The watch key changed (for example the watch was re-paired
                // with the vendor app).  Forget the stale key, but do not
                // touch the existing binding.
                LOG.warn("Stored TouchGUI key rejected, clearing it");
                authWithStoredKey = false;
                clearStoredAuthKey();
                postAuthCommands();
            } else {
                LOG.warn("Authentication failed, the watch may ignore some commands");
                postAuthCommands();
            }
        } else {
            LOG.debug("Unhandled bind command, key={}", incoming.key);
        }
    }

    private void scheduleAuthTimeout() {
        final int attempt = ++authAttempt;
        final Handler handler = new Handler(Looper.getMainLooper());
        handler.postDelayed(() -> {
            if (attempt != authAttempt) {
                return;
            }
            if (!authenticated && !postAuthCommandsSent) {
                LOG.warn("No bind/auth response, continuing without authentication");
                postAuthCommands();
            }
        }, AUTH_TIMEOUT_MS);
    }

    /**
     * Sends the commands that the watch only answers once the connection is
     * authenticated (time and battery).
     */
    private void postAuthCommands() {
        if (postAuthCommandsSent) {
            return;
        }
        postAuthCommandsSent = true;

        if (writeCharacteristic == null) {
            return;
        }

        try {
            // Use performConnected() and not performInitialized(): the latter
            // would re-run initializeDevice() (and therefore the whole
            // authentication sequence) when the authentication response
            // arrives before the initial transaction has finished.
            final TransactionBuilder builder = createTransactionBuilder("post auth sync");
            builder.write(writeCharacteristic, buildTimeSyncCommand());
            builder.sleep(300);
            builder.write(writeCharacteristic,
                    TouchGuiPacket.paddedShortCommand(TouchGuiConstants.CMD_DEVICE,
                            TouchGuiConstants.KEY_BATTERY));
            builder.queueConnected();
        } catch (final IOException e) {
            LOG.warn("Unable to send post auth commands", e);
        }
    }

    private SharedPreferences getPrefs() {
        return GBApplication.getDeviceSpecificSharedPrefs(getDevice().getAddress());
    }

    private String getStoredAuthKey() {
        return getPrefs().getString(PREF_AUTH_KEY, null);
    }

    private void storeAuthKey(final String key) {
        LOG.info("Storing TouchGUI auth key for future connections");
        getPrefs().edit().putString(PREF_AUTH_KEY, key).apply();
    }

    private void clearStoredAuthKey() {
        LOG.info("Clearing stored TouchGUI auth key");
        getPrefs().edit().remove(PREF_AUTH_KEY).apply();
    }

    /** Exact port of the vendor SDK key obfuscation. */
    private static byte[] scrambleAuthKey(final byte[] key) {
        final int half = key.length / 2;
        final byte[] out = new byte[key.length];
        for (int i = 0; i < 6 && i < half; i++) {
            final byte a = key[i];
            final byte b = key[i + half];
            out[i] = (byte) ((b & ~a) | (a & b));
            out[half + i] = (byte) (a ^ b);
        }
        return out;
    }

    private static String hexEncode(final byte[] data, final int offset, final int length) {
        final StringBuilder sb = new StringBuilder(length * 2);
        for (int i = 0; i < length; i++) {
            sb.append(String.format(Locale.ROOT, "%02X", data[offset + i]));
        }
        return sb.toString();
    }

    private static byte[] hexDecode(final String value) {
        if (value == null) {
            return null;
        }
        String clean = value.replaceAll("[^0-9A-Fa-f]", "");
        if (clean.isEmpty()) {
            return null;
        }
        if (clean.length() % 2 != 0) {
            clean = "0" + clean;
        }
        final byte[] out = new byte[clean.length() / 2];
        try {
            for (int i = 0; i < out.length; i++) {
                out[i] = (byte) Integer.parseInt(clean.substring(i * 2, i * 2 + 2), 16);
            }
        } catch (final NumberFormatException e) {
            return null;
        }
        return out;
    }

    private void sendCommand(final String taskName, final byte[] command) {
        if (writeCharacteristic == null) {
            LOG.warn("Cannot send {}: write characteristic is null", taskName);
            return;
        }
        try {
            final TransactionBuilder builder = performInitialized(taskName);
            LOG.debug("Write {}: {}", taskName, hexEncode(command, 0, command.length));
            builder.write(writeCharacteristic, command);
            builder.queue();
        } catch (final IOException e) {
            LOG.warn("Unable to send {}", taskName, e);
        }
    }

    private void sendExtendedFrame(final String taskName, final short command, final byte[] payload) {
        if (writeCharacteristic == null) {
            LOG.warn("Cannot send {}: write characteristic is null", taskName);
            return;
        }
        try {
            LOG.debug("Send extended frame {}: command={}, payload={}",
                    taskName, command, GB.hexdump(payload));
            final TransactionBuilder builder = performInitialized(taskName);
            final List<byte[]> chunks = TouchGuiPacket.chunkExtendedFrame(
                    command, nextSequence(), payload, TouchGuiPacket.DEFAULT_WRITE_SIZE);
            for (final byte[] chunk : chunks) {
                builder.write(writeCharacteristic, chunk);
            }
            builder.queue();
        } catch (final IOException e) {
            LOG.warn("Unable to send {}", taskName, e);
        }
    }

    private int nextSequence() {
        return (sequence.getAndIncrement() % 65534) + 1;
    }

    private byte[] buildTimeSyncCommand() {
        final Calendar calendar = Calendar.getInstance();
        final ByteBuffer buffer = ByteBuffer.allocate(14);
        buffer.order(ByteOrder.LITTLE_ENDIAN);
        buffer.putShort((short) calendar.get(Calendar.YEAR));
        buffer.put((byte) (calendar.get(Calendar.MONTH) + 1));
        buffer.put((byte) calendar.get(Calendar.DAY_OF_MONTH));
        buffer.put((byte) calendar.get(Calendar.HOUR_OF_DAY));
        buffer.put((byte) calendar.get(Calendar.MINUTE));
        buffer.put((byte) calendar.get(Calendar.SECOND));
        int dayOfWeek = calendar.get(Calendar.DAY_OF_WEEK) - 2;
        if (dayOfWeek < 0) {
            dayOfWeek = 6;
        }
        buffer.put((byte) dayOfWeek);
        buffer.putInt(0);
        // The TouchGUI stack shipped with Realme Link sends the timezone as a
        // whole number of hours for this watch (captured traffic: 01 00 in
        // winter, 02 00 in summer).  Protocol 3.x devices instead use minutes,
        // as does the public TouchGUI SDK.
        int timezoneOffset;
        if (supportsTimezone()) {
            timezoneOffset = calendar.getTimeZone().getRawOffset() / 60000;
            if (timezoneOffset <= 0) {
                timezoneOffset += 1440;
            }
        } else {
            timezoneOffset = calendar.getTimeZone().getRawOffset() / 3600000;
            if (timezoneOffset <= 0) {
                timezoneOffset += 24;
            }
        }
        buffer.putShort((short) timezoneOffset);

        return TouchGuiPacket.shortCommand(TouchGuiConstants.CMD_SETTINGS,
                TouchGuiConstants.KEY_TIME, buffer.array());
    }

    private boolean supportsTimezone() {
        return ((protocolVersion & 0xFF00) >> 8) == 3 || deviceId == 506;
    }

    private byte[] buildMessagePayload(final String name, final String phone,
                                       final String text, final int type) {
        final byte[] nameBytes = truncateUtf8(name, MAX_MESSAGE_FRAME_PAYLOAD / 3);
        final byte[] phoneBytes = truncateUtf8(phone, 64);
        final byte[] textBytes = truncateUtf8(text, MAX_MESSAGE_FRAME_PAYLOAD / 2);

        int total = 7;
        if (nameBytes.length > 0) {
            total += 5 + nameBytes.length;
        }
        if (phoneBytes.length > 0) {
            total += 5 + phoneBytes.length;
        }
        if (textBytes.length > 0) {
            total += 5 + textBytes.length;
        }
        if (total > MAX_MESSAGE_FRAME_PAYLOAD) {
            LOG.warn("Message payload too long: {} bytes", total);
            return null;
        }

        final ByteBuffer buffer = ByteBuffer.allocate(total);
        buffer.order(ByteOrder.LITTLE_ENDIAN);
        buffer.put((byte) 0);
        buffer.put((byte) 0);
        buffer.put((byte) (nameBytes.length > 0 ? 1 : 0));
        buffer.put((byte) (phoneBytes.length > 0 ? 1 : 0));
        buffer.put((byte) (textBytes.length > 0 ? 1 : 0));
        buffer.put((byte) type);
        buffer.put((byte) 0);

        writeMessageSection(buffer, nameBytes);
        writeMessageSection(buffer, phoneBytes);
        writeMessageSection(buffer, textBytes);

        return buffer.array();
    }

    private static void writeMessageSection(final ByteBuffer buffer, final byte[] data) {
        if (data.length == 0) {
            return;
        }
        buffer.put((byte) 0);
        buffer.putInt(data.length);
        buffer.put(data);
    }

    private byte[] buildIncomingCallPayload(final String name, final String number) {
        final byte[] nameBytes = truncateUtf8(name, 64);
        final byte[] numberBytes = truncateUtf8(number, 64);
        final ByteBuffer buffer = ByteBuffer.allocate(2 + nameBytes.length + numberBytes.length);
        buffer.put((byte) nameBytes.length);
        buffer.put((byte) numberBytes.length);
        buffer.put(nameBytes);
        buffer.put(numberBytes);
        return buffer.array();
    }

    private static byte[] truncateUtf8(final String value, final int maxBytes) {
        if (value == null || value.isEmpty() || maxBytes <= 0) {
            return new byte[0];
        }
        final byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= maxBytes) {
            return bytes;
        }

        int end = maxBytes;
        // Do not split a multi-byte UTF-8 sequence.
        while (end > 0 && (bytes[end] & 0xC0) == 0x80) {
            end--;
        }
        final byte[] truncated = new byte[end];
        System.arraycopy(bytes, 0, truncated, 0, end);
        return truncated;
    }

    private static String firstNotEmpty(final String... values) {
        for (final String value : values) {
            if (value != null && !value.isEmpty()) {
                return value;
            }
        }
        return null;
    }

    private static int mapNotificationType(final NotificationType type) {
        if (type == null) {
            return TouchGuiConstants.MESSAGE_TYPE_OTHER;
        }
        switch (type) {
            case GENERIC_SMS:
                return TouchGuiConstants.MESSAGE_TYPE_SMS;
            case GENERIC_EMAIL:
            case GMAIL:
            case GOOGLE_INBOX:
            case MAILBOX:
            case OUTLOOK:
            case YAHOO_MAIL:
                return TouchGuiConstants.MESSAGE_TYPE_EMAIL;
            case WECHAT:
                return TouchGuiConstants.MESSAGE_TYPE_WECHAT;
            case FACEBOOK:
                return TouchGuiConstants.MESSAGE_TYPE_FACEBOOK;
            case TWITTER:
                return TouchGuiConstants.MESSAGE_TYPE_TWITTER;
            case WHATSAPP:
                return TouchGuiConstants.MESSAGE_TYPE_WHATSAPP;
            case FACEBOOK_MESSENGER:
            case GOOGLE_MESSENGER:
                return TouchGuiConstants.MESSAGE_TYPE_MESSENGER;
            case INSTAGRAM:
                return TouchGuiConstants.MESSAGE_TYPE_INSTAGRAM;
            case TELEGRAM:
                return TouchGuiConstants.MESSAGE_TYPE_TELEGRAM;
            default:
                return TouchGuiConstants.MESSAGE_TYPE_OTHER;
        }
    }
}
