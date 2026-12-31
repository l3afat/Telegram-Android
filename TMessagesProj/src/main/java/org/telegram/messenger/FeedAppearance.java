package org.telegram.messenger;

import android.util.SparseArray;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** How posts look in the feed. The settings are common for the whole feed, and a folder may have its own ones instead. */
public class FeedAppearance {

    /** Posts take the whole width, there is no share button beside them. */
    public static final int WIDE = 1;
    /** Reactions are shown only on the posts with a reaction of the user. */
    public static final int HIDE_REACTIONS = 1 << 1;
    public static final int HIDE_COMMENTS = 1 << 2;

    /** The settings of the whole feed. */
    public static final int COMMON = 0;

    private static class Folder {
        boolean own;
        /** Kept while the folder uses the common ones, to be there when it is switched back. -1: it has never had them. */
        int value = -1;
    }

    private final FeedController controller;
    private int common;
    private final SparseArray<Folder> folders = new SparseArray<>();

    FeedAppearance(FeedController controller) {
        this.controller = controller;
    }

    public int get(int folderId) {
        return hasOwn(folderId) ? folders.get(folderId).value : common;
    }

    public boolean hasOwn(int folderId) {
        final Folder folder = folderId != COMMON ? folders.get(folderId) : null;
        return folder != null && folder.own;
    }

    public void setOwn(int folderId, boolean own) {
        Folder folder = folders.get(folderId);
        if (folder == null) {
            folders.put(folderId, folder = new Folder());
        }
        if (own && folder.value < 0) {
            folder.value = common;
        }
        folder.own = own;
        controller.onAppearanceChanged();
    }

    public void toggle(int folderId, int setting) {
        if (hasOwn(folderId)) {
            folders.get(folderId).value ^= setting;
        } else {
            common ^= setting;
        }
        controller.onAppearanceChanged();
    }

    void removeFolder(int folderId) {
        folders.remove(folderId);
        controller.saveAppearance();
    }

    void clear() {
        common = 0;
        folders.clear();
    }

    JSONObject save() throws JSONException {
        final JSONObject object = new JSONObject();
        object.put("common", common);
        final JSONArray array = new JSONArray();
        for (int i = 0; i < folders.size(); i++) {
            final JSONObject folder = new JSONObject();
            folder.put("id", folders.keyAt(i));
            folder.put("own", folders.valueAt(i).own);
            folder.put("value", folders.valueAt(i).value);
            array.put(folder);
        }
        object.put("folders", array);
        return object;
    }

    /** @param object null in the copies that were saved before these settings appeared */
    void load(JSONObject object) {
        clear();
        if (object == null) {
            return;
        }
        common = object.optInt("common");
        final JSONArray array = object.optJSONArray("folders");
        for (int i = 0; array != null && i < array.length(); i++) {
            final JSONObject saved = array.optJSONObject(i);
            if (saved != null) {
                final Folder folder = new Folder();
                folder.value = saved.optInt("value", -1);
                folder.own = saved.optBoolean("own") && folder.value >= 0;
                folders.put(saved.optInt("id"), folder);
            }
        }
    }
}
