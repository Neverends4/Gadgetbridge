/*  Copyright (C) 2026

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
package nodomain.freeyourgadget.gadgetbridge.service.devices.lifesense;

import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCharacteristic;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import nodomain.freeyourgadget.gadgetbridge.GBApplication;
import nodomain.freeyourgadget.gadgetbridge.database.DBHandler;
import nodomain.freeyourgadget.gadgetbridge.database.DBHelper;
import nodomain.freeyourgadget.gadgetbridge.deviceevents.GBDeviceEventBatteryInfo;
import nodomain.freeyourgadget.gadgetbridge.deviceevents.GBDeviceEventVersionInfo;
import nodomain.freeyourgadget.gadgetbridge.devices.lifesense.LSBand5Constants;
import nodomain.freeyourgadget.gadgetbridge.devices.lifesense.LSBand5SampleProvider;
import nodomain.freeyourgadget.gadgetbridge.entities.BatteryLevelDao;
import nodomain.freeyourgadget.gadgetbridge.entities.DaoSession;
import nodomain.freeyourgadget.gadgetbridge.entities.Device;
import nodomain.freeyourgadget.gadgetbridge.entities.LSBand5ActivitySample;
import nodomain.freeyourgadget.gadgetbridge.entities.User;
import nodomain.freeyourgadget.gadgetbridge.impl.GBDevice;
import nodomain.freeyourgadget.gadgetbridge.model.ActivityKind;
import nodomain.freeyourgadget.gadgetbridge.model.ActivitySample;
import nodomain.freeyourgadget.gadgetbridge.model.ActivityUser;
import nodomain.freeyourgadget.gadgetbridge.model.BatteryState;
import nodomain.freeyourgadget.gadgetbridge.service.btle.AbstractBTLESingleDeviceSupport;
import nodomain.freeyourgadget.gadgetbridge.service.btle.GattService;
import nodomain.freeyourgadget.gadgetbridge.service.btle.TransactionBuilder;
import nodomain.freeyourgadget.gadgetbridge.service.btle.profiles.IntentListener;
import nodomain.freeyourgadget.gadgetbridge.service.btle.profiles.deviceinfo.DeviceInfo;
import nodomain.freeyourgadget.gadgetbridge.service.btle.profiles.deviceinfo.DeviceInfoProfile;
import nodomain.freeyourgadget.gadgetbridge.util.GB;
import nodomain.freeyourgadget.gadgetbridge.util.StringUtils;
import nodomain.freeyourgadget.gadgetbridge.util.healthconnect.HealthConnectUtils;

/**
 * Experimental support for the Lifesense A5 pedometer protocol (LS BAND 5).
 *
 * <p>Protocol facts extracted from Lifesense 4.10.1:</p>
 * <ul>
 *     <li>service A500, notify/indicate A501, write A502</li>
 *     <li>A5 frame: packetSerial(2) length(1) frameSeq(1) command... crc32(4)</li>
 *     <li>FE01 is the header of the protobuf payload stream, NOT the A5 frame header</li>
 *     <li>CRC32: polynomial 0xEDB88320, init 0, no final xor</li>
 * </ul>
 *
 * <p>The band sends a login request on A501 after notifications are enabled.
 * The reference client decodes A5 packets with expected commandVersion "AA01", so
 * the login response is: 01 + unix timestamp(4) + timezone code 0x50 + 02,
 * wrapped with commandVersion AA01 and the Lifesense CRC32. After that the
 * band pushes protobuf measurement data on A501.</p>
 */
public class LSBand5Support extends AbstractBTLESingleDeviceSupport {
    private static final Logger LOG = LoggerFactory.getLogger(LSBand5Support.class);

    private final DeviceInfoProfile<LSBand5Support> deviceInfoProfile;

    private boolean authSent = false;
    private byte[] currentCommandVersion;
    private String currentSerial;
    private int currentTotalLength;
    private int currentFrameCount;
    private final Map<Integer, byte[]> currentFrames = new TreeMap<>();

    // --- Battery (FCC8 GATT read, verified 2026-12-21) ---
    // FCC8 response (9 bytes): [0..5] band MAC, [6] flag (0 normal / 1 charging),
    // [7..8] battery voltage in mV, big-endian. Observed E40170XXXXXX 00 0E92 =
    // 3730 mV, exactly matching the 0x51/0x57 voltage byte 213 (1600 + 10*213).
    // Reference client behavior uses the same layout; the
    // fcc0 service is the only source of the charging flag (the older 0x52
    // "battery" byte was a constant 0x3C=60, actually a deltaUtc field, not %).
    private static final int FCC8_BATTERY_MIN_MV = 3600; // 0% on the reference curve
    private static final int FCC8_BATTERY_MAX_MV = 4100; // 100%
    private static final int BATTERY_SANE_MIN_MV = 2500;
    private static final int BATTERY_SANE_MAX_MV = 4600;
    private static final long FCC8_BATTERY_POLL_INTERVAL_MS = 15 * 60 * 1000L;
    private static final long FALLBACK_BATTERY_REPUBLISH_MS = 60 * 60 * 1000L;
    private final Handler batteryPollHandler = new Handler(Looper.getMainLooper());
    private final Runnable batteryPollRunnable = new Runnable() {
        @Override
        public void run() {
            pollFcc8Battery();
            batteryPollHandler.postDelayed(this, FCC8_BATTERY_POLL_INTERVAL_MS);
        }
    };
    private volatile boolean fcc8Readable = false;
    private volatile boolean fcc8Failed = false;
    private long lastFcc8OkElapsedMs = 0;
    private int lastBatteryLevel = -1;
    private BatteryState lastBatteryState = BatteryState.UNKNOWN;
    private long lastBatteryPublishElapsedMs = 0;

    public LSBand5Support() {
        super(LOG);
        LOG.warn("LSBAND5 support constructed");

        addSupportedService(LSBand5Constants.UUID_SERVICE_A5);
        addSupportedService(GattService.SERVICE_DEVICE_INFORMATION.uuid);
        // Register FCC0 so FCC8 (real battery voltage/charging flag) is available.
        addSupportedService(LSBand5Constants.UUID_SERVICE_FCC0);

        final IntentListener listener = intent -> {
            if (DeviceInfoProfile.ACTION_DEVICE_INFO.equals(intent.getAction())) {
                final DeviceInfo info = intent.getParcelableExtra(DeviceInfoProfile.EXTRA_DEVICE_INFO);
                if (info != null) {
                    final GBDeviceEventVersionInfo versionCmd = new GBDeviceEventVersionInfo();
                    versionCmd.hwVersion = info.getHardwareRevision();
                    versionCmd.fwVersion = info.getFirmwareRevision();
                    handleGBDeviceEvent(versionCmd);
                    LOG.warn("LSBAND5 version info: hw={} fw={}", info.getHardwareRevision(), info.getFirmwareRevision());
                }
            }
        };
        deviceInfoProfile = new DeviceInfoProfile<>(this);
        deviceInfoProfile.addListener(listener);
        addSupportedProfile(deviceInfoProfile);
    }

    @Override
    public boolean useAutoConnect() {
        return false;
    }

    @Override
    protected TransactionBuilder initializeDevice(final TransactionBuilder builder) {
        LOG.warn("LSBAND5 initializeDevice start");
        builder.setDeviceState(GBDevice.State.INITIALIZING);
        authSent = false;
        resetPacketState();
        // Remember where the previous realtime session ended: the first push of
        // the new session carries the band's cumulative totals, and the delta
        // against this is the disconnect backlog, spread over the offline
        // window (see trySpreadBacklog).
        //
        // The capture must SURVIVE record-less reconnect cycles. Normal usage
        // is "phone on the desk, band taken to another room": the link drops
        // on distance and flaps while the user moves around, often with no
        // 0x51 records between cycles (stationary). Nulling the capture here
        // made every later baseline absorption a permanent loss (observed
        // 2026-12-14: 78 steps lost in one morning of range flapping). Keep
        // the newest known position; an older one is still the best estimate.
        if (lastRealtimeUtc != 0 && baseTotalSteps != null
                && (prevSessionLastUtc == null || lastRealtimeUtc > prevSessionLastUtc)) {
            prevSessionLastUtc = lastRealtimeUtc;
            prevSessionLastSteps = baseTotalSteps;
            prevSessionLastKcal = baseTotalKcal;
            prevSessionLastDistM = baseTotalDistMeters;
        }
        // else: keep the existing capture (or none, on a fresh app process —
        // then the 0x57 hourly reconciliation covers the gap).
        // Re-baseline the realtime activity totals for this session.
        baseTotalSteps = null;
        baseTotalKcal = null;
        baseTotalDistMeters = null;
        lastRealtimeUtc = 0;
        // Sleep confirmation is per-session: require a fresh confirmation window
        // after every reconnect so stale daytime stillness is not backfilled.
        pendingSleep.clear();
        sleepConfirmed = false;
        awakeRun = 0;
        // The hourly baseline survives restarts: without it, every hour between
        // the restart and the next snapshot would lose its increments.
        restoreHourlyState();
        rewindHealthConnectCursorOnce();

        purgeBogusBatterySamples();
        purgeConstant60BatterySamples();

        deviceInfoProfile.requestDeviceInfo(builder);

        final BluetoothGattCharacteristic notifyCharacteristic =
                getCharacteristic(LSBand5Constants.UUID_CHAR_A501);
        final BluetoothGattCharacteristic writeCharacteristic =
                getCharacteristic(LSBand5Constants.UUID_CHAR_A502);

        LOG.warn("LSBAND5 characteristics: A501={} A502={}",
                notifyCharacteristic != null, writeCharacteristic != null);

        if (notifyCharacteristic != null) {
            builder.notify(notifyCharacteristic, true);
            LOG.warn("LSBAND5 enabled A501 notifications");
        } else {
            LOG.warn("LSBAND5 A501 characteristic not found - no login request can be received");
        }
        // Reference client behavior enables notifications on A501, A502 AND A503
        // of the A5 service. Data pushes may arrive on A503, so subscribe to it too.
        final BluetoothGattCharacteristic notifyA503 =
                getCharacteristic(LSBand5Constants.UUID_CHAR_A503);
        if (notifyA503 != null) {
            builder.notify(notifyA503, true);
            LOG.warn("LSBAND5 enabled A503 notifications");
        }
        if (writeCharacteristic == null) {
            LOG.warn("LSBAND5 A502 characteristic not found - cannot answer login request");
        }

        // Real battery: FCC8 read (reference client behavior). Verified on-device:
        // 9 bytes = MAC(6) + flag(0 normal / 1 charging) + voltage mV(2, BE).
        // Read once per connection here, then polled periodically.
        final BluetoothGattCharacteristic fcc8 = getCharacteristic(LSBand5Constants.UUID_CHAR_FCC8);
        fcc8Readable = fcc8 != null
                && (fcc8.getProperties() & BluetoothGattCharacteristic.PROPERTY_READ) != 0;
        fcc8Failed = false;
        if (fcc8Readable) {
            builder.read(fcc8);
            LOG.warn("LSBAND5 queued FCC8 battery read (readable=true)");
        } else {
            LOG.warn("LSBAND5 FCC8 not readable (char={}) - battery will use 0x51/0x57 voltage byte fallback",
                    fcc8);
        }
        scheduleBatteryPoll();

        builder.setDeviceState(GBDevice.State.INITIALIZED);
        return builder;
    }

    @Override
    public void dispose() {
        batteryPollHandler.removeCallbacksAndMessages(null);
        super.dispose();
    }

    @Override
    public boolean onCharacteristicRead(final BluetoothGatt gatt,
                                        final BluetoothGattCharacteristic characteristic,
                                        final byte[] value,
                                        final int status) {
        final String hex = value == null ? "null" : StringUtils.bytesToHex(value);
        LOG.warn("LSBAND5 characteristic read uuid={} status={} len={} bytes={}",
                characteristic.getUuid(), status, value == null ? -1 : value.length, hex);
        if (LSBand5Constants.UUID_CHAR_FCC8.equals(characteristic.getUuid())) {
            if (status == BluetoothGatt.GATT_SUCCESS && value != null && value.length >= 9) {
                handleFcc8Battery(value);
            } else {
                fcc8Failed = true;
                LOG.warn("LSBAND5 FCC8 battery read failed: status={} len={}",
                        status, value == null ? -1 : value.length);
            }
            return true;
        }
        if (super.onCharacteristicRead(gatt, characteristic, value, status)) {
            return true;
        }
        return false;
    }

    /** FCC8: MAC(6) + flag(1: 0 normal, 1 charging) + voltage mV(2, big-endian). */
    private void handleFcc8Battery(final byte[] value) {
        final int flagByte = value[6] & 0xff;
        final int rawMv = ((value[7] & 0xff) << 8) | (value[8] & 0xff);
        if (flagByte != 0 && flagByte != 1) {
            fcc8Failed = true;
            LOG.warn("LSBAND5 FCC8 invalid flag {} (rawMv={}), ignoring", flagByte, rawMv);
            return;
        }
        if (rawMv < BATTERY_SANE_MIN_MV || rawMv > BATTERY_SANE_MAX_MV) {
            fcc8Failed = true;
            LOG.warn("LSBAND5 FCC8 voltage out of range: {}mV, ignoring", rawMv);
            return;
        }
        fcc8Failed = false;
        lastFcc8OkElapsedMs = SystemClock.elapsedRealtime();
        final float voltage = rawMv / 1000f;
        final int level = voltageToPercent(rawMv);
        final BatteryState state = flagByte == 1
                ? BatteryState.BATTERY_CHARGING : BatteryState.BATTERY_NORMAL;
        LOG.warn("LSBAND5 FCC8 battery: {}mV flag={} -> {}% {}",
                rawMv, flagByte, level, state);
        publishBattery(level, state, voltage, true);
    }

    private static int voltageToPercent(final int rawMv) {
        final float pct = (rawMv - FCC8_BATTERY_MIN_MV) * 100f
                / (FCC8_BATTERY_MAX_MV - FCC8_BATTERY_MIN_MV);
        return Math.max(0, Math.min(100, Math.round(pct)));
    }

    private void publishBattery(final int level, final BatteryState state,
                                final float voltage, final boolean force) {
        final long now = SystemClock.elapsedRealtime();
        if (!force && level == lastBatteryLevel && state == lastBatteryState
                && now - lastBatteryPublishElapsedMs < FALLBACK_BATTERY_REPUBLISH_MS) {
            return;
        }
        lastBatteryLevel = level;
        lastBatteryState = state;
        lastBatteryPublishElapsedMs = now;
        final GBDeviceEventBatteryInfo batteryEvent = new GBDeviceEventBatteryInfo();
        batteryEvent.level = level;
        batteryEvent.state = state;
        batteryEvent.voltage = voltage;
        handleGBDeviceEvent(batteryEvent);
    }

    private void scheduleBatteryPoll() {
        batteryPollHandler.removeCallbacks(batteryPollRunnable);
        batteryPollHandler.postDelayed(batteryPollRunnable, FCC8_BATTERY_POLL_INTERVAL_MS);
    }

    private void pollFcc8Battery() {
        if (!isConnected() || !fcc8Readable) {
            return;
        }
        final BluetoothGattCharacteristic fcc8 =
                getCharacteristic(LSBand5Constants.UUID_CHAR_FCC8);
        if (fcc8 == null || (fcc8.getProperties() & BluetoothGattCharacteristic.PROPERTY_READ) == 0) {
            return;
        }
        try {
            final TransactionBuilder builder = createTransactionBuilder("LSBAND5 battery poll");
            builder.read(fcc8);
            builder.queue();
            LOG.info("LSBAND5 queued periodic FCC8 battery read");
        } catch (final Exception e) {
            LOG.warn("LSBAND5 failed to queue periodic FCC8 battery read", e);
        }
    }

    /**
     * Fallback when FCC8 is unavailable or its last read failed: every 0x51/0x57
     * record carries battery voltage as byte 18: mV = 1600 + 10 * byte (10 mV
     * resolution, verified 213 -> 3730 mV). No charging flag there, so state is
     * UNKNOWN. Throttled: only publishes if level changed or after an hour.
     */
    private void maybeFallbackBatteryFromRecord(final int batteryByte) {
        if (batteryByte <= 0) {
            return;
        }
        if (fcc8Readable && !fcc8Failed) {
            return; // FCC8 is the primary (1 mV + charging flag)
        }
        final int rawMv = 1600 + 10 * batteryByte;
        if (rawMv < BATTERY_SANE_MIN_MV || rawMv > BATTERY_SANE_MAX_MV) {
            return;
        }
        final int level = voltageToPercent(rawMv);
        LOG.warn("LSBAND5 battery fallback from record voltage byte {} -> {}mV -> {}%",
                batteryByte, rawMv, level);
        publishBattery(level, BatteryState.UNKNOWN, rawMv / 1000f, false);
    }

    @Override
    public boolean onCharacteristicChanged(final BluetoothGatt gatt,
                                           final BluetoothGattCharacteristic characteristic,
                                           final byte[] value) {
        final String hex = StringUtils.bytesToHex(value);
        LOG.warn("LSBAND5 notify uuid={} bytes={}", characteristic.getUuid(), hex);

        if (super.onCharacteristicChanged(gatt, characteristic, value)) {
            return true;
        }

        // Both A501 (indicate) and A503 (notify) carry band->phone frames.
        if (!LSBand5Constants.UUID_CHAR_A501.equals(characteristic.getUuid())
                && !LSBand5Constants.UUID_CHAR_A503.equals(characteristic.getUuid())) {
            return false;
        }

        if (isProtobufFrame(value)) {
            LOG.warn("LSBAND5 protobuf chunk: {}", hex);
            return true;
        }

        if (isA5FrameStart(value)) {
            handleA5FrameStart(value, hex);
            return true;
        }

        if (currentSerial != null) {
            handleA5FrameContinuation(value, hex);
            return true;
        }

        LOG.warn("LSBAND5 unrecognized A501/A503 payload: {}", hex);
        return true;
    }

    private static boolean isProtobufFrame(final byte[] value) {
        return value.length >= 4
                && (value[0] & 0xff) == 0xFE
                && (value[1] & 0xff) == 0x01;
    }

    /**
     * Reference client detection: the first byte of an A5 packet serial has bit 7 set.
     * Default push serial is 8000, login serials are typically 8xxx.
     */
    private static boolean isA5FrameStart(final byte[] value) {
        return value.length >= 8 && (value[0] & 0x80) != 0;
    }

    private void handleA5FrameStart(final byte[] value, final String hex) {
        final String serial = String.format("%02X%02X", value[0] & 0xff, value[1] & 0xff);
        final int totalLength = value[2] & 0xff;
        final int frameSeq = value[3] & 0xff;
        final int frameCount = calculateFrameCount(totalLength);

        if (frameSeq == 1 || !serial.equals(currentSerial)) {
            resetPacketState();
            currentSerial = serial;
            currentTotalLength = totalLength;
            currentFrameCount = frameCount;
            // Reference client decodes A5 packets with expected commandVersion "AA01".
            // When bytes 4..5 are AA01, that is the command version, not payload.
            if (value.length >= 6 && (value[4] & 0xff) == 0xAA && (value[5] & 0xff) == 0x01) {
                currentCommandVersion = new byte[]{(byte) 0xAA, 0x01};
            }
        }

        currentFrames.put(frameSeq, Arrays.copyOfRange(value, 4, value.length));
        LOG.warn("LSBAND5 A5 frame serial={} len={} seq={}/{} cmdVer={} raw={}",
                serial, totalLength, frameSeq, frameCount,
                currentCommandVersion == null ? "null" : StringUtils.bytesToHex(currentCommandVersion),
                hex);

        // Answer immediately: the auth response only needs the serial and the
        // command version. Waiting for the continuation frame can stall forever.
        if (!authSent && frameSeq == 1) {
            LOG.warn("LSBAND5 login request detected, sending auth response immediately");
            sendAuthResponse(parseHexBytes(serial), currentCommandVersion);
            authSent = true;
        }

        finishPacketIfComplete(true);
    }

    private void handleA5FrameContinuation(final byte[] value, final String hex) {
        final int frameSeq = value[0] & 0xff;
        currentFrames.put(frameSeq, Arrays.copyOfRange(value, 1, value.length));
        LOG.warn("LSBAND5 A5 continuation seq={}/{} raw={}",
                frameSeq, currentFrameCount, hex);
        finishPacketIfComplete(false);
    }

    private static int calculateFrameCount(final int totalLength) {
        if (totalLength <= 16) {
            return 1;
        }
        // Reference client uses Math.ceil((length - 16) / 19.0) + 1.
        // Integer division here would treat a 22-byte login packet as 1 frame
        // and discard its continuation frame.
        return (int) Math.ceil((totalLength - 16) / 19.0) + 1;
    }

    private void finishPacketIfComplete(final boolean fromStartFrame) {
        if (currentSerial == null || currentFrames.isEmpty() || currentFrames.size() < currentFrameCount) {
            return;
        }

        final ByteArrayOutputStream allFrames = new ByteArrayOutputStream();
        for (final byte[] frame : currentFrames.values()) {
            allFrames.write(frame, 0, frame.length);
        }
        final byte[] joined = allFrames.toByteArray();

        // "length" counts 4 header bytes + content + 4 CRC bytes, so the
        // decoded content is length - 4 bytes and the CRC is the following 4.
        final int contentLength = Math.max(0, currentTotalLength - 4);
        if (joined.length < contentLength + 4) {
            LOG.warn("LSBAND5 incomplete packet data, waiting for more frames: joined={} expected>={}",
                    joined.length, contentLength + 4);
            return;
        }

        final byte[] content = Arrays.copyOf(joined, contentLength);
        final byte[] crc = Arrays.copyOfRange(joined, contentLength, contentLength + 4);
        final byte[] payload = currentCommandVersion == null
                ? content
                : Arrays.copyOfRange(content, Math.min(currentCommandVersion.length, content.length), content.length);

        LOG.warn("LSBAND5 packet complete serial={} cmd={} crc={} payload={}",
                currentSerial,
                payload.length > 0 ? String.format("%02X", payload[0] & 0xff) : "(empty)",
                StringUtils.bytesToHex(crc),
                StringUtils.bytesToHex(payload));

        respondToPacket(parseHexBytes(currentSerial), payload, currentCommandVersion);

        resetPacketState();
    }

    /**
     * Reference client packet handling:
     * - command 0x50 (PEDOMETER_DEVIE_INFO): reply with the 28-byte user info record.
     * - 0x51: real-time activity push (every ~20s while values change) carrying the
     *   DAY CUMULATIVE totals. They are differenced into per-interval increments
     *   and stored, so the charts show data without waiting for the hourly archive.
     * - 0x57: hourly archive record — its values are also DAY CUMULATIVE
     *   (verified against the band screen). Consecutive snapshots are differenced
     *   into hourly increments, which are stored ONLY for hours without realtime
     *   (0x51) coverage, so offline periods get hourly-resolution history
     *   without double counting.
     * - any other command: reply with a 2-byte normal ACK (getNormalResponsePackage("01", cmd) = cmd + 0x01).
     */
    private void respondToPacket(final byte[] packetSerial, final byte[] payload, final byte[] commandVersion) {
        if (payload.length == 0) {
            return;
        }
        final int cmd = payload[0] & 0xff;
        if (cmd == 0xFE) {
            return; // login request, already answered
        }
        if (cmd == 0x50) {
            sendUserInfoResponse(packetSerial, commandVersion);
        } else if (cmd == 0x51) {
            handleRealtimeActivity(payload);
            sendNormalAck(packetSerial, (byte) cmd, commandVersion);
        } else if (cmd == 0x57) {
            handleHourlyHistory(payload);
            sendNormalAck(packetSerial, (byte) cmd, commandVersion);
        } else if (cmd == 0x52) {
            // Periodic sleep/status push (~5 min, reference client pattern):
            //   52 | utc(4) | 3C 00 00 00 | 01 | sleepValue(1)
            // The byte after utc is a constant 0x3C (=60), previously mistaken
            // for a battery percentage; the sleep data structure has no
            // battery field at all. Real battery comes from FCC8 (see
            // handleFcc8Battery). The last byte moves 0-38 during sleep and
            // 84-99 while active: the sleep/movement raw value
            // that the reference client uploads verbatim.
            //
            // Thresholds calibrated against the user's own ground truth
            // (asleep 23:45, woke 06:00 tossing, up 06:50): the value jumps to
            // 58 exactly at 06:04 and to 96 at 06:49.
            handleSleepPush(payload);
            sendNormalAck(packetSerial, (byte) cmd, commandVersion);
        } else {
            sendNormalAck(packetSerial, (byte) cmd, commandVersion);
        }
    }

    /**
     * Sleep detection with a confirmation window: the band only gives a
     * movement value every ~5 minutes, and brief daytime stillness (sitting,
     * standing in line) produces low values too. A single low value must NOT
     * become a sleep sample. Instead:
     *
     * - Before sleep is confirmed: values within the SLEEP BAND
     *   (&lt;= SLEEP_CONFIRM_MAX_VALUE) are only buffered. After
     *   SLEEP_CONFIRM_SAMPLES consecutive in-band values (~30 min) sleep is
     *   confirmed and the buffered samples are classified and stored. Any
     *   value above the band (restless or active) flushes the buffer — the
     *   "rest" was just sitting still.
     * - While sleep is confirmed: every value is stored with its stage. Values
     *   up to SLEEP_MAX_VALUE keep the period alive; a value above it marks
     *   ACTIVITY and ends the confirmed period, and so does a long restless
     *   stretch (see SLEEP_AWAKE_EXIT_SAMPLES), so the next sleep (e.g. a real
     *   nap) needs its own confirmation again.
     * - Clock gate: OUTSIDE the configured sleep window (see
     *   inSleepGateWindow) a new session needs more consecutive in-band
     *   samples (daytime confirmation, default 8 ≈ 40 min) — toilet/phone
     *   stillness is short, real sleep is not. Ongoing confirmed sessions are
     *   never cut by the gate, so sleeping in past the window end is fine.
     */
    private void handleSleepPush(final byte[] payload) {
        if (payload.length < 11) {
            return;
        }
        final long utcSeconds = u32be(payload, 1) & 0xffffffffL;
        final int sleepValue = payload[payload.length - 1] & 0xff;

        // No battery here: byte 5 is a constant 0x3C metadata field, not a
        // percentage. Real battery is read from FCC8 (handleFcc8Battery).
        LOG.warn("LSBAND5 sleep push utc={} sleepValue={} confirmed={}",
                utcSeconds, sleepValue, sleepConfirmed);

        if (sleepConfirmed) {
            final ActivityKind kind = classifySleepValue(sleepValue);
            persistSamples(java.util.Collections.singletonList(
                    buildSleepSample(utcSeconds, sleepValue, kind)));
            if (sleepValue > SLEEP_MAX_VALUE) {
                // Movement burst ends the confirmed sleep period; the segmenter
                // closes the session once the awake phase exceeds its limit.
                LOG.warn("LSBAND5 sleep period ended (movement {})", sleepValue);
                sleepConfirmed = false;
                awakeRun = 0;
            } else if (sleepValue > SLEEP_CONFIRM_MAX_VALUE) {
                // Restless-awake stretch (51-70): end the sleep period after
                // SLEEP_AWAKE_EXIT_SAMPLES consecutive ones (~30 min).
                awakeRun++;
                if (awakeRun >= SLEEP_AWAKE_EXIT_SAMPLES) {
                    LOG.warn("LSBAND5 sleep period ended after {} restless-awake samples", awakeRun);
                    sleepConfirmed = false;
                    awakeRun = 0;
                }
            } else {
                awakeRun = 0;
            }
            return;
        }

        if (sleepValue > SLEEP_CONFIRM_MAX_VALUE) {
            if (!pendingSleep.isEmpty()) {
                LOG.warn("LSBAND5 sleep candidate flushed ({} pending, movement {})",
                        pendingSleep.size(), sleepValue);
                pendingSleep.clear();
            }
            return;
        }

        // Low value: buffer it and check the confirmation window.
        if (!pendingSleep.isEmpty()) {
            final long lastUtc = pendingSleep.get(pendingSleep.size() - 1)[0];
            if (utcSeconds - lastUtc > SLEEP_CONFIRM_WINDOW_SECONDS) {
                // Stale buffer (band was away / big gap): restart the window.
                LOG.warn("LSBAND5 sleep buffer stale, restarting window");
                pendingSleep.clear();
            }
        }
        pendingSleep.add(new long[]{utcSeconds, sleepValue});
        if (pendingSleep.size() < requiredConfirmSamples()) {
            return;
        }
        // Enough consecutive low values within the window -> asleep. Backfill.
        LOG.warn("LSBAND5 sleep confirmed after {} low samples (required {}, gate window {}), backfilling",
                pendingSleep.size(), requiredConfirmSamples(), inSleepGateWindow());
        final List<LSBand5ActivitySample> backfill = new ArrayList<>();
        for (final long[] p : pendingSleep) {
            backfill.add(buildSleepSample(p[0], (int) p[1], classifySleepValue((int) p[1])));
        }
        pendingSleep.clear();
        sleepConfirmed = true;
        persistSamples(backfill);
    }

    private static LSBand5ActivitySample buildSleepSample(final long utcSeconds,
                                                          final int sleepValue,
                                                          final ActivityKind kind) {
        final LSBand5ActivitySample sample = new LSBand5ActivitySample();
        sample.setTimestamp((int) utcSeconds);
        sample.setSteps(0);
        sample.setDistanceCm(0);
        sample.setActiveCalories(0);
        sample.setRawKind(kind.getCode());
        // Reference convention: sleep-stage samples carry intensity NOT_MEASURED
        // so the charts render them at their fixed stage heights (deep 0.10 /
        // light 0.15 / awake 0.25 on the normalized axis). Storing the raw
        // movement value here would break the chart scale.
        sample.setRawIntensity(ActivitySample.NOT_MEASURED);
        sample.setHeartRate(ActivitySample.NOT_MEASURED);
        return sample;
    }

    /**
     * Movement value (0-99) → sleep stage. Calibrated on one night of ground
     * truth (see class docs); tune after a few more nights if needed.
     */
    private static ActivityKind classifySleepValue(final int v) {
        if (v < 20) {
            return ActivityKind.DEEP_SLEEP;
        }
        if (v < 50) {
            return ActivityKind.LIGHT_SLEEP;
        }
        if (v <= 70) {
            return ActivityKind.AWAKE_SLEEP;
        }
        return ActivityKind.ACTIVITY;
    }

    // --- 0x52 sleep confirmation state ---
    // Confirmation requires SLEEP_CONFIRM_SAMPLES consecutive movement values
    // ALL within the sleep band (<= SLEEP_CONFIRM_MAX_VALUE): lying in bed
    // with a phone produces intermittent 40-70 values that rarely stay in the
    // sleep band for 30 minutes, while falling asleep does. Once confirmed,
    // values up to SLEEP_MAX_VALUE (70, the awake-lying band) keep the sleep
    // period alive, but SLEEP_AWAKE_EXIT_SAMPLES consecutive awake-lying
    // values end it, so long restless-but-awake stretches don't read as sleep.
    private static final int SLEEP_MAX_VALUE = 70;
    private static final int SLEEP_CONFIRM_MAX_VALUE = 50;
    private static final int SLEEP_CONFIRM_SAMPLES = 6;          // ~30 min at 5 min cadence
    private static final int SLEEP_AWAKE_EXIT_SAMPLES = 6;       // ~30 min of restless-awake ends sleep
    private static final long SLEEP_CONFIRM_WINDOW_SECONDS = 60 * 20; // tolerate missed pushes

    /**
     * Sleep-gate window: new-session CONFIRMATION outside this local-time
     * window requires the (longer) daytime sample count instead of
     * {@link #SLEEP_CONFIRM_SAMPLES}. Configured in minutes-of-day via device
     * prefs; defaults wrap midnight (22:00-08:00). Confirmed sessions always
     * continue regardless of the clock — the gate only raises the bar for
     * STARTING a new session, so sleeping in past the window end still works.
     * Rationale: toilet/phone sessions produce values indistinguishable from
     * real sleep (wrist micro-movements stay &lt;= 50); only clock context and
     * duration separate them. Defaults are conservative: an 8-sample (40 min)
     * daytime bar still admits longer still bouts — tune via prefs.
     */
    private static final String PREF_SLEEP_GATE_START_MINUTES = "lifesense_sleep_gate_start_minutes";
    private static final String PREF_SLEEP_GATE_END_MINUTES = "lifesense_sleep_gate_end_minutes";
    private static final String PREF_SLEEP_DAY_CONFIRM_SAMPLES = "lifesense_sleep_day_confirm_samples";
    private static final int SLEEP_GATE_START_DEFAULT = 22 * 60; // 22:00
    private static final int SLEEP_GATE_END_DEFAULT = 8 * 60;    // 08:00
    private static final int SLEEP_DAY_CONFIRM_SAMPLES_DEFAULT = 8; // ~40 min

    private final List<long[]> pendingSleep = new ArrayList<>(); // {utcSeconds, sleepValue}
    private int awakeRun = 0;
    private boolean sleepConfirmed = false;

    /** Local-time gate check: true inside the configured sleep window. */
    private boolean inSleepGateWindow() {
        final java.util.Calendar cal = java.util.Calendar.getInstance();
        final int minutesOfDay = cal.get(java.util.Calendar.HOUR_OF_DAY) * 60
                + cal.get(java.util.Calendar.MINUTE);
        final int start = getSleepPrefs().getInt(PREF_SLEEP_GATE_START_MINUTES, SLEEP_GATE_START_DEFAULT);
        final int end = getSleepPrefs().getInt(PREF_SLEEP_GATE_END_MINUTES, SLEEP_GATE_END_DEFAULT);
        if (start == end) {
            return true; // degenerate window: treat every moment as night rules
        }
        return start < end
                ? (minutesOfDay >= start && minutesOfDay < end)
                : (minutesOfDay >= start || minutesOfDay < end); // wraps midnight
    }

    /** Samples required to confirm a NEW sleep session at the current clock. */
    private int requiredConfirmSamples() {
        if (inSleepGateWindow()) {
            return SLEEP_CONFIRM_SAMPLES;
        }
        final int daySamples = getSleepPrefs().getInt(
                PREF_SLEEP_DAY_CONFIRM_SAMPLES, SLEEP_DAY_CONFIRM_SAMPLES_DEFAULT);
        return Math.max(SLEEP_CONFIRM_SAMPLES, daySamples);
    }

    private SharedPreferences getSleepPrefs() {
        return GBApplication.getDeviceSpecificSharedPrefs(getDevice().getAddress());
    }

    // Cumulative-totals baseline for the 0x51 realtime stream. The first record
    // of a session only establishes the baseline; increments are derived from it.
    private Long baseTotalSteps;
    private Float baseTotalKcal;
    private Integer baseTotalDistMeters;
    private long lastRealtimeUtc;

    // Where the previous realtime session ended; the disconnect backlog
    // (cumulative delta across the offline window) is spread over that window
    // when the new session's first push arrives. Null after an app restart —
    // those windows are covered by the 0x57 hourly reconciliation instead.
    private static final long BACKLOG_MAX_WINDOW_SECONDS = 7200;
    private Long prevSessionLastUtc;
    private long prevSessionLastSteps;
    private float prevSessionLastKcal;
    private int prevSessionLastDistM;

    // 0x57 hourly archive baseline: the values are day-cumulative hourly
    // snapshots. Consecutive same-day snapshots differenced give hourly
    // increments, stored only for hours without realtime coverage.
    // The gap cap is a sanity limit, not a hard rule: the owed remainder is
    // exact (snapshot diff minus all stored samples in the span), so multi-hour
    // gaps from range outages are reconciled (v284). 6h keeps pathological
    // multi-day diffs (device off for days) from smearing steps across days;
    // gaps crossing midnight re-baseline via the negative-delta guard anyway.
    private static final long HOURLY_SNAPSHOT_MAX_GAP_SECONDS = 6 * 3600;

    /**
     * One-time cleanup: every battery event published before 2026-12-10 09:53 CST
     * (version 273) came from the 270-era misparse, which stored the 0x52
     * movement value as the battery percentage (0-38 at night, 84-99 by day).
     * The correct level (payload byte 5, currently a steady 60%) only started
     * with 273. This purges those bogus rows so the battery chart makes sense.
     */
    private static final int BOGUS_BATTERY_CUTOFF_UTC = 1796866412; // 2026-12-10 09:53:32 CST
    private static final String PREF_BOGUS_BATTERY_PURGED = "lifesense_bogus_battery_purged";

    private void purgeBogusBatterySamples() {
        final SharedPreferences prefs =
                GBApplication.getDeviceSpecificSharedPrefs(getDevice().getAddress());
        if (prefs.getBoolean(PREF_BOGUS_BATTERY_PURGED, false)) {
            return;
        }
        try (DBHandler db = GBApplication.acquireDB()) {
            final DaoSession session = db.getDaoSession();
            final Device device = DBHelper.getDevice(getDevice(), session);
            session.getBatteryLevelDao().queryBuilder()
                    .where(BatteryLevelDao.Properties.DeviceId.eq(device.getId()),
                            BatteryLevelDao.Properties.Timestamp.lt(BOGUS_BATTERY_CUTOFF_UTC))
                    .buildDelete().executeDeleteWithoutDetachingEntities();
            prefs.edit().putBoolean(PREF_BOGUS_BATTERY_PURGED, true).apply();
            LOG.warn("LSBAND5 purged bogus battery samples (270-era movement misparse)");
        } catch (final Exception e) {
            LOG.warn("LSBAND5 battery purge failed, will retry on next connect", e);
        }
    }

    /**
     * One-time cleanup of the v273-v286 fake battery: the 0x52 byte 5 was a
     * constant 0x3C = 60 persisted as "60%" for every sleep push. Real battery
     * starts with v287's FCC8 read, so remove every level==60 sample written
     * since the 273 cutoff. Without this the battery chart shows a flat 60%
     * line that abruptly drops to the true ~26% on upgrade.
     */
    private static final String PREF_CONSTANT60_BATTERY_PURGED = "lifesense_constant60_battery_purged";

    private void purgeConstant60BatterySamples() {
        final SharedPreferences prefs =
                GBApplication.getDeviceSpecificSharedPrefs(getDevice().getAddress());
        if (prefs.getBoolean(PREF_CONSTANT60_BATTERY_PURGED, false)) {
            return;
        }
        try (DBHandler db = GBApplication.acquireDB()) {
            final DaoSession session = db.getDaoSession();
            final Device device = DBHelper.getDevice(getDevice(), session);
            session.getBatteryLevelDao().queryBuilder()
                    .where(BatteryLevelDao.Properties.DeviceId.eq(device.getId()),
                            BatteryLevelDao.Properties.Timestamp.ge(BOGUS_BATTERY_CUTOFF_UTC),
                            BatteryLevelDao.Properties.Level.eq(60))
                    .buildDelete().executeDeleteWithoutDetachingEntities();
            prefs.edit().putBoolean(PREF_CONSTANT60_BATTERY_PURGED, true).apply();
            LOG.warn("LSBAND5 purged constant-60% fake battery samples (0x52 misparse)");
        } catch (final Exception e) {
            LOG.warn("LSBAND5 constant-60 battery purge failed, will retry on next connect", e);
        }
    }
    private Long lastHourlyUtc;
    private long lastHourlySteps;
    private float lastHourlyKcal;
    private int lastHourlyDistM;

    /**
     * 0x51 realtime records use the same 19-byte "pedometerMeasurementPerTime"
     * layout, but the values are running day totals. Difference them into
     * per-interval samples so the charts show actual movement.
     *
     * <p>Records can arrive out of order: at midnight the band first pushes the
     * new day's zeroed record and then the previous day's final daily total.
     * Sorting by utc fixes the order, so the daily total is differenced against
     * the previous baseline (yielding the correct overnight increment) before
     * the zeroed record resets the baseline for the new day.</p>
     */
    private void handleRealtimeActivity(final byte[] payload) {
        final int recordCount = countMeasurementRecords(payload);
        final List<LSBand5ActivitySample> samples = new ArrayList<>();
        final List<long[]> records = new ArrayList<>(); // {utc, totalSteps}
        final List<Object[]> extras = new ArrayList<>(); // {totalKcal, totalDistMeters}
        int latestBatteryByte = -1;
        long latestBatteryUtc = -1;
        for (int i = 0; i < recordCount; i++) {
            final int o = 1 + i * 19; // skip command byte
            if (o + 19 > payload.length) {
                break;
            }
            final int totalSteps = u24be(payload, o);
            final long utcSeconds = u32be(payload, o + 3) & 0xffffffffL;
            final float totalKcal = lFloat(payload, o + 9);
            final int totalDistMeters = u16be(payload, o + 15);
            records.add(new long[]{utcSeconds, totalSteps});
            extras.add(new Object[]{totalKcal, totalDistMeters});
            if (utcSeconds > latestBatteryUtc) {
                latestBatteryUtc = utcSeconds;
                latestBatteryByte = payload[o + 18] & 0xff;
            }
        }
        maybeFallbackBatteryFromRecord(latestBatteryByte);
        // sort by utc ascending
        final Integer[] order = new Integer[records.size()];
        for (int i = 0; i < order.length; i++) {
            order[i] = i;
        }
        java.util.Arrays.sort(order, (a, b) -> Long.compare(records.get(a)[0], records.get(b)[0]));

        for (final int idx : order) {
            final long utcSeconds = records.get(idx)[0];
            final int totalSteps = (int) records.get(idx)[1];
            final float totalKcal = (Float) extras.get(idx)[0];
            final int totalDistMeters = (Integer) extras.get(idx)[1];

            LOG.warn("LSBAND5 realtime activity utc={} totalSteps={} totalKcal={} totalDist={}m",
                    utcSeconds, totalSteps, String.format("%.1f", totalKcal), totalDistMeters);

            if (baseTotalSteps == null || baseTotalKcal == null || baseTotalDistMeters == null) {
                // First record of a session: establish baseline, store nothing.
                baseTotalSteps = (long) totalSteps;
                baseTotalKcal = totalKcal;
                baseTotalDistMeters = totalDistMeters;
                lastRealtimeUtc = utcSeconds;
                LOG.warn("LSBAND5 realtime baseline set: steps={} kcal={} dist={}",
                        totalSteps, String.format("%.1f", totalKcal), totalDistMeters);
                trySpreadBacklog(utcSeconds, totalSteps, totalKcal, totalDistMeters);
                continue;
            }

            if (utcSeconds <= lastRealtimeUtc) {
                // Re-sent / backfilled record already covered by the baseline.
                LOG.warn("LSBAND5 realtime record out of order or duplicate (utc={}), skipping", utcSeconds);
                continue;
            }

            final int deltaSteps = (int) (totalSteps - baseTotalSteps);
            final int deltaKcal = Math.round((totalKcal - baseTotalKcal) * 1000f);
            final int deltaDistM = totalDistMeters - baseTotalDistMeters;

            if (deltaSteps < 0 || deltaKcal < 0 || deltaDistM < 0) {
                // day rollover or band reset: re-baseline and drop
                LOG.warn("LSBAND5 realtime counter reset detected, re-baselining");
                baseTotalSteps = (long) totalSteps;
                baseTotalKcal = totalKcal;
                baseTotalDistMeters = totalDistMeters;
                lastRealtimeUtc = utcSeconds;
                continue;
            }

            lastRealtimeUtc = utcSeconds;
            baseTotalSteps = (long) totalSteps;
            baseTotalKcal = totalKcal;
            baseTotalDistMeters = totalDistMeters;

            if (deltaSteps == 0 && deltaKcal == 0 && deltaDistM == 0) {
                continue; // nothing changed
            }

            final LSBand5ActivitySample sample = new LSBand5ActivitySample();
            sample.setTimestamp((int) utcSeconds);
            sample.setSteps(deltaSteps);
            sample.setDistanceCm(deltaDistM * 100); // protocol distance is meters
            sample.setActiveCalories(deltaKcal); // already in calories
            sample.setRawKind(ActivityKind.ACTIVITY.getCode());
            sample.setRawIntensity(deltaSteps);
            sample.setHeartRate(ActivitySample.NOT_MEASURED);
            samples.add(sample);
        }
        if (samples.isEmpty()) {
            return;
        }
        persistSamples(samples);
    }

    /**
     * 0x57 hourly archive records use the same 19-byte layout; the values are
     * day-cumulative snapshots taken roughly every hour. Differencing
     * consecutive snapshots yields hourly increments. An increment is stored
     * only the OWED remainder — the snapshot diff minus what the realtime
     * stream already stored for that window — so partially covered hours
     * (e.g. a disconnect mid-hour) still get their missing tail, while fully
     * covered hours store nothing.
     *
     * <p>This fills past days with hourly-resolution history (reconnect bursts
     * re-push snapshots covering previous days) while connected periods keep
     * the finer 20 s realtime granularity, without double counting. Gap
     * samples are spread uniformly over the uncovered window (see
     * {@link #buildGapSamples}); when the span contains sleep samples the
     * sleep-bearing hour buckets are excluded and the remainder is apportioned
     * across the other buckets (see {@link #buildSleepAwareGapSamples}).
     * Coverage is decided solely by {@code owed <= 0} (stored sums), which
     * doubles as re-push dedup. Increments spanning more than
     * {@link #HOURLY_SNAPSHOT_MAX_GAP_SECONDS} (missed snapshots) and midnight
     * rollovers (negative delta) only re-baseline.</p>
     */
    /**
     * The first 0x51 push of a new session carries the band's cumulative
     * totals; the delta against where the previous session ended is the
     * disconnect backlog (steps/kcal/distance accumulated while the link was
     * down). Spread it uniformly over the offline window — with minute-mid
     * timestamps and integer remainder conservation, isomorphic to the 0x57
     * gap fills — so sessions, charts and the disconnect window's minute
     * distribution are complete immediately instead of waiting for the next
     * hourly snapshot reconciliation (which then finds the window covered and
     * skips, so the two mechanisms never double count).
     *
     * <p>Skipped when the window is longer than
     * {@link #BACKLOG_MAX_WINDOW_SECONDS} (multi-day gaps: the hourly
     * snapshots reconcile those), when it crosses an hour boundary (hourly
     * snapshots reconcile exact hourly totals), or when nothing is actually
     * owed (already filled, e.g. by a reconciliation that ran before the
     * reconnect). Sleep-containing windows are split by hour bucket so only
     * the sleep-bearing part is skipped.</p>
     */
    private void trySpreadBacklog(final long firstUtc,
                                  final int totalSteps,
                                  final float totalKcal,
                                  final int totalDistMeters) {
        if (prevSessionLastUtc == null) {
            return;
        }
        final long winStart = prevSessionLastUtc;
        final long winEnd = firstUtc;
        final long backlogSteps = totalSteps - prevSessionLastSteps;
        final float backlogKcal = totalKcal - prevSessionLastKcal;
        final int backlogDistM = totalDistMeters - prevSessionLastDistM;
        prevSessionLastUtc = null; // consume once

        if (winEnd <= winStart) {
            return;
        }
        if (backlogSteps <= 0 || backlogKcal < 0 || backlogDistM < 0) {
            // counter reset (midnight) or nothing accumulated
            return;
        }
        if (winEnd - winStart > BACKLOG_MAX_WINDOW_SECONDS) {
            // multi-hour outage: leave it to the 0x57 hourly snapshots
            LOG.warn("LSBAND5 backlog window too large ({}s), leaving it to hourly reconciliation",
                    winEnd - winStart);
            return;
        }
        if (winStart / 3600 != (winEnd - 1) / 3600) {
            // Window crosses an hour boundary. The uniform spread would
            // misallocate steps across the boundary (the band's real walking
            // within the window is never uniform), and the hourly snapshot
            // reconciliation is add-only: it fills the deficit hour but never
            // claws back the surplus hour, so the misallocation becomes a net
            // double count (observed: +133 steps on 2026-12-12, disconnect
            // 13:08-14:08 with 320-step backlog concentrated near the hour
            // boundary). Cross-hour windows are left entirely to the snapshot
            // reconciliation, which diffs every hour exactly; reconnect bursts
            // usually deliver the needed snapshot immediately, only the
            // in-progress hour waits for its own snapshot (<= 1 h).
            LOG.warn("LSBAND5 backlog window {}-{}s crosses an hour boundary, leaving it to hourly reconciliation",
                    winStart, winEnd);
            return;
        }

        final HourStats win = inspectWindow(winStart, winEnd);
        final int owedSteps = (int) backlogSteps - win.stepsSum;
        // kcal/dist owed can go slightly negative from re-baseline rounding
        // while steps owed stays positive (observed 2026-12-14: owed kcal=-0.6
        // produced a negative-calorie sample); clamp so nothing negative is stored.
        final int owedKcal = Math.max(0, Math.round(backlogKcal * 1000f) - win.kcalCalSum);
        final int owedDistM = Math.max(0, backlogDistM - win.distMetersSum);
        if (owedSteps <= 0) {
            LOG.warn("LSBAND5 backlog window already covered (stored {} steps)", win.stepsSum);
            return;
        }

        final List<LSBand5ActivitySample> gapSamples;
        if (win.hasSleepSamples) {
            // Only the sleep-containing sub-window is skipped, not the whole
            // backlog (a single sleep sample used to discard every step of the
            // window, see 2026-12-23 16:18).
            gapSamples = buildSleepAwareGapSamples(winStart, winEnd, owedSteps, owedKcal, owedDistM);
            if (gapSamples.isEmpty()) {
                LOG.warn("LSBAND5 backlog window contains only sleep samples, skipping spread");
                return;
            }
            LOG.warn("LSBAND5 disconnect backlog spread (sleep-aware split) over {}-{}s window: owed steps={} kcal={} dist={}m -> {} sample(s)",
                    winStart, winEnd, owedSteps, String.format("%.1f", owedKcal / 1000f), owedDistM,
                    gapSamples.size());
        } else {
            gapSamples = buildGapSamples(win.lastSampleUtc, winEnd, owedSteps, owedKcal, owedDistM);
            LOG.warn("LSBAND5 disconnect backlog spread over {}-{}s window: owed steps={} kcal={} dist={}m -> {} sample(s)",
                    winStart, winEnd, owedSteps, String.format("%.1f", owedKcal / 1000f), owedDistM,
                    gapSamples.size());
        }
        persistSamples(gapSamples);
    }

    private void handleHourlyHistory(final byte[] payload) {
        final int recordCount = countMeasurementRecords(payload);
        final List<long[]> records = new ArrayList<>(); // {utc, totalSteps}
        final List<Object[]> extras = new ArrayList<>(); // {totalKcal, totalDistMeters}
        int latestBatteryByte = -1;
        long latestBatteryUtc = -1;
        for (int i = 0; i < recordCount; i++) {
            final int o = 1 + i * 19; // skip command byte
            if (o + 19 > payload.length) {
                break;
            }
            final long utcSeconds = u32be(payload, o + 3) & 0xffffffffL;
            records.add(new long[]{utcSeconds, u24be(payload, o)});
            extras.add(new Object[]{lFloat(payload, o + 9), u16be(payload, o + 15)});
            if (utcSeconds > latestBatteryUtc) {
                latestBatteryUtc = utcSeconds;
                latestBatteryByte = payload[o + 18] & 0xff;
            }
        }
        maybeFallbackBatteryFromRecord(latestBatteryByte);
        // chronological order, mirroring handleRealtimeActivity
        final Integer[] order = new Integer[records.size()];
        for (int i = 0; i < order.length; i++) {
            order[i] = i;
        }
        java.util.Arrays.sort(order, (a, b) -> Long.compare(records.get(a)[0], records.get(b)[0]));

        final List<LSBand5ActivitySample> samples = new ArrayList<>();
        for (final int idx : order) {
            final long utcSeconds = records.get(idx)[0];
            final int totalSteps = (int) records.get(idx)[1];
            final float totalKcal = (Float) extras.get(idx)[0];
            final int totalDistMeters = (Integer) extras.get(idx)[1];

            if (lastHourlyUtc == null) {
                lastHourlyUtc = utcSeconds;
                lastHourlySteps = totalSteps;
                lastHourlyKcal = totalKcal;
                lastHourlyDistM = totalDistMeters;
                LOG.warn("LSBAND5 hourly baseline set: utc={} steps={}", utcSeconds, totalSteps);
                continue;
            }
            if (utcSeconds <= lastHourlyUtc) {
                continue; // older duplicate from a re-pushed burst
            }

            final long gap = utcSeconds - lastHourlyUtc;
            final int deltaSteps = (int) (totalSteps - lastHourlySteps);
            final int deltaKcal = Math.round((totalKcal - lastHourlyKcal) * 1000f);
            final int deltaDistM = totalDistMeters - lastHourlyDistM;
            final long spanStart = lastHourlyUtc; // diff covers (spanStart, utcSeconds]
            lastHourlyUtc = utcSeconds;
            lastHourlySteps = totalSteps;
            lastHourlyKcal = totalKcal;
            lastHourlyDistM = totalDistMeters;

            if (deltaSteps < 0 || deltaKcal < 0 || deltaDistM < 0) {
                // midnight rollover / band reset
                LOG.warn("LSBAND5 hourly counter reset at utc={}, re-baselining", utcSeconds);
                saveHourlyState();
                continue;
            }
            if (gap > HOURLY_SNAPSHOT_MAX_GAP_SECONDS) {
                LOG.warn("LSBAND5 hourly gap too large ({}s) at utc={}, skipping increment", gap, utcSeconds);
                saveHourlyState();
                continue;
            }
            saveHourlyState();

            if (deltaSteps == 0 && deltaKcal == 0 && deltaDistM == 0) {
                continue;
            }

            // Reconciliation: the snapshot diff covers (spanStart, utcSeconds].
            // Missed snapshots (band out of BLE range while the phone stays
            // behind) make this span several hours; the owed remainder minus
            // ALL stored samples in the span is still exact, so reconcile over
            // the whole span instead of only its tail hour.
            //
            // Deliberately NO "last sample within N seconds of the snapshot"
            // shortcut: it silently dropped real step debt whenever the last
            // stored sample happened to sit close to the hour end. On
            // 2026-12-23 it discarded 34 steps at 07:14 (last sample 06:58:04,
            // 115 s before the 06:59:59 snapshot; owed included the 12-step gap
            // plus 22 steps in the final two minutes) and 22 steps at 12:00
            // (last sample 11:59:38; the 22 steps absorbed by the 11:00:18
            // cross-hour reconnect). The `owedSteps <= 0` check below is the
            // real coverage test and already doubles as re-push dedup.
            final HourStats win = inspectWindow(spanStart, utcSeconds);
            final int owedSteps = deltaSteps - win.stepsSum;
            // kcal/dist owed can go slightly negative from re-baseline rounding
            // (steps owed stays positive); clamp so no negative sample is stored.
            final int owedKcal = Math.max(0, deltaKcal - win.kcalCalSum);
            final int owedDistM = Math.max(0, deltaDistM - win.distMetersSum);
            if (owedSteps <= 0) {
                continue; // fully covered (or rounding overshoot)
            }

            final List<LSBand5ActivitySample> gapSamples;
            if (win.hasSleepSamples) {
                // Never skip the WHOLE span because one hour contains sleep:
                // a false daytime nap (13:15-14:20) made the 2-hour span
                // 14:00-16:00 "sleepy" and discarded the entire 195-step debt
                // at 16:18 on 2026-12-23. Split at hour boundaries; only the
                // sleep-bearing buckets are excluded (spreading steps into a
                // sleep session cuts the segmenter apart) — the remaining
                // buckets still receive their share of the owed totals.
                gapSamples = buildSleepAwareGapSamples(spanStart, utcSeconds,
                        owedSteps, owedKcal, owedDistM);
                if (gapSamples.isEmpty()) {
                    LOG.warn("LSBAND5 hourly gap at utc={} owed steps={} only overlaps sleep samples, skipping fill",
                            utcSeconds, owedSteps);
                    continue;
                }
                LOG.warn("LSBAND5 hourly gap fill at utc={} owed steps={} kcal={} dist={}m (sleep-aware split) -> {} sample(s)",
                        utcSeconds, owedSteps, String.format("%.1f", owedKcal / 1000f),
                        owedDistM, gapSamples.size());
            } else {
                gapSamples = buildGapSamples(win.lastSampleUtc, utcSeconds,
                        owedSteps, owedKcal, owedDistM);
                LOG.warn("LSBAND5 hourly gap fill at utc={} owed steps={} kcal={} dist={}m -> {} sample(s)",
                        utcSeconds, owedSteps, String.format("%.1f", owedKcal / 1000f),
                        owedDistM, gapSamples.size());
            }
            samples.addAll(gapSamples);
        }
        if (!samples.isEmpty()) {
            persistSamples(samples);
        }
    }

    /** Persisted (per device) hourly baseline, so an app restart does not
     *  silently drop the increments of every hour until the next snapshot. */
    private static final String PREF_HOURLY_UTC = "lifesense_hourly_utc";
    private static final String PREF_HOURLY_STEPS = "lifesense_hourly_steps";
    private static final String PREF_HOURLY_KCAL = "lifesense_hourly_kcal";
    private static final String PREF_HOURLY_DIST = "lifesense_hourly_dist";

    private void saveHourlyState() {
        if (lastHourlyUtc == null) {
            return;
        }
        try {
            final SharedPreferences prefs =
                    GBApplication.getDeviceSpecificSharedPrefs(getDevice().getAddress());
            prefs.edit()
                    .putLong(PREF_HOURLY_UTC, lastHourlyUtc)
                    .putInt(PREF_HOURLY_STEPS, (int) lastHourlySteps)
                    .putFloat(PREF_HOURLY_KCAL, lastHourlyKcal)
                    .putInt(PREF_HOURLY_DIST, lastHourlyDistM)
                    .apply();
        } catch (final Exception e) {
            LOG.warn("LSBAND5 could not save hourly baseline", e);
        }
    }

    /**
     * v290 one-time repair: before this version, hourly reconciliation could backfill
     * step samples hours in the past (e.g. 2026-12-24 07:00 moved 31 steps to 03:00:00),
     * which Health Connect's forward-only cursor with its 1h late-sample lookback never
     * picked up. On the first connect after the upgrade, rewind the ACTIVITY cursor to
     * the earliest step sample of the last 36h so the next sync upserts the whole window
     * and closes the GB-vs-HC gap. Per-minute clientRecordIds make the re-sync idempotent.
     */
    private static final String PREF_HC_REWIND_V290 = "lifesense_hc_rewind_v290_done";

    private void rewindHealthConnectCursorOnce() {
        final SharedPreferences prefs =
                GBApplication.getDeviceSpecificSharedPrefs(getDevice().getAddress());
        if (prefs.getBoolean(PREF_HC_REWIND_V290, false)) {
            return;
        }
        try {
            final long nowSec = System.currentTimeMillis() / 1000L;
            final int since = (int) (nowSec - 36 * 3600L);
            int earliestStepTs = Integer.MAX_VALUE;
            try (DBHandler db = GBApplication.acquireDB()) {
                final LSBand5SampleProvider provider =
                        new LSBand5SampleProvider(getDevice(), db.getDaoSession());
                for (final LSBand5ActivitySample s
                        : provider.getAllActivitySamples(since, (int) nowSec)) {
                    if (s.getSteps() > 0 && s.getTimestamp() < earliestStepTs) {
                        earliestStepTs = s.getTimestamp();
                    }
                }
            }
            if (earliestStepTs != Integer.MAX_VALUE) {
                HealthConnectUtils.rewindActivitySyncState(getDevice(), earliestStepTs);
                LOG.warn("LSBAND5 v290 HC cursor rewind triggered at earliest step sample utc={}", earliestStepTs);
            }
            prefs.edit().putBoolean(PREF_HC_REWIND_V290, true).apply();
        } catch (final Exception e) {
            LOG.warn("LSBAND5 v290 HC cursor rewind failed, will retry on next connect", e);
        }
    }

    private void restoreHourlyState() {
        try {
            final SharedPreferences prefs =
                    GBApplication.getDeviceSpecificSharedPrefs(getDevice().getAddress());
            if (!prefs.contains(PREF_HOURLY_UTC)) {
                return;
            }
            lastHourlyUtc = prefs.getLong(PREF_HOURLY_UTC, 0);
            lastHourlySteps = prefs.getInt(PREF_HOURLY_STEPS, 0);
            lastHourlyKcal = prefs.getFloat(PREF_HOURLY_KCAL, 0f);
            lastHourlyDistM = prefs.getInt(PREF_HOURLY_DIST, 0);
            LOG.warn("LSBAND5 hourly baseline restored: utc={} steps={}",
                    lastHourlyUtc, lastHourlySteps);
        } catch (final Exception e) {
            LOG.warn("LSBAND5 could not restore hourly baseline", e);
        }
    }

    /**
     * Shape of a gap increment in HC:
     *
     * - the uncovered window (lastSampleUtc, utcSeconds] spans fewer than
     *   the uncovered window spans a single minute, or the owed steps are
     *   fewer than the uncovered minutes: a single sample at the window's end. A small "spike" in one
     *   minute is harmless.
     * - otherwise: the owed amounts are spread uniformly over the uncovered
     *   minutes, so no HC consumer sees a per-hour end spike. Integer
     *   remainders go to the FIRST minutes, keeping the window sum exactly
     *   equal to the owed amounts for steps, calories and distance alike.
     */
    private List<LSBand5ActivitySample> buildGapSamples(final long lastSampleUtc,
                                                        final long utcSeconds,
                                                        final int owedSteps,
                                                        final int owedKcal,
                                                        final int owedDistM) {
        final List<LSBand5ActivitySample> out = new ArrayList<>();
        if (utcSeconds <= lastSampleUtc) {
            // No free second left in the window (e.g. a stored sample sits
            // exactly on the window end). Never reuse lastSampleUtc: the
            // primary key (timestamp, deviceId) would replace that stored
            // sample (observed 2026-12-23 08:47:30: a 3-step spread sample
            // overwrote a 13-step realtime sample, net -10 steps). Put the
            // owed remainder one second later; the next reconciliation window
            // queries from utcSeconds+1 and credits it against its own debt.
            LOG.warn("LSBAND5 gap window empty (lastSampleUtc={} >= end={}), deferring owed steps={}",
                    lastSampleUtc, utcSeconds, owedSteps);
            out.add(buildActivitySample(lastSampleUtc + 1, owedSteps, owedKcal, owedDistM * 100));
            return out;
        }
        // Uncovered window (lastSampleUtc, utcSeconds]. Buckets are minute
        // aligned so each spread sample lands in its own minute; their stamps
        // are clamped strictly inside the window: >= lastSampleUtc+1 (the
        // midpoint of a partial first minute can fall at/before lastSampleUtc)
        // and <= utcSeconds (the midpoint of a partial last minute can fall
        // after the window end, where the next realtime sample would overwrite
        // it).
        final long firstBucketEnd = ((lastSampleUtc + 1 + 59) / 60) * 60;
        final long lastBucketEnd = ((utcSeconds + 59) / 60) * 60;
        final int minutes = (int) Math.max(1, (lastBucketEnd - firstBucketEnd) / 60);
        if (minutes <= 1 || owedSteps < minutes) {
            out.add(buildActivitySample(utcSeconds, owedSteps, owedKcal, owedDistM * 100));
            return out;
        }

        final int stepsBase = owedSteps / minutes;
        final int stepsRem = owedSteps % minutes;
        final int kcalBase = owedKcal / minutes;
        final int kcalRem = owedKcal % minutes;
        final int distBase = owedDistM / minutes;
        final int distRem = owedDistM % minutes;
        for (int i = 0; i < minutes; i++) {
            final int s = stepsBase + (i < stepsRem ? 1 : 0);
            final int k = kcalBase + (i < kcalRem ? 1 : 0);
            final int d = distBase + (i < distRem ? 1 : 0);
            long stamp = firstBucketEnd + i * 60L - 30;
            if (stamp <= lastSampleUtc) {
                stamp = lastSampleUtc + 1;
            } else if (stamp > utcSeconds) {
                stamp = utcSeconds;
            }
            out.add(buildActivitySample(stamp, s, k, d * 100));
        }
        return out;
    }

    private static final class FillBucket {
        final long end;
        final long lastSampleUtc;
        final long weightSeconds; // uncovered duration of this bucket
        int steps;
        int kcal;
        int distM;

        FillBucket(final long end, final long lastSampleUtc, final long weightSeconds) {
            this.end = end;
            this.lastSampleUtc = lastSampleUtc;
            this.weightSeconds = weightSeconds;
        }
    }

    /**
     * Sleep-aware variant of {@link #buildGapSamples} for spans that contain
     * sleep samples: split (spanStart, spanEnd] at hour boundaries, drop the
     * buckets that contain sleep samples (so spreading never cuts a sleep
     * session apart), and apportion the owed totals across the remaining
     * buckets in proportion to their uncovered duration. Total steps/kcal/
     * distance are conserved exactly (leftover remainder goes to the last
     * fillable bucket).
     *
     * <p>Why this exists: on 2026-12-23 a false daytime nap (13:15-14:20) made
     * the whole multi-hour reconciliation span (13:59:59-15:59:59] "contain
     * sleep samples", so 195 real steps owed for the 15:47-15:59 gap were
     * discarded. The hour 15:00-16:00 had no sleep samples at all.</p>
     */
    private static final int MIN_SLEEP_AWARE_BUCKET_WEIGHT_SECONDS = 60;

    private List<LSBand5ActivitySample> buildSleepAwareGapSamples(final long spanStart,
                                                                  final long spanEnd,
                                                                  final int owedSteps,
                                                                  final int owedKcal,
                                                                  final int owedDistM) {
        final List<FillBucket> buckets = new ArrayList<>();
        boolean hadNonSleepWindow = false;
        long cursor = spanStart;
        while (cursor < spanEnd) {
            final long nextHour = (cursor / 3600 + 1) * 3600;
            final long end = Math.min(nextHour, spanEnd);
            final HourStats st = inspectWindow(cursor, end);
            if (!st.hasSleepSamples) {
                final long weight = Math.max(0, end - st.lastSampleUtc);
                if (weight > 0) {
                    hadNonSleepWindow = true;
                    if (weight >= MIN_SLEEP_AWARE_BUCKET_WEIGHT_SECONDS) {
                        buckets.add(new FillBucket(end, st.lastSampleUtc, weight));
                    }
                }
            }
            cursor = end;
        }
        final List<LSBand5ActivitySample> out = new ArrayList<>();
        if (buckets.isEmpty()) {
            if (hadNonSleepWindow) {
                // Only a sub-minute non-sleep sliver remained (typical for a span start at
                // HH:59:59, whose first hour bucket is one second wide). Letting that sliver
                // absorb the whole debt placed e.g. 31 morning steps at 03:00:00, hours before
                // the user woke up, and long behind the Health Connect sync cursor. Place the
                // debt at the span end instead; the caller rewinds HC's cursor when needed.
                LOG.warn("LSBAND5 sleep-aware gap fill: only sub-minute non-sleep window in ({},{}], placing owed steps={} at span end",
                        spanStart, spanEnd, owedSteps);
                return buildGapSamples(spanEnd - 1, spanEnd, owedSteps, owedKcal, owedDistM);
            }
            return out;
        }
        long totalWeight = 0;
        for (final FillBucket b : buckets) {
            totalWeight += b.weightSeconds;
        }
        if (totalWeight <= 0) {
            return out;
        }
        int remSteps = owedSteps;
        int remKcal = owedKcal;
        int remDist = owedDistM;
        for (int i = 0; i < buckets.size(); i++) {
            final FillBucket b = buckets.get(i);
            final boolean last = i == buckets.size() - 1;
            final int allocSteps;
            final int allocKcal;
            final int allocDist;
            if (last) {
                // Same-bucket path if the last fillable bucket is the only one
                // with weight; otherwise keep the integer remainder here.
                allocSteps = remSteps;
                allocKcal = remKcal;
                allocDist = remDist;
            } else {
                allocSteps = (int) Math.min(remSteps, (long) owedSteps * b.weightSeconds / totalWeight);
                allocKcal = (int) Math.min(remKcal, (long) owedKcal * b.weightSeconds / totalWeight);
                allocDist = (int) Math.min(remDist, (long) owedDistM * b.weightSeconds / totalWeight);
            }
            remSteps -= allocSteps;
            remKcal -= allocKcal;
            remDist -= allocDist;
            if (allocSteps <= 0 && allocKcal <= 0 && allocDist <= 0) {
                continue;
            }
            out.addAll(buildGapSamples(b.lastSampleUtc, b.end, allocSteps, allocKcal, allocDist));
        }
        return out;
    }

    private static LSBand5ActivitySample buildActivitySample(final long utcSeconds,
                                                             final int steps,
                                                             final int activeCalories,
                                                             final int distanceCm) {
        final LSBand5ActivitySample sample = new LSBand5ActivitySample();
        sample.setTimestamp((int) utcSeconds);
        sample.setSteps(steps);
        sample.setDistanceCm(distanceCm);
        sample.setActiveCalories(activeCalories);
        sample.setRawKind(ActivityKind.ACTIVITY.getCode());
        sample.setRawIntensity(steps);
        sample.setHeartRate(ActivitySample.NOT_MEASURED);
        return sample;
    }

    /** Stored-data context of the minute-aligned hour ending at utcSeconds. */
    private static final class HourStats {
        final long lastSampleUtc;   // newest sample in the hour; hourStart-1 when empty
        final boolean hasSleepSamples;
        final int stepsSum;
        final int kcalCalSum;
        final int distMetersSum;

        HourStats(final long lastSampleUtc, final boolean hasSleepSamples,
                  final int stepsSum, final int kcalCalSum, final int distMetersSum) {
            this.lastSampleUtc = lastSampleUtc;
            this.hasSleepSamples = hasSleepSamples;
            this.stepsSum = stepsSum;
            this.kcalCalSum = kcalCalSum;
            this.distMetersSum = distMetersSum;
        }
    }

    /**
     * Stored-data context of the half-open window {@code (winStart, winEnd]}.
     * The sample at {@code winStart} itself (if any) belongs to the previous
     * accounting interval and is already folded into the caller's baseline
     * ({@code prevSessionLastSteps} / {@code lastHourlySteps}); the query
     * bounds in the provider are inclusive on both ends, so winStart must be
     * shifted by one second. Counting the boundary sample used to subtract
     * its steps a second time: on 2026-12-20 an 11:29 reconnect owed 40 steps
     * but the boundary sample (45 steps at 11:29:00) made the window look
     * "already covered" and all 40 steps were dropped, and a 12:04 reconnect
     * trimmed a 42-step backlog to 40. The same off-by-one also let a sleep
     * sample sitting exactly on winStart mark a whole span as containing
     * sleep and skip its reconciliation.
     */
    private HourStats inspectWindow(final long winStart, final long winEnd) {
        long lastSampleUtc = winStart;
        boolean sleep = false;
        int stepsSum = 0;
        int kcalCalSum = 0;
        int distMetersSum = 0;
        try (DBHandler db = GBApplication.acquireDB()) {
            final LSBand5SampleProvider provider =
                    new LSBand5SampleProvider(getDevice(), db.getDaoSession());
            final java.util.List<LSBand5ActivitySample> inHour =
                    provider.getAllActivitySamples((int) Math.max(0, winStart + 1), (int) winEnd);
            for (final LSBand5ActivitySample s : inHour) {
                stepsSum += Math.max(0, s.getSteps());
                kcalCalSum += Math.max(0, s.getActiveCalories());
                distMetersSum += Math.max(0, s.getDistanceCm()) / 100;
                if (s.getTimestamp() > lastSampleUtc) {
                    lastSampleUtc = s.getTimestamp();
                }
                if (s.getRawKind() == ActivityKind.DEEP_SLEEP.getCode()
                        || s.getRawKind() == ActivityKind.LIGHT_SLEEP.getCode()
                        || s.getRawKind() == ActivityKind.AWAKE_SLEEP.getCode()) {
                    sleep = true;
                }
            }
        } catch (final Exception e) {
            LOG.warn("LSBAND5 window inspection failed, assuming covered", e);
            // fail safe: never risk double counting
            return new HourStats(winEnd, false, Integer.MAX_VALUE, 0, 0);
        }
        return new HourStats(lastSampleUtc, sleep, stepsSum, kcalCalSum, distMetersSum);
    }

    private static int countMeasurementRecords(final byte[] payload) {
        final int dataLen = payload.length - 1; // minus command byte
        return dataLen / 19;
    }

    private void persistSamples(final List<LSBand5ActivitySample> samples) {
        // Dedup by exact timestamp: heart-rate samples (0x52) interleave with
        // activity samples (0x51) and may have earlier utc values, so a
        // "newer than last" baseline would wrongly drop them.
        final List<LSBand5ActivitySample> fresh = new ArrayList<>();
        long earliestRetroStepTs = Long.MAX_VALUE;
        try (DBHandler db = GBApplication.acquireDB()) {
            final DaoSession session = db.getDaoSession();
            final LSBand5SampleProvider provider =
                    new LSBand5SampleProvider(getDevice(), session);
            final Device device = DBHelper.getDevice(getDevice(), session);
            final User user = DBHelper.getUser(session);
            for (final LSBand5ActivitySample s : samples) {
                final int wantedTs = s.getTimestamp();
                long ts = wantedTs;
                boolean duplicate = false;
                boolean placed = false;
                for (int shift = 0; shift <= 60; shift++) {
                    final java.util.List<LSBand5ActivitySample> existing =
                            provider.getAllActivitySamples((int) ts, (int) ts);
                    if (existing.isEmpty()) {
                        placed = true;
                        break;
                    }
                    boolean same = false;
                    for (final LSBand5ActivitySample e : existing) {
                        if (e.getSteps() == s.getSteps()
                                && e.getHeartRate() == s.getHeartRate()
                                && e.getRawKind() == s.getRawKind()) {
                            same = true;
                            break;
                        }
                    }
                    if (same) {
                        duplicate = true;
                        break;
                    }
                    // Occupied by different data: addGBActivitySamples does
                    // insertOrReplace on (timestamp, deviceId), so writing here
                    // would silently destroy the existing sample. Probe forward
                    // for a free second instead and log the shift.
                    ts++;
                }
                if (duplicate) {
                    continue;
                }
                if (!placed) {
                    LOG.warn("LSBAND5 no free timestamp within 60s after {}, dropping sample with {} steps",
                            wantedTs, s.getSteps());
                    continue;
                }
                if (ts != wantedTs) {
                    LOG.warn("LSBAND5 sample timestamp {} already occupied by a different sample, storing at {} instead",
                            wantedTs, ts);
                    s.setTimestamp((int) ts);
                }
                s.setDeviceId(device.getId());
                s.setUserId(user.getId());
                s.setProvider(provider);
                fresh.add(s);
                if (s.getSteps() > 0 && s.getTimestamp() < earliestRetroStepTs) {
                    earliestRetroStepTs = s.getTimestamp();
                }
            }
            if (fresh.isEmpty()) {
                LOG.warn("LSBAND5 all {} samples already stored, skipping", samples.size());
                return;
            }
            provider.addGBActivitySamples(fresh);
            LOG.warn("LSBAND5 stored {} new activity samples", fresh.size());
        } catch (final Exception e) {
            LOG.error("LSBAND5 failed to store activity samples", e);
            return;
        }
        // Gap/backlog fills are stamped in the past (sometimes hours ago). Health Connect
        // sync is forward-only with a 1h late-sample lookback, so without rewinding the
        // ACTIVITY cursor those step samples would never be synced and HC/FakeMeter would
        // permanently trail GB. Rewind before signaling so the next sync upserts them.
        final long nowSec = System.currentTimeMillis() / 1000L;
        if (earliestRetroStepTs != Long.MAX_VALUE && earliestRetroStepTs < nowSec - 120) {
            HealthConnectUtils.rewindActivitySyncState(getDevice(), earliestRetroStepTs);
        }
        // Signal new data so the dashboard card refreshes and Health Connect
        // auto-sync (if enabled) picks the samples up with its debounce.
        GB.signalActivityDataFinish(getDevice());
    }

    private static int u24be(final byte[] b, final int o) {
        return ((b[o] & 0xff) << 16) | ((b[o + 1] & 0xff) << 8) | (b[o + 2] & 0xff);
    }

    private static int u16be(final byte[] b, final int o) {
        return ((b[o] & 0xff) << 8) | (b[o + 1] & 0xff);
    }

    private static long u32be(final byte[] b, final int o) {
        return ((long) (b[o] & 0xff) << 24) | ((long) (b[o + 1] & 0xff) << 16)
                | ((long) (b[o + 2] & 0xff) << 8) | (b[o + 3] & 0xff);
    }

    /** Decode sfloat: first nibble = signed exponent, remaining 3 hex digits = mantissa. */
    private static float sFloat(final byte[] b, final int o) {
        final int raw = ((b[o] & 0xff) << 8) | (b[o + 1] & 0xff);
        int exponent = (raw >>> 12) & 0xf;
        if (exponent > 7) {
            exponent -= 16;
        }
        final int mantissa = raw & 0x0fff;
        return (float) (mantissa * Math.pow(10.0, exponent));
    }

    /** Decode float: first byte (signed) = exponent, remaining 3 bytes = mantissa. */
    private static float lFloat(final byte[] b, final int o) {
        int exponent = b[o]; // signed byte
        final int mantissa = u24be(b, o + 1);
        return (float) (mantissa * Math.pow(10.0, exponent));
    }

    private void sendUserInfoResponse(final byte[] packetSerial, final byte[] commandVersion) {
        final BluetoothGattCharacteristic writeCharacteristic =
                getCharacteristic(LSBand5Constants.UUID_CHAR_A502);
        if (writeCharacteristic == null) {
            LOG.warn("LSBAND5 A502 missing, cannot send user info response");
            return;
        }
        final byte[] userInfo = buildUserInfoCommand();
        writeA502(writeCharacteristic, packetSerial, userInfo, commandVersion, "user info response");
    }

    private void sendNormalAck(final byte[] packetSerial, final byte cmd, final byte[] commandVersion) {
        final BluetoothGattCharacteristic writeCharacteristic =
                getCharacteristic(LSBand5Constants.UUID_CHAR_A502);
        if (writeCharacteristic == null) {
            return;
        }
        final byte[] ack = new byte[]{cmd, 0x01};
        LOG.warn("LSBAND5 sending normal ack cmd={}", String.format("%02X", cmd & 0xff));
        writeA502(writeCharacteristic, packetSerial, ack, commandVersion, "normal ack");
    }

    private void writeA502(final BluetoothGattCharacteristic writeCharacteristic,
                           final byte[] packetSerial,
                           final byte[] command,
                           final byte[] commandVersion,
                           final String what) {
        final List<byte[]> frames = encodeA5Frames(packetSerial, command, commandVersion);
        final TransactionBuilder builder = createTransactionBuilder("LSBAND5 A5 response");
        for (final byte[] frame : frames) {
            LOG.warn("LSBAND5 sending {}: frame {} {}", what,
                    frames.size() > 1 ? "(multi)" : "", StringUtils.bytesToHex(frame));
            builder.write(writeCharacteristic, frame);
        }
        builder.queue();
    }

    /**
     * User info record: 28 bytes.
     * [0]=0x50, [1..4]=unix ts, [5..8]=weight float kg BE (reference client clamps 5..300),
     * [9..12]=height float m BE (clamped 0.5..3.0), [13]=target STEP(1),
     * [14..17]=weekly step target BE, [18..21]=0 (clearData=0),
     * [22]=0, [23]=heart rate detect enable, [24..27]=detect disable window 08:00-22:00.
     *
     * <p>Weight, height and the step goal come from the Gadgetbridge user profile
     * instead of the reference client's hardcoded defaults (70 kg / 1.75 m / 100000
     * weekly steps), so the band's calorie and distance estimates are based on
     * what the user actually entered. The band's own weekly goal semantics is
     * approximated as 7 × the GB daily step goal. Gender / age are not part of
     * this frame, so they cannot be forwarded.</p>
     */
    private static byte[] buildUserInfoCommand() {
        final long timestampSeconds = System.currentTimeMillis() / 1000L;

        final ActivityUser user = new ActivityUser();
        float weightKg = user.getWeightKg();
        if (weightKg <= 0f) {
            weightKg = 70f; // reference client default when the profile has no weight
        }
        weightKg = Math.max(5f, Math.min(300f, weightKg));
        float heightM = user.getHeightCm() / 100f;
        if (heightM <= 0f) {
            heightM = 1.75f;
        }
        heightM = Math.max(0.5f, Math.min(3.0f, heightM));
        long weeklyStepsGoal = (long) user.getStepsGoal() * 7L;
        if (weeklyStepsGoal <= 0) {
            weeklyStepsGoal = 100000L;
        }
        LOG.warn("LSBAND5 user info from GB profile: weight={}kg height={}m weeklyGoal={}",
                weightKg, heightM, weeklyStepsGoal);

        final ByteArrayOutputStream payload = new ByteArrayOutputStream(28);
        payload.write(0x50);
        payload.write((int) (timestampSeconds >>> 24) & 0xff);
        payload.write((int) (timestampSeconds >>> 16) & 0xff);
        payload.write((int) (timestampSeconds >>> 8) & 0xff);
        payload.write((int) timestampSeconds & 0xff);
        writeFloatBE(payload, weightKg);
        writeFloatBE(payload, heightM);
        // target state STEP
        payload.write(0x01);
        payload.write((int) (weeklyStepsGoal >>> 24) & 0xff);
        payload.write((int) (weeklyStepsGoal >>> 16) & 0xff);
        payload.write((int) (weeklyStepsGoal >>> 8) & 0xff);
        payload.write((int) weeklyStepsGoal & 0xff);
        payload.write(0x00);
        payload.write(0x00);
        payload.write(0x00);
        payload.write(0x00); // clearData = 0
        payload.write(0x00);
        payload.write(0x01); // heart rate detection enabled (value does not power the sensor)
        payload.write(0x08); // disable start 08:00
        payload.write(0x00);
        payload.write(0x16); // disable end 22:00
        payload.write(0x00);
        return payload.toByteArray();
    }

    private static void writeFloatBE(final ByteArrayOutputStream out, final float value) {
        final int bits = Float.floatToIntBits(value);
        out.write((bits >>> 24) & 0xff);
        out.write((bits >>> 16) & 0xff);
        out.write((bits >>> 8) & 0xff);
        out.write(bits & 0xff);
    }

    private void sendAuthResponse(final byte[] packetSerial, final byte[] commandVersion) {
        final BluetoothGattCharacteristic writeCharacteristic =
                getCharacteristic(LSBand5Constants.UUID_CHAR_A502);
        if (writeCharacteristic == null) {
            LOG.warn("LSBAND5 A502 characteristic not found, cannot send auth response");
            return;
        }

        final byte[] command = buildAuthCommand(commandVersion != null);
        final List<byte[]> frames = encodeA5Frames(packetSerial, command, commandVersion);
        final TransactionBuilder builder = createTransactionBuilder("LSBAND5 A5 auth response");
        for (final byte[] frame : frames) {
            LOG.warn("LSBAND5 sending auth response: {}", StringUtils.bytesToHex(frame));
            builder.write(writeCharacteristic, frame);
        }
        builder.queue();
        LOG.warn("LSBAND5 auth response queued to A502");
    }

    /**
     * 01 + unix timestamp (4 bytes BE) + timezone code + 02.
     * With commandVersion AA01 the reference client encodes the timezone as 0x50
     * for UTC+8; without it uses the raw hour offset (0x08).
     */
    private static byte[] buildAuthCommand(final boolean hasCommandVersion) {
        final long timestampSeconds = System.currentTimeMillis() / 1000L;
        final int timezone = hasCommandVersion ? 0x50 : 0x08;

        final ByteArrayOutputStream payload = new ByteArrayOutputStream();
        payload.write(0x01);
        payload.write((int) (timestampSeconds >>> 24) & 0xff);
        payload.write((int) (timestampSeconds >>> 16) & 0xff);
        payload.write((int) (timestampSeconds >>> 8) & 0xff);
        payload.write((int) timestampSeconds & 0xff);
        payload.write(timezone);
        payload.write(0x02);
        return payload.toByteArray();
    }

    /**
     * A5 packet encoding with commandVersion and multi-frame
     * splitting, required because Android BLE writes are limited to 20 payload
     * bytes (MTU 23 - 3). A 38-byte single-frame user info response gets
     * truncated at 21 bytes and the band rejects the CRC.
     *
     * <p>Layout logic: body = [commandVersion] + command; data = body + crc32(body);
     * totalLength = data.length; frame count = 1 if totalLength &le; 16,
     * otherwise ceil((totalLength - 16) / 19) + 1.
     * Frame 1 = serial(2) + totalLength(1) + seq(1) + data[0:16];
     * frames 2..n = seq(1) + next 19 data bytes each.</p>
     */
    private static List<byte[]> encodeA5Frames(final byte[] packetSerial,
                                               final byte[] command,
                                               final byte[] commandVersion) {
        final ByteArrayOutputStream body = new ByteArrayOutputStream();
        if (commandVersion != null) {
            body.write(commandVersion, 0, commandVersion.length);
        }
        body.write(command, 0, command.length);
        final byte[] bodyBytes = body.toByteArray();
        final long crc = crc32(bodyBytes);

        // data = body + crc32
        final byte[] data = new byte[bodyBytes.length + 4];
        System.arraycopy(bodyBytes, 0, data, 0, bodyBytes.length);
        data[bodyBytes.length] = (byte) (crc >>> 24);
        data[bodyBytes.length + 1] = (byte) (crc >>> 16);
        data[bodyBytes.length + 2] = (byte) (crc >>> 8);
        data[bodyBytes.length + 3] = (byte) crc;

        final int totalLength = data.length;
        final int frameCount = totalLength <= 16
                ? 1
                : (int) Math.ceil((totalLength - 16) / 19.0) + 1;

        final List<byte[]> frames = new ArrayList<>(frameCount);
        int offset = 0;
        for (int seq = 1; seq <= frameCount; seq++) {
            final ByteArrayOutputStream frame = new ByteArrayOutputStream();
            if (seq == 1) {
                frame.write(packetSerial, 0, packetSerial.length);
                frame.write(totalLength);
            }
            frame.write(seq);
            final int chunk = seq == 1 ? 16 : 19;
            final int end = Math.min(offset + chunk, data.length);
            frame.write(data, offset, end - offset);
            offset = end;
            frames.add(frame.toByteArray());
        }
        return frames;
    }

    /** CRC32 with init=0, polynomial 0xEDB88320, no final xor. */
    private static long crc32(final byte[] data) {
        final long[] table = new long[256];
        for (int i = 0; i < 256; i++) {
            long value = i;
            for (int j = 0; j < 8; j++) {
                value = (value & 1) == 1 ? (value >>> 1) ^ 0xEDB88320L : value >>> 1;
            }
            table[i] = value;
        }
        long crc = 0;
        for (final byte b : data) {
            crc = (crc >>> 8) ^ table[(int) ((crc ^ b) & 0xff)];
        }
        return crc;
    }

    private static byte[] parseHexBytes(final String hex) {
        final byte[] result = new byte[hex.length() / 2];
        for (int i = 0; i < result.length; i++) {
            result[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
        }
        return result;
    }

    private void resetPacketState() {
        currentSerial = null;
        currentTotalLength = 0;
        currentFrameCount = 0;
        currentCommandVersion = null;
        currentFrames.clear();
    }
}
