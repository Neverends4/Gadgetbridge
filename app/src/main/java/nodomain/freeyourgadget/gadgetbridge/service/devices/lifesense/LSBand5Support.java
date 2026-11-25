package nodomain.freeyourgadget.gadgetbridge.service.devices.lifesense;

import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCharacteristic;
import android.content.Intent;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;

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
 * The protocol was extracted from the official Lifesense 4.10.1 APK:
 * - service  A500, notify A501, write A502
 * - frames   FE01 <len> <seq> <payload> <crc32>
 * - CRC32    polynomial 0xEDB88320, init 0, no final xor
 *
 * This class performs the A5 login handshake and logs all raw A501 frames so
 * the protobuf payload can be decoded in a later step.
 */
public class LSBand5Support extends AbstractBTLESingleDeviceSupport {
    private static final Logger LOG = LoggerFactory.getLogger(LSBand5Support.class);

    private final DeviceInfoProfile<LSBand5Support> deviceInfoProfile;
    private final ByteArrayOutputStream frameBuffer = new ByteArrayOutputStream();
    private boolean authSent = false;

    public LSBand5Support() {
        super(LOG);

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
        builder.setDeviceState(GBDevice.State.INITIALIZING);
        authSent = false;

        deviceInfoProfile.requestDeviceInfo(builder);

        final BluetoothGattCharacteristic notifyCharacteristic =
                getCharacteristic(LSBand5Constants.UUID_CHAR_A501);
        if (notifyCharacteristic != null) {
            builder.notify(notifyCharacteristic, true);
        } else {
            LOG.warn("A501 characteristic not found");
        }

        builder.setDeviceState(GBDevice.State.INITIALIZED);
        return builder;
    }

    @Override
    public boolean onCharacteristicChanged(final BluetoothGatt gatt,
                                           final BluetoothGattCharacteristic characteristic,
                                           final byte[] value) {
        if (super.onCharacteristicChanged(gatt, characteristic, value)) {
            return true;
        }

        if (LSBand5Constants.UUID_CHAR_A501.equals(characteristic.getUuid())) {
            LOG.info("A501 notify: {}", StringUtils.bytesToHex(value));
            handleA501Frame(value);
            return true;
        }
        return false;
    }

    private void handleA501Frame(final byte[] value) {
        frameBuffer.write(value, 0, value.length);

        // A5 frames are self-contained notifications: FE01 <len> <seq> <data...>
        // Log every frame; a protobuf decoder will be added after we confirm the
        // handshake against a real band.
        if (value.length >= 4 && value[0] == (byte) 0xFE && value[1] == 0x01) {
            final int declaredLength = value[2] & 0xff;
            final int sequence = value[3] & 0xff;
            final byte[] payload = Arrays.copyOfRange(value, 4, value.length);
            LOG.info("A5 frame seq={} len={} payload={}", sequence, declaredLength,
                    StringUtils.bytesToHex(payload));

            if (!authSent && sequence == 1 && payload.length >= 8) {
                // The first frame is the band's login request. Mirror its packet
                // serial number and command version, then answer with the auth
                // response defined by ProtocolCommand.getAuthResponseCommand("01", ...).
                final byte[] packetSerial = new byte[]{payload[0], payload[1]};
                final byte[] commandVersion = new byte[]{payload[4], payload[5]};
                sendAuthResponse(packetSerial, commandVersion);
                authSent = true;
            }
        }
    }

    private void sendAuthResponse(final byte[] packetSerial, final byte[] commandVersion) {
        final BluetoothGattCharacteristic writeCharacteristic =
                getCharacteristic(LSBand5Constants.UUID_CHAR_A502);
        if (writeCharacteristic == null) {
            LOG.warn("A502 characteristic not found, cannot send auth response");
            return;
        }

        // Payload: "01" + unix timestamp (4 bytes BE) + timezone code (UTC+8 = 0x50) + "02"
        final long timestampSeconds = System.currentTimeMillis() / 1000L;
        final ByteArrayOutputStream payload = new ByteArrayOutputStream();
        payload.write(0x01);
        payload.write((int) (timestampSeconds >>> 24) & 0xff);
        payload.write((int) (timestampSeconds >>> 16) & 0xff);
        payload.write((int) (timestampSeconds >>> 8) & 0xff);
        payload.write((int) timestampSeconds & 0xff);
        payload.write(0x50); // UTC+8, (8*60)/15 + 48 = 0x50
        payload.write(0x02);

        final byte[] command = payload.toByteArray();
        final byte[] frame = encodeFrame(command, packetSerial, commandVersion);
        LOG.info("Sending A5 auth response: {}", StringUtils.bytesToHex(frame));

        try {
            final TransactionBuilder builder = performInitialized("A5 auth response");
            builder.write(writeCharacteristic, frame);
        } catch (final java.io.IOException e) {
            LOG.error("Failed to send A5 auth response", e);
        }
    }

    /** Encodes a single FE01 frame with the Lifesense non-standard CRC32. */
    private byte[] encodeFrame(final byte[] command, final byte[] packetSerial, final byte[] commandVersion) {
        final ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write(packetSerial, 0, packetSerial.length);
        body.write(commandVersion, 0, commandVersion.length);
        body.write(command, 0, command.length);

        final byte[] bodyBytes = body.toByteArray();
        final long crc = crc32(bodyBytes);

        final ByteArrayOutputStream frame = new ByteArrayOutputStream();
        frame.write(0xFE);
        frame.write(0x01);
        frame.write(bodyBytes.length + 4);
        frame.write(0x01); // first/only frame
        frame.write(bodyBytes, 0, bodyBytes.length);
        frame.write((int) (crc >>> 24) & 0xff);
        frame.write((int) (crc >>> 16) & 0xff);
        frame.write((int) (crc >>> 8) & 0xff);
        frame.write((int) crc & 0xff);
        return frame.toByteArray();
    }

    /** CRC32 with init=0, polynomial 0xEDB88320, no final xor (as used by Lifesense). */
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
            crc = (crc >>> 8) ^ table[(int) (((crc ^ b) & 0xff))];
        }
        return crc;
    }
}
