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
import androidx.annotation.Nullable;

import de.greenrobot.dao.AbstractDao;
import de.greenrobot.dao.Property;
import nodomain.freeyourgadget.gadgetbridge.devices.AbstractSampleProvider;
import nodomain.freeyourgadget.gadgetbridge.entities.DaoSession;
import nodomain.freeyourgadget.gadgetbridge.entities.LSBand5ActivitySample;
import nodomain.freeyourgadget.gadgetbridge.entities.LSBand5ActivitySampleDao;
import nodomain.freeyourgadget.gadgetbridge.impl.GBDevice;
import nodomain.freeyourgadget.gadgetbridge.model.ActivityKind;

/**
 * Activity samples for the Lifesense LS BAND 5, populated from the A5
 * protocol's per-hour measurement records (command 0x57).
 */
public class LSBand5SampleProvider extends AbstractSampleProvider<LSBand5ActivitySample> {
    public LSBand5SampleProvider(final GBDevice device, final DaoSession session) {
        super(device, session);
    }

    @Override
    public ActivityKind normalizeType(final int rawType) {
        return ActivityKind.fromCode(rawType);
    }

    @Override
    public int toRawActivityKind(final ActivityKind activityKind) {
        return activityKind.getCode();
    }

    @Override
    public float normalizeIntensity(final int rawIntensity) {
        // The 24h chart's intensity axis is normalized to 0..1
        // (SleepStagesChartData.MAX_INTENSITY). Our raw intensity is the number
        // of steps per ~20 s realtime sample (or per spread minute): typical
        // walking is 10-40, brisk walking up to ~60, running beyond. Dividing
        // by 60 puts walking in the 0.2-0.7 band, comparable in visibility to
        // the fixed sleep-stage heights (0.10-0.25).
        return rawIntensity / 60.0f;
    }

    @Override
    public LSBand5ActivitySample createActivitySample() {
        return new LSBand5ActivitySample();
    }

    @Override
    public AbstractDao<LSBand5ActivitySample, ?> getSampleDao() {
        return getSession().getLSBand5ActivitySampleDao();
    }

    @Nullable
    @Override
    protected Property getRawKindSampleProperty() {
        return LSBand5ActivitySampleDao.Properties.RawKind;
    }

    @NonNull
    @Override
    protected Property getTimestampSampleProperty() {
        return LSBand5ActivitySampleDao.Properties.Timestamp;
    }

    @NonNull
    @Override
    protected Property getDeviceIdentifierSampleProperty() {
        return LSBand5ActivitySampleDao.Properties.DeviceId;
    }
}
