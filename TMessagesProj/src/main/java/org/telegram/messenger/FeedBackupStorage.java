package org.telegram.messenger;

import java.io.File;
import java.util.ArrayList;

/** The place where the copies of the themes are kept. {@link FeedBackup} does not depend on what it is. All of it is called on the UI thread, and answers there. */
public interface FeedBackupStorage {

    class Copy {
        public final int date;
        /** What the storage needs to find the copy. */
        final Object source;

        Copy(int date, Object source) {
            this.date = date;
            this.source = source;
        }
    }

    /** Takes the place of the copy that this device has made or loaded before; the copies it does not know about stay. */
    void save(File file, int themesCount, Utilities.Callback<Boolean> done);

    /** The newest first, null if they could not be requested. */
    void list(Utilities.Callback<ArrayList<Copy>> done);

    /** The file belongs to the storage; null if it could not be loaded. */
    void load(Copy copy, Utilities.Callback<File> done);

    /** The themes were taken from this copy: the next one takes its place. */
    void onUsed(Copy copy);
}
