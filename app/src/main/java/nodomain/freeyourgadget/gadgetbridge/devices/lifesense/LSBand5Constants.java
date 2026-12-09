package nodomain.freeyourgadget.gadgetbridge.devices.lifesense;

import java.util.UUID;

/** Constants extracted from the official Lifesense 4.10.1 APK (A5 pedometer protocol). */
public final class LSBand5Constants {
    /** A5 proprietary pedometer service. */
    public static final UUID UUID_SERVICE_A5 = UUID.fromString("0000a500-0000-1000-8000-00805f9b34fb");
    /** Indication/notification channel used by the band to send login requests and protobuf data. */
    public static final UUID UUID_CHAR_A501 = UUID.fromString("0000a501-0000-1000-8000-00805f9b34fb");
    /** Write channel used by the phone to send commands. */
    public static final UUID UUID_CHAR_A502 = UUID.fromString("0000a502-0000-1000-8000-00805f9b34fb");
    /**
     * Additional notification channel on the A5 service. The official app
     * enables notifications for A501, A502 and A503 alike
     * (BluetoothGattHandler + PedometerPairWorker), so data may also arrive here.
     */
    public static final UUID UUID_CHAR_A503 = UUID.fromString("0000a503-0000-1000-8000-00805f9b34fb");

    /** FE01 is the protobuf payload header, not the A5 frame header. */
    public static final byte[] PROTOBUF_HEADER = new byte[]{(byte) 0xFE, 0x01};

    private LSBand5Constants() {
    }
}
