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

import java.util.UUID;

/**
 * Constants for the TouchGUI protocol used by the realme Watch S Pro.
 *
 * <p>The watch exposes the TouchGUI vendor service {@code 0AF0}, with a write
 * characteristic {@code 0AF6} and a notify characteristic {@code 0AF7}. Short
 * commands are sent as {@code [command][key][payload...]} on {@code 0AF6} and
 * their responses are received on {@code 0AF7} starting with the same command
 * and key bytes. Larger payloads (messages, workout records, ...) are wrapped
 * in an extended frame, see {@link TouchGuiPacket}.</p>
 */
public final class TouchGuiConstants {
    public static final UUID UUID_SERVICE_TOUCHGUI = UUID.fromString("00000af0-0000-1000-8000-00805f9b34fb");
    public static final UUID UUID_CHARACTERISTIC_WRITE = UUID.fromString("00000af6-0000-1000-8000-00805f9b34fb");
    public static final UUID UUID_CHARACTERISTIC_NOTIFY = UUID.fromString("00000af7-0000-1000-8000-00805f9b34fb");
    public static final UUID UUID_CHARACTERISTIC_WRITE_HEALTH = UUID.fromString("00000af1-0000-1000-8000-00805f9b34fb");
    public static final UUID UUID_CHARACTERISTIC_NOTIFY_HEALTH = UUID.fromString("00000af2-0000-1000-8000-00805f9b34fb");

    // Extended frame
    public static final byte EXTENDED_CHUNK_PREFIX = 0x33;
    public static final byte[] EXTENDED_MAGIC = {(byte) 0xDA, (byte) 0xAD, (byte) 0xDA, (byte) 0xAD};
    public static final int EXTENDED_VERSION = 1;

    // Commands
    public static final byte CMD_DEVICE = 0x02;
    public static final byte CMD_SETTINGS = 0x03;
    /** Bind and authentication commands. */
    public static final byte CMD_BIND = 0x04;
    public static final byte CMD_CALL = 0x05;
    /** Events pushed by the watch (e.g. call answer/refuse). */
    public static final byte CMD_EVENT = 0x07;
    public static final byte CMD_HEALTH = 0x08;
    /** Weather data (TGWeather). */
    public static final byte CMD_WEATHER = 0x0A;
    public static final byte CMD_SPORT = 0x09;
    public static final byte CMD_MESSAGE = 0x0B;

    // Device keys (CMD_DEVICE)
    public static final byte KEY_DEVICE_INFO = 0x01;
    public static final byte KEY_FUNCTIONS = 0x02;
    public static final byte KEY_BATTERY = 0x05;
    public static final byte KEY_FUNCTIONS_EXT = 0x07;
    public static final byte KEY_VERSION_INFO = 0x11;
    public static final byte KEY_REALTIME_DATA = (byte) 0xA0;

    // Bind keys (CMD_BIND)
    public static final byte KEY_BIND = 0x01;
    public static final byte KEY_UNBIND = 0x02;
    public static final byte KEY_AUTH = 0x05;

    // Settings keys (CMD_SETTINGS)
    public static final byte KEY_TIME = 0x01;
    /** Enable/disable the watch face weather widget (p.d(boolean)). */
    public static final byte KEY_WEATHER_ON_OFF = 0x2D;

    // Weather keys (CMD_WEATHER)
    public static final byte KEY_WEATHER_SET = 0x01;

    // Call keys (CMD_CALL)
    public static final byte KEY_CALL_INCOMING = 0x01;
    public static final byte KEY_CALL_STATUS = 0x02;

    // Event keys (CMD_EVENT)
    public static final byte KEY_CALL_EVENT = 0x01;
    /** TGEventListener.ANSWER — the user answered on the watch. */
    public static final int CALL_EVENT_ANSWER = 12;
    /** TGEventListener.REFUSE — the user rejected on the watch. */
    public static final int CALL_EVENT_REFUSE = 13;
    /** TGEventListener.SILENT — the user silenced the alert on the watch. */
    public static final int CALL_EVENT_SILENT = 14;

    // Health keys (CMD_HEALTH)
    public static final byte KEY_HEALTH_SYNC = 0x01;
    /** Marks the end of a health data stream (answered with {@code 08 <key> 02}). */
    public static final byte KEY_HEALTH_END = (byte) 0xEE;
    public static final byte KEY_STEPS_TODAY = 0x03;
    public static final byte KEY_SLEEP_TODAY = 0x04;
    public static final byte KEY_STEPS_YESTERDAY = 0x05;
    public static final byte KEY_SLEEP_YESTERDAY = 0x06;
    public static final byte KEY_HEART_RATE_TODAY = 0x07;
    public static final byte KEY_HEART_RATE_YESTERDAY = 0x08;

    // Sport keys (CMD_SPORT)
    public static final byte KEY_SPORT_RECORD = 0x04;
    public static final byte KEY_SPORT_RECORD_COUNT = 0x07;

    // Message types
    public static final int MESSAGE_TYPE_SMS = 1;
    public static final int MESSAGE_TYPE_EMAIL = 2;
    public static final int MESSAGE_TYPE_WECHAT = 3;
    public static final int MESSAGE_TYPE_QQ = 4;
    public static final int MESSAGE_TYPE_FACEBOOK = 6;
    public static final int MESSAGE_TYPE_TWITTER = 7;
    public static final int MESSAGE_TYPE_WHATSAPP = 8;
    public static final int MESSAGE_TYPE_MESSENGER = 9;
    public static final int MESSAGE_TYPE_INSTAGRAM = 10;
    public static final int MESSAGE_TYPE_TELEGRAM = 23;
    public static final int MESSAGE_TYPE_OTHER = 128;

    private TouchGuiConstants() {
    }
}
