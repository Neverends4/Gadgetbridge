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
package nodomain.freeyourgadget.gadgetbridge.devices.lifesense;

import java.util.UUID;

/** Protocol constants for the Lifesense A5 pedometer protocol (reference client 4.10.1). */
public final class LSBand5Constants {
    /** A5 proprietary pedometer service. */
    public static final UUID UUID_SERVICE_A5 = UUID.fromString("0000a500-0000-1000-8000-00805f9b34fb");
    /** Indication/notification channel used by the band to send login requests and protobuf data. */
    public static final UUID UUID_CHAR_A501 = UUID.fromString("0000a501-0000-1000-8000-00805f9b34fb");
    /** Write channel used by the phone to send commands. */
    public static final UUID UUID_CHAR_A502 = UUID.fromString("0000a502-0000-1000-8000-00805f9b34fb");
    /**
     * Additional notification channel on the A5 service. Reference client
     * behavior enables notifications for A501, A502 and A503 alike, so data
     * may also arrive here.
     */
    public static final UUID UUID_CHAR_A503 = UUID.fromString("0000a503-0000-1000-8000-00805f9b34fb");

    /**
     * FCC0 service / FCC8 characteristic: the reference client reads FCC8 on
     * demand; the response layout is:
     * byte[6] = flag (0 normal work, 1 charging, 0xFF non), byte[7..8] = battery voltage
     * in mV (big-endian). Present in the LS Band 5 GATT table (fcc0 service).
     */
    public static final UUID UUID_SERVICE_FCC0 = UUID.fromString("0000fcc0-0000-1000-8000-00805f9b34fb");
    public static final UUID UUID_CHAR_FCC8 = UUID.fromString("0000fcc8-0000-1000-8000-00805f9b34fb");

    /** FE01 is the protobuf payload header, not the A5 frame header. */
    public static final byte[] PROTOBUF_HEADER = new byte[]{(byte) 0xFE, 0x01};

    private LSBand5Constants() {
    }
}
