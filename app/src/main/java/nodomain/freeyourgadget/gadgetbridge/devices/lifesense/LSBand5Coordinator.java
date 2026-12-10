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

import androidx.annotation.NonNull;

import java.util.regex.Pattern;

import nodomain.freeyourgadget.gadgetbridge.R;
import nodomain.freeyourgadget.gadgetbridge.devices.DeviceCoordinator;
import nodomain.freeyourgadget.gadgetbridge.devices.SampleProvider;
import nodomain.freeyourgadget.gadgetbridge.entities.DaoSession;
import nodomain.freeyourgadget.gadgetbridge.devices.generic_hr.GenericHeartRateCoordinator;
import nodomain.freeyourgadget.gadgetbridge.impl.GBDevice;
import nodomain.freeyourgadget.gadgetbridge.impl.GBDeviceCandidate;
import nodomain.freeyourgadget.gadgetbridge.model.ActivitySample;
import nodomain.freeyourgadget.gadgetbridge.service.DeviceSupport;
import nodomain.freeyourgadget.gadgetbridge.service.devices.lifesense.LSBand5Support;

/**
 * Experimental coordinator for the Lifesense LS BAND 5.
 *
 * <p>Currently only standard BLE profiles are used:</p>
 * <ul>
 *     <li>Device Information Service (0x180A) for firmware / hardware versions</li>
 *     <li>Battery Service (0x180F) for the battery level</li>
 *     <li>Heart Rate Service (0x180D) for live heart rate samples</li>
 * </ul>
 *
 * <p>The proprietary A500/A501/A502 service is handled by LSBand5Support,
 * which performs the A5 login handshake and logs the pushed protobuf payloads.
 * Protobuf step/sleep decoding is not implemented yet.</p>
 */
public class LSBand5Coordinator extends GenericHeartRateCoordinator {
    private static final Pattern DEVICE_NAME = Pattern.compile("(?i)^LS[ _-]?BAND\\s*5.*");

    @Override
    public boolean supports(@NonNull final GBDeviceCandidate candidate) {
        final String name = candidate.getName();
        return name != null && DEVICE_NAME.matcher(name).matches();
    }

    @Override
    public boolean isExperimental() {
        return true;
    }

    @Override
    public String getManufacturer() {
        return "Lifesense";
    }

    @Override
    public int getDeviceNameResource() {
        return R.string.devicetype_ls_band_5;
    }

    @Override
    public int getDefaultIconResource() {
        return R.drawable.ic_device_h30_h10;
    }

    @Override
    public DeviceCoordinator.DeviceKind getDeviceKind(@NonNull final GBDevice device) {
        return DeviceCoordinator.DeviceKind.FITNESS_BAND;
    }

    @Override
    public DeviceSupport createDeviceSupport(@NonNull final GBDevice device) {
        return new LSBand5Support();
    }

    @Override
    public boolean supportsHeartRateMeasurement(@NonNull final GBDevice device) {
        // Not implemented yet: the A5 driver currently only handles the login handshake.
        return false;
    }

    @Override
    public boolean supportsActivityTracking(@NonNull final GBDevice device) {
        return true;
    }

    @Override
    public boolean supportsStepCounter(@NonNull final GBDevice device) {
        // Required for the device card / dashboard daily totals to be loaded.
        return true;
    }

    @Override
    public boolean supportsSleepMeasurement(@NonNull final GBDevice device) {
        // Sleep stages derived from the 0x52 movement values; the sleep session
        // is auto-segmented by DefaultSleepSessionProvider from the samples.
        return true;
    }

    @Override
    public boolean supportsActiveCalories(@NonNull final GBDevice device) {
        // Active calories are differenced from the 0x51 realtime totals and
        // stored per sample; required for ActiveCaloriesSyncer to run.
        return true;
    }

    @Override
    public boolean supportsActivityDistance(@NonNull final GBDevice device) {
        // Distance is differenced from the 0x51 realtime totals; required for
        // DistanceSyncer to run.
        return true;
    }

    @Override
    public SampleProvider<? extends ActivitySample> getSampleProvider(final GBDevice device, final DaoSession session) {
        return new LSBand5SampleProvider(device, session);
    }
}

