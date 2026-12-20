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
package nodomain.freeyourgadget.gadgetbridge.database.schema;

import android.database.sqlite.SQLiteDatabase;

import nodomain.freeyourgadget.gadgetbridge.database.DBHelper;
import nodomain.freeyourgadget.gadgetbridge.database.DBUpdateScript;
import nodomain.freeyourgadget.gadgetbridge.entities.LSBand5ActivitySampleDao;

/**
 * The LS Band 5 sample table was created without the rawIntensity column
 * (the base-class setter is a no-op for undeclared properties), so the
 * per-sample intensity was never persisted and the charts rendered all
 * activity at zero height. Existing rows get -1 (= NOT_MEASURED), which
 * keeps old sleep rows on their fixed stage heights; old activity rows
 * keep no intensity (the values were never stored).
 */
public class GadgetbridgeUpdate_164 implements DBUpdateScript {
    @Override
    public void upgradeSchema(final SQLiteDatabase db) {
        DBHelper.addColumnIfNotExist(
                LSBand5ActivitySampleDao.TABLENAME,
                LSBand5ActivitySampleDao.Properties.RawIntensity.columnName,
                "INTEGER NOT NULL DEFAULT -1",
                db
        );
    }

    @Override
    public void downgradeSchema(final SQLiteDatabase db) {
    }
}
