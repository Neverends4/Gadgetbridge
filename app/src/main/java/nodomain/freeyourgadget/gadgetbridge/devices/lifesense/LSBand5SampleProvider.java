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
        return rawIntensity;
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
