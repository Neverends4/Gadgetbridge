package nodomain.freeyourgadget.gadgetbridge.service.devices.lifesense;

import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCharacteristic;
import android.content.Intent;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.Map;
import java.util.TimeZone;
import java.util.TreeMap;

import nodomain.freeyourgadget.gadgetbridge.deviceevents.GBDeviceEventVersionInfo;
import nodomain.freeyourgadget.gadgetbridge.devices.lifesense.LSBand5Constants;
import nodomain.freeyourgadget.gadgetbridge.impl.GBDevice;
import nodomain.freeyourgadget.gadgetbridge.service.btle.AbstractBTLESingleDeviceSupport;
import nodomain.freeyourgadget.gadgetbridge.service.btle.GattService;
import nodomain.freeyourgadget.gadgetbridge.service.btle.TransactionBuilder;
import nodomain.freeyourgadget.gadgetbridge.service.btle.profiles.IntentListener;
import nodomain.freeyourgadget.gadgetbridge.service.btle.profiles.deviceinfo.DeviceInfo;
import nodomain.freeyourgadget.gadgetbridge.service.btle.profiles.deviceinfo.DeviceInfoProfile;
import nodomain.freeyourgadget.gadgetbridge.util.StringUtils;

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
 * The phone answers on A502 with: 01 + unix timestamp(4) + timezone hour + 02.
 * After that the band pushes protobuf measurement data on A501.</p>
 */
public class LSBand5Support extends AbstractBTLESingleDeviceSupport {
    private static final Logger LOG = LoggerFactory.getLogger(LSBand5Support.class);

    private final DeviceInfoProfile<LSBand5Support> deviceInfoProfile;

    private boolean authSent = false;
    private String currentSerial;
    private int currentTotalLength;
    private int currentFrameCount;
    private final Map<Integer, byte[]> currentFrames = new TreeMap<>();

    public LSBand5Support() {
        super(LOG);
        LOG.warn("LSBAND5 support constructed");

        addSupportedService(LSBand5Constants.UUID_SERVICE_A5);
        addSupportedService(GattService.SERVICE_DEVICE_INFORMATION.uuid);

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
        if (writeCharacteristic == null) {
            LOG.warn("LSBAND5 A502 characteristic not found - cannot answer login request");
        }

        builder.setDeviceState(GBDevice.State.INITIALIZED);
        return builder;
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

        if (!LSBand5Constants.UUID_CHAR_A501.equals(characteristic.getUuid())) {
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

        LOG.warn("LSBAND5 unrecognized A501 payload: {}", hex);
        return true;
    }

    private static boolean isProtobufFrame(final byte[] value) {
        return value.length >= 4
                && (value[0] & 0xff) == 0xFE
                && (value[1] & 0xff) == 0x01;
    }

    /**
     * Official detection: the first byte of an A5 packet serial has bit 7 set.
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
        }

        currentFrames.put(frameSeq, Arrays.copyOfRange(value, 4, value.length));
        LOG.warn("LSBAND5 A5 frame serial={} len={} seq={}/{} raw={}",
                serial, totalLength, frameSeq, frameCount, hex);

        // The login response only needs the packet serial and the (possibly null)
        // command version. The official app waits for the full login packet, but
        // waiting for the continuation frame can stall forever on some firmware.
        // Since this is the first A5 frame on A501 after connect, it is the
        // login request, so answer immediately.
        if (!authSent && frameSeq == 1) {
            LOG.warn("LSBAND5 login request detected, sending auth response immediately");
            sendAuthResponse(parseHexBytes(serial));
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
        // Official parser uses Math.ceil((length - 16) / 19.0) + 1.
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
        final byte[] packetSerial = parseHexBytes(currentSerial);

        LOG.warn("LSBAND5 packet complete serial={} cmd={} crc={} content={}",
                currentSerial,
                content.length > 0 ? String.format("%02X", content[0] & 0xff) : "(empty)",
                StringUtils.bytesToHex(crc),
                StringUtils.bytesToHex(content));

        if (fromStartFrame && !authSent) {
            sendAuthResponse(packetSerial);
            authSent = true;
        }

        resetPacketState();
    }

    private void sendAuthResponse(final byte[] packetSerial) {
        final BluetoothGattCharacteristic writeCharacteristic =
                getCharacteristic(LSBand5Constants.UUID_CHAR_A502);
        if (writeCharacteristic == null) {
            LOG.warn("LSBAND5 A502 characteristic not found, cannot send auth response");
            return;
        }

        final byte[] command = buildAuthCommand();
        final byte[] frame = encodeA5Frame(packetSerial, command);
        LOG.warn("LSBAND5 sending auth response: {}", StringUtils.bytesToHex(frame));

        try {
            final TransactionBuilder builder = performInitialized("LSBAND5 A5 auth response");
            builder.write(writeCharacteristic, frame);
        } catch (final java.io.IOException e) {
            LOG.error("LSBAND5 failed to send A5 auth response", e);
        }
    }

    /** 01 + unix timestamp (4 bytes BE) + timezone hour + 02. */
    private static byte[] buildAuthCommand() {
        final long timestampSeconds = System.currentTimeMillis() / 1000L;
        final int timezoneHour = TimeZone.getDefault().getRawOffset() / (60 * 60 * 1000);

        final ByteArrayOutputStream payload = new ByteArrayOutputStream();
        payload.write(0x01);
        payload.write((int) (timestampSeconds >>> 24) & 0xff);
        payload.write((int) (timestampSeconds >>> 16) & 0xff);
        payload.write((int) (timestampSeconds >>> 8) & 0xff);
        payload.write((int) timestampSeconds & 0xff);
        payload.write(timezoneHour & 0xff);
        payload.write(0x02);
        return payload.toByteArray();
    }

    /**
     * Frame used by official encodePackage(serial, command, null):
     * serial(2) length(1) frameSeq(1) command crc32(command).
     * The length field is command.length + 4.
     */
    private static byte[] encodeA5Frame(final byte[] packetSerial, final byte[] command) {
        final long crc = crc32(command);
        final ByteArrayOutputStream frame = new ByteArrayOutputStream();
        frame.write(packetSerial, 0, packetSerial.length);
        frame.write(command.length + 4);
        frame.write(0x01);
        frame.write(command, 0, command.length);
        frame.write((int) (crc >>> 24) & 0xff);
        frame.write((int) (crc >>> 16) & 0xff);
        frame.write((int) (crc >>> 8) & 0xff);
        frame.write((int) crc & 0xff);
        return frame.toByteArray();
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
        currentFrames.clear();
    }
}
